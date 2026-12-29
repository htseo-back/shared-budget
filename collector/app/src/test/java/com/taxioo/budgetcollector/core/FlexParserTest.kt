package com.taxioo.budgetcollector.core

import java.time.LocalDate
import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class FlexParserTest {
    private val today = LocalDate.of(2027, 1, 12)
    private val readAt = OffsetDateTime.parse("2027-01-12T14:00:37+09:00")
    private val period = FlexPeriod(LocalDate.of(2026, 12, 27), LocalDate.of(2027, 1, 26))
    private fun time(value: String) = OffsetDateTime.parse(value)

    @Test fun fixturesLoadBoundsWithoutChangingOlderFixtures() {
        assertEquals(Bounds(0, 0, 1248, 1972), Fixtures.load("flex-home").bounds)
        assertNull(Fixtures.load("lottemart-detail").bounds)
        assertTrue(Fixtures.load("flex-schedule").nodes().all { it.visible })
        assertTrue(ScreenNode().visible)
    }

    @Test fun offscreenDayCannotEndThePrefixOrContributeLeave() {
        val root = Fixtures.load("flex-schedule-pager")
        val hidden = root.nodes().single { !it.visible }
        val boundaries = root.nodes().filter { it.label == FlexScreen.COLLEAGUES }
        assertEquals(2, boundaries.size)
        assertTrue(boundaries.first() in hidden.nodes())

        val prefix = FlexScreen.ownPrefix(root)
        assertSame(boundaries.last(), prefix.last())
        assertTrue(hidden.nodes().none { it in prefix })
        assertEquals(1, prefix.count { it.label == FlexScreen.MINE })
        for (label in listOf("휴가 (연차)", "하루 종일", "가상동료가", "가상동료나", "동료가", "동료나"))
            assertFalse(prefix.any { it.label == label })
        assertEquals(listOf(WorkLeave.Timed(time("2027-01-12T14:00:00+09:00"), time("2027-01-12T18:00:00+09:00"))),
            FlexParser.leaves(root, today))
    }

    @Test fun invisibleHeadingAndFieldsAreSkippedWithinTheVisibleDay() {
        val root = ScreenNode(children = listOf(
            ScreenNode(text = FlexScreen.MINE), ScreenNode(text = "2", visible = false), ScreenNode(text = "1"),
            ScreenNode(text = FlexScreen.COLLEAGUES, visible = false),
            ScreenNode(children = listOf(ScreenNode(viewId = "value", text = "휴가"),
                ScreenNode(text = "미정", visible = false), ScreenNode(text = "하루 종일"))),
            ScreenNode(text = FlexScreen.COLLEAGUES)))
        assertSame(root.children.last(), FlexScreen.ownPrefix(root).last())
        assertEquals(listOf(WorkLeave.AllDay), FlexParser.leaves(root, today))
    }

    @Test fun onlyMyLeaveIsReadAndColleaguesAreNotTraversed() {
        val root = Fixtures.load("flex-schedule")
        val leaves = FlexParser.leaves(root, today)
        assertEquals(listOf(WorkLeave.Timed(time("2027-01-12T14:00:00+09:00"), time("2027-01-12T18:00:00+09:00"))), leaves)
        val prefix = FlexScreen.ownPrefix(root)
        assertEquals("동료 일정", prefix.last().label)
        for (label in listOf("동료가", "동료나", "하루 종일", "오전 9:00 - 오후 8:00"))
            assertFalse(prefix.any { it.label == label })
        val encoded = Payloads.workDays(listOf(WorkDay(today, WorkKind.NONE, leaves = leaves!!))).toString()
        assertFalse(encoded.contains("동료"))
        assertFalse(encoded.contains("all_day"))
        assertFalse(encoded.contains("외근"))
    }

    @Test fun emptyOwnScheduleNeverUsesColleaguesAllDayLeave() {
        val root = Fixtures.load("flex-schedule-empty")
        assertEquals(emptyList<WorkLeave>(), FlexParser.leaves(root, today))
        assertFalse(FlexScreen.ownPrefix(root).any { it.label == "동료다" || it.label == "하루 종일" })
    }

    @Test fun allDayAndExactLeavePrefixAreSupportedAndOtherTypesIgnored() {
        val root = Fixtures.load("flex-schedule")
        assertEquals(listOf(WorkLeave.AllDay), FlexParser.leaves(
            Fixtures.text(root, "오후 2:00 - 오후 6:00", "하루 종일"), today))
        assertEquals(1, FlexParser.leaves(Fixtures.text(root, "휴가", "휴가 (반차)"), today)!!.size)
        for (value in listOf("외근", "개인 휴가", "연차휴가"))
            assertEquals(emptyList<WorkLeave>(), FlexParser.leaves(Fixtures.text(root, "휴가", value), today))
    }

    @Test fun missingBoundariesAndUnreadableOwnLeaveFailClosed() {
        val root = Fixtures.load("flex-schedule")
        assertNull(FlexParser.leaves(Fixtures.text(root, "내 일정", "일정 목록"), today))
        assertNull(FlexParser.leaves(Fixtures.text(root, "동료 일정", "팀 목록"), today))
        assertNull(FlexParser.leaves(Fixtures.text(root, "오후 2:00 - 오후 6:00", "시간 미정"), today))
        val missingValueId = Fixtures.map(root) { node ->
            if (node.viewId?.endsWith("/value") == true) ScreenNode(node.cls, node.text, node.desc, null,
                node.clickable, node.scrollable, node.checkable, node.editable, node.children, node.bounds) else node
        }
        assertNull(FlexParser.leaves(missingValueId, today))
        // Invalid text in the colleagues section cannot affect my result either.
        assertEquals(FlexParser.leaves(root, today), FlexParser.leaves(Fixtures.text(root, "하루 종일", "시간 미정"), today))
    }

    @Test fun leavesMustUseTheAdjacentTimeOfTheirOwnItemAndRespectTheLimit() {
        fun item(value: String, time: String) = ScreenNode(children = listOf(
            ScreenNode(viewId = "team.flex.app:id/value", text = value), ScreenNode(text = time)))
        fun schedule(items: List<ScreenNode>) = ScreenNode(children = listOf(ScreenNode(text = "내 일정")) + items + ScreenNode(text = "동료 일정"))
        assertNull(FlexParser.leaves(schedule(listOf(item("휴가", "미정"), item("외근", "하루 종일"))), today))
        val items = (1..6).map { item("휴가", "오후 $it:00 - 오후 $it:30") }
        assertEquals(5, FlexParser.leaves(schedule(items.take(5)), today)!!.size)
        assertNull(FlexParser.leaves(schedule(items), today))
    }

    @Test fun cycleDatesResolveAcrossNewYearAndOrdinaryMonthBoundaries() {
        assertEquals(period, FlexParser.period(Fixtures.load("flex-period"), today))
        assertEquals(period, FlexParser.period("12. 27 - 1. 26", LocalDate.of(2026, 12, 30)))
        assertEquals(LocalDate.of(2026, 12, 31), period.date(31))
        assertEquals(LocalDate.of(2027, 1, 1), period.date(1))
        assertEquals(LocalDate.of(2027, 1, 26), period.date(26))
        assertEquals(LocalDate.of(2026, 12, 27), period.date(27))
        val february = FlexParser.period("2. 27 - 3. 26", LocalDate.of(2028, 3, 1))!!
        assertEquals(LocalDate.of(2028, 2, 29), february.date(29))
        assertEquals(LocalDate.of(2028, 3, 1), february.date(1))
        assertNull(FlexParser.period("2. 30 - 3. 26", LocalDate.of(2027, 3, 1)))
        assertNull(FlexParser.period("12. 27 - 1. 26", LocalDate.of(2027, 2, 1)))
        assertNull(FlexParser.period("1. 1 - 3. 1", today))
        assertNull(FlexParser.period("주기", today))
    }

    @Test fun periodFixtureDistinguishesOfficeRemoteOngoingAndEmptyDays() {
        val rows = FlexParser.days(Fixtures.load("flex-period"), period, readAt)
        assertEquals(listOf(8, 9, 10, 11, 12), rows.map { it.workDate.dayOfMonth })
        assertEquals(listOf("office", "none", "none", "remote", "in_progress"), rows.map { it.kind })
        assertEquals(time("2027-01-08T09:05:00+09:00"), rows[0].startAt)
        assertEquals(time("2027-01-08T18:05:00+09:00"), rows[0].endAt)
        assertEquals(time("2027-01-11T09:00:00+09:00"), rows[3].startAt)
        assertEquals(time("2027-01-11T18:00:00+09:00"), rows[3].endAt)
        // Elapsed work time excludes lunch; the requested estimate is read time minus duration.
        assertEquals(time("2027-01-12T10:30:00+09:00"), rows[4].startAt)
        assertNull(rows[4].endAt)
        assertTrue(rows.all { it.leaves.isEmpty() })
        assertTrue(rows.all(WorkDay::valid))
        assertEquals(rows, FlexParser.days(Fixtures.load("flex-period"), period, readAt.withOffsetSameInstant(java.time.ZoneOffset.UTC)))
    }

    @Test fun noonMidnightAndOvernightRangesAreNotLunchOrTwelveHoursOff() {
        for ((label, start, end) in listOf(
            Triple("오후 12:00 - 오후 6:00", "2027-01-12T12:00:00+09:00", "2027-01-12T18:00:00+09:00"),
            Triple("오전 12:00 - 오전 9:00", "2027-01-12T00:00:00+09:00", "2027-01-12T09:00:00+09:00"),
            Triple("오후 10:00 - 오전 1:30", "2027-01-12T22:00:00+09:00", "2027-01-13T01:30:00+09:00"),
        )) assertEquals(time(start) to time(end), FlexParser.range(label, today))
        for (label in listOf("오후 13:00 - 오후 6:00", "오전 0:00 - 오후 6:00", "오전 9:60 - 오후 6:00", "오전 9:00 - 오전 9:00"))
            assertNull(FlexParser.range(label, today))
        val overnight = Fixtures.text(Fixtures.load("flex-period"), "오전 9:05 - 오후 6:05", "오후 10:00 - 오전 1:30")
        assertEquals(time("2027-01-09T01:30:00+09:00"), FlexParser.days(overnight, period, readAt).first().endAt)
    }

    @Test fun minuteOnlyElapsedTimeAndFutureRowsUseSeoulToday() {
        val root = Fixtures.text(Fixtures.load("flex-period"), "3시간 30분", "45분")
        val rows = FlexParser.days(root, period, readAt)
        assertEquals(time("2027-01-12T13:15:00+09:00"), rows.last().startAt)
        assertFalse(rows.any { it.workDate > today })
        assertTrue(FlexParser.days(root, period, time("2026-12-30T20:30+09:00")).isEmpty())
        assertFalse(FlexParser.days(root, period, time("2027-01-12T00:20+09:00")).any { it.workDate == today })
    }

    @Test fun partialOrUnrecognisedWorkIsNotOverwrittenAsNone() {
        val root = Fixtures.load("flex-period")
        for (replacement in listOf("시간 미정", "오전 99:00 - 오후 6:05")) {
            val changed = Fixtures.text(root, "오전 9:05 - 오후 6:05", replacement)
            assertFalse(FlexParser.days(changed, period, readAt).any { it.workDate.dayOfMonth == 8 })
        }
        assertFalse(FlexParser.days(Fixtures.text(root, "9시간 · 근무", "9시간 · 알 수 없음"), period, readAt)
            .any { it.workDate.dayOfMonth == 8 })
        for (elapsed in listOf("3시간 70분", "2000분", "알 수 없음"))
            assertFalse(FlexParser.days(Fixtures.text(root, "3시간 30분", elapsed), period, readAt).any { it.workDate == today })
    }

    private fun row(day: Int, vararg details: String): ScreenNode = ScreenNode(
        bounds = Bounds(0, 200, 1000, 500), children = listOf(
            ScreenNode(text = day.toString(), bounds = Bounds(0, 200, 50, 250)), ScreenNode(text = "화")) + details.map { ScreenNode(text = it) })
    private fun page(vararg rows: ScreenNode) = ScreenNode(bounds = Bounds(0, 0, 1000, 1200), children = listOf(
        ScreenNode(text = "12. 27 - 1. 26"), ScreenNode(text = "주기"),
        ScreenNode(scrollable = true, bounds = Bounds(0, 100, 1000, 1100), children = rows.toList())))

    private fun holiday(vararg fields: String): ScreenNode {
        val labels = listOf("12", "화") + fields
        return ScreenNode("View", desc = labels.joinToString(" "), children =
            labels.map { ScreenNode("TextView", it, bounds = Bounds(20, 220, 80, 260)) } +
                ScreenNode("Button", clickable = true))
    }

    @Test fun holidayNameLeavesOnlyTheWorkFieldsAndAnEmptyHolidayCompletesToday() {
        val buffer = FlexWorkBuffer(today, emptyList())
        assertTrue(buffer.append(page(holiday("·", "구름별 기념일")), readAt))
        assertEquals(WorkDay(today, WorkKind.NONE), buffer.result()?.single())
        fun parse(vararg fields: String) = FlexParser.days(holiday("·", "구름별 기념일", *fields), period, readAt).single()
        val hours = "오전 8:15 - 오후 5:15"
        val office = WorkDay(today, WorkKind.OFFICE, time("2027-01-12T08:15+09:00"), time("2027-01-12T17:15+09:00"))
        assertEquals(office, parse(hours, "9시간 · 근무"))
        assertEquals(office.copy(kind = WorkKind.REMOTE),
            parse("8시간", hours, "9시간 · 재택근무", "오후 12:15 - 1:15", "재택근무"))
        assertEquals(WorkDay(today, WorkKind.IN_PROGRESS, time("2027-01-12T12:35+09:00")), parse("1시간 25분"))
    }

    @Test fun missingOrWorkLikeHolidayNamesAndUnknownDetailsAreNotEmptyDays() {
        fun parse(vararg fields: String) = FlexParser.days(holiday(*fields), period, readAt)
        val hours = "오전 8:15 - 오후 5:15"
        assertTrue(parse("·").isEmpty())
        assertTrue(parse("-", "구름별 기념일").isEmpty())
        for (field in listOf(hours, "오전 8:15 -", "4시간 5분", "55분", "9시간 · 근무", "8시간 · 재택근무"))
            assertTrue(parse("·", field).isEmpty())
        assertEquals(WorkKind.OFFICE, parse("·", hours, "9시간 · 근무").single().kind)
        assertTrue(parse("·", "구름별 기념일", "미확인").isEmpty())
        assertTrue(parse("·", "구름별 기념일", hours, "9시간 · 근무", "미확인").isEmpty())
    }

    @Test fun scrollingDeduplicatesDaysKeepsCompleteRowsAndOnlyAttachesTodaysLeaves() {
        val leaves = listOf(WorkLeave.AllDay)
        val buffer = FlexWorkBuffer(today, leaves)
        assertTrue(buffer.append(page(row(8, "오전 9:05 - 오후 6:05", "9시간 · 근무"), row(9)), readAt))
        assertNull(buffer.result())
        assertTrue(buffer.append(page(row(8), row(9), row(10), row(11, "오전 9:00 - 오후 6:00", "9시간 · 재택근무"), row(12, "45분"), row(13)), readAt))
        val result = buffer.result()!!
        assertEquals(listOf(8, 9, 10, 11, 12), result.map { it.workDate.dayOfMonth })
        assertEquals(WorkKind.OFFICE, result.first().kind)
        assertEquals(leaves, result.last().leaves)
        assertTrue(result.dropLast(1).all { it.leaves.isEmpty() })
        assertTrue(buffer.append(page(row(12, "45분")), readAt))
        assertEquals(result, buffer.result())
        buffer.clear()
        assertNull(buffer.result())
    }

    @Test fun offscreenTodayDoesNotCompleteNavigationAndCycleChangesFailClosed() {
        val buffer = FlexWorkBuffer(today, emptyList())
        assertTrue(buffer.append(Fixtures.load("flex-period"), readAt))
        assertFalse(buffer.todayVisible)
        assertNull(buffer.result())
        assertFalse(buffer.append(Fixtures.text(page(row(12)), "12. 27 - 1. 26", "1. 1 - 1. 31"), readAt))
        assertFalse(buffer.append(page(row(12)), readAt.plusDays(1)))
    }
}
