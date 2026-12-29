package com.taxioo.budgetcollector.core

import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/** Skip hidden subtrees and stop at the first visible colleagues heading. */
object FlexScreen {
    const val MINE = "내 일정"
    const val COLLEAGUES = "동료 일정"
    fun isHeading(node: ScreenNode, title: String) =
        node.visible && Regex("${compact(title)}\\d*").matches(compact(node.label))

    fun ownPrefix(root: ScreenNode): List<ScreenNode> {
        val result = mutableListOf<ScreenNode>()
        fun visit(node: ScreenNode): Boolean {
            if (!node.visible) return false
            result += node
            if (isHeading(node, COLLEAGUES)) return true
            for (child in node.children) if (visit(child)) return true
            return false
        }
        visit(root)
        return result
    }

    fun labels(root: ScreenNode) = ownPrefix(root).filter { node -> node.clickable || node.children.none { it.visible } }
        .flatMap { listOfNotNull(it.text, it.desc) }.map { it.trim() }.filter { it.isNotEmpty() }

    fun expected(root: ScreenNode?, title: String): Boolean {
        if (root == null || title.isEmpty()) return false
        return when (title) {
            "일정" -> FlexNavigation.scheduleTab(root) != null
            MINE -> ownPrefix(root).any { isHeading(it, MINE) }
            else -> labels(root).any { it == title }
        }
    }

    fun classify(root: ScreenNode?, expectedTitle: String): String {
        val labels = root?.let(::labels).orEmpty()
        if (expected(root, expectedTitle)) return StoreState.OK
        if (labels.any { s -> listOf("보안문자", "자동입력", "비정상", "인증").any { it in s } }) return StoreState.BLOCKED
        if (labels.any { "로그인" in it }) return StoreState.LOGIN
        return StoreState.LAYOUT
    }
}

data class FlexPeriod(val start: LocalDate, val end: LocalDate) {
    fun date(day: Int): LocalDate? = generateSequence(start) { it.plusDays(1) }.takeWhile { it <= end }
        .filter { it.dayOfMonth == day }.toList().singleOrNull()
}

object FlexParser {
    private val periodPattern = Regex("^(\\d{1,2})\\.\\s*(\\d{1,2})\\s*-\\s*(\\d{1,2})\\.\\s*(\\d{1,2})$")
    private val rangePattern = Regex("^(오전|오후)\\s*(\\d{1,2}):(\\d{2})\\s*-\\s*(?:(오전|오후)\\s*)?(\\d{1,2}):(\\d{2})$")
    private val elapsedPattern = Regex("^(?:(\\d{1,2})시간)?\\s*(?:(\\d{1,3})분)?$")
    private val workPattern = Regex("^.+·\\s*(근무|재택근무)$")
    private val workMarker = Regex("""오전|오후|:|시간|\d\s*분|근무""")
    private val weekdays = setOf("월", "화", "수", "목", "금", "토", "일")

    /** null means an incomplete/unrecognised own section, not an empty day. */
    fun leaves(root: ScreenNode, today: LocalDate): List<WorkLeave>? {
        val prefix = FlexScreen.ownPrefix(root)
        val first = prefix.indexOfFirst { FlexScreen.isHeading(it, FlexScreen.MINE) }
        val last = prefix.indexOfFirst { FlexScreen.isHeading(it, FlexScreen.COLLEAGUES) }
        if (first < 0 || last <= first) return null
        val own = prefix.subList(first + 1, last)
        val values = own.filter { it.viewId?.substringAfterLast('/') == "value" }
        // Match adjacent fields in the same item, just as in a snapshot pruned at capture.
        fun nextField(node: ScreenNode): ScreenNode? {
            val parent = prefix.firstOrNull { node in it.children } ?: return null
            val siblings = parent.children.filter { it.visible }
            return siblings.getOrNull(siblings.indexOf(node) + 1)?.takeIf { it in own }
        }
        val heading = prefix[first]
        val count = compact(heading.label).removePrefix("내일정").toIntOrNull()
            ?: nextField(heading)?.label?.toIntOrNull()
        if (count != null && values.size != count) return null
        val result = mutableListOf<WorkLeave>()
        for (value in values) {
            if (!value.label.trim().startsWith("휴가")) continue
            val time = nextField(value)?.label?.trim() ?: return null
            val leave = if (compact(time) == "하루종일") WorkLeave.AllDay else {
                val range = range(time, today) ?: return null
                WorkLeave.Timed(range.first, range.second)
            }
            if (leave !in result) result += leave
            if (result.size > 5) return null
        }
        return result
    }

