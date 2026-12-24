package com.taxioo.budgetcollector.core

import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FlexPayloadTest {
    private val today = LocalDate.of(2027, 1, 12)
    private fun time(value: String) = OffsetDateTime.parse(value)

    @Test fun rpcRowsHaveOnlyContractFieldsWithExplicitSeoulOffsetsAndNulls() {
        val days = listOf(
            WorkDay(today.minusDays(4), WorkKind.OFFICE, time("2027-01-08T00:05:00Z"), time("2027-01-08T09:05:00Z")),
            WorkDay(today.minusDays(1), WorkKind.REMOTE, time("2027-01-11T09:00+09:00"), time("2027-01-11T18:00+09:00")),
            WorkDay(today, WorkKind.IN_PROGRESS, time("2027-01-12T10:30+09:00"), leaves = listOf(
                WorkLeave.Timed(time("2027-01-12T14:00+09:00"), time("2027-01-12T18:00+09:00")))),
        )
        val payload = Payloads.workDays(days)
        for (index in days.indices) {
            val row = payload.getJSONObject(index)
            assertEquals(setOf("work_date", "kind", "start_at", "end_at", "leaves"), row.keys().asSequence().toSet())
            assertEquals(days[index].workDate.toString(), row.getString("work_date"))
            for (field in listOf("start_at", "end_at")) if (!row.isNull(field)) {
                assertTrue(row.getString(field).endsWith("+09:00"))
                OffsetDateTime.parse(row.getString(field))
            }
        }
        assertEquals("2027-01-08T09:05:00+09:00", payload.getJSONObject(0).getString("start_at"))
        assertEquals("2027-01-08T18:05:00+09:00", payload.getJSONObject(0).getString("end_at"))
        assertTrue(payload.getJSONObject(2).isNull("end_at"))
        assertEquals(0, payload.getJSONObject(0).getJSONArray("leaves").length())
        val leave = payload.getJSONObject(2).getJSONArray("leaves").getJSONObject(0)
        assertEquals(setOf("start", "end"), leave.keys().asSequence().toSet())
        assertEquals("2027-01-12T14:00:00+09:00", leave.getString("start"))
        assertEquals("2027-01-12T18:00:00+09:00", leave.getString("end"))
        val none = Payloads.workDays(listOf(WorkDay(today, WorkKind.NONE, leaves = listOf(WorkLeave.AllDay)))).getJSONObject(0)
        assertTrue(none.isNull("start_at") && none.isNull("end_at"))
        assertEquals(setOf("all_day"), none.getJSONArray("leaves").getJSONObject(0).keys().asSequence().toSet())
        assertTrue(none.getJSONArray("leaves").getJSONObject(0).getBoolean("all_day"))
    }

    @Test fun fortyDaysLimitDuplicateDatesAndInvalidContractTimesAreRejected() {
        val days = (0L..39L).map { WorkDay(today.minusDays(it), WorkKind.NONE) }
        assertEquals(40, Payloads.workDays(days).length())
        fun invalid(rows: List<WorkDay>) {
            try { Payloads.workDays(rows); fail("invalid work days") }
            catch (e: IllegalArgumentException) { assertEquals("근무 기록을 확인하지 못했어요", e.message) }
        }
        invalid(days + WorkDay(today.minusDays(40), WorkKind.NONE))
        invalid(listOf(days.first(), days.first()))
        val start = time("2027-01-12T09:00+09:00")
        val valid = WorkDay(today, WorkKind.OFFICE, start, start.plusHours(9))
        for (day in listOf(valid.copy(kind = "unknown"), valid.copy(startAt = null), valid.copy(endAt = null),
            valid.copy(endAt = start), valid.copy(startAt = start.minusDays(1)), valid.copy(kind = WorkKind.NONE),
            valid.copy(kind = WorkKind.IN_PROGRESS), valid.copy(endAt = time("2027-01-13T06:00+09:00")),
            valid.copy(leaves = List(6) { WorkLeave.AllDay }),
            valid.copy(leaves = listOf(WorkLeave.Timed(start, start.minusMinutes(1)))))) invalid(listOf(day))
        assertTrue(valid.copy(endAt = time("2027-01-13T05:59+09:00")).valid())
    }

    @Test fun flexStatusIncludesEveryStateAndLastSuccessWithoutAffectingOtherStores() {
        for (state in StoreState.values) {
            val status = StoreStatus(state != StoreState.DISABLED, state, lastOkAt = Instant.parse("2027-01-12T11:31:00Z"))
            val stores = mapOf(CollectorSources.FLEX to status)
            val payload = Payloads.status("0.1.0", 0, 0, stores, screenLocked = false).getJSONObject("stores")
            assertEquals(10, payload.length())
            val flex = payload.getJSONObject("flex")
            assertEquals(setOf("enabled", "state", "last_ok_at", "note"), flex.keys().asSequence().toSet())
            assertEquals(state, flex.getString("state"))
            assertEquals(status.enabled, flex.getBoolean("enabled"))
            assertEquals("2027-01-12T20:31:00+09:00", flex.getString("last_ok_at"))
            assertEquals(StoreState.DISABLED, payload.getJSONObject("lottemart").getString("state"))
        }
    }

    @Test fun statusSizeLimitAlsoIncludesFlexAndDiagnosticObjectsAreRedacted() {
        val statuses = CollectorSources.all.associate { it.id to StoreStatus(true, StoreState.LOGIN, note = "확인 필요😀".repeat(500)) }
        val payload = Payloads.status("0.1.0", 1, 0, statuses, screenLocked = false)
        assertTrue(payload.toString().toByteArray(Charsets.UTF_8).size <= 3500)
        assertTrue(Payloads.jsonbBytes(payload.toString()) <= 4096)
        assertEquals(10, JSONObject(payload.toString()).getJSONObject("stores").length())
        val day = WorkDay(today, WorkKind.NONE)
        assertEquals("WorkDay(redacted)", day.toString())
        val leave = WorkLeave.Timed(time("2027-01-12T14:00+09:00"), time("2027-01-12T18:00+09:00"))
        assertEquals("WorkLeave(redacted)", leave.toString())
    }
}
