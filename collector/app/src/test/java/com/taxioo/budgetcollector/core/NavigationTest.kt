package com.taxioo.budgetcollector.core

import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class NavigationTest {
    @Test fun forbiddenActionsAndConsentGroupsAreRejectedInFixtures() {
        val cases = mapOf("lottemart-list" to listOf("스마트영수증만 받기", "개인정보 (CI) 수집 및 이용 동의", "보기"),
            "naver-list" to listOf("내역 삭제", "구매확정", "반품요청", "교환요청", "리뷰쓰기", "판매자 정보/문의"),
            "naver-my" to listOf("로그아웃"))
        for ((file, labels) in cases) {
            val root = Fixtures.load(file)
            for (label in labels) {
                val nodes = root.nodes().filter { it.label == label }
                assertTrue("fixture includes safety case", nodes.isNotEmpty())
                assertTrue("unsafe action blocked", nodes.all { !SafeTap.allowed(it, root) })
            }
        }
    }
    @Test fun knownTabsAndPaymentRowsAreAllowed() {
        for ((file, labels) in mapOf("lottemart-list" to listOf("스마트영수증"), "naver-my" to listOf("마이쇼핑", "주문/배송내역 알림 7개"))) {
            val root = Fixtures.load(file)
            for (label in labels) assertTrue("navigation allowed", root.nodes().filter { it.label == label }.any { SafeTap.allowed(it, root) })
        }
        val root = Fixtures.load("naver-list")
        val row = root.nodes().first { node -> node.children.any { it.label == "내역 삭제" } }
        assertTrue("separately clickable unsafe children do not taint row", SafeTap.allowed(row, root))
        assertFalse("unsafe child remains blocked", SafeTap.allowed(row.children.first { it.label == "내역 삭제" }, root))
    }
    @Test fun allForbiddenWordsInputControlsAndDescriptionsAreChecked() {
        for (word in SafeTap.forbidden) {
            assertFalse(SafeTap.allowed(ScreenNode(text = "$word 하기")))
            assertFalse(SafeTap.allowed(ScreenNode(text = "보기", desc = word)))
            assertFalse(SafeTap.allowed(ScreenNode(children = listOf(ScreenNode(desc = word)))))
        }
        assertFalse(SafeTap.allowed(ScreenNode(text = "닫기", checkable = true)))
        assertFalse(SafeTap.allowed(ScreenNode(text = "닫기", editable = true)))
        assertFalse(SafeTap.allowed(ScreenNode(cls = "android.widget.CheckBox", text = "보기")))
        assertFalse(SafeTap.allowed(ScreenNode(text = "구매 확정")))
    }
    @Test fun deliveryReorderActionsAreRejected() {
        for (label in listOf("재주문", "재 주문", "다시 주문", "같은 메뉴", "같은 메뉴 담기", "바로 주문", "찜", "리뷰쓰기", "문의하기")) {
            assertFalse(SafeTap.allowed(ScreenNode(text = label, clickable = true)))
            assertFalse(SafeTap.allowed(ScreenNode(text = "보기", desc = label, clickable = true)))
        }
        for (label in listOf("주문상세", "영수증", "주문내역", "하단탭바 주문내역탭", "닫기"))
            assertTrue("read-only navigation allowed", SafeTap.allowed(ScreenNode(text = label)))
    }
    @Test fun popupAllowlistDoesNotOverrideForbiddenWords() {
        for (label in listOf("닫기", "창닫기", "오늘 하루 보지 않기", "다시 보지 않기")) assertTrue(SafeTap.popupClose(ScreenNode(text = label)))
        for (label in listOf("확인", "동의하고 닫기", "쿠폰 받기")) assertFalse(SafeTap.popupClose(ScreenNode(text = label)))
        assertFalse(SafeTap.popupClose(ScreenNode(text = "닫기", desc = "동의")))
    }
    @Test fun rowFinderSelectsCorrectAmountAndDateFromFixtures() {
        val lotte = Fixtures.load("lottemart-list")
        val payment = Payment("test", 68480, "롯데마트", OffsetDateTime.parse("2026-01-10T18:30+09:00"))
        val row = RowFinder.find(lotte, "lottemart", payment)
        assertNotNull(row)
        assertTrue("correct lotte row", row!!.row.texts().contains("68,480원") && row.target.label == "롯데마트 테스트점")
        assertNull(RowFinder.find(lotte, "lottemart", payment.copy(amount = 104760)))
        assertNull(RowFinder.find(lotte, "lottemart", payment.copy(paidAt = payment.paidAt.plusDays(1))))
    }
    @Test fun amountAndTimeFromDifferentRowsDoNotMatch() {
        val rowA = ScreenNode(clickable = true, children = listOf(
            ScreenNode(text = "롯데마트 테스트점"), ScreenNode(text = "결제"),
            ScreenNode(text = "68,480원"),
            ScreenNode(text = "2026.01.10(토) 18:30:12")))
        val rowB = ScreenNode(clickable = true, children = listOf(
            ScreenNode(text = "롯데마트 테스트점"), ScreenNode(text = "결제"),
            ScreenNode(text = "104,760원"),
            ScreenNode(text = "2026.01.02(금) 18:30:12")))
        val root = ScreenNode(children = listOf(rowA, rowB))
        val payment = Payment("test", 68480, "롯데마트", OffsetDateTime.parse("2026-01-10T18:30+09:00"))

        assertNull("다른 구매 행의 시간과 금액을 짝지으면 안 됨",
            RowFinder.find(root, "lottemart", payment.copy(amount = 104760)))
        assertSame("컨테이너가 아닌 일치하는 구매 행을 선택해야 함", rowA,
            RowFinder.find(root, "lottemart", payment)?.row)
    }
    @Test fun smallestMatchingNodeIsUsedAndWrongDateIsIgnored() {
        val root = Fixtures.text(Fixtures.load("lottemart-list"), "104,760원", "68,480원")
        val p = Payment("test", 68480, "롯데마트", OffsetDateTime.parse("2026-01-10T18:30+09:00"))
        val row = RowFinder.find(root, "lottemart", p)
        assertTrue("only selected row", row != null && row.row.nodes().count { it.label == "68,480원" } == 1)
        val duplicate = ScreenNode(children = listOf(row!!.row, row.row))
        assertNull(RowFinder.find(duplicate, "lottemart", p))
    }
    @Test fun coordinateTargetCannotOverlapAnotherClickableControl() {
        val title = ScreenNode(text = "롯데마트", bounds = Bounds(0, 0, 100, 40))
        val button = ScreenNode(text = "삭제", clickable = true, bounds = Bounds(40, 0, 80, 40))
        val row = ScreenNode(bounds = Bounds(0, 0, 200, 120), children = listOf(title, button, ScreenNode(text = "결제"),
            ScreenNode(text = "100원"), ScreenNode(text = "2026.01.10(토) 18:30:00")))
        val p = Payment("test", 100, "롯데마트", OffsetDateTime.parse("2026-01-10T18:30+09:00"))
        assertFalse(SafeTap.coordinateAllowed(title, row))
        assertNull(RowFinder.find(row, "lottemart", p))
        val good = ScreenNode(text = "롯데마트", bounds = Bounds(0, 50, 100, 90))
        val safeRow = ScreenNode(bounds = row.bounds, children = listOf(good) + row.children.drop(1))
        assertTrue(SafeTap.coordinateAllowed(good, safeRow))
        assertTrue("safe title selected", RowFinder.find(safeRow, "lottemart", p)?.target === good)
        assertFalse(SafeTap.coordinateAllowed(ScreenNode(text = "test"), safeRow))
    }
    @Test fun deliveryTabsUseExactLabelsAndAtMostTwoNonClickableLevels() {
        val eats = Fixtures.load("coupangeats-list")
        val tab = eats.nodes().single { it.viewId?.endsWith("/home_tab_orders") == true }
        assertSame(tab, SafeTap.labelTarget(eats, Recipes.COUPANGEATS_TAB))
        val baeminTab = ScreenNode(cls = "View", desc = Recipes.BAEMIN_TAB, bounds = Bounds(0, 40, 100, 80))
        val baemin = ScreenNode(bounds = Bounds(0, 0, 100, 100), children = listOf(baeminTab))
        assertSame(baeminTab, SafeTap.labelTarget(baemin, Recipes.BAEMIN_TAB))
        assertTrue(SafeTap.coordinateAllowed(baeminTab, baemin))
        val longer = ScreenNode(clickable = true, children = listOf(ScreenNode(children = listOf(ScreenNode(text = "과거 주문내역")))))
        assertNull(SafeTap.labelTarget(longer, "주문내역"))
        val label = ScreenNode(text = "주문내역")
        val tooDeep = ScreenNode(clickable = true, children = listOf(ScreenNode(children = listOf(ScreenNode(children = listOf(label))))))
        assertSame("deeper labels use the existing coordinate fallback", label, SafeTap.labelTarget(tooDeep, "주문내역"))
        val unsafe = ScreenNode(clickable = true, children = listOf(ScreenNode(text = "문의하기"), label))
        assertNull(SafeTap.labelTarget(unsafe, "주문내역"))
    }
    @Test fun baeminFlatSegmentsUsePaidAmountAndSeoulDate() {
        val root = Fixtures.load("baemin-list")
        val payment = Payment("test", 9800, "배달의민족", OffsetDateTime.parse("2026-01-10T12:05:30+09:00"))
        val buttons = root.nodes().filter { it.label == "주문상세" }
        val match = RowFinder.find(root, "baemin", payment)
        assertNotNull(match)
        assertSame(buttons[0], match!!.target)
        assertSame(root.nodes().single { it.viewId == "r1-content-FOOD" }, match.row)
        assertEquals(OffsetDateTime.parse("2026-01-10T00:00+09:00"), match.purchasedAt)
        assertTrue(match.target.clickable)
        assertSame(buttons[0], RowFinder.find(root, "baemin", payment.copy(paidAt = OffsetDateTime.parse("2026-01-09T15:05Z")))?.target)
        assertSame(buttons[1], RowFinder.find(root, "baemin", payment.copy(paidAt = payment.paidAt.minusDays(1)))?.target)
        assertNull(RowFinder.find(root, "baemin", payment.copy(paidAt = payment.paidAt.plusDays(1))))
        assertNull("pre-discount amount is not paid", RowFinder.find(root, "baemin", payment.copy(amount = 17900)))
    }
    @Test fun baeminRejectsGroupOrdersAmbiguityAndIncompleteSegments() {
        val root = Fixtures.load("baemin-list")
        val payment = Payment("test", 9800, "배민", OffsetDateTime.parse("2026-01-10T12:05:30+09:00"))
        assertNull("group order cannot stand in for a card share", RowFinder.find(
            Fixtures.text(root, "1. 10 (토)", "1. 11 (일)"), "baemin", payment))
        assertNull("two matching segments", RowFinder.find(Fixtures.text(root, "1. 9 (금)", "1. 10 (토)"), "baemin", payment))
        assertNull("amount must follow its label", RowFinder.find(Fixtures.text(root, "결제금액", "합계"), "baemin", payment))
        assertNull("incomplete payment boundary", RowFinder.find(Fixtures.text(root, "배달팁", "기타"), "baemin", payment))
        val misleadingHeader = ScreenNode(children = listOf(ScreenNode(text = "1. 11 (일)"), ScreenNode(text = "결제금액"),
            ScreenNode(text = "9,800원"), ScreenNode(text = "배달팁 0원"), root))
        assertNull("ignore text before the first detail button", RowFinder.find(misleadingHeader, "baemin", payment.copy(paidAt = payment.paidAt.plusDays(1))))
    }
    @Test fun baeminFreshMatchingDistinguishesButtonsInTheSharedContainer() {
        val payment = Payment("test", 9800, "배민", OffsetDateTime.parse("2026-01-10T12:05:30+09:00"))
        val old = Fixtures.load("baemin-list")
        val fresh = Fixtures.text(Fixtures.text(old, "1. 10 (토)", "1. 8 (목)"), "1. 9 (금)", "1. 10 (토)")
        val oldButtons = old.nodes().filter { it.label == "주문상세" }
        val freshButtons = fresh.nodes().filter { it.label == "주문상세" }
        assertSame(oldButtons[0], RowFinder.find(old, "baemin", payment)?.target)
        val current = RowFinder.find(fresh, "baemin", payment)!!
        assertSame(freshButtons[1], current.target)
        assertNotSame("same container does not authorize the old button", freshButtons[0], current.target)
        assertSame(fresh.nodes().single { it.viewId == "r1-content-FOOD" }, current.row)
    }
    @Test fun coupangEatsRowsUseTenMinutesAndCashInclusiveTotal() {
        val root = Fixtures.load("coupangeats-list")
        val payment = Payment("test", 21860, "쿠팡이츠", OffsetDateTime.parse("2026-01-10T19:19:40+09:00"))
        val cards = root.nodes().filter { it.viewId?.endsWith("order_history_previous_card") == true }
        val match = RowFinder.find(root, "coupangeats", payment)
        assertNotNull(match)
        assertSame(cards[0], match!!.row)
        assertSame(cards[0].nodes().single { it.label == "영수증" }, match.target)
        assertFalse(match.target.clickable)
        assertTrue(SafeTap.allowed(match.target, root))
        assertEquals(OffsetDateTime.parse("2026-01-10T19:19+09:00"), match.purchasedAt)
        assertNull(RowFinder.find(root, "coupangeats", payment.copy(paidAt = OffsetDateTime.parse("2026-01-10T12:55+09:00"))))
        assertNull(RowFinder.find(root, "coupangeats", payment.copy(amount = 22301)))
        for (minutes in listOf(-10L, 10L)) assertSame(cards[0], RowFinder.find(root, "coupangeats",
            payment.copy(paidAt = match.purchasedAt.plusMinutes(minutes)))?.row)
        assertNull(RowFinder.find(root, "coupangeats", payment.copy(paidAt = match.purchasedAt.plusMinutes(10).plusSeconds(1))))
        assertNull(RowFinder.find(root, "coupangeats", payment.copy(paidAt = match.purchasedAt.minusMinutes(10).minusSeconds(1))))
        assertNull("two qualifying orders are ambiguous", RowFinder.find(Fixtures.text(root, "2026-01-03", "2026-01-10"), "coupangeats", payment))
    }
    @Test fun coupangEatsReadsTheTotalAfterTheNumberOfOtherMenus() {
        val root = Fixtures.load("coupangeats-list")
        val payment = Payment("test", 21860, "쿠팡이츠", OffsetDateTime.parse("2026-01-10T19:19:40+09:00"))
        fun with(text: String) = RowFinder.find(Fixtures.text(root, " 22,300원", text), "coupangeats", payment)
        assertNotNull(with("\u00a0외 2개 22,300원"))
        assertNotNull(with("\u00a0외 12개\u00a022,300원"))
        assertNull("a refunded order shows 0", with("\u00a0외 2개 0원"))
        assertNull(with("\u00a0외 2개 21,859원"))
        assertNull(with("\u00a0외 2개"))
    }
    @Test fun coupangEatsTimeConvertsNoonMidnightAndRejectsMalformedDates() {
        val payment = Payment("test", 1, "쿠팡이츠", OffsetDateTime.parse("2026-01-10T19:19+09:00"))
        for ((text, expected) in listOf("2026-01-10 오후 12:55" to "2026-01-10T12:55+09:00",
            "2026-01-10 오전 12:55" to "2026-01-10T00:55+09:00", "2026-01-10 오전 07:19" to "2026-01-10T07:19+09:00"))
            assertEquals(OffsetDateTime.parse(expected), RowFinder.time(text, "coupangeats", payment))
        for (text in listOf("2026-02-30 오후 07:19", "2026-01-10 오후 13:19", "2026-01-10 오후 00:19", "2026-01-10 오전 12:60"))
            assertNull(RowFinder.time(text, "coupangeats", payment))
    }
    @Test fun coupangEatsFallsBackToSmallestCompleteRowWhenCardIdsAreMissing() {
        val root = Fixtures.load("coupangeats-list")
        val withoutIds = Fixtures.map(root) { node -> ScreenNode(node.cls, node.text, node.desc, null,
            node.clickable, node.scrollable, node.checkable, node.editable, node.children, node.bounds) }
        val payment = Payment("test", 21860, "쿠팡이츠", OffsetDateTime.parse("2026-01-10T19:19:40+09:00"))
        val row = RowFinder.find(withoutIds, "coupangeats", payment)
        assertNotNull(row)
        assertEquals(1, row!!.row.nodes().count { it.label == "영수증" })
        assertEquals("영수증", row.target.label)
        assertNull(RowFinder.find(Fixtures.text(withoutIds, "영수증", "재주문하기"), "coupangeats", payment))
    }
    @Test fun coupangEatsReceiptCoordinatesCannotActivateReorder() {
        val payment = Payment("test", 21860, "쿠팡이츠", OffsetDateTime.parse("2026-01-10T19:19:40+09:00"))
        val receipt = ScreenNode(text = "영수증", bounds = Bounds(0, 40, 100, 80))
        fun card(reorderBounds: Bounds) = ScreenNode(viewId = "order_history_previous_card", bounds = Bounds(0, 0, 200, 200),
            children = listOf(ScreenNode(text = "2026-01-10 오후 07:19"), ScreenNode(text = " 22,300원"), receipt,
                ScreenNode(text = "재주문하기", clickable = true, bounds = reorderBounds)))
        assertNull(RowFinder.find(card(Bounds(0, 40, 100, 80)), "coupangeats", payment))
        assertSame(receipt, RowFinder.find(card(Bounds(0, 120, 100, 180)), "coupangeats", payment)?.target)
    }
    @Test fun recipeStepsContainOnlySupportedRoutesAndBoundedWaits() {
        val lotte = Recipes.forStore("lottemart")
        val naver = Recipes.forStore("naverpay")
        val baemin = Recipes.forStore("baemin")
        val eats = Recipes.forStore("coupangeats")
        assertTrue("lotte sequence", lotte.map { it::class.simpleName } == listOf("Launch", "TapLabel", "WaitFor", "FindRow", "WaitFor", "ReadDetail"))
        assertTrue("previous month label for lotte", (lotte[3] as Step.FindRow).previousMonth == Recipes.LOTTE_PREVIOUS)
        assertEquals(listOf("마이쇼핑", "주문/배송내역"), naver.filterIsInstance<Step.TapLabel>().map { it.label })
        assertEquals(listOf(Step.Launch("com.sampleapp"), Step.TapLabel("하단탭바 주문내역탭"),
            Step.WaitFor("주문상세"), Step.FindRow(maxScrolls = 3), Step.WaitFor("주문일시"), Step.ReadDetail("결제방법")), baemin)
        assertEquals(listOf(Step.Launch("com.coupang.mobile.eats"), Step.TapLabel("주문내역"),
            Step.WaitFor("과거 주문 내역"), Step.FindRow(maxScrolls = 6), Step.WaitFor("총 결제금액"), Step.ReadDetail("총 결제금액")), eats)
        assertTrue(Recipes.parser("baemin") is BaeminParser)
        assertTrue(Recipes.parser("coupangeats") is CoupangEatsParser)
        assertTrue("all waits bounded", (lotte + naver + baemin + eats).filterIsInstance<Step.WaitFor>().all { it.timeoutMs in 1..15000 })
        assertTrue(Recipes.forStore("auction").isEmpty())
        assertNull(Recipes.parser("auction"))
        try { Step.WaitFor("test", 15001); fail("unbounded wait") } catch (_: IllegalArgumentException) { }
        assertTrue(Recipes.MAX_RUN_MS == 90000L && Recipes.MIN_TAP_DELAY_MS == 800L && Recipes.MAX_TAP_DELAY_MS == 2000L)
    }

    @Test fun eatsMovesTheOrderListNotTheSidewaysSuggestions() {
        val root = Fixtures.load("coupangeats-list")
        // The suggestions come later in the tree, so "the last scrollable area" would be the wrong one.
        assertNull(root.nodes().last { it.scrollable }.viewId)
        assertTrue(RowFinder.deliveryList(root, "coupangeats")!!.viewId!!.endsWith("/common_main_list"))
        assertTrue(RowFinder.deliveryList(root, "baemin") === root.nodes().last { it.scrollable })
    }
}
