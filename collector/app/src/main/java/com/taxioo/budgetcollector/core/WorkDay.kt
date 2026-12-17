package com.taxioo.budgetcollector.core

import java.time.LocalDate
import java.time.OffsetDateTime

/** flex is a collection source, never a merchant or a receipt source. */
object CollectorSources {
    const val FLEX = "flex"
    const val FLEX_PACKAGE = "team.flex.app"
    val flex = Shop(FLEX, "flex 근무 기록", FLEX_PACKAGE, true)
    val all = StoreMatcher.stores + flex
    fun source(id: String) = all.first { it.id == id }
}

object WorkKind {
    const val OFFICE = "office"
    const val REMOTE = "remote"
    const val IN_PROGRESS = "in_progress"
    const val NONE = "none"
}

sealed class WorkLeave {
    data object AllDay : WorkLeave()
    data class Timed(val start: OffsetDateTime, val end: OffsetDateTime) : WorkLeave() {
        override fun toString() = "WorkLeave(redacted)"
    }
}

/** Only the work_days allowlist; no screen labels, names, or company identifiers. */
data class WorkDay(
    val workDate: LocalDate,
    val kind: String,
    val startAt: OffsetDateTime? = null,
    val endAt: OffsetDateTime? = null,
    val leaves: List<WorkLeave> = emptyList(),
) {
    fun valid(): Boolean {
        when (kind) {
            WorkKind.OFFICE, WorkKind.REMOTE -> if (startAt == null || endAt == null || !endAt.isAfter(startAt)) return false
            WorkKind.IN_PROGRESS -> if (startAt == null || endAt != null) return false
            WorkKind.NONE -> if (startAt != null || endAt != null) return false
            else -> return false
        }
        if (startAt != null && startAt.atZoneSameInstant(SEOUL).toLocalDate() != workDate) return false
        if (endAt != null) {
            val end = endAt.atZoneSameInstant(SEOUL)
            if (end.toLocalDate() != workDate &&
                !(end.toLocalDate() == workDate.plusDays(1) && end.hour < 6)) return false
        }
        return leaves.size <= 5 && leaves.all { it !is WorkLeave.Timed || it.end.isAfter(it.start) }
    }
    override fun toString() = "WorkDay(redacted)"
}
