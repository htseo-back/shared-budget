package com.taxioo.budgetcollector.core

import java.time.Instant
import java.time.OffsetDateTime
import org.junit.Assert.*
import org.junit.Test

class FlexScheduleTest {
    private fun instant(time: String, day: String = "2027-01-12") = OffsetDateTime.parse("${day}T$time+09:00").toInstant()
    private fun slot(time: String, last: Instant? = null, ok: Instant? = null, enabled: Boolean = true) =
        FlexSchedule.attemptSlot(instant(time), enabled, last, ok)

    @Test fun dailyWindowsIncludeLateFirstWakesAndStopAt2115() {
        assertNull(slot("20:29:59"))
        assertEquals(0, slot("20:30:00"))
        assertEquals(0, slot("20:44:59"))
        assertEquals(1, slot("20:45:00"))
        assertEquals(1, slot("20:59:59"))
        assertEquals(2, slot("21:00:00"))
        assertEquals(2, slot("21:14:59"))
        assertNull(slot("21:15:00"))
        assertNull(slot("22:00:00"))
        assertNull(slot("20:30:00", enabled = false))
    }

    @Test fun failuresRetryInTheNextSlotOnlyAndNeverReplayMissedSlots() {
        assertNull(slot("20:44:00", last = instant("20:31:00")))
        assertEquals(1, slot("20:45:00", last = instant("20:31:00")))
        assertNull(slot("20:59:00", last = instant("20:46:00")))
        assertEquals(2, slot("21:02:00", last = instant("20:46:00")))
        assertNull(slot("21:14:59", last = instant("21:02:00")))
        assertEquals(2, slot("21:14:59", last = instant("20:31:00")))
    }

    @Test fun successSuppressesTodaysRetriesAndNextSeoulDateResets() {
        for (time in listOf("20:30:00", "20:45:00", "21:00:00", "21:14:59"))
            assertNull(slot(time, ok = instant("20:30:00")))
        assertEquals(0, FlexSchedule.attemptSlot(instant("20:30:00", "2027-01-13"), true,
            instant("21:00:00"), instant("20:31:00")))
        // UTC yesterday at 15:01 is already today's successful sync in Seoul.
        assertNull(slot("20:30:00", ok = Instant.parse("2027-01-11T15:01:00Z")))
        assertEquals(0, slot("20:30:00", ok = Instant.parse("2027-01-11T14:59:00Z")))
    }

    @Test fun alarmAlignsTheExistingLoopWithDailyBoundariesAndReschedulesTomorrow() {
        assertEquals(instant("20:30:00"), FlexSchedule.nextAlarm(instant("20:29:00")))
        assertEquals(instant("20:45:00"), FlexSchedule.nextAlarm(instant("20:30:00")))
        assertEquals(instant("21:00:00"), FlexSchedule.nextAlarm(instant("20:59:00")))
        assertEquals(instant("20:30:00", "2027-01-13"), FlexSchedule.nextAlarm(instant("21:00:00")))
    }
}
