package com.taxioo.sharedbudget.core

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.Base64

class LedgerTest {
    private val now = LocalDateTime.of(2026, 12, 14, 18, 20)
    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var s: Store
    private fun obj(vararg pairs: Pair<String, Any?>) = JSONObject().apply { pairs.forEach { (k, v) -> putN(k, v) } }
    private fun encode(json: String, padded: Boolean = false): String {
        val encoder = if (padded) Base64.getUrlEncoder() else Base64.getUrlEncoder().withoutPadding()
        val input = if (padded && json.toByteArray(Charsets.UTF_8).size % 3 == 0) "$json " else json
        return "SB1." + encoder.encodeToString(input.toByteArray(Charsets.UTF_8))
    }
    private fun code(token: String = "test-device-token", url: String = "https://budget.example.invalid", padded: Boolean = false) =
        encode(obj("u" to url, "k" to "test-public-key", "t" to token).toString(), padded)

    private fun message(digits: String = "1234", time: String = "18:20", merchant: String = "롯데마트", cancel: Boolean = false) =
        "신한카드($digits)${if (cancel) "승인취소" else "승인"} 홍*동 12,000원(일시불)12/14 $time $merchant"
    private fun ingest(text: String = message()) = s.ingest(text, "noti", now)
    private fun status() = s.status(JSONObject())
    private fun pending() = status().getInt("pending")
    private fun connect() = s.setConnection(code())

    private class FakeTransport(var response: LedgerResponse = LedgerResponse(200, "added")) : LedgerTransport {
        val requests = mutableListOf<JSONObject>()
        var fail = false
        override fun send(connection: LedgerConnection, payment: LedgerPayment): LedgerResponse {
            requests.add(payment.requestBody(connection.token))
            if (fail) throw IOException("private diagnostic that must not reach settings")
            return response
        }
    }

