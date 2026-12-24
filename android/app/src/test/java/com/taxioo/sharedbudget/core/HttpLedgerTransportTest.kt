package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

class HttpLedgerTransportTest : StoreFixture() {
    private class LocalRequest(uri: URI) : HttpURLConnection(uri.toURL()) {
        val request = ByteArrayOutputStream()
        var result = """{"status":"added"}"""
        var httpStatus = 200
        var closed = false
        var readBody = false

        override fun connect() = fail("실제 연결은 사용하지 않아요.")
        override fun usingProxy() = false
        override fun disconnect() { closed = true }
        override fun getOutputStream() = request
        override fun getResponseCode() = httpStatus
        override fun getErrorStream(): InputStream = throw AssertionError("오류 본문을 읽었어요.")
        override fun getInputStream(): InputStream {
            readBody = true
            return result.byteInputStream()
        }
        fun body() = JSONObject(request.toString("UTF-8"))
    }

    private val connection = LedgerConnection.parse(code())
    private val payment = LedgerPayment.from(SharePayment(1, 1, 12000, "테스트 가게", date.atTime(9, 0)), "sb-1234abcd-1")
    private lateinit var request: LocalRequest
    private fun transport(httpStatus: Int, result: String) = HttpLedgerTransport { uri ->
        LocalRequest(uri).also {
            request = it
            it.httpStatus = httpStatus
            it.result = result
        }
    }

    @Test fun allFourCallsUseOnlyTheirRpcFields() {
        assertTrue(transport(200, """{"status":"duplicate"}""").send(connection, payment).accepted)
        assertEquals("/rest/v1/rpc/ingest_card_payment", request.url.path)
        assertEquals("https", request.url.protocol)
        assertEquals("POST", request.requestMethod)
        assertEquals(connection.publicKey, request.getRequestProperty("apikey"))
        assertEquals(connection.token, request.body().getString("p_token"))
        assertFalse(request.instanceFollowRedirects)
        assertFalse(request.useCaches)
        assertTrue(request.closed)

        assertTrue(transport(200, """{"status":"missing"}""").withdraw(connection, payment.externalId).withdrawn)
        assertEquals("/rest/v1/rpc/withdraw_card_payment", request.url.path)
        assertEquals(setOf("p_token", "p_external_id"), request.body().keys().asSequence().toSet())

        assertTrue(transport(200, """{"status":"ok"}""").reportStatus(connection, "1.1", 1000).reported)
        assertEquals("/rest/v1/rpc/card_report_status", request.url.path)
        assertEquals(setOf("p_token", "p_status"), request.body().keys().asSequence().toSet())
        val status = request.body().getJSONObject("p_status")
        assertEquals(setOf("app_version", "pending_review"), status.keys().asSequence().toSet())
        assertEquals("1.1", status.getString("app_version"))
        assertEquals(999, status.getInt("pending_review"))

        val work = WorkDay(date, "none")
        val days = transport(200, JSONArray().put(work.toJson()).toString()).workDays(connection, date)
        assertEquals("/rest/v1/rpc/card_work_days", request.url.path)
        assertEquals(setOf("p_token", "p_from"), request.body().keys().asSequence().toSet())
        assertEquals(date.toString(), request.body().getString("p_from"))
        assertEquals(listOf(work), days.days)
    }

    @Test fun redirectsAndFailuresNeverReadResponseBodies() {
        for (status in listOf(301, 302, 307, 308, 400, 401, 500)) {
            val response = transport(status, "test-token").send(connection, payment)
            assertEquals(status, response.httpStatus)
            assertNull(response.status)
            assertFalse(request.instanceFollowRedirects)
            assertFalse(request.readBody)
            assertTrue(request.closed)
        }
    }

    @Test fun oversizedAndMalformedResponsesAreDiscardedWithoutDiagnostics() {
        val invalid = listOf("test-token", " ".repeat(8192) + """{"status":"added"}""")
        for (body in invalid) {
            val error = runCatching { transport(200, body).send(connection, payment) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertFalse(error!!.message!!.contains("test-token"))
            assertNull(error.cause)
            assertTrue(request.closed)
        }
        val tooManyRows = JSONArray(List(47) { WorkDay(date, "none").toJson() }).toString()
        for (body in listOf(tooManyRows, " ".repeat(131072) + "[]")) {
            assertTrue(runCatching { transport(200, body).workDays(connection, date) }.exceptionOrNull() is IOException)
            assertTrue(request.closed)
        }
        val result = transport(200, """{"status":"test-token"}""").send(connection, payment)
        assertNull(result.status)
    }
}
