package com.taxioo.budgetcollector.core

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class AttemptUpdateTest {
    private val now = Instant.parse("2032-03-17T05:00:00Z")
    private val policy = AttemptPolicy(Clock.fixed(now, ZoneOffset.UTC))
    private val status = StoreStatus(true, StoreState.OK)
    private val payment = Payment("first", 3440, "쿠팡", OffsetDateTime.ofInstant(now.minusSeconds(86400), SEOUL))

    @Test fun eligiblePaymentsAreSortedByFewestAttemptsThenLatestInstant() {
        val older = payment.copy(id = "older", paidAt = payment.paidAt.minusDays(25))
        val newest = payment.copy(id = "newest", paidAt = payment.paidAt.plusHours(10).withOffsetSameInstant(ZoneOffset.UTC))
        val pending = listOf(older, payment, newest)
        val stores = mapOf("coupang" to status)
        fun next(vararg seen: Pair<String, PaymentAttempt>) = policy.nextPayment(pending, stores, mapOf(*seen))
        val one = PaymentAttempt(1, now.minusSeconds(3600))
        assertSame(newest, next())
        assertSame(payment, next(newest.id to one))
        assertSame(older, next(newest.id to one, payment.id to one))
        assertSame(newest, next(older.id to one, newest.id to one, payment.id to one))
        assertSame(older, next(newest.id to PaymentAttempt(6), payment.id to PaymentAttempt(2, dateMisses = 2)))
        assertNull(next(older.id to one.copy(last = now), payment.id to PaymentAttempt(6), newest.id to PaymentAttempt(6)))
        assertNull(policy.nextPayment(pending, mapOf("coupang" to status.copy(enabled = false)), emptyMap()))
    }

    @Test fun oneHourThenSixHoursThenStopAtSixFailures() {
        for (count in 1..5) {
            val delay = Duration.ofHours(if (count < 3) 1 else 6)
            assertFalse(policy.eligible(payment, status, now.minus(delay).plusSeconds(1), attemptCount = count))
            assertTrue(policy.eligible(payment, status, now.minus(delay), attemptCount = count))
        }
        for (source in listOf("lottemart", "emart", "coupang", "naverpay", "11st", "gmarket", "coupangeats", "baemin")) {
            val p = payment.copy(merchant = StoreMatcher.shop(source).label)
            assertFalse(policy.eligible(p, status, now.minusSeconds(86400), attemptCount = 6))
            assertTrue(PaymentAttempt(6).missed(source))
            assertEquals(isOrderShop(source), PaymentAttempt(2, dateMisses = 2).missed(source))
        }
    }

    @Test fun incompleteDayRequiresBothEdgesAndCandidatesCannotDisappearOrChange() {
        val same = Fixtures.text(Fixtures.load("coupang-list"), "2027. 1. 6", "2027. 1. 9")
        val orders = RowFinder.orders(same, "coupang")!!
        val p = payment.copy(paidAt = OffsetDateTime.parse("2027-01-09T15:30+09:00"))
        val guard = CandidateGuard()
        assertEquals(CandidateGuard.State.CHANGED, orders.checkDay(p, CandidateGuard(), atStart = false, atEnd = true))
        assertEquals(CandidateGuard.State.NEED_MORE, orders.checkDay(p, guard, atStart = true, atEnd = false))
        assertEquals(CandidateGuard.State.READY, orders.checkDay(p, guard, atStart = false, atEnd = true))
        val changed = RowFinder.orders(Fixtures.text(same, "달빛 냄비받침", "가상 컵"), "coupang")!!
        assertEquals(CandidateGuard.State.CHANGED, changed.checkDay(p, guard, false, true))
        val fewer = RowFinder.orders(Fixtures.load("coupang-list"), "coupang")!!
        assertEquals(CandidateGuard.State.CHANGED, fewer.checkDay(p, guard, false, true))
        val stable = CandidateGuard()
        assertEquals(CandidateGuard.State.READY, fewer.checkDay(p, stable, true, false))
        assertEquals(CandidateGuard.State.CHANGED, orders.checkDay(p, stable, true, true))
    }

    @Test fun clippedTargetsCanMoveWhileAnUnchangedOrderSequenceStaysPinned() {
        val base = Fixtures.load("gmarket-list")
        val p = payment.copy(merchant = "G마켓", paidAt = OffsetDateTime.parse("2027-01-09T11:00+09:00"))
        val guard = CandidateGuard()
        val orders = RowFinder.orders(base, "gmarket")!!
        assertEquals(CandidateGuard.State.READY, orders.checkDay(p, guard, true, false))
        val moved = Fixtures.map(base) { node ->
            if (node.label == "주문상세" && node.clickable) ScreenNode(node.cls, node.text, node.desc, node.viewId,
                true, children = node.children, bounds = Bounds(0, 400, 150, 460)) else node
        }
        assertEquals(CandidateGuard.State.READY, RowFinder.orders(moved, "gmarket")!!.checkDay(p, guard, false, false))
    }

    @Test fun statusHonorsJsonbLimitAndKeepsFullMissCountAndNewestIds() {
        val ids = (1L..200L).map { UUID(0, it).toString() }
        val statuses = CollectorSources.all.associate { it.id to status.copy(note = "시험".repeat(450), lastOkAt = now) }
        val report = Payloads.status("0.2.0", 200, 200, statuses, false, ids)
        val sent = report.getJSONArray("missed")
        assertTrue(sent.length() in 1..199)
        assertEquals(ids.take(sent.length()), (0 until sent.length()).map { sent.getString(it) })
        assertEquals(200, report.getInt("unreadable"))
        assertTrue(Payloads.jsonbBytes(report.toString()) <= 4096)
        val small = Payloads.status("0.2.0", 2, 2, emptyMap(), false, listOf(ids[0], "invalid", ids[0], ids[1]))
        assertEquals(2, small.getJSONArray("missed").length())
        assertEquals(0, Payloads.status("0.2.0", 0, 0, emptyMap(), false, emptyList()).getJSONArray("missed").length())
    }

    @Test fun orderBudgetIncludesTwelveListScrollsManagementWaitsAndCapture() {
        for (source in StoreMatcher.stores.map { it.id }.filter(::isOrderShop)) {
            val route = Recipes.forStore(source)
            assertEquals(12, route.filterIsInstance<Step.FindRow>().single().maxScrolls)
            val scrolls = 12 + if (Step.OpenCoupangDetail in route) 5 else 0
            val normal = (scrolls + route.size) * Recipes.MAX_TAP_DELAY_MS + 4 * 15000L + Recipes.MAX_PHOTO_MS
            assertTrue(normal <= Recipes.maxRunMs(source))
            assertTrue(Recipes.maxRunMs(source) <= 180000L)
        }
    }

    /** The page appends older orders while scrolling. What follows the last loaded order is not part of it. */
    @Test fun lastLoadedOrderStaysTheSameWhenOlderOrdersAppearBelowIt() {
        fun list(vararg below: ScreenNode) = RowFinder.orders(Fixtures.map(Fixtures.load("coupang-list")) { node ->
            if (node.viewId != "order-list-scroll-root") node else ScreenNode(node.cls, viewId = node.viewId,
                children = node.children + below, bounds = node.bounds)
        }, "coupang")!!
        val p = payment.copy(paidAt = OffsetDateTime.parse("2027-01-06T15:30+09:00"))
        val guard = CandidateGuard()
        val older = ScreenNode("android.widget.TextView", text = "2027. 1. 3")
        assertEquals(CandidateGuard.State.NEED_MORE,
            list(ScreenNode("android.view.View", text = "불러오는 중")).checkDay(p, guard, atStart = false, atEnd = false))
        assertEquals(CandidateGuard.State.READY, list(older).checkDay(p, guard, atStart = false, atEnd = false))
        // Another order of the same day still has to be seen before one of them is chosen.
        val pair = CandidateGuard()
        val same = ScreenNode("android.widget.TextView", text = "2027. 1. 6")
        assertEquals(CandidateGuard.State.NEED_MORE, list().checkDay(p, pair, atStart = false, atEnd = false))
        assertEquals(CandidateGuard.State.NEED_MORE, list(same).checkDay(p, pair, atStart = false, atEnd = false))
        assertEquals(CandidateGuard.State.READY, list(same, older).checkDay(p, pair, atStart = false, atEnd = false))
    }
}
