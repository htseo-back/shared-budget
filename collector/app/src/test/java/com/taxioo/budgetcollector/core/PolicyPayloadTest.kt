package com.taxioo.budgetcollector.core

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PolicyPayloadTest {
    private val now = Instant.parse("2026-01-10T11:00:00Z")
    private val policy = AttemptPolicy(Clock.fixed(now, ZoneOffset.UTC))
    private val payment = Payment("test", 71290, "롯데마트", OffsetDateTime.ofInstant(now.minusSeconds(600), ZoneOffset.UTC))
    private val status = StoreStatus(true, StoreState.OK)
    @Test fun deviceLockBackoffLastsOneHour() {
        assertTrue(policy.deviceReady(null))
        assertFalse(policy.deviceReady(now.minus(Duration.ofMinutes(30))))
        assertFalse(policy.deviceReady(now.minusSeconds(3599)))
        assertTrue(policy.deviceReady(now.minus(Duration.ofMinutes(60))))
        assertTrue(policy.deviceReady(now.minus(Duration.ofMinutes(61))))
    }
    @Test fun expiredPaymentsOnlyCountAsUnreadableAfterAnAttempt() {
        val expiredAt = now.minus(Duration.ofDays(3)).minusSeconds(1)
        assertTrue(policy.expired(expiredAt))
        assertFalse(policy.unreadable(expiredAt, 0))
        assertTrue(policy.unreadable(expiredAt, 1))
        assertFalse(policy.unreadable(now.minus(Duration.ofDays(3)), 1))
        assertFalse(policy.unreadable(payment.paidAt.toInstant(), 1))
    }
    @Test fun minimumDelayCooldownAndThreeDayLimit() {
        assertTrue(policy.eligible(payment, status, null))
        assertFalse(policy.eligible(payment.copy(paidAt = payment.paidAt.plusSeconds(1)), status, null))
        assertFalse(policy.eligible(payment.copy(paidAt = payment.paidAt.plusHours(1)), status, null))
        assertFalse(policy.eligible(payment, status, now.minusSeconds(3599)))
        assertTrue(policy.eligible(payment, status, now.minusSeconds(3600)))
        val old = payment.copy(paidAt = OffsetDateTime.ofInstant(now.minus(Duration.ofDays(3)), ZoneOffset.UTC))
        assertTrue(policy.eligible(old, status, null))
        assertFalse(policy.expired(old))
        assertTrue(policy.expired(old.copy(paidAt = old.paidAt.minusSeconds(1))))
        assertFalse(policy.eligible(old.copy(paidAt = old.paidAt.minusSeconds(1)), status, null))
    }
    @Test fun enabledPauseAndDailyOpenLimitUseSeoulDate() {
        assertFalse(policy.eligible(payment, status.copy(enabled = false), null))
        assertFalse(policy.eligible(payment, status.copy(pauseUntil = now.plusSeconds(1)), null))
        assertTrue(policy.eligible(payment, status.copy(pauseUntil = now), null))
        val day = now.atZone(SEOUL).toLocalDate()
        assertFalse(policy.eligible(payment, status.copy(openedOn = day, openedCount = 12), null))
        assertTrue(policy.eligible(payment, status.copy(openedOn = day, openedCount = 11), null))
        assertTrue(policy.eligible(payment, status.copy(openedOn = day.minusDays(1), openedCount = 12), null))
        val midnight = Instant.parse("2026-01-10T15:00:00Z")
        val nextDay = AttemptPolicy(Clock.fixed(midnight, ZoneOffset.UTC))
        assertTrue(nextDay.eligible(payment, status.copy(openedOn = day, openedCount = 12), null))
        for (merchant in listOf("쿠팡"))
            assertFalse(policy.eligible(payment.copy(merchant = merchant), status, null))
        for (merchant in listOf("배달의민족", "쿠팡이츠"))
            assertTrue(policy.eligible(payment.copy(merchant = merchant), status, null))
        assertFalse(policy.eligible(payment.copy(merchant = "알 수 없음"), status, null))
    }
    @Test fun failureStatesPauseAndClassification() {
        assertTrue(policy.pauseUntil(StoreState.LOGIN) == now.plus(Duration.ofHours(6)))
        assertTrue(policy.pauseUntil(StoreState.BLOCKED) == now.plus(Duration.ofHours(24)))
        assertTrue(policy.pauseUntil(StoreState.LAYOUT) == now.plus(Duration.ofHours(1)))
        assertNull(policy.pauseUntil(StoreState.OK))
        assertTrue(policy.classify(ScreenNode(text = "로그인"), "주문 상세정보") == StoreState.LOGIN)
        for (label in listOf("보안문자", "자동입력", "비정상", "인증"))
            assertTrue(policy.classify(ScreenNode(text = label), "주문 상세정보") == StoreState.BLOCKED)
        assertTrue(policy.classify(ScreenNode(text = "다른 화면"), "결제정보") == StoreState.LAYOUT)
        assertTrue(policy.classify(ScreenNode(children = listOf(ScreenNode(text = "주문 상세정보"), ScreenNode(text = "로그인"))), "주문 상세정보") == StoreState.OK)
        assertTrue(policy.classify(null, "결제정보") == StoreState.LAYOUT)
    }
    @Test fun receiptPayloadContainsOnlyAllowedFieldsAndHashedIdentity() {
        val expected = setOf("source", "store_label", "purchased_at", "items_total", "discount_total", "delivery_fee", "adjust_total", "paid_amount", "receipt_key", "lines")
        val lineFields = setOf("line_no", "kind", "name", "unit_price", "quantity", "amount", "applies_to")
        for (source in listOf("lottemart", "naverpay", "baemin", "coupangeats")) {
            val receipt = Fixtures.receipt(source)
            val payload = Payloads.receipt(receipt)
            assertTrue("receipt keys", payload.keys().asSequence().toSet() == expected)
            assertTrue("seoul timestamp", payload.getString("purchased_at").endsWith("+09:00"))
            assertTrue("hashed identity", payload.getString("receipt_key") == ReceiptKey.of(source, receipt.rawKey))
            val encoded = payload.toString()
            assertTrue("no raw identity", !encoded.contains(receipt.rawKey))
            for (privateText in listOf("TEL)", "홍길동", "010-", "L.POINT", "2200000000001", "서울특별시", "0000 ****", "배달주소", "예시로", "000000******000*"))
                assertTrue("private fields absent", !encoded.contains(privateText))
            val lines = payload.getJSONArray("lines")
            for (i in 0 until lines.length()) assertTrue("line whitelist", lines.getJSONObject(i).keys().asSequence().toSet() == lineFields)
        }
    }
    @Test fun invalidReceiptCannotBecomePayload() {
        try { Payloads.receipt(Fixtures.receipt("lottemart").copy(paidAmount = 1)); fail("invalid payload") }
        catch (e: IllegalArgumentException) { assertTrue("fixed error", e.message == "품목 합계를 확인하지 못했어요") }
    }
    @Test fun statusPayloadTrimsNotesByUtf8BytesAndPreservesCountersAndState() {
        val statuses = StoreMatcher.stores.associate { shop -> shop.id to StoreStatus(true, StoreState.LOGIN,
            lastOkAt = now, note = "확인이 필요해요😀".repeat(500)) }
        for (screenLocked in listOf(true, false)) {
            val payload = Payloads.status("0.1.0", 10, 2, statuses, screenLocked = screenLocked)
            val compact = payload.toString()
            assertTrue("compact byte limit", compact.toByteArray(Charsets.UTF_8).size <= 3500)
            assertTrue("jsonb space overhead", Payloads.jsonbBytes(compact) <= 4096)
            assertEquals("boolean screen lock flag", screenLocked, payload.get("screen_locked"))
            assertTrue("counters preserved", payload.getInt("pending") == 10 && payload.getInt("unreadable") == 2)
            assertTrue("top-level whitelist", payload.keys().asSequence().toSet() == setOf("app_version", "pending", "unreadable", "stores", "screen_locked"))
            val rows = payload.getJSONObject("stores")
            for (shop in StoreMatcher.stores) {
                val row = rows.getJSONObject(shop.id)
                assertTrue("status whitelist", row.keys().asSequence().toSet() == setOf("enabled", "state", "last_ok_at", "note"))
                assertTrue("valid state", row.getString("state") in StoreState.values)
                assertTrue("notes shrunk", row.getString("note").length < statuses[shop.id]!!.note.length)
                assertTrue("supported switch", row.getBoolean("enabled") == shop.supported)
                if (!shop.supported) assertTrue(row.getString("state") == StoreState.NOT_READY)
            }
            val decoded = JSONObject(compact)
            assertTrue("json round trip", decoded.getJSONObject("stores").length() == 8)
            assertEquals("flag round trip", screenLocked, decoded.get("screen_locked"))
        }
    }
    @Test fun statusDefaultsAndDisabledStoresAreAccurate() {
        val payload = Payloads.status("0.1.0", 0, 0, emptyMap(), screenLocked = false).getJSONObject("stores")
        for (source in listOf("lottemart", "naverpay", "baemin", "coupangeats")) {
            assertTrue(payload.getJSONObject(source).getString("state") == StoreState.DISABLED)
            assertFalse(payload.getJSONObject(source).getBoolean("enabled"))
        }
        for (source in listOf("coupang", "11st", "gmarket", "auction")) {
            assertTrue(payload.getJSONObject(source).getString("state") == StoreState.NOT_READY)
            assertFalse(payload.getJSONObject(source).getBoolean("enabled"))
        }
        assertTrue(payload.getJSONObject("naverpay").isNull("last_ok_at"))
        try {
            Payloads.status("0.1.0", 0, 0, mapOf("lottemart" to status.copy(state = "unknown")), screenLocked = true)
            fail("invalid state")
        } catch (_: IllegalArgumentException) { }
    }
}
