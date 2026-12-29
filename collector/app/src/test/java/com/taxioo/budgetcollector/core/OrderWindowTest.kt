package com.taxioo.budgetcollector.core

import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class OrderWindowTest {
    private val payment = Payment("window", 37, "쿠팡", OffsetDateTime.parse("2027-04-17T11:45+09:00"))
    private val guard = CandidateGuard()
    private fun card(name: String, day: Int = 17, status: String = "배송완료", button: String = Recipes.COUPANG_MANAGE) =
        ScreenNode("View", children = listOf(ScreenNode("TextView", "2027. 4. $day"), ScreenNode("TextView", status),
            ScreenNode("TextView", name), ScreenNode("Button", button, clickable = true)))
    private val newer = card("구름별 솔", 18)
    private val a = card("파란별 채반", status = "취소완료")
    private val b = card("초록별 주걱")
    private val c = card("노란별 집게")
    private val older = card("모래별 잔", 16)
    private fun window(vararg rows: ScreenNode) = RowFinder.orders(
        ScreenNode(viewId = "order-list-scroll-root", children = rows.toList()), "coupang")!!
    private fun DatedOrders.read() = checkDay(payment, guard, atStart = false, atEnd = false)

    @Test fun aCancelledFirstOrderStillCountsAfterItLeavesTheTree() {
        assertEquals(CandidateGuard.State.NEED_MORE, window(newer, a, b).read())
        val bottom = window(b, older, card("바람별 병", 15))
        assertEquals(CandidateGuard.State.READY, bottom.read())
        assertEquals(2, guard.total)
        assertEquals(1, guard.first)
        assertEquals(0, bottom.turn(payment, 1, guard))
        assertSame(b, bottom.select(payment, 1, guard)?.row)
        assertSame(b, bottom.select(payment, 3, guard)?.row)
        assertNull(bottom.select(payment, 0, guard))
        assertEquals(-1, bottom.turn(payment, 0, guard))
        val top = window(newer, a, b)
        assertEquals(CandidateGuard.State.READY, top.read())
        assertEquals(0, guard.first)
        assertSame(a, top.select(payment, 0, guard)?.row)
    }

    @Test fun overlappingPairsProveThreeOrdersAndAllowScrollingBothWays() {
        val top = window(newer, a, b)
        val bottom = window(b, c, older)
        assertEquals(CandidateGuard.State.NEED_MORE, top.read())
        assertEquals(CandidateGuard.State.READY, bottom.read())
        assertEquals(3, guard.total)
        assertSame(c, bottom.select(payment, 2, guard)?.row)
        assertEquals(-1, bottom.turn(payment, 3, guard))
        assertEquals(CandidateGuard.State.READY, top.read())
        assertEquals(1, top.turn(payment, 2, guard))
        assertNull(top.select(payment, 2, guard))
        assertSame(b, top.select(payment, 4, guard)?.row)
        assertEquals(CandidateGuard.State.CHANGED, window(newer, a, b, older).read())
        assertEquals(CandidateGuard.State.CHANGED, window(b, c, card("달별 국자")).read())
        assertEquals(CandidateGuard.State.READY, bottom.read())
    }

    @Test fun ambiguousOrDisjointWindowsCannotEstablishPosition() {
        val twin = card("초록별 주걱")
        assertEquals(CandidateGuard.State.NEED_MORE, window(newer, b, twin).read())
        assertEquals(CandidateGuard.State.CHANGED, window(twin, older).read())
        assertEquals(CandidateGuard.State.CHANGED, window(c, older).read())
        assertEquals(CandidateGuard.State.CHANGED, window(older).read())
        assertEquals(CandidateGuard.State.READY, window(newer, b, twin, older).read())
        assertEquals(CandidateGuard.State.READY, window(twin, older).read())
        assertEquals(1, guard.first)
    }

    @Test fun unfoldingTheSecondOrderKeepsTheFirstAndPinsTheReplacementOnce() {
        val folded = card("초록별 묶음", button = "3개 상품 모두 보기")
        assertEquals(CandidateGuard.State.NEED_MORE, window(newer, a, folded).read())
        val bottom = window(folded, older)
        assertEquals(CandidateGuard.State.READY, bottom.read())
        assertNull(bottom.folded(payment, 0, guard))
        assertSame(folded, bottom.folded(payment, 3, guard)?.row)
        guard.unfolded(guard.wanted(3))
        assertEquals(CandidateGuard.State.CHANGED, window(newer, c, b, older).read())
        val opened = window(b)
        assertEquals(CandidateGuard.State.READY, opened.read())
        assertEquals(2, guard.total)
        assertSame(b, opened.select(payment, 1, guard)?.row)
        assertEquals(CandidateGuard.State.CHANGED, bottom.read())
        assertEquals(CandidateGuard.State.READY, window(newer, a, b).read())
        assertEquals(CandidateGuard.State.CHANGED, window(newer, c, b).read())
    }

    @Test fun onlyAVisibleCoupangSearchBarOverTheTapPointCoversAButton() {
        fun bar(top: Int = 120, visible: Boolean = true) = ScreenNode("View", viewId = "search-order-ipt",
            visible = visible, bounds = Bounds(0, top, 800, top + 140))
        for (label in listOf(Recipes.COUPANG_MANAGE, "3개 상품 모두 보기")) {
            fun visible(box: Bounds, search: ScreenNode? = bar(), source: String = "coupang"): Boolean {
                val target = ScreenNode("Button", label, clickable = true, bounds = box)
                val list = ScreenNode(viewId = "order-list-scroll-root", bounds = Bounds(0, 120, 800, 1400),
                    children = listOfNotNull(search, target))
                return ShopNavigation.rowVisible(list, source, target)
            }
            val clipped = Bounds(20, 120, 400, 160)
            assertFalse(visible(clipped))
            assertTrue(visible(Bounds(20, 235, 400, 305)))
            assertTrue(visible(Bounds(20, 230, 400, 290)))
            assertTrue(visible(clipped, null))
            assertTrue(visible(clipped, bar(visible = false)))
            assertTrue(visible(clipped, bar(top = 20)))
            assertTrue(visible(clipped, bar(top = 300)))
            assertTrue(visible(clipped, source = "gmarket"))
        }
    }
}