    @Before fun setUp() {
        dir = Files.createTempDirectory("shared-budget").toFile()
        file = File(dir, "finance.json")
        s = Store(file)
        s.ensureStartDate(now.toLocalDate())
        s.saveCard(obj("name" to "테스트 카드", "keywords" to "신한", "last4" to "1234", "mode" to "rules"))
    }

    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun connectionCodeAcceptsPaddingAndOptionalTrailingSlash() {
        val a = LedgerConnection.parse(code(padded = true))
        val b = LedgerConnection.parse("  ${code(url = "https://budget.example.invalid/")}\n")
        assertEquals("budget.example.invalid", a.host)
        assertEquals("https://budget.example.invalid", a.url)
        assertEquals("test-public-key", a.publicKey)
        assertEquals("test-device-token", a.token)
        assertEquals(a.fingerprint, b.fingerprint)
        assertTrue(code(padded = true).endsWith('='))
        assertFalse(code().substringAfter('.').contains('='))
    }

    @Test fun malformedAndNonHttpsCodesAreRejectedInKoreanWithoutEchoingInput() {
        val invalid = listOf("", "SB2.abc", "SB1.!!!", "SB1.a", encode("not json"), encode("[]"),
            encode(obj("u" to "https://budget.example.invalid", "k" to 12, "t" to "token").toString()),
            encode(obj("u" to "https://budget.example.invalid", "k" to "key").toString()),
            code(url = "http://budget.example.invalid"), code(url = "https:///missing-host"),
            code(url = "https://user:password@budget.example.invalid"), code(url = "https://budget.example.invalid?token=x"),
            code(url = "https://budget.example.invalid#fragment"), code(url = "https://budget.example.invalid/path"),
            code(url = "https://budget.example.invalid:70000"), code(token = "token\r\nheader"))
        for (input in invalid) {
            val error = runCatching { LedgerConnection.parse(input) }.exceptionOrNull()
            assertTrue(error is InputError)
            assertTrue(error!!.message!!.contains("연결 코드"))
            assertFalse(error.message!!.contains("password"))
        }
    }

    @Test fun cancellationHasPositiveAmountAndSeoulTimestampAndOnlyContractFields() {
        ingest(message(time = "18:19"))
        val tx = ingest(message(cancel = true)).paymentId!!
        assertEquals(2, pending())
        connect()
        val fake = FakeTransport()
        s.send(fake)
        val body = fake.requests.single { it.getBoolean("p_cancel") }
        assertEquals(setOf("p_token", "p_amount", "p_merchant", "p_paid_at", "p_category", "p_external_id", "p_cancel"), body.keys().asSequence().toSet())
        assertEquals(12000L, body.getLong("p_amount"))
        assertEquals("롯데마트", body.getString("p_merchant"))
        assertEquals("2026-12-14T18:20:00+09:00", body.getString("p_paid_at"))
        assertTrue(body.getString("p_external_id").matches(Regex("sb-[a-f0-9]{8}-$tx")))
        assertEquals("grocery", body.getString("p_category"))
        assertTrue(body.getBoolean("p_cancel"))
    }

    @Test fun missingMerchantUsesCardPaymentAndSeoulTimestamp() {
        val tx = ingest(message(merchant = "")).paymentId!!
        s.updatePayment(tx, "shared")
        connect()
        val fake = FakeTransport()
        s.send(fake)
        assertEquals("카드 결제", fake.requests.single().getString("p_merchant"))
        assertEquals("2026-12-14T18:20:00+09:00", fake.requests.single().getString("p_paid_at"))
        assertFalse(fake.requests.single().getBoolean("p_cancel"))
    }

    @Test fun groceriesExcludeDeliveryMembershipsAndConvenienceStores() {
        for (merchant in listOf("롯데마트", "노브랜드", "쿠팡", "롯데프레시", "GS THE FRESH", "gs the fresh 테스트점",
            "GS더프레시", "컬리", "마켓컬리", "우리 슈퍼", "동네 정육", "하나로")) {
            assertEquals(merchant, "grocery", sharedBudgetCategory(merchant))
        }
        for (merchant in listOf("쿠팡이츠", "쿠팡 이츠", "쿠팡와우", "쿠팡 와우 멤버십", "쿠팡 멤버십", "외식", "국밥 식당", "GS25", "이마트24")) {
            assertEquals(merchant, "other", sharedBudgetCategory(merchant))
        }
        assertEquals("other", sharedBudgetCategory(null))
    }

    @Test fun outboxAndAcknowledgementsSurviveRestartAndDuplicateResponseCountsOnce() {
        ingest()
        connect()
        s = Store(file)
        assertEquals(1, pending())
        assertTrue(status().getBoolean("connected"))
        val fake = FakeTransport(LedgerResponse(200, "duplicate"))
        s.send(fake)
        assertEquals(0, pending())
        assertEquals(1, status().getInt("sent_count"))
        assertTrue(status().getString("last_sent_at").endsWith("+09:00"))
        s = Store(file)
        s.send(fake)
        assertEquals(1, fake.requests.size)
        assertEquals(1, status().getInt("sent_count"))
    }

    @Test fun serverAndNetworkFailuresKeepOutboxUntilNextAttempt() {
        ingest()
        connect()
        val fake = FakeTransport(LedgerResponse(503))
        s.send(fake)
        assertEquals(1, fake.requests.size)
        assertEquals(1, pending())
        assertFalse(status().isNull("last_error"))
        assertEquals(0, status().getInt("sent_count"))
        s = Store(file)
        fake.fail = true
        s.send(fake)
        assertEquals(2, fake.requests.size)
        assertEquals(1, pending())
        assertFalse(status().toString().contains("private diagnostic"))
        assertFalse(status().getBoolean("retry_blocked"))
        fake.fail = false
        fake.response = LedgerResponse(200, "added")
        s.send(fake)
        assertEquals(0, pending())
        assertTrue(status().isNull("last_error"))
        assertEquals(fake.requests[0].getString("p_external_id"), fake.requests[2].getString("p_external_id"))
    }

    @Test fun unexpectedSuccessBodyAndRedirectAreNotAcknowledged() {
        ingest()
        connect()
        val fake = FakeTransport(LedgerResponse(200, "unexpected"))
        s.send(fake)
        assertEquals(1, pending())
        fake.response = LedgerResponse(302)
        s.send(fake)
        assertEquals(1, pending())
        assertEquals(0, status().getInt("sent_count"))
    }

    @Test fun clientErrorStopsSameConnectionAcrossRestartReconnect() {
        ingest()
        connect()
        val fake = FakeTransport(LedgerResponse(401))
        s.send(fake)
        assertEquals("연결 코드가 맞지 않아요. 장부에서 새로 만든 코드를 붙여 넣어 주세요.", status().getString("last_error"))
        assertTrue(status().getBoolean("retry_blocked"))
        s = Store(file)
        s.send(fake)
        s.setConnection(code(padded = true))
        s.send(fake)
        s.setConnection(null)
        s.setConnection(code())
        s.send(fake)
        assertEquals(1, fake.requests.size)
        assertEquals(1, pending())
        s.setConnection(code(token = "replacement-token"))
        assertFalse(status().getBoolean("retry_blocked"))
        fake.response = LedgerResponse(200, "added")
        s.send(fake)
        assertEquals("replacement-token", fake.requests.last().getString("p_token"))
        assertEquals(0, pending())
    }

    @Test fun noConnectionOrDisconnectKeepsPendingWithoutSending() {
        ingest()
        val fake = FakeTransport()
        s.send(fake)
        assertTrue(fake.requests.isEmpty())
        connect()
        s.setConnection(null)
        s = Store(file)
        s.send(fake)
        assertFalse(status().getBoolean("connected"))
        assertTrue(status().isNull("host"))
        assertEquals(1, pending())
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun secretsAndPaymentContentsAreAbsentFromStatusAndErrors() {
        connect()
        ingest(message(merchant = "테스트가게"))
        val api = Api(s, { JSONObject() })
        val results = listOf(
            status(), api.handle("GET", "/api/status", null).body,
            api.handle("PUT", "/api/connection", obj("code" to code()).toString()).body,
            api.handle("PUT", "/api/connection", obj("code" to code(token = "not valid")).toString()).body,
            api.handle("PUT", "/api/connection", "{"+code()).body,
        )
        for (result in results) {
            for (secret in listOf(code(), "SB1.", "test-device-token", "test-public-key", "테스트가게", "홍*동")) {
                assertFalse(result.toString().contains(secret))
            }
        }
        assertEquals("budget.example.invalid", status().getString("host"))
        assertTrue(Store(file).status(JSONObject()).getBoolean("connected"))
    }

    @Test fun disconnectDuringSendStopsFollowingPaymentsAndDoesNotHoldStoreLock() {
        connect()
        ingest()
        ingest(message(time = "18:21"))
        var calls = 0
        s.send(LedgerTransport { _, _ ->
            calls++
            val reader = Thread { s.setConnection(null) }
            reader.start()
            reader.join(2000)
            assertFalse("네트워크 처리 중 Store 잠금이 잡혀 있어요", reader.isAlive)
            LedgerResponse(200, "added")
        })
        assertEquals(1, calls)
        assertEquals(1, pending())
        assertEquals(1, status().getInt("sent_count"))
        assertFalse(status().getBoolean("connected"))
    }
}
