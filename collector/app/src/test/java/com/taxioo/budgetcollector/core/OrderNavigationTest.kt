package com.taxioo.budgetcollector.core

import java.time.LocalDate
import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class OrderNavigationTest {
    private val payment = Payment("test", 14120, "쿠팡", OffsetDateTime.parse("2027-01-08T15:30Z"))

    @Test fun orderRoutesHaveExplicitListAndDetailChecks() {
        for (source in listOf("coupang", "gmarket")) {
            val steps = Recipes.forStore(source)
            assertEquals(Step.Launch(StoreMatcher.shop(source).packageName), steps.first())
            assertEquals(listOf(if (source == "coupang") "마이쿠팡" else "마이 지", "주문내역"),
                steps.filterIsInstance<Step.TapLabel>().map { it.label })
            assertEquals(Step.VerifyOrderList, steps[3])
            assertTrue(steps[4] is Step.FindRow)
            assertEquals(source == "coupang", steps.contains(Step.OpenCoupangDetail))
            assertEquals(Step.WaitFor("주문상세"), steps[steps.lastIndex - 1])
            assertTrue(steps.last() is Step.ReadDetail)
            assertEquals(180000L, Recipes.maxRunMs(source))
        }
        assertTrue(Recipes.parser("coupang") is CoupangParser)
        assertTrue(Recipes.parser("gmarket") is GmarketParser)
        for (source in listOf("lottemart", "coupangeats", "baemin", "flex"))
            assertEquals(90000L, Recipes.maxRunMs(source))
    }

    @Test fun coupangRotatesByDateHeaderWithoutSubstitutingAnotherManageButton() {
        val root = Fixtures.load("coupang-list")
        val buttons = root.nodes().filter { it.label == "배송 · 주문 관리" }
        assertSame(buttons.first(), RowFinder.find(root, "coupang", payment)?.target)
        assertSame(buttons.first(), RowFinder.find(root, "coupang", payment.copy(amount = 1))?.target)
        assertNull(RowFinder.find(root, "coupang", payment.copy(paidAt = payment.paidAt.plusDays(1))))
        val duplicate = Fixtures.text(root, "2027. 1. 6", "2027. 1. 9")
        val links = duplicate.nodes().filter { it.label == Recipes.COUPANG_MANAGE }
        assertSame(links.first(), RowFinder.find(duplicate, "coupang", payment)?.target)
        assertSame(links.last(), RowFinder.find(duplicate, "coupang", payment, 1)?.target)
        assertSame(links.first(), RowFinder.find(duplicate, "coupang", payment, 2)?.target)
        val collapsed = Fixtures.map(duplicate) { node ->
            if (node.label == "배송 · 주문 관리" && node.bounds?.valid == false)
                ScreenNode(cls = "Button", clickable = true, text = "펼치기") else node
        }
        assertNull(RowFinder.find(collapsed, "coupang", payment, 1))
        assertNull(RowFinder.find(Fixtures.text(root, "배송 · 주문 관리", "배송 · 주문 관리하기"), "coupang", payment))
    }

    @Test fun gmarketRotatesBecauseListedPricesDoNotProveTheCardCharge() {
        val root = Fixtures.load("gmarket-list")
        val buttons = root.nodes().filter { it.clickable && it.label == "주문상세" }
        val p = payment.copy(merchant = "G마켓", amount = 14700)
        assertSame(buttons[0], RowFinder.find(root, "gmarket", p)?.target)
        assertSame(buttons[1], RowFinder.find(root, "gmarket", p.copy(amount = 9210), 1)?.target)
        assertSame(buttons[0], RowFinder.find(root, "gmarket", p.copy(amount = 6430), 2)?.target)
        for (text in listOf("14,700원 / 1개", "알 수 없음")) {
            val list = Fixtures.text(root, "9,210원 / 1개", text)
            assertSame(list.nodes().filter { it.clickable && it.label == "주문상세" }[1],
                RowFinder.find(list, "gmarket", p, 3)?.target)
        }
        assertSame(buttons[2], RowFinder.find(root, "gmarket", p.copy(paidAt = p.paidAt.minusDays(5)))?.target)
        assertNull(RowFinder.find(root, "gmarket", p.copy(paidAt = p.paidAt.plusDays(1))))
        assertNull(RowFinder.find(Fixtures.text(root, "주문상세", "내역삭제"), "gmarket", p))
        assertFalse("list link is not a detail title", ShopNavigation.title(root, "gmarket", Recipes.ORDER_DETAIL))
    }

    @Test fun newestOrderTestNeedsNoPaymentAndAnUnreadableListDoesNotProveAbsence() {
        for (source in listOf("coupang", "gmarket")) {
            val root = Fixtures.load("$source-list")
            val orders = RowFinder.orders(root, source)!!
            val match = orders.select(null)!!
            assertSame(root.nodes().first { it.clickable && it.label == match.target.label }, match.target)
            assertEquals(OffsetDateTime.parse("2027-01-09T00:00+09:00"), match.purchasedAt)
            assertEquals(match.purchasedAt,
                RowFinder.time(if (source == "coupang") "2027. 1. 9" else "2027.01.09", source, payment))
            assertTrue(orders.contains(LocalDate.parse("2027-01-09")))
            assertFalse(orders.confirmsMissing(LocalDate.parse("2027-01-09"), atEnd = true))
            assertTrue(orders.confirmsMissing(LocalDate.parse("2027-01-08"), atEnd = false))
            assertFalse(orders.confirmsMissing(LocalDate.parse("2027-01-01"), atEnd = false))
            assertTrue(orders.confirmsMissing(LocalDate.parse("2027-01-01"), atEnd = true))
            assertNull(RowFinder.orders(ScreenNode(text = "주문내역"), source))
        }
        assertNull(RowFinder.orders(Fixtures.text(Fixtures.load("gmarket-list"), "2027.01.04", "2027.02.31"), "gmarket"))
    }

    @Test fun coupangPopupMustHaveTheExactClickableCloseIdAndCannotReachTheTabBehindIt() {
        val checkbox = ScreenNode(cls = "CheckBox", text = "7일간 보지 않기", clickable = true, checkable = true)
        fun close(id: String, clickable: Boolean = true) =
            ScreenNode(cls = "ImageView", viewId = id, clickable = clickable, desc = "Close Button")
        val id = "com.coupang.mobile:id/close_button"
        val button = close(id)
        val popup = ScreenNode(viewId = "popup_parent", children = listOf(checkbox, button))
        val root = ScreenNode(children = listOf(Fixtures.load("coupang-my"), popup))
        assertTrue(SafeTap.popupClose(button, root))
        assertSame(button, ShopNavigation.adClose(root))
        assertNull(ShopNavigation.target(root, "coupang", "마이쿠팡"))
        for (bad in listOf(checkbox, close(id, false), close("close_button"), close(id + "_other"), close("test/other"))) {
            assertFalse(SafeTap.popupClose(bad))
            assertFalse(SafeTap.allowed(bad))
        }
    }

    @Test fun coupangShortcutRequiresItsVisibleOwnerAndTheListNeedsProof() {
        val root = Fixtures.load("coupang-my")
        val tab = ShopNavigation.target(root, "coupang", "마이쿠팡")!!
        assertTrue(tab.clickable && tab.children.single().desc == "마이쿠팡")
        assertNull(ShopNavigation.target(root, "coupang", "장바구니"))
        val target = ShopNavigation.target(root, "coupang", "주문내역")!!
        assertFalse(target.clickable)
        assertSame(root.nodes().single { it.text == "주문내역" && it.cls == "TextView" }, target)
        assertTrue(SafeTap.coordinateAllowed(target, root))
        assertSame(target, SafeTap.labelTarget(root, "주문내역"))
        assertFalse(ShopNavigation.orderList(root, "coupang"))
        assertFalse(ShopNavigation.orderList(ScreenNode(text = "주문내역"), "coupang"))
        val list = Fixtures.load("coupang-list")
        assertTrue(ShopNavigation.orderList(list, "coupang"))
        assertTrue(ShopNavigation.orderList(Fixtures.text(list, "주문내역", ""), "coupang"))
        assertEquals("order-list-scroll-root", ShopNavigation.scrollContainer(list, "coupang", Step.FindRow())?.viewId)
        val hidden = Fixtures.map(root) { if (it.viewId == "header-order-list")
            ScreenNode(viewId = it.viewId, children = it.children, visible = false, bounds = it.bounds) else it }
        assertNull(ShopNavigation.target(hidden, "coupang", "주문내역"))
    }

    @Test fun managePageUsesOnlyDetailTextAndWebViewScroll() {
        val root = Fixtures.load("coupang-manage")
        val choices = root.texts().distinct().mapNotNull { ShopNavigation.target(root, "coupang", it) }
        assertEquals(listOf("주문 상세보기"), choices.map { it.label })
        assertTrue(SafeTap.coordinateAllowed(choices.single(), root))
        assertEquals("WebView", ShopNavigation.scrollContainer(root, "coupang", Step.OpenCoupangDetail)?.cls)
        val clipped = Fixtures.map(root) { node ->
            if (node.text == "주문 상세보기") ScreenNode(cls = node.cls, text = node.text, bounds = Bounds(30,1480,770,1480))
            else node
        }
        assertNull(ShopNavigation.target(clipped, "coupang", "주문 상세보기"))
        assertNotNull(ShopNavigation.scrollContainer(clipped, "coupang", Step.OpenCoupangDetail))
        val covered = ScreenNode(bounds = root.bounds, children = listOf(root,
            ScreenNode(cls = "Button", clickable = true, bounds = choices.single().bounds)))
        assertNull(ShopNavigation.target(covered, "coupang", "주문 상세보기"))
        val wrong = Fixtures.text(root, "배송 · 주문 관리", "다른 화면")
        assertNull(ShopNavigation.target(wrong, "coupang", "주문 상세보기"))
        assertNull(ShopNavigation.scrollContainer(wrong, "coupang", Step.OpenCoupangDetail))
    }

    @Test fun gmarketTabsRequireIdAndExactChildText() {
        val list = Fixtures.load("gmarket-list")
        assertTrue(ShopNavigation.target(list, "gmarket", "마이 지")!!.viewId!!.endsWith("/btn_my_g"))
        assertEquals("WebView", ShopNavigation.scrollContainer(list, "gmarket", Step.FindRow())?.cls)
        val shortcut = ScreenNode(cls = "View", clickable = true, text = "미확인 알림 3 주문내역",
            children = listOf(ScreenNode(cls = "TextView", text = "주문내역")))
        assertSame(shortcut, ShopNavigation.target(shortcut, "gmarket", "주문내역"))
        assertNull(ShopNavigation.target(Fixtures.text(shortcut, "주문내역", "주문내역 더보기"), "gmarket", "주문내역"))
        assertNull(ShopNavigation.target(ScreenNode(cls = "ImageButton", desc = "마이 지", clickable = true), "gmarket", "마이 지"))
    }

    @Test fun allShoppingControlsNeedTheirOwnOrNonClickableChildLabel() {
        for (word in listOf("구매결정", "신고", "상품평", "별점", "후기", "바로구매", "내역삭제", "장바구니 담기"))
            assertFalse(SafeTap.allowed(ScreenNode(clickable = true, desc = word)))
        for (file in listOf("coupang-manage", "coupang-list")) {
            val root = Fixtures.load(file)
            val blank = root.nodes().filter { it.clickable && it.label.isBlank() }
            assertTrue(blank.isNotEmpty())
            if (file == "coupang-manage") assertEquals(5, blank.size)
            assertTrue(blank.all { !SafeTap.allowed(it, root) })
        }
        val list = Fixtures.load("gmarket-list")
        for (word in listOf("내역삭제", "구매결정", "상품평", "미수령신고", "장바구니 담기")) {
            val buttons = list.nodes().filter { it.label == word && it.clickable }
            assertTrue(buttons.isNotEmpty() && buttons.none { SafeTap.allowed(it, list) })
        }
        assertFalse(SafeTap.allowed(ScreenNode(clickable = true, desc = "...")))
        assertFalse(SafeTap.allowed(ScreenNode(clickable = true, children = listOf(ScreenNode(clickable = true, text = "보기")))))
    }

    @Test fun aGestureCannotHitAnotherControlAnywhereInTheWindow() {
        val box = Bounds(10, 20, 90, 80)
        val target = ScreenNode(text = "주문 상세보기", bounds = box)
        val row = ScreenNode(bounds = box, children = listOf(target))
        val screen = Bounds(0, 0, 100, 100)
        for (overlay in listOf(ScreenNode(clickable = true, bounds = box),
            ScreenNode(clickable = true, text = "구매결정", bounds = box))) {
            val root = ScreenNode(bounds = screen, children = listOf(row, overlay))
            assertFalse(SafeTap.coordinateAllowed(target, row, root))
        }
        assertFalse(SafeTap.coordinateAllowed(target, row, ScreenNode(bounds = Bounds(0,0,30,30), children = listOf(row))))
        assertTrue(SafeTap.coordinateAllowed(target, row, ScreenNode(bounds = screen, children = listOf(row))))
    }

    @Test fun repeatsATapOnlyWhileThePreviousPageIsStillOpen() {
        val coupang = Recipes.forStore("coupang")
        val open = coupang.indexOf(Step.OpenCoupangDetail)
        assertEquals(open - 1, ShopNavigation.repeatStep(Fixtures.load("coupang-list"), "coupang", coupang, open))
        assertNull(ShopNavigation.repeatStep(Fixtures.load("coupang-manage"), "coupang", coupang, open))
        assertEquals(open, ShopNavigation.repeatStep(Fixtures.load("coupang-manage"), "coupang", coupang, open + 1))
        assertNull(ShopNavigation.repeatStep(Fixtures.load("coupang-detail"), "coupang", coupang, open + 1))
        assertNull(ShopNavigation.repeatStep(Fixtures.load("coupang-list"), "coupang", coupang, open - 1))
        val shortcut = coupang.indexOf(Step.TapLabel(Recipes.ORDER_LIST))
        assertEquals(shortcut, ShopNavigation.repeatStep(Fixtures.load("coupang-my"), "coupang", coupang, shortcut + 1))
        assertNull(ShopNavigation.repeatStep(Fixtures.load("coupang-list"), "coupang", coupang, shortcut + 1))
        val gmarket = Recipes.forStore("gmarket")
        val find = gmarket.indexOfFirst { it is Step.FindRow }
        assertEquals(find, ShopNavigation.repeatStep(Fixtures.load("gmarket-list"), "gmarket", gmarket, find + 1))
        assertNull(ShopNavigation.repeatStep(Fixtures.load("gmarket-detail"), "gmarket", gmarket, find + 1))
    }

    @Test fun touchingAnOrderButtonNeverReachesANeighbouringControl() {
        for (source in listOf("coupang", "gmarket")) {
            val root = Fixtures.load("$source-list")
            val match = RowFinder.orders(root, source)!!.select(null)!!
            assertTrue(SafeTap.coordinateAllowed(match.target, match.row, root))
            val box = match.target.bounds!!
            val covered = ScreenNode(bounds = root.bounds, children = listOf(root,
                ScreenNode(cls = "Button", clickable = true, bounds = box)))
            assertFalse(SafeTap.coordinateAllowed(match.target, match.row, covered))
        }
    }
}