    fun period(root: ScreenNode, today: LocalDate): FlexPeriod? {
        val labels = FlexScreen.labels(root).filter { periodPattern.matches(it) }.distinct()
        if (labels.size != 1) return null
        return period(labels.single(), today)
    }

    fun period(label: String, today: LocalDate): FlexPeriod? {
        val match = periodPattern.matchEntire(label.trim()) ?: return null
        val (sm, sd, em, ed) = match.destructured
        val startMonth = sm.toInt(); val startDay = sd.toInt()
        val endMonth = em.toInt(); val endDay = ed.toInt()
        val spansYear = endMonth < startMonth || (endMonth == startMonth && endDay < startDay)
        val candidates = (today.year - 1..today.year + 1).mapNotNull { year ->
            try {
                val start = LocalDate.of(year, startMonth, startDay)
                val end = LocalDate.of(year + if (spansYear) 1 else 0, endMonth, endDay)
                if (today < start || today > end || ChronoUnit.DAYS.between(start, end) !in 0L..39L) null
                else FlexPeriod(start, end)
            } catch (_: java.time.DateTimeException) { null }
        }
        return candidates.singleOrNull()
    }

    internal fun dateNumber(row: ScreenNode): Int? {
        val day = row.children.getOrNull(0)?.label?.trim()?.takeIf { it.matches(Regex("[0-9]{1,2}")) }?.toIntOrNull()
        val weekday = row.children.getOrNull(1)?.label?.trim()
        return day?.takeIf { it in 1..31 && weekday in weekdays }
    }

    fun rows(root: ScreenNode) = FlexScreen.ownPrefix(root).filter { dateNumber(it) != null }

    /** Unknown/partial rows are omitted rather than overwriting a day with guessed times. */
    fun days(root: ScreenNode, period: FlexPeriod, readAt: OffsetDateTime): List<WorkDay> {
        val now = readAt.atZoneSameInstant(SEOUL).toOffsetDateTime()
        val today = now.toLocalDate()
        return rows(root).mapNotNull { row ->
            val date = period.date(dateNumber(row)!!) ?: return@mapNotNull null
            if (date > today) return@mapNotNull null
            val labels = row.parserTexts()
            val holiday = labels.size >= 4 && labels[2] == "·" && labels[3].any(Char::isLetter) &&
                !workMarker.containsMatchIn(labels[3])
            val texts = if (holiday) labels.take(2) + labels.drop(4) else labels
            val summaries = texts.withIndex().filter { workPattern.matches(it.value) }
            if (summaries.isNotEmpty()) {
                if (summaries.size != 1) return@mapNotNull null
                val summary = summaries.single()
                if (holiday && texts.drop(2).any { it != summary.value && it != "재택근무" && it != "근무" &&
                    elapsed(it) == null && range(it, date) == null }) return@mapNotNull null
                val range = texts.getOrNull(summary.index - 1)?.let { range(it, date) } ?: return@mapNotNull null
                val kind = if (workPattern.matchEntire(summary.value)!!.groupValues[1] == "재택근무") WorkKind.REMOTE else WorkKind.OFFICE
                WorkDay(date, kind, range.first, range.second)
            } else if (texts.size == 2) {
                WorkDay(date, WorkKind.NONE)
            } else if (date == today && texts.size == 3) {
                val elapsed = elapsed(texts.last()) ?: return@mapNotNull null
                val start = now.truncatedTo(ChronoUnit.MINUTES).minus(elapsed)
                if (start.toLocalDate() != date) return@mapNotNull null
                WorkDay(date, WorkKind.IN_PROGRESS, start)
            } else null
        }
    }

