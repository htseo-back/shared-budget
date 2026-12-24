package com.taxioo.budgetcollector.core

import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class TimedOrderNavigationTest {
    private val payment = Payment("test", 6290, "네이버", OffsetDateTime.parse("2032-03-16T14:30+09:00"))
    private val screen = Bounds(0, 0, 840, 1640)
    private fun window(vararg nodes: ScreenNode) = ScreenNode(bounds = screen, children = nodes.toList())

    @Test fun localOrderTestsDoNotChangeTheLedgerTimeRule() {
        assertEquals(setOf("coupang", "gmarket", "naverpay", "11st", "emart", "lottemart"),
            CollectorSources.all.map { it.id }.filter(::hasShopTest).toSet())
        assertEquals(setOf("coupang", "gmarket"), StoreMatcher.stores.map { it.id }.filter(::isDateOnlyShop).toSet())
        for (source in listOf("naverpay", "11st")) {
            val route = Recipes.forStore(source)
            assertEquals(Step.Launch(StoreMatcher.shop(source).packageName), route.first())
            assertEquals(180000L, Recipes.maxRunMs(source))
            assertTrue(route[route.indexOf(Step.VerifyOrderList) + 1] is Step.FindRow)
            assertEquals(Step.WaitFor(Recipes.ORDER_DETAIL), route[route.lastIndex - 1])
            assertTrue(route.last() is Step.ReadDetail)
        }
        assertEquals(listOf(Step.TapLabel("나의11번가"), Step.WaitFor("나의 11번가"), Step.TapLabel("주문/배송")),
            Recipes.forStore("11st").subList(1, 4))
    }

    @Test fun fullScreenAdOverALivePageOnlyOffersItsOwnCloseButton() {
        // The page behind an ad stays in the tree, with controls at the very same place.
        val behind = ScreenNode(cls = "View", desc = "상품 보기", clickable = true, bounds = Bounds(0,700,900,1000))
        val close = ScreenNode(cls = "Button", desc = "Close Message", clickable = true, bounds = Bounds(700,740,820,860))
        val offer = ScreenNode(cls = "Button", text = "혜택 받으러 가기", clickable = true, bounds = Bounds(200,900,500,980))
        fun ad(vararg content: ScreenNode) = ScreenNode(cls = "RelativeLayout", viewId = "app:id/com_braze_inappmessage_html",
            clickable = true, bounds = screen,
            children = listOf(ScreenNode(cls = "WebView", bounds = screen, children = content.toList())))
        for (source in listOf("naverpay", "11st")) {
            val root = window(behind, ad(offer, close))
            assertTrue(ShopNavigation.popupPresent(root, source))
            assertSame(close, ShopNavigation.popupClose(root, source))
            assertTrue(SafeTap.coordinateAllowed(close, ShopNavigation.adArea(root, source)!!))
            assertNull(ShopNavigation.popupClose(window(behind, ad(offer)), source))
            assertNull(ShopNavigation.popupClose(window(behind, close), source))
            assertNull(ShopNavigation.popupClose(window(ad(offer, close), behind), source))
            assertNull(ShopNavigation.popupClose(window(behind, ad(offer, close), ad(offer, close)), source))
        }
        assertNull(ShopNavigation.popupClose(window(behind, ad(offer, close)), "gmarket"))
        assertNull(ShopNavigation.adArea(window(behind, ad(offer, close)), "coupang"))
    }

    @Test fun coupangEventNoticeOnlyOffersItsOwnCloseButton() {
        val behind = ScreenNode(cls = "View", desc = "상품 보기", clickable = true, bounds = Bounds(0,700,900,1000))
        val later = ScreenNode(cls = "Button", text = "7일간 보지 않기", clickable = true, bounds = Bounds(80,740,400,860))
        val close = ScreenNode(cls = "Button", text = "닫기", clickable = true, bounds = Bounds(700,740,820,860))
        val event = ScreenNode(cls = "View", desc = "행사 그림", clickable = true, bounds = Bounds(80,200,820,700))
        fun portal(vararg content: ScreenNode) = ScreenNode(cls = "View", viewId = "portal", bounds = screen, children = content.toList())
        val root = window(behind, portal(event, later, close))
        assertTrue(ShopNavigation.popupPresent(root, "coupang"))
        assertSame(close, ShopNavigation.popupClose(root, "coupang"))
        for (other in listOf(window(behind, portal()), window(behind, portal(event, close)), window(behind, later, close)))
            assertFalse(ShopNavigation.popupPresent(other, "coupang"))
        assertNull(ShopNavigation.popupClose(window(portal(event, later, close), behind), "coupang"))
        assertNull(ShopNavigation.adArea(root, "gmarket"))
    }

    @Test fun naverOnlyClosesTheExactStartupAdThenUsesNativeControls() {
        val tab = ScreenNode(cls = "View", desc = "마이쇼핑", clickable = true, bounds = Bounds(620,1480,820,1620))
        val close = ScreenNode(cls = "Button", text = "닫기", clickable = true, bounds = Bounds(480,840,780,940))
        val hide = ScreenNode(cls = "Button", text = "하루 동안 보지 않기", clickable = true, bounds = Bounds(70,840,430,940))
        val ad = ScreenNode(cls = "WebView", viewId = "app:id/com_braze_inappmessage_html",
            bounds = screen, children = listOf(hide, close))
        val home = window(tab, ad)
        assertSame(close, ShopNavigation.popupClose(home, "naverpay"))
        assertNull(ShopNavigation.target(home, "naverpay", "마이쇼핑"))
        assertNull(ShopNavigation.popupClose(window(tab, hide, close), "naverpay"))
        assertNull(ShopNavigation.popupClose(Fixtures.text(home, hide.label, "확인"), "naverpay"))
        assertNull(ShopNavigation.popupClose(Fixtures.text(home, "닫기", "동의하고 닫기"), "naverpay"))
        assertSame(tab, ShopNavigation.target(window(tab), "naverpay", "마이쇼핑"))
        assertNull(ShopNavigation.target(window(ScreenNode(cls = "WebView", children = listOf(tab))), "naverpay", "마이쇼핑"))
        val my = Fixtures.load("naver-my")
        assertTrue(ShopNavigation.naverMy(my))
        assertNull(ShopNavigation.target(my, "naverpay", "마이쇼핑"))
        for (label in listOf("주문/배송내역", "주문/배송내역 알림 7개")) {
            val page = Fixtures.text(my, "주문/배송내역 알림 7개", label)
            assertEquals(label, ShopNavigation.target(page, "naverpay", "주문/배송내역")?.label)
        }
        assertNull(ShopNavigation.target(Fixtures.text(my, "알림", "더보기"), "naverpay", "주문/배송내역"))
        assertNull(ShopNavigation.target(my, "naverpay", "네이버페이 내역"))
        assertFalse(ShopNavigation.needsTouch(Recipes.NAVER_LIST))
        assertFalse(ShopNavigation.needsTouch(Recipes.NAVER_TAB))
    }

    @Test fun elevenNativeTabMayOpenUnderTheHomeAdButOnlyTheVerifiedWebShortcutIsTouched() {
        val my = Fixtures.load("11st-my")
        val tab = my.nodes().single { it.label == "나의11번가" }
        val home = window(tab, ScreenNode(cls = "WebView", bounds = screen))
        assertSame(tab, ShopNavigation.target(home, "11st", "나의11번가"))
        assertFalse(ShopNavigation.needsTouch(Recipes.ELEVEN_TAB))
        assertNull(ShopNavigation.target(my, "11st", "주문/배송"))
        val cleared = Fixtures.text(my, "닫기", "")
        assertEquals("주문/배송", ShopNavigation.target(cleared, "11st", "주문/배송")?.label)
        assertTrue(ShopNavigation.needsTouch(Recipes.ELEVEN_LIST))
        assertNull(ShopNavigation.target(Fixtures.text(cleared, "나의 11번가", ""), "11st", "주문/배송"))
        assertNull(ShopNavigation.target(Fixtures.text(cleared, "주문/배송", "주문/배송 조회"), "11st", "주문/배송"))
    }

    @Test fun elevenCouponCloseIsScopedToOneSmallSafeImageOnMyPage() {
        val root = Fixtures.load("11st-my")
        val image = root.nodes().single { it.label == "닫기" }
        assertSame(image, ShopNavigation.popupClose(root, "11st"))
        for (source in listOf("naverpay", "gmarket", "coupang", "baemin"))
            assertNull(ShopNavigation.popupClose(root, source))
        assertNull(ShopNavigation.popupClose(Fixtures.text(root, "나의 11번가", "다른 화면"), "11st"))
        assertNull(ShopNavigation.popupClose(Fixtures.text(root, "닫기", "닫기 및 받기"), "11st"))
        for (overlay in listOf("쿠폰 받기", "주문/배송", "")) {
            val covered = window(root, ScreenNode(cls = "View", text = overlay, clickable = true, bounds = image.bounds))
            assertNull(ShopNavigation.popupClose(covered, "11st"))
        }
        for (bad in listOf(
            ScreenNode(cls = "Image", text = "닫기", clickable = true, bounds = image.bounds),
            ScreenNode(cls = "Image", text = "닫기", bounds = screen),
            ScreenNode(cls = "Image", text = "닫기", bounds = Bounds(40,1400,114,1470)),
            ScreenNode(cls = "Image", text = "닫기", bounds = Bounds(40,160,114,160)),
            ScreenNode(cls = "Image", text = "닫기", desc = "동의", bounds = image.bounds),
            ScreenNode(cls = "Button", text = "닫기", bounds = image.bounds))) {
            val changed = Fixtures.map(root) { if (it.label == "닫기") bad else it }
            assertNull(ShopNavigation.popupClose(changed, "11st"))
        }
    }

    @Test fun naverGroupsByMinuteIncludingAdditionalProductsButNeverRecommendationPrices() {
        val root = Fixtures.load("naver-list")
        val targets = root.nodes().filter { it.label == "상세보기" }
        val orders = RowFinder.orders(root, "naverpay")!!
        assertSame(targets.first(), orders.select(null)?.target)
        assertSame(targets.first(), RowFinder.find(root, "naverpay", payment)?.target)
        assertSame(targets[2], RowFinder.find(root, "naverpay", payment.copy(amount = 8170))?.target)
        for (amount in listOf(3450, 5680, 6291)) assertNull(orders.select(payment.copy(amount = amount)))
        assertNull(RowFinder.find(Fixtures.text(root, "8,170원", "6,290원"), "naverpay", payment))
        val oneGroup = payment.copy(paidAt = payment.paidAt.plusMinutes(75), amount = 1)
        assertSame(targets.first(), orders.select(oneGroup)?.target)
        assertNull(orders.select(oneGroup.copy(paidAt = oneGroup.paidAt.plusSeconds(1))))
        val clipped = Fixtures.map(root) { node ->
            if (node.bounds == targets[2].bounds) ScreenNode(cls = "View", desc = node.label, clickable = true,
                bounds = Bounds(0,1600,400,1600)) else node
        }
        assertNull(RowFinder.find(clipped, "naverpay", payment.copy(amount = 1)))
    }

    @Test fun naverUsesNearestSeoulYearAndConfirmsMissingOnlyAfterPassingTheHour() {
        val jan = payment.copy(paidAt = OffsetDateTime.parse("2032-12-31T15:17Z"))
        val dec = payment.copy(paidAt = OffsetDateTime.parse("2032-12-31T23:58+09:00"))
        assertEquals(dec.paidAt, RowFinder.time("12.31. 23:58 주문", "naverpay", jan))
        assertEquals(jan.paidAt.toInstant(), RowFinder.time("1.1. 00:17 주문", "naverpay", dec)?.toInstant())
        assertNull(RowFinder.time("2.31. 00:17 주문", "naverpay", dec))
        val root = Fixtures.load("naver-list")
        val orders = RowFinder.orders(root, "naverpay")!!
        assertFalse(orders.confirmsMissing(payment.copy(amount = 1), atEnd = true))
        assertTrue(orders.confirmsMissing(payment.copy(paidAt = payment.paidAt.minusDays(1)), atEnd = false))
        val early = payment.copy(paidAt = OffsetDateTime.parse("2032-03-14T08:10+09:00"))
        assertFalse(orders.confirmsMissing(early, atEnd = true))
        val before = early.copy(paidAt = early.paidAt.minusSeconds(1))
        assertFalse(orders.confirmsMissing(before, atEnd = false))
        assertTrue(orders.confirmsMissing(before, atEnd = true))
        assertNull(RowFinder.orders(Fixtures.text(root, Recipes.NAVER_HEADER, ""), "naverpay"))
    }

    @Test fun aRecommendationCannotReplaceAMissingDetailLinkOrPrice() {
        val root = Fixtures.load("naver-list")
        val ad = Fixtures.map(root) { node ->
            when {
                node.label == "상품 보기" -> ScreenNode(cls = "View", desc = "상세보기", clickable = true, bounds = node.bounds)
                node.label == "상세보기" && node.bounds?.y == 620 -> ScreenNode()
                else -> node
            }
        }
        assertNull(RowFinder.find(ad, "naverpay", payment))
        val incomplete = RowFinder.orders(Fixtures.text(root, "610원", "금액 확인 중"), "naverpay")!!
        assertNull(incomplete.select(payment.copy(amount = 8170)))
        assertFalse(incomplete.confirmsMissing(payment.copy(paidAt = payment.paidAt.plusDays(1)), true))
    }

    @Test fun coveredNaverRowMustScrollAndBeReselected() {
        val root = Fixtures.load("naver-list")
        val p = payment.copy(paidAt = OffsetDateTime.parse("2032-03-14T09:14+09:00"))
        val target = RowFinder.orders(root, "naverpay")!!.select(p)!!.target
        assertTrue(SafeTap.onScreen(target, root))
        assertFalse(ShopNavigation.rowVisible(root, "naverpay", target))
        assertNull(RowFinder.find(root, "naverpay", p))
        assertEquals("WebView", ShopNavigation.scrollContainer(root, "naverpay", Step.FindRow())?.cls)
        val scrolled = Fixtures.map(root) { node ->
            if (node.bounds == target.bounds) ScreenNode(cls = "View", desc = node.label, clickable = true,
                bounds = Bounds(280,1380,490,1450)) else node
        }
        assertEquals("상세보기", RowFinder.find(scrolled, "naverpay", p)?.target?.label)
    }

    @Test fun elevenUsesFirstLinkAndOnlyUsesItemSumsToResolveSameDayOrders() {
        val root = Fixtures.load("11st-list")
        val targets = root.nodes().filter { it.label == Recipes.ELEVEN_DETAIL }
        val p = payment.copy(amount = 6540, merchant = "십일번가", paidAt = OffsetDateTime.parse("2032-03-15T15:01Z"))
        val orders = RowFinder.orders(root, "11st")!!
        assertSame(targets[0], orders.select(null)?.target)
        assertSame(targets[0], RowFinder.find(root, "11st", p)?.target)
        assertSame(targets[2], RowFinder.find(root, "11st", p.copy(amount = 7350))?.target)
        assertNull(orders.select(p.copy(amount = 4910)))
        assertNull(RowFinder.find(Fixtures.text(root, "7,350원", "6,540원"), "11st", p))
        assertSame(targets[3], orders.select(p.copy(paidAt = p.paidAt.minusDays(3)))?.target)
        assertFalse(orders.confirmsMissing(p.copy(amount = 1), true))
        assertTrue(orders.confirmsMissing(p.copy(paidAt = p.paidAt.minusMonths(2)), false))
        val noEnd = Fixtures.text(Fixtures.text(root, "2032년 02월", ""), "2031년", "")
        val more = RowFinder.orders(noEnd, "11st")!!
        assertFalse(more.confirmsMissing(p.copy(paidAt = p.paidAt.minusMonths(2)), false))
        assertTrue(more.confirmsMissing(p.copy(paidAt = p.paidAt.minusDays(1)), false))
    }

    @Test fun elevenEmptyMustBeExplicitOnARecognisedList() {
        val empty = Fixtures.load("11st-list-empty")
        val orders = RowFinder.orders(empty, "11st")!!
        assertTrue(orders.empty)
        assertTrue(orders.confirmsMissing(payment, false))
        assertNull(orders.select(null))
        for (missing in listOf("최근 6개월", "배송상품", Recipes.ELEVEN_EMPTY))
            assertNull(RowFinder.orders(Fixtures.text(empty, missing, ""), "11st"))
        assertNull(RowFinder.orders(Fixtures.text(Fixtures.load("11st-list"), "2032/03/13", "2032/02/31"), "11st"))
    }

    @Test fun rowGesturesRejectNeighbouringControlsAndRepeatOnlyOnThePreviousScreen() {
        for ((source, short) in listOf("naverpay" to "naver", "11st" to "11st")) {
            val list = Fixtures.load("$short-list")
            val my = Fixtures.text(Fixtures.load("$short-my"), "닫기", "")
            val detail = Fixtures.load(if (source == "11st") "11st-detail-card" else "naver-detail-option")
            val route = Recipes.forStore(source)
            val verify = route.indexOf(Step.VerifyOrderList)
            val wait = route.indexOfFirst { it is Step.FindRow } + 1
            assertEquals(verify - 1, ShopNavigation.repeatStep(my, source, route, verify))
            assertNull(ShopNavigation.repeatStep(list, source, route, verify))
            assertEquals(wait - 1, ShopNavigation.repeatStep(list, source, route, wait))
            assertNull(ShopNavigation.repeatStep(detail, source, route, wait))
            val p = if (source == "11st") payment.copy(amount = 6540) else payment
            val match = RowFinder.find(list, source, p)!!
            for (action in listOf("구매확정", "옵션 더보기", "내역 삭제", "리뷰쓰기", "판매자 정보/문의", "네이버페이 내역",
                "주문내역삭제", "메뉴더보기", "장바구니 담기", "판매자문의", "배송조회", "2031년", "")) {
                assertNull(ShopNavigation.target(list, source, action))
                assertNull(RowFinder.find(Fixtures.text(list, match.target.label, action), source, p))
                val overlay = ScreenNode(cls = "Button", clickable = true, text = action, bounds = match.target.bounds)
                assertNull(RowFinder.find(window(list, overlay), source, p))
            }
        }
    }
}
