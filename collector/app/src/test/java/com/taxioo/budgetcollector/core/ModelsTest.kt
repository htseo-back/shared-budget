package com.taxioo.budgetcollector.core

import java.time.OffsetDateTime
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelsTest {
    private fun code(url: String = "https://example.invalid/", key: String = "public-test", token: String = "private-test"): String =
        "SB1." + Base64.getUrlEncoder().withoutPadding().encodeToString(JSONObject().put("u", url).put("k", key).put("t", token).toString().toByteArray())
    @Test fun connectionCodeParsesHostAndRedactsCredentials() {
        val connection = ConnectionCode.parse(code())
        assertTrue("connection fields", connection.url == "https://example.invalid" && connection.key == "public-test" && connection.token == "private-test")
        assertTrue("redacted", connection.toString() == "ConnectionCode(redacted)")
    }
    @Test fun connectionCodeRejectsUnsafeOrMalformedInputsWithFixedError() {
        val invalid = listOf("", "SB1.", "SB1.!!!", "SB2.aaaa", "SB1." + "a".repeat(16384),
            code("http://example.invalid"), code("https://user@example.invalid"), code("https://example.invalid/rpc"),
            code("https://example.invalid?x=1"), code("https://example.invalid#x"), code("https://example.invalid:444"),
            code(key = ""), code(token = ""), code(key = "test value"), code(token = "test\nvalue"),
            code(key = "test\u0001value"), code(token = "test\u00a0value"), "SB1." + Base64.getUrlEncoder().encodeToString(byteArrayOf(0xff.toByte())))
        for (input in invalid) {
            try { ConnectionCode.parse(input); fail("invalid connection accepted") }
            catch (e: IllegalArgumentException) {
                assertTrue("fixed safe message", e.message == ConnectionCode.ERROR && e.cause == null)
            }
        }
    }
    @Test fun storeMatchingAndReadiness() {
        val examples = mapOf("롯 데 마 트 테스트점" to "lottemart", "COUPANG" to "coupang", "쿠팡" to "coupang",
            "네이버 페이" to "naverpay", "N Pay" to "naverpay", "NAVER" to "naverpay", "11 번가" to "11st",
            "11ST" to "11st", "십일번가(주)" to "11st", "지마켓" to "gmarket", "G마켓" to "gmarket", "G MARKET" to "gmarket", "옥 션" to "auction", "AUCTION" to "auction",
            "쿠팡이츠" to "coupangeats", "쿠팡이츠서비스" to "coupangeats", "쿠팡 이츠" to "coupangeats", "COUPANG EATS" to "coupangeats",
            "(주)우아한형제들" to "baemin", "배달의민족" to "baemin", "배민페이" to "baemin", "BAEMIN" to "baemin", "Woowa" to "baemin")
        for ((name, expected) in examples) assertTrue("merchant routing", StoreMatcher.storeOf(name) == expected)
        assertNull(StoreMatcher.storeOf("모르는 가게"))
        assertEquals(setOf("lottemart", "emart", "naverpay", "baemin", "coupangeats", "coupang", "gmarket", "11st"),
            StoreMatcher.stores.filter { it.supported }.map { it.id }.toSet())
        assertTrue("nine unique packages", StoreMatcher.stores.map { it.packageName }.distinct().size == 9)
        assertEquals(listOf("lottemart", "emart", "coupang", "naverpay", "11st", "gmarket", "auction", "baemin", "coupangeats"),
            StoreMatcher.stores.map { it.id })
        assertEquals(Shop("baemin", "배달의민족", "com.sampleapp", true), StoreMatcher.shop("baemin"))
        assertEquals(Shop("coupangeats", "쿠팡이츠", "com.coupang.mobile.eats", true), StoreMatcher.shop("coupangeats"))
        assertEquals(Shop("coupang", "쿠팡", "com.coupang.mobile", true), StoreMatcher.shop("coupang"))
        assertEquals(Shop("gmarket", "G마켓", "com.ebay.kr.gmarket", true), StoreMatcher.shop("gmarket"))
        assertEquals(Shop("naverpay", "네이버플러스 스토어", "com.navercorp.navershopping", true), StoreMatcher.shop("naverpay"))
        assertEquals(Shop("11st", "11번가", "com.elevenst", true), StoreMatcher.shop("11st"))
    }
    @Test fun everyReceiptInvariantRejectsInvalidLines() {
        val r = Fixtures.receipt("lottemart")
        fun invalid(line: ReceiptLine) = r.copy(lines = r.lines.toMutableList().also { it[0] = line })
        val first = r.lines[0]
        val variants = listOf(
            r.copy(lines = emptyList()), r.copy(lines = List(201) { first }),
            invalid(first.copy(lineNo = 0)), invalid(first.copy(name = "")), invalid(first.copy(name = "a".repeat(201))),
            invalid(first.copy(kind = "unknown")), invalid(first.copy(amount = -1)), invalid(first.copy(quantity = 0)),
            invalid(first.copy(unitPrice = -1)), invalid(first.copy(appliesTo = 1)), invalid(first.copy(quantity = 2)),
            r.copy(itemsTotal = r.itemsTotal + 1), r.copy(discountTotal = r.discountTotal + 1),
            r.copy(deliveryFee = 1), r.copy(adjustTotal = 0), r.copy(paidAmount = r.paidAmount + 1),
            r.copy(lines = r.lines.toMutableList().also { it[3] = it[3].copy(amount = 1) }),
            r.copy(lines = r.lines.toMutableList().also { it[3] = it[3].copy(appliesTo = 4) }),
            r.copy(lines = r.lines.toMutableList().also { it[3] = it[3].copy(unitPrice = 1) }),
            r.copy(lines = r.lines.toMutableList().also { it[10] = it[10].copy(quantity = 1) }),
        )
        assertTrue("baseline valid", r.valid())
        for (variant in variants) assertFalse("invalid receipt rejected", variant.valid())
    }
    @Test fun sumsDoNotWrapAtIntBoundary() {
        val lines = listOf(ReceiptLine(1, "item", "a", Int.MAX_VALUE), ReceiptLine(2, "item", "b", Int.MAX_VALUE), ReceiptLine(3, "item", "c", 3))
        assertFalse(Fixtures.receipt("lottemart").copy(lines = lines, itemsTotal = 1, paidAmount = 1, discountTotal = 0, adjustTotal = 0).valid())
    }
    @Test fun paymentMatchRequiresExactAmountAndInclusiveOneHour() {
        val r = Fixtures.receipt("lottemart")
        val base = Payment("test", r.paidAmount, "롯데마트", r.purchasedAt)
        assertTrue(PaymentMatcher.matches(r, base))
        assertTrue(PaymentMatcher.matches(r, base.copy(paidAt = r.purchasedAt.plusHours(1))))
        assertTrue(PaymentMatcher.matches(r, base.copy(paidAt = r.purchasedAt.minusHours(1))))
        assertFalse(PaymentMatcher.matches(r, base.copy(paidAt = r.purchasedAt.plusHours(1).plusSeconds(1))))
        assertFalse(PaymentMatcher.matches(r, base.copy(amount = r.paidAmount + 1)))
        assertTrue(PaymentMatcher.matches(r, base.copy(paidAt = OffsetDateTime.parse("2026-01-10T09:30Z"))))
    }
    @Test fun ledgerGetsTheCardApprovalTimeOnlyForDateOnlyShops() {
        for (source in listOf("coupang", "gmarket")) {
            val r = Fixtures.receipt(source)
            val payment = Payment("test", r.paidAmount, r.storeLabel, OffsetDateTime.parse("2027-01-09T11:20Z"))
            assertEquals(r.copy(purchasedAt = payment.paidAt), PaymentMatcher.forLedger(r, payment))
            // A different day or amount is never disguised as a match.
            assertEquals(r, PaymentMatcher.forLedger(r, payment.copy(paidAt = payment.paidAt.plusDays(1))))
            assertEquals(r, PaymentMatcher.forLedger(r, payment.copy(amount = payment.amount + 1)))
        }
        val lotte = Fixtures.receipt("lottemart")
        assertEquals(lotte, PaymentMatcher.forLedger(lotte,
            Payment("test", lotte.paidAmount, lotte.storeLabel, lotte.purchasedAt.plusMinutes(5))))
    }
    @Test fun onlyDateOnlyShopsUseTheWholeSeoulDay() {
        for (source in listOf("coupang", "gmarket")) {
            val r = Fixtures.receipt(source)
            val payment = Payment("test", r.paidAmount, r.storeLabel, OffsetDateTime.parse("2027-01-08T15:00Z"))
            assertTrue(PaymentMatcher.matches(r, payment))
            assertTrue(PaymentMatcher.matches(r, payment.copy(paidAt = payment.paidAt.plusDays(1).minusSeconds(1))))
            assertFalse(PaymentMatcher.matches(r, payment.copy(paidAt = payment.paidAt.minusSeconds(1))))
            assertFalse(PaymentMatcher.matches(r, payment.copy(paidAt = payment.paidAt.plusDays(1))))
            assertFalse(PaymentMatcher.matches(r, payment.copy(amount = payment.amount + 1)))
        }
        for (source in listOf("lottemart", "emart", "naverpay", "baemin", "coupangeats")) {
            val r = Fixtures.receipt(source)
            for (minutes in listOf(-60L, 60L)) {
                val payment = Payment("test", r.paidAmount, r.storeLabel, r.purchasedAt.plusMinutes(minutes))
                assertTrue(PaymentMatcher.matches(r, payment))
                assertFalse(PaymentMatcher.matches(r, payment.copy(paidAt = payment.paidAt.plusSeconds(minutes / 60))))
            }
        }
    }
    @Test fun receiptKeyIsStableNamespacedSha256() {
        val hash = ReceiptKey.of("source", "key")
        assertTrue("hash format", hash.matches(Regex("[0-9a-f]{64}")))
        assertTrue("deterministic", hash == ReceiptKey.of("source", "key"))
        assertTrue("namespaced", hash != ReceiptKey.of("other", "key"))
        val expected = java.security.MessageDigest.getInstance("SHA-256").digest("source:key".toByteArray())
        assertTrue("hash input contract", hash == expected.joinToString("") { "%02x".format(it.toInt() and 255) })
    }
    @Test fun deliveryReceiptsMatchOnlyTheCardChargeAndDetailTime() {
        val baemin = Fixtures.receipt("baemin")
        val baeminPayment = Payment("test", 9800, "배달의민족", OffsetDateTime.parse("2026-01-10T12:05:30+09:00"))
        assertTrue(PaymentMatcher.matches(baemin, baeminPayment))
        assertFalse(PaymentMatcher.matches(baemin, baeminPayment.copy(paidAt = baeminPayment.paidAt.plusHours(2))))
        val eats = Fixtures.receipt("coupangeats")
        val eatsPayment = Payment("test", 21860, "쿠팡이츠", OffsetDateTime.parse("2026-01-10T19:19:40+09:00"))
        assertTrue(PaymentMatcher.matches(eats, eatsPayment))
        assertFalse(PaymentMatcher.matches(eats, eatsPayment.copy(amount = 22300)))
    }
}
