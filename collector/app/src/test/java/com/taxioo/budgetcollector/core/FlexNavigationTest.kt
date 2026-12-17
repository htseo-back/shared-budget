package com.taxioo.budgetcollector.core

import org.junit.Assert.*
import org.junit.Test

class FlexNavigationTest {
    @Test fun homeTabIsChosenByDescriptionAndBottomTabBarNotTheMiddleCard() {
        val root = Fixtures.load("flex-home")
        val tab = FlexNavigation.scheduleTab(root)!!
        assertEquals("일정", tab.desc)
        assertEquals(Bounds(312, 1770, 624, 1933), tab.bounds)
        assertTrue(tab.clickable)
        assertTrue(SafeTap.allowedForFlex(tab, root))
        assertFalse(tab.nodes().any { it.label == "오늘은 일정이 없어요." })
        val moved = Fixtures.map(root) { node ->
            if (node.desc == "일정") ScreenNode(node.cls, node.text, node.desc, node.viewId, node.clickable,
                children = node.children, bounds = Bounds(312, 500, 624, 663)) else node
        }
        assertNull(FlexNavigation.scheduleTab(moved))
        assertNull(FlexNavigation.scheduleTab(ScreenNode(children = listOf(ScreenNode(desc = "일정", clickable = true)))))
        assertNull(FlexNavigation.scheduleTab(Fixtures.load("flex-period")))
    }

    @Test fun firstWorkRowIsAllowedForWorkingAndEmptySchedules() {
        for (name in listOf("flex-schedule", "flex-schedule-empty")) {
            val root = Fixtures.load(name)
            val row = FlexNavigation.workRow(root)!!
            assertEquals(Bounds(0, 558, 1248, 743), row.bounds)
            assertTrue(SafeTap.allowedForFlex(row, root))
            assertTrue(row.nodes().any { "근무" in it.label })
        }
        assertNull(FlexNavigation.workRow(Fixtures.load("flex-home")))
        assertNull(FlexNavigation.workRow(Fixtures.load("flex-period")))
    }

    @Test fun unknownFirstListActionCannotFallThroughToAnotherWorkControl() {
        val root = Fixtures.map(Fixtures.load("flex-schedule")) { node ->
            if (node.viewId == "team.flex.app:id/recyclerView") ScreenNode(node.cls, viewId = node.viewId,
                scrollable = true, bounds = node.bounds,
                children = listOf(ScreenNode(text = "알림", clickable = true, bounds = Bounds(0, 500, 1000, 550))) + node.children)
            else node
        }
        assertNull(FlexNavigation.workRow(root))
        assertNull(FlexNavigation.workRow(Fixtures.text(Fixtures.load("flex-schedule"), "근무중", "출근 근무중")))
    }

    @Test fun dangerousButtonsAndTheirCardsAreBlockedEvenWithClickableChildren() {
        for (name in listOf("flex-home", "flex-schedule", "flex-schedule-empty")) {
            val root = Fixtures.load(name)
            val dangerous = root.nodes().filter { node -> node.clickable && node.nodes().any {
                listOf("정시", "출근", "근무 등록", "휴가 등록", "미팅 추가").any { word -> word in it.label }
            } }
            assertTrue(dangerous.isNotEmpty())
            for (node in dangerous) assertFalse(SafeTap.allowedForFlex(node, root))
        }
    }

    @Test fun anonymousDateButtonsToolbarMoreAndPeriodSettingsAreBlocked() {
        val root = Fixtures.load("flex-period")
        val unnamed = root.nodes().filter { it.clickable && it.nodes().all { node -> node.text.isNullOrBlank() && node.desc.isNullOrBlank() } }
        assertTrue(unnamed.size >= 6)
        unnamed.forEach { assertFalse(SafeTap.allowedForFlex(it, root)) }
        for (label in listOf("더보기", "period work setting")) {
            val targets = root.nodes().filter { it.label == label || (it.clickable && it.nodes().any { child -> child.label == label }) }
            assertTrue(targets.isNotEmpty())
            targets.forEach { assertFalse(SafeTap.allowedForFlex(it, root)) }
        }
        val back = root.nodes().first { it.clickable && it.nodes().any { child -> child.desc == "뒤로 가기" } }
        assertTrue(SafeTap.allowedForFlex(back, root))
    }