    internal fun range(label: String, date: LocalDate): Pair<OffsetDateTime, OffsetDateTime>? {
        val match = rangePattern.matchEntire(label.trim()) ?: return null
        fun time(marker: String, hour: String, minute: String): LocalTime? {
            val h = hour.toInt(); val m = minute.toInt()
            if (h !in 1..12 || m !in 0..59) return null
            return LocalTime.of(h % 12 + if (marker == "오후") 12 else 0, m)
        }
        val values = match.groupValues
        val startTime = time(values[1], values[2], values[3]) ?: return null
        val endTime = time(values[4].ifEmpty { values[1] }, values[5], values[6]) ?: return null
        val start = date.atTime(startTime).atZone(SEOUL).toOffsetDateTime()
        var end = date.atTime(endTime).atZone(SEOUL).toOffsetDateTime()
        if (end.isBefore(start)) end = end.plusDays(1)
        if (!end.isAfter(start)) return null
        return start to end
    }

    private fun elapsed(label: String): Duration? {
        val match = elapsedPattern.matchEntire(label.trim()) ?: return null
        val hours = match.groupValues[1].toLongOrNull()
        val minutes = match.groupValues[2].toLongOrNull()
        if (hours == null && minutes == null || (hours != null && minutes != null && minutes > 59)) return null
        val total = (hours ?: 0) * 60 + (minutes ?: 0)
        return if (total in 0L..1439L) Duration.ofMinutes(total) else null
    }
}

/** Keeps only typed work data between scrolls, never a screen tree or its text. */
class FlexWorkBuffer(private val today: LocalDate, private val leaves: List<WorkLeave>) {
    private var period: FlexPeriod? = null
    private val days = sortedMapOf<LocalDate, WorkDay>()
    var todayVisible = false; private set

    fun append(root: ScreenNode, readAt: OffsetDateTime): Boolean {
        if (readAt.atZoneSameInstant(SEOUL).toLocalDate() != today) return false
        val current = FlexParser.period(root, today) ?: return false
        if (period != null && current != period) return false
        period = current
        val parsed = FlexParser.days(root, current, readAt)
        for (day in parsed) {
            val old = days[day.workDate]
            if (old != null && old.kind != WorkKind.NONE && day.kind == WorkKind.NONE) continue
            days[day.workDate] = day.copy(leaves = if (day.workDate == today) leaves else emptyList())
        }
        todayVisible = parsed.any { it.workDate == today } && FlexParser.rows(root).any { row ->
            current.date(FlexParser.dateNumber(row)!!) == today && visibleDate(root, row)
        }
        return days.size <= 40
    }

    private fun visibleDate(root: ScreenNode, row: ScreenNode): Boolean {
        val date = row.children.first().bounds ?: return false
        val viewport = root.bounds ?: return false
        if (!date.valid || !viewport.contains(date.x, date.y)) return false
        // An accessibility tree can include dates beyond the scroll viewport.
        fun ancestors(node: ScreenNode): List<ScreenNode>? {
            if (node === row) return listOf(node)
            for (child in node.children) ancestors(child)?.let { return listOf(node) + it }
            return null
        }
        return ancestors(root).orEmpty().filter { it.scrollable }.all { it.bounds?.contains(date.x, date.y) == true }
    }

    fun result(): List<WorkDay>? = days.values.toList().takeIf { todayVisible && it.any { day -> day.workDate == today } && it.all(WorkDay::valid) }
    fun clear() { days.clear(); period = null; todayVisible = false }
}
