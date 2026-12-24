package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/** 기기 토큰이 들어 있으므로 로그, API 상태, 백업에 이 객체나 원문을 내보내지 않는다. */
class LedgerConnection private constructor(val url: String, val publicKey: String, val token: String, val host: String) {
    // 패딩·JSON 공백만 바꿔 붙여도 같은 연결이다. 4xx로 중단된 연결을 구별할 때만 쓴다.
    val fingerprint: String = MessageDigest.getInstance("SHA-256")
        .digest(listOf(url, publicKey, token).joinToString("\u0000").toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    companion object {
        fun parse(code: String): LedgerConnection {
            try {
                val clean = code.trim()
                require(clean.length <= 16384 && clean.startsWith("SB1."))
                val encoded = clean.removePrefix("SB1.")
                require(encoded.matches(Regex("[A-Za-z0-9_-]+={0,2}")))
                val json = parseObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(encoded))).toString())
                fun value(key: String): String = (json.opt(key) as? String)?.takeIf {
                    it.isNotBlank() && it.none { c -> c.isWhitespace() || c.isISOControl() }
                } ?: throw IllegalArgumentException()
                val uri = URI(value("u"))
                require(uri.scheme.equals("https", ignoreCase = true))
                require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
                require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")
                require(uri.port == -1 || uri.port in 1..65535)
                val host = uri.host.lowercase(Locale.ROOT)
                val url = URI("https", null, host, if (uri.port == 443) -1 else uri.port, null, null, null).toASCIIString()
                return LedgerConnection(url, value("k"), value("t"), host)
            } catch (_: Exception) {
                throw InputError("연결 코드가 맞지 않아요. 장부에서 새로 만든 코드를 붙여 넣어 주세요.")
            }
        }
    }
}

/** 전송에 필요한 값만 담는다. 문자 원문·카드번호·잔액·그 밖의 거래 정보는 포함하지 않는다. */
class LedgerPayment(
    val externalId: String,
    val amount: Long,
    val merchant: String,
    val paidAt: String,
    val category: String,
    val cancel: Boolean,
) {
    fun requestBody(token: String): JSONObject = JSONObject()
        .put("p_token", token).put("p_amount", amount).put("p_merchant", merchant).put("p_paid_at", paidAt)
        .put("p_category", category).put("p_external_id", externalId).put("p_cancel", cancel)

    companion object {
        fun from(payment: SharePayment, externalId: String): LedgerPayment {
            val paidAt = payment.at.atZone(SharedRules.SEOUL).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            return LedgerPayment(externalId, payment.amount, payment.merchant?.takeIf { it.isNotBlank() } ?: "카드 결제",
                paidAt, sharedBudgetCategory(payment.merchant), payment.cancel)
        }

        fun sentAt(): String = OffsetDateTime.now(SharedRules.SEOUL).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }
}

fun sharedBudgetCategory(merchant: String?): String {
    val name = merchant.orEmpty().lowercase(Locale.ROOT).replace(Regex("\\s+"), "")
    val coupangMembership = ("쿠팡" in name || "coupang" in name) &&
        listOf("멤버십", "멤버쉽", "membership").any { it in name }
    if (coupangMembership || listOf("쿠팡이츠", "쿠팡와우", "coupangeats", "coupangwow").any { it in name }) return "other"
    return if (Parsing.isMart(merchant) ||
        listOf("롯데프레시", "gsthefresh", "gs더프레시", "컬리", "슈퍼", "정육", "하나로", "쿠팡").any { it in name }
    ) "grocery" else "other"
}

data class LedgerResponse(
    val httpStatus: Int, val status: String? = null, val days: List<WorkDay>? = null,
) {
    val accepted: Boolean get() = httpStatus == 200 && status in setOf("added", "duplicate")
    val withdrawn: Boolean get() = httpStatus == 200 && status in setOf("removed", "missing")
    val reported: Boolean get() = httpStatus == 200 && status == "ok"
}

fun interface LedgerTransport {
    @Throws(IOException::class)
    fun send(connection: LedgerConnection, payment: LedgerPayment): LedgerResponse

    fun withdraw(connection: LedgerConnection, externalId: String): LedgerResponse = LedgerResponse(501)
    fun reportStatus(connection: LedgerConnection, appVersion: String, pendingReview: Int): LedgerResponse = LedgerResponse(501)
    fun workDays(connection: LedgerConnection, from: LocalDate): LedgerResponse = LedgerResponse(501)
}

/** 리다이렉트로 다른 호스트에 토큰·결제가 전달되는 것도 허용하지 않는다. */
class HttpLedgerTransport internal constructor(private val openConnection: (URI) -> HttpURLConnection) : LedgerTransport {
    constructor() : this({ it.toURL().openConnection() as HttpURLConnection })

