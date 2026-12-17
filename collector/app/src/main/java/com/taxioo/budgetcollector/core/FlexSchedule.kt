package com.taxioo.budgetcollector.core

import java.time.Instant
import java.time.LocalTime

object FlexSchedule {
    private val start = LocalTime.of(20, 30)
    private val end = LocalTime.of(21, 15)

    /** At most one attempt per window. Missed windows never cause catch-up bursts. */
    fun attemptSlot(now: Instant, enabled: Boolean, lastAttemptAt: Instant?, lastOkAt: Instant?): Int? {
        if (!enabled) return null
        val local = now.atZone(SEOUL)
        val today = local.toLocalDate()
        if (lastOkAt?.atZone(SEOUL)?.toLocalDate() == today) return null
        val time = local.toLocalTime()
        if (time < start || time >= end) return null
        val slot = (time.toSecondOfDay() - start.toSecondOfDay()) / 900
        val last = lastAttemptAt?.atZone(SEOUL)
        if (last != null && last.toLocalDate() == today &&
            last.toLocalTime().toSecondOfDay() >= start.toSecondOfDay() + slot * 900) return null
        return slot
    }

    /** The existing alarm also wakes at these boundaries instead of drifting past them. */
    fun nextAlarm(now: Instant): Instant {
        val day = now.atZone(SEOUL).toLocalDate()
        return listOf(start, start.plusMinutes(15), start.plusMinutes(30))
            .map { day.atTime(it).atZone(SEOUL).toInstant() }.firstOrNull { it > now }
            ?: day.plusDays(1).atTime(start).atZone(SEOUL).toInstant()
    }
}
