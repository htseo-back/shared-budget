package com.taxioo.sharedbudget.core

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class StartDateTest : StoreFixture() {
    private val start = "2026-12-01"
    private val events = mutableListOf<String>()
    private var sendResponse = LedgerResponse(200, "added")
    private val transport = object : LedgerTransport {
        override fun send(connection: LedgerConnection, payment: LedgerPayment): LedgerResponse {
            events.add("send:${payment.externalId}")
            return sendResponse
        }
        override fun withdraw(connection: LedgerConnection, externalId: String): LedgerResponse {
            events.add("withdraw:$externalId")
            return LedgerResponse(200, "removed")
        }
    }

    private fun queued(key: String = "outbox"): List<Long> {
        val ids = state().getJSONArray(key)
        return (0 until ids.length()).map { ids.getLong(it) }
    }

    @Test fun firstDayDefaultIsAppliedOnlyOnceAndListenersCanBeRemoved() {
        var commits = 0
        val listener: () -> Unit = { commits++ }
        store.addListener(listener)
        store.ensureStartDate(date)
        store.ensureStartDate(date.plusMonths(1))
        store.setStartDate(start, date)
        assertEquals(1, commits)
        store.removeListener(listener)
        store.saveCard(card())
        assertEquals(1, commits)
        store = Store(file)
        assertEquals(start, status().getString("start_date"))
    }

    @Test fun earlierPaymentsAreNeitherClassifiedNorSentUntilStartMovesBack() {
        store.setConnection(code())
        store.saveCard(card())
        store.setStartDate(start, date)
        val grocery = ingest("11/30 23:59")
        ingest("11/30 20:00", "네이버페이")
        ingest("11/30 19:00", "식당")
        val midnight = ingest("12/01 00:00")
        assertTrue(runCatching { store.updatePayment(grocery, "shared") }.exceptionOrNull() is MissingItem)
        assertEquals(listOf(midnight), queued())
        store.settleEvening(date.atTime(21, 0))
        assertEquals(0, store.reviewCount())
        assertEquals(0, status().getInt("held_count"))
        assertEquals(midnight, items().single().getLong("id"))
        store.send(transport)
        assertEquals(1, events.size)
        store.setStartDate("2026-11-30", date)
        assertEquals(1, store.reviewCount())
        assertEquals(1, status().getInt("held_count"))
        assertEquals(listOf(grocery), queued())
    }

    @Test fun cancellationsOfPreStartApprovalsArePersonalEvenAfterUserOverride() {
        store.setStartDate("2026-11-30", date)
        store.saveCard(card())
        ingest("11/30 20:00")
        val chosen = ingest("11/30 21:00", "식당")
        store.updatePayment(chosen, "shared")
        store.setStartDate(start, date)
        val oldCancel = ingest("12/01 09:00", cancel = true)
        val chosenCancel = ingest("12/01 09:01", "식당", cancel = true)
        val current = ingest("12/01 10:00")
        val currentCancel = ingest("12/01 10:01", cancel = true)
        assertEquals("personal", item(oldCancel).getString("share"))
        assertEquals("personal", item(chosenCancel).getString("share"))
        assertEquals("shared", item(currentCancel).getString("share"))
        assertEquals(listOf(current, currentCancel), queued())
        store.setStartDate("2026-11-30", date)
        assertEquals("user", item(chosen).getString("by"))
        assertEquals("shared", item(chosenCancel).getString("share"))
    }

    @Test fun movingStartForwardWithdrawsAndMovingBackResends() {
        store.saveCard(card())
        store.setConnection(code())
        val id = ingest("12/01 14:00")
        store.send(transport)
        store.setStartDate("2026-12-02", date)
        assertEquals(listOf(id), queued("withdrawals"))
        assertTrue(queued().isEmpty())
        store.send(transport)
        assertEquals(0, status().getInt("sent_count"))
        store.setStartDate(start, date)
        store.send(transport)
        val key = events.first().substringAfter(':')
        assertEquals(listOf("send:$key", "withdraw:$key", "send:$key"), events)
        assertEquals(0, status().getInt("pending"))
    }

    @Test fun pendingWithdrawalOfUncertainPaymentPrecedesResendAcrossRestart() {
        store.saveCard(card())
        store.setConnection(code())
        val id = ingest("12/01 14:00")
        sendResponse = LedgerResponse(503)
        store.send(transport)
        assertEquals(listOf(id), queued("uncertain"))
        store.setStartDate("2026-12-02", date)
        store.setStartDate(start, date)
        store = Store(file)
        sendResponse = LedgerResponse(200, "added")
        store.send(transport)
        val key = events.first().substringAfter(':')
        assertEquals(listOf("send:$key", "withdraw:$key", "send:$key"), events)
        assertTrue(queued("uncertain").isEmpty())
    }

    @Test fun acceptsOnlyStrictDatesWithinInclusiveBoundsAndKeepsPreviousDateOnError() {
        val reference = LocalDate.of(2026, 1, 1)
        val last = reference.plusDays(366).toString()
        store.setStartDate(last, reference)
        assertEquals(last, status().getString("start_date"))
        store.setStartDate("2020-01-01", reference)
        for (value in listOf(null, "", " ", " 2026-01-01", "2026-01-01 ", "2026-13-01", "2026-2-1",
            "2026-02-29", "2019-12-31", reference.plusDays(367).toString())) {
            assertTrue(runCatching { store.setStartDate(value, reference) }.exceptionOrNull() is InputError)
            assertEquals("2020-01-01", status().getString("start_date"))
        }
    }
}