    @Test fun flexWordPolicyDoesNotChangeShoppingPolicyAndChecksBothTextAndDescription() {
        for (word in SafeTap.forbidden + SafeTap.flexForbidden) {
            assertFalse(SafeTap.allowedForFlex(ScreenNode(text = word, clickable = true)))
            assertFalse(SafeTap.allowedForFlex(ScreenNode(text = "보기", desc = word, clickable = true)))
            assertFalse(SafeTap.allowedForFlex(ScreenNode(text = "근무", clickable = true,
                children = listOf(ScreenNode(text = word, clickable = true)))))
        }
        assertTrue(SafeTap.allowed(ScreenNode(text = "저장", clickable = true)))
        assertTrue(SafeTap.allowed(ScreenNode(text = "근무", clickable = true, children = listOf(ScreenNode(text = "퇴근", clickable = true)))))
        assertFalse(SafeTap.allowedForFlex(ScreenNode(text = "근무", checkable = true)))
        assertFalse(SafeTap.allowedForFlex(ScreenNode(text = "일정", editable = true)))
        assertFalse(SafeTap.allowedForFlex(ScreenNode(clickable = true, children = listOf(ScreenNode(desc = " ")))))
        val child = ScreenNode(text = "일정", clickable = true)
        assertFalse(SafeTap.allowedForFlex(child, ScreenNode(text = "요청", children = listOf(child))))
    }

    @Test fun flexRouteHasBoundedScrollsTwoBacksAndNoReceiptSteps() {
        assertEquals(listOf(Step.Launch("team.flex.app"), Step.FlexScheduleTab, Step.WaitFor("내 일정"),
            Step.ReadFlexSchedule, Step.FlexWorkRow, Step.WaitFor("주기"), Step.ReadFlexPeriod(8), Step.Back, Step.Back), FlexRecipe.steps)
        assertTrue(Recipes.forStore("flex").isEmpty())
        assertNull(Recipes.parser("flex"))
        assertNull(StoreMatcher.storeOf("flex"))
        assertEquals(8, StoreMatcher.stores.size)
        assertEquals(9, CollectorSources.all.size)
        try { Step.ReadFlexPeriod(9); fail("unbounded flex scrolls") } catch (_: IllegalArgumentException) { }
        val root = Fixtures.load("flex-period")
        val list = FlexNavigation.workList(root)!!
        assertTrue(list.scrollable)
        assertTrue(FlexParser.rows(list).isNotEmpty())
        assertNull(FlexNavigation.workList(Fixtures.load("flex-schedule")))
    }

    @Test fun loginAndBlockedAreRecognisedOnlyWhenExpectedScreenIsMissing() {
        assertEquals(StoreState.LOGIN, FlexScreen.classify(ScreenNode(text = "flex 로그인"), "주기"))
        assertEquals(StoreState.LOGIN, FlexScreen.classify(ScreenNode(text = "일정을 보려면 로그인하세요"), "일정"))
        assertEquals(StoreState.LOGIN, FlexScreen.classify(ScreenNode(text = "내 일정 로그인"), "내 일정"))
        assertEquals(StoreState.BLOCKED, FlexScreen.classify(ScreenNode(text = "인증이 필요해요"), "주기"))
        assertEquals(StoreState.LAYOUT, FlexScreen.classify(null, "주기"))
        assertEquals(StoreState.OK, FlexScreen.classify(Fixtures.load("flex-period"), "주기"))
        assertEquals(StoreState.OK, FlexScreen.classify(ScreenNode(children = listOf(ScreenNode(text = "주기"), ScreenNode(text = "로그인"))), "주기"))
        val root = Fixtures.text(Fixtures.load("flex-schedule-empty"), "동료다", "로그인")
        assertEquals(StoreState.LAYOUT, FlexScreen.classify(root, "주기"))
    }
}