    override fun send(connection: LedgerConnection, payment: LedgerPayment) =
        rpc(connection, "ingest_card_payment", payment.requestBody(connection.token))

    override fun withdraw(connection: LedgerConnection, externalId: String) =
        rpc(connection, "withdraw_card_payment", JSONObject().put("p_token", connection.token).put("p_external_id", externalId))

    override fun reportStatus(connection: LedgerConnection, appVersion: String, pendingReview: Int) =
        rpc(connection, "card_report_status", JSONObject().put("p_token", connection.token).put("p_status",
            JSONObject().put("app_version", appVersion.take(40)).put("pending_review", pendingReview.coerceIn(0, 999))))

    override fun workDays(connection: LedgerConnection, from: LocalDate) =
        rpc(connection, "card_work_days", JSONObject().put("p_token", connection.token).put("p_from", from.toString()), work = true)

    private fun rpc(connection: LedgerConnection, name: String, arguments: JSONObject, work: Boolean = false): LedgerResponse {
        return try {
            post(connection, name, arguments, work)
        } catch (_: Exception) {
            throw IOException("장부와 통신하지 못했어요.")
        }
    }

    private fun post(connection: LedgerConnection, name: String, arguments: JSONObject, work: Boolean): LedgerResponse {
        val http = openConnection(URI("${connection.url}/rest/v1/rpc/$name"))
        try {
            http.requestMethod = "POST"
            http.connectTimeout = 10_000
            http.readTimeout = 10_000
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.doOutput = true
            http.setRequestProperty("apikey", connection.publicKey)
            http.setRequestProperty("Content-Type", "application/json")
            val bytes = arguments.toString().toByteArray(Charsets.UTF_8)
            http.setFixedLengthStreamingMode(bytes.size)
            http.outputStream.use { it.write(bytes) }
            val code = http.responseCode
            // 오류 본문과 예외 원문은 거래·토큰을 포함할 수 있어 저장하지 않는다.
            if (code != 200) return LedgerResponse(code)
            val body = http.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val out = StringBuilder()
                val buffer = CharArray(1024)
                while (true) {
                    val n = reader.read(buffer)
                    if (n < 0) break
                    if (out.length + n > (if (work) 131072 else 8192)) throw IOException()
                    out.append(buffer, 0, n)
                }
                out.toString()
            }
            return if (work) {
                val rows = JSONArray(body)
                require(rows.length() <= 46)
                LedgerResponse(code, days = rows.objects().map { workDayFromJson(it) })
            } else LedgerResponse(code, parseObject(body).optString("status").takeIf {
                it in setOf("added", "duplicate", "removed", "missing", "ok")
            })
        } finally {
            http.disconnect()
        }
    }
}

internal fun WorkDay.toJson(): JSONObject = JSONObject().put("work_date", date.toString()).put("kind", kind)
    .putN("start_at", start?.atZone(SharedRules.SEOUL)?.toOffsetDateTime()?.toString())
    .putN("end_at", end?.atZone(SharedRules.SEOUL)?.toOffsetDateTime()?.toString()).putN("read_at", readAt)
    .put("leaves", JSONArray(leaves.map { leave ->
        if (leave.allDay) JSONObject().put("all_day", true)
        else JSONObject().putN("start", leave.start?.atZone(SharedRules.SEOUL)?.toOffsetDateTime()?.toString())
            .putN("end", leave.end?.atZone(SharedRules.SEOUL)?.toOffsetDateTime()?.toString())
    }))

internal fun workDayFromJson(o: JSONObject): WorkDay {
    val date = LocalDate.parse(o.getString("work_date"))
    val kind = o.getString("kind")
    require(kind in setOf("office", "remote", "in_progress", "none"))
    val start = o.str("start_at")?.let { SharedRules.seoulTime(it) }
    val end = o.str("end_at")?.let { SharedRules.seoulTime(it) }
    require(kind !in setOf("office", "remote", "in_progress") || start != null)
    require(kind !in setOf("office", "remote") || (end != null && start != null && end > start))
    require(start == null || start.toLocalDate() == date)
    val leaves = (o.optJSONArray("leaves") ?: JSONArray()).also { require(it.length() <= 5) }.objects().map {
        if (it.optBoolean("all_day")) WorkLeave(allDay = true)
        else {
            val from = SharedRules.seoulTime(it.getString("start"))
            val to = SharedRules.seoulTime(it.getString("end"))
            require(to > from)
            WorkLeave(start = from, end = to)
        }
    }
    return WorkDay(date, kind, start, end, leaves, o.str("read_at"))
}
