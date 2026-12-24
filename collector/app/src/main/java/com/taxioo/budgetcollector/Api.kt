package com.taxioo.budgetcollector

import com.taxioo.budgetcollector.core.*
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

class ApiFailure(val disconnected: Boolean = false, val missing: Boolean = false) : Exception(
    if (disconnected) "연결 코드가 끊겼어요" else "장부에 연결하지 못했어요. 잠시 뒤 다시 확인해 주세요."
)

class Api(private val connection: ConnectionCode) {
    fun pendingPayments(): List<Payment> = safe {
        val array = JSONArray(call("collector_pending_payments", JSONObject()))
        (0 until array.length()).map { i ->
            val row = array.getJSONObject(i)
            val id = row.getString("id")
            require(UUID.fromString(id).toString() == id)
            val amount = row.getLong("amount")
            require(amount in 1..Int.MAX_VALUE.toLong())
            Payment(id, amount.toInt(), row.getString("merchant"), OffsetDateTime.parse(row.getString("paid_at")))
        }
    }
    fun submit(payment: Payment, receipt: Receipt): String = safe {
        require(receipt.valid() && PaymentMatcher.matches(receipt, payment))
        JSONObject(call("collector_submit_purchase", JSONObject().put("p_transaction_id", payment.id)
            .put("p_receipt", Payloads.receipt(receipt)))).getString("status").also {
            require(it in setOf("added", "duplicate", "mismatch", "not_found"))
        }
    }
    fun putPhotos(payment: Payment, receipt: Receipt, batch: List<ProductPhoto>): Int = safe {
        require(PaymentMatcher.matches(receipt, payment) && batch.size <= PhotoRules.BATCH)
        val result = JSONObject(call("collector_put_photos", JSONObject().put("p_transaction_id", payment.id)
            .put("p_photos", Payloads.photos(receipt, batch))))
        when (result.getString("status")) {
            "ok" -> result.getInt("saved").also { require(it in 0..batch.size) }
            else -> throw ApiFailure()
        }
    }
    /** An empty list writes nothing. It only tells whether the ledger already has the 0.2.0 tables and functions. */
    fun photosReady(payment: Payment): Boolean = safe {
        try {
            JSONObject(call("collector_put_photos", JSONObject().put("p_transaction_id", payment.id)
                .put("p_photos", JSONArray()))).getString("status") in setOf("not_found", "invalid")
        } catch (e: ApiFailure) { if (e.missing) false else throw e }
    }
    fun report(status: JSONObject) = safe {
        require(JSONObject(call("collector_report_status", JSONObject().put("p_status", status))).getString("status") == "ok")
    }
    fun putWorkDays(days: List<WorkDay>): Boolean = safe {
        require(days.isNotEmpty())
        val result = JSONObject(call("collector_put_work_days", JSONObject().put("p_days", Payloads.workDays(days))))
        require(result.getString("status") == "ok")
        val saved = result.getInt("saved")
        val skipped = result.getInt("skipped")
        require(saved >= 0 && skipped >= 0 && saved + skipped == days.size)
        // HTTP 200 alone is not a successful daily sync: the RPC can skip invalid rows.
        saved == days.size && skipped == 0
    }
    private fun <T> safe(block: () -> T): T = try { block() } catch (e: ApiFailure) { throw e } catch (_: Exception) { throw ApiFailure() }
    private fun call(function: String, args: JSONObject): String = safe {
        val http = URL("${connection.url}/rest/v1/rpc/$function").openConnection() as HttpURLConnection
        try {
            http.requestMethod = "POST"
            http.instanceFollowRedirects = false
            http.connectTimeout = 15000
            http.readTimeout = 15000
            http.setRequestProperty("apikey", connection.key)
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Accept", "application/json")
            http.doOutput = true
            val bytes = args.put("p_token", connection.token).toString().toByteArray(Charsets.UTF_8)
            http.setFixedLengthStreamingMode(bytes.size)
            try { http.outputStream.use { it.write(bytes) } } finally { bytes.fill(0) }
            val code = http.responseCode
            if (code == 401 || code == 403) throw ApiFailure(true)
            if (code == 404 && function == "collector_put_photos") throw ApiFailure(missing = true)
            if (code in 300..399) throw ApiFailure()
            // A page can contain 200 merchants with up to 100 multibyte characters each.
            val responseLimit = if (function == "collector_pending_payments") 192 * 1024 else 65536
            if (http.contentLengthLong > responseLimit) throw ApiFailure()
            val stream = if (code in 200..299) http.inputStream else http.errorStream
            val result = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > responseLimit) throw ApiFailure()
                    out.write(buffer, 0, count)
                }
                out.toString("UTF-8")
            }.orEmpty()
            val serverCode = try { JSONObject(result).optString("code") } catch (_: Exception) { "" }
            if (serverCode == "28000") throw ApiFailure(true)
            if (function == "collector_put_photos" && serverCode == "PGRST202") throw ApiFailure(missing = true)
            if (code !in 200..299) throw ApiFailure()
            result
        } finally { http.disconnect() }
    }
}
