package com.taxioo.sharedbudget.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class ImportTest : StoreFixture() {
    private val now = date.atTime(20, 59)
    private fun load(data: JSONObject) {
        store.ensureStartDate(date)
        store.loadImport(data.toString())
    }
    private fun preview() = store.importPreview(now).getJSONArray("cards").objects()
    private fun confirm(mode: String = "rules") = store.confirmImport(choices(mode = mode), { _, _ -> fail("연결되지 않았어요.") }, now)

    @Test fun onlySelectedEligibleRowsAndCardMetadataAreSaved() {
        val data = backup(
            backupRow(1, "2026-11-30 23:59", "시작 전"),
            backupRow(2, "2026-12-01 00:00", "테스트마트"),
            backupRow(3, "2026-12-02 10:00", "테스트마트", cancel = true),
            backupRow(4, "2026-12-03 12:00", "통장줄").put("kind", "bank"),
            backupRow(5, "2026-12-03 13:00", "중복줄").put("duplicate_of", 2),
            backupRow(6, "2026-12-03 14:00", "제외줄").put("category", "ignore"),
            backupRow(7, "2026-12-03 15:00", "다른카드", 2),
            backupRow(8, "2026-12-03 16:00", "수입줄").put("direction", "in"),
            backupRow(9, "2026-12-03 17:00", "미지정", 0),
            backupRow(10, "2026-12-03 18:00", "원문매칭", null),
            backupRow(11, "2026-12-03 19:00", "유효하지않은카드", 99),
            backupRow(12, "2026-12-03 20:00", "구분불가", null).put("raw", "신한카드 승인"),
            backupRow(13, "2026-12-03 21:00", "금액없음").put("amount", 0),
        )
        load(data)
        assertEquals(listOf(3, 1), preview().map { it.getInt("count") })
        assertEquals(0, state().getJSONArray("cards").length())
        assertFalse(store.importPreview(now).toString().contains("원문표시"))
        assertEquals(3, confirm().getInt("added"))
        assertFalse(store.importPreview(now).getBoolean("ready"))
        store = Store(file)
        val included = items()
        assertEquals(listOf("원문매칭", "테스트마트", "테스트마트"), included.map { it.getString("merchant") })
        assertEquals("cancel_follow", included[1].getString("rule"))
        assertEquals(included[2].getString("share"), included[1].getString("share"))
        val saved = file.readText()
        for (v in listOf("987654321", "다른카드", "통장줄", "시작 전", "중복줄", "원문표시", "옮기지 않는 메모",
            "제외 카드", "받지 않는 연결", "홍*동", "사용하지 않는 이름", "구분불가", "제외줄")) {
            assertFalse(saved.contains(v))
        }
        assertFalse(status().getBoolean("connected"))
        val selected = store.cards().getJSONArray("items").objects().single()
        assertEquals("테스트 카드", selected.getString("name"))
        assertEquals("신한", selected.getString("keywords"))
        assertEquals("1234", selected.getString("last4"))
        assertEquals("2026-12-01", status().getString("start_date"))
        assertTrue(status().isNull("last_captured_at"))
        load(data)
        val again = confirm()
        assertEquals(0, again.getInt("added"))
        assertEquals(3, again.getInt("skipped"))
        assertEquals(3, items().size)
    }

    @Test fun duplicatesWithNotificationOrSameImportReferenceAreSkippedAtPreviewAndConfirmation() {
        store.saveCard(card(name = "먼저 등록한 카드"))
        ingest("12/14 12:00", "테스트 가게")
        val data = backup(
            backupRow(1, "2026-12-14 12:03", "테스트가게"),
            backupRow(2, "2026-12-14 12:04", "테스트가게"),
            backupRow(3, "2026-12-14 12:03", "테스트가게", cancel = true),
            backupRow(4, "2026-12-14 12:03", "다른가게"),
        )
        load(data)
        val candidate = preview().single()
        assertEquals("rules", candidate.getString("registered_mode"))
        assertEquals(3, candidate.getInt("count"))
        assertEquals(3, candidate.getJSONObject("by_mode").getJSONObject("rules").getInt("held"))
        val result = confirm()
        assertEquals(3, result.getInt("added"))
        assertEquals(1, result.getInt("skipped"))
        assertEquals(4, items().size)
        assertTrue(items().all { it.getString("card_name") == "먼저 등록한 카드" })
        load(backup(backupRow(2, "2026-12-14 16:00", "바뀐이름")))
        assertEquals(0, preview().single().getInt("count"))
        assertEquals(1, confirm().getInt("skipped"))
        assertEquals("duplicate", store.ingest(notice("12/14 12:06", "다른가게"), "sms", now).status)
        assertEquals(4, items().size)
    }

    @Test fun nearbyRowsWithinTheFileSurviveAndExactReferencesAreReservedOnLaterImports() {
        val initial = backup(backupRow(1, "2026-12-14 12:00"), backupRow(2, "2026-12-14 12:01"))
        load(initial)
        assertEquals(2, preview().single().getInt("count"))
        assertEquals(2, confirm().getInt("added"))
        val extended = backup(backupRow(3, "2026-12-14 11:59"),
            backupRow(2, "2026-12-14 12:01"), backupRow(1, "2026-12-14 12:00"))
        store = Store(file)
        load(extended)
        assertEquals(1, preview().single().getInt("count"))
        assertEquals(1, confirm().getInt("added"))
        load(extended)
        assertEquals(0, preview().single().getInt("count"))
        assertEquals(3, confirm().getInt("skipped"))
        assertEquals(3, items().size)
    }

    @Test fun eachExistingPaymentCanSkipOnlyOneBackupRowEvenAtIdenticalTimes() {
        store.saveCard(card())
        ingest("12/14 12:00", "테스트 가게")
        val data = backup(backupRow(1, "2026-12-14 12:02"), backupRow(2, "2026-12-14 12:01"),
            backupRow(3, "2026-12-14 12:02"))
        load(data)
        val projected = preview().single()
        assertEquals(2, projected.getInt("count"))
        assertEquals(2, projected.getJSONObject("by_mode").getJSONObject("rules").getInt("held"))
        val result = confirm()
        assertEquals(2, result.getInt("added"))
        assertEquals(1, result.getInt("skipped"))
        load(data)
        assertEquals(0, confirm().getInt("added"))
        load(backup(backupRow(4, "2026-12-14 12:05"), backupRow(5, "2026-12-14 12:05")))
        assertEquals(0, preview().single().getInt("count"))
        assertEquals(2, confirm().getInt("skipped"))
    }

    @Test fun exactReferenceRemainsReservedEvenIfTheBackupMovedItToAnotherCard() {
        load(backup(backupRow(1, "2026-12-14 12:00")))
        confirm()
        load(backup(backupRow(2, "2026-12-14 12:01"), backupRow(1, "2026-12-14 12:00", cardId = 2)))
        assertEquals(listOf(1, 0), preview().map { it.getInt("count") })
        val selection = choices()
        selection.getJSONArray("cards").put(obj("key" to "2", "mode" to "rules"))
        val result = store.confirmImport(selection, { _, _ -> fail("연결되지 않았어요.") }, now)
        assertEquals(1, result.getInt("added"))
        assertEquals(1, result.getInt("skipped"))
        assertEquals(2, items().size)
    }

    @Test fun malformedCardsAndPaymentsAreSkippedIndividuallyAndOnlyFourDigitGroupsSurvive() {
        val time = "2026-12-14 12:00"
        val data = backup(backupRow(1, "wrong-date"), backupRow(2, time, cardId = 2),
            backupRow(3, time).put("id", "wrong"), backupRow(4, time).put("amount", "wrong"),
            backupRow(5, time, cardId = null), backupRow(6, time).put("cancel", "unknown"))
        data.getJSONArray("cards").apply {
            getJSONObject(0).put("last4", "123, 1234 / 5678; 12345,1234")
            getJSONObject(1).remove("name")
            put("wrong")
            put(card().put("id", -1))
        }
        data.getJSONArray("transactions").put(false)
        load(data)
        assertEquals("1234, 5678", preview().single().getString("last4"))
        assertEquals(1, confirm().getInt("added"))
        assertEquals(1, items().size)
        load(backup(backupRow(1, "wrong-date")))
        assertTrue(preview().isEmpty())
    }

    @Test fun modeChangeDuringImportUsesTheSameEveningForOriginalAndCancellation() {
        store.saveCard(card(mode = "personal"))
        ingest("12/13 12:00", "테스트 가게")
        load(backup(backupRow(1, "2026-12-14 12:01", cancel = true)))
        assertEquals(1, preview().single().getJSONObject("by_mode").getJSONObject("rules").getInt("review"))
        assertEquals(1, confirm().getInt("added"))
        assertTrue(items().all { it.getString("share") == "review" })
    }

    @Test fun bothModePreviewsMatchConfirmationIncludingCancellationOrderingAndEvening() {
        val data = backup(
            backupRow(1, "2026-12-14 14:00", "동네식당", cancel = true),
            backupRow(2, "2026-12-14 12:00", "동네식당"),
            backupRow(3, "2026-12-13 12:00", "동네식당"),
            backupRow(4, "2026-12-14 15:00", "이마트"),
            backupRow(5, "2026-12-14 16:00", "배민"),
            backupRow(6, "2026-12-14 17:00", "약국"),
            backupRow(7, "2026-12-14 18:00", "미연결취소", cancel = true),
            backupRow(8, "2026-12-11 12:00", "동네식당"),
        )
        for (mode in listOf("rules", "personal")) {
            store = Store(directory.resolve("$mode.json"))
            load(data)
            val card = preview().single()
            val expected = card.getJSONObject("by_mode").getJSONObject(mode)
            assertEquals(8, card.getInt("count"))
            assertEquals(if (mode == "rules") 2 else 0, expected.getInt("held"))
            assertEquals(if (mode == "rules") 2 else 0, expected.getInt("shared"))
            assertEquals(if (mode == "rules") 2 else 6, expected.getInt("personal"))
            assertEquals(2, expected.getInt("review"))
            val result = confirm(mode)
            assertEquals(8, result.getInt("added"))
            for (share in listOf("shared", "personal", "review", "held")) {
                assertEquals(share, expected.getInt(share), items().count { it.getString("share") == share })
            }
        }
    }

    @Test fun importedPaymentCanPairOnlyOnceWithEachLiveSource() {
        load(backup(backupRow(1, "2026-12-14 12:00")))
        confirm()
        val imported = items().single().getLong("id")
        assertEquals(IngestResult("duplicate", imported), store.ingest(notice(), "sms", now))
        store = Store(file)
        val next = store.ingest(notice("12/14 12:02"), "sms", now)
        assertEquals("added", next.status)
        assertEquals(IngestResult("duplicate", imported), store.ingest(notice(), "noti", now))
        assertEquals(IngestResult("duplicate", next.paymentId), store.ingest(notice("12/14 12:02"), "noti", now))
        assertEquals(2, items().size)
    }

    @Test fun startBoundaryUsesSeoulAndPreviewChangesWithStartDate() {
        load(backup(
            backupRow(1, "2026-11-30T14:59:59Z", "이전"),
            backupRow(2, "2026-11-30T15:00:00Z", "자정"),
            backupRow(3, "2026-12-02 00:00", "다음날"),
        ))
        assertEquals(2, preview().single().getInt("count"))
        store.setStartDate("2026-12-02", date)
        assertEquals(1, preview().single().getInt("count"))
        store.setStartDate("2026-12-01", date)
        assertEquals(2, confirm().getInt("added"))
        assertEquals("2026-12-01T00:00:00", items().last().getString("paid_at"))
    }

    @Test fun knownWorkDaysAndForcedRefreshAreAppliedOutsideLockBeforeClassification() {
        val work = object : LedgerTransport {
            var from: LocalDate? = null
            var remote = false
            override fun send(connection: LedgerConnection, payment: LedgerPayment) = LedgerResponse(500)
            override fun workDays(connection: LedgerConnection, from: LocalDate): LedgerResponse {
                this.from = from
                val kind = if (remote) "remote" else "office"
                return LedgerResponse(200, days = listOf(WorkDay(date, kind, date.atTime(9, 0), date.atTime(18, 0))))
            }
        }
        store.setStartDate(date.minusDays(80).toString(), date)
        store.setConnection(code())
        val evening = date.atTime(21, 0)
        store.syncWorkDaysAt(work, evening.atZone(SharedRules.SEOUL))
        load(backup(backupRow(1, "2026-12-14 12:00")))
        fun projected() = store.importPreview(evening).getJSONArray("cards").getJSONObject(0)
            .getJSONObject("by_mode").getJSONObject("rules")
        assertEquals(1, projected().getInt("personal"))
        work.remote = true
        val result = store.confirmImport(choices(), { force, from ->
            assertTrue(force)
            assertEquals(date.minusDays(45), from)
            val refresh = Thread { store.syncWorkDaysAt(work, evening.atZone(SharedRules.SEOUL), force, from) }
            refresh.start()
            refresh.join(2000)
            assertFalse(refresh.isAlive)
            assertEquals(1, projected().getInt("review"))
        }, evening)
        assertEquals(date.minusDays(45), work.from)
        assertEquals(1, result.getInt("added"))
        assertEquals("review", items().single().getString("share"))
    }

    @Test fun cancelInvalidAndOversizedFilesLeaveNoStagedOrStoredPayments() {
        val valid = backup(backupRow(1, "2026-12-14 12:00"))
        load(valid)
        store.cancelImport()
        assertFalse(store.importPreview(now).getBoolean("ready"))
        assertTrue(runCatching { confirm() }.exceptionOrNull() is InputError)
        val before = file.readText()
        for (bad in listOf("invalid", "[]", "{}", """{"app":"my-asset"}""",
            backup().put("app", "another-app").toString(), valid.toString() + "bad",
            backup().put("transactions", false).toString(), backup().put("cards", false).toString(), "가".repeat(3_500_000))) {
            load(valid)
            val e = runCatching { store.loadImport(bad) }.exceptionOrNull()
            assertTrue(e is InputError)
            assertFalse(e!!.message!!.contains("wrong-date"))
            assertFalse(store.importPreview(now).getBoolean("ready"))
            assertEquals(before, file.readText())
        }
    }

    @Test fun invalidSelectionsAreAtomicAndCancellationDuringWorkFetchIsRespected() {
        store.setConnection(code())
        load(backup(backupRow(1, "2026-12-14 12:00")))
        val invalid = choices()
        invalid.getJSONArray("cards").put(obj("key" to "other", "mode" to "rules"))
        assertTrue(runCatching { store.confirmImport(invalid, { _, _ -> fail("선택이 올바르지 않아요.") }, now) }.isFailure)
        assertTrue(items().isEmpty())
        assertTrue(store.importPreview(now).getBoolean("ready"))
        val cancelled = runCatching { store.confirmImport(choices(), { _, _ -> store.cancelImport() }, now) }
        assertTrue(cancelled.exceptionOrNull() is InputError)
        assertTrue(items().isEmpty())
        assertEquals(0, status().getInt("card_count"))
    }

    @Test fun importHonorsExistingUserChoiceForCancellationAndClearsMatchingHints() {
        assertEquals("unknown_card", store.ingest(notice(), "noti", now).status)
        load(backup(backupRow(1, "2026-12-14 12:00")))
        confirm()
        assertEquals(0, store.cards().getJSONArray("unknown").length())
        store.updatePayment(items().single().getLong("id"), "shared")
        load(backup(backupRow(2, "2026-12-14 12:01", cancel = true)))
        assertEquals(1, preview().single().getJSONObject("by_mode").getJSONObject("personal").getInt("shared"))
        confirm("personal")
        assertEquals(2, status().getInt("pending"))
        assertTrue(items().all { it.getString("share") == "shared" })
    }

    @Test fun explicitCardIdsOverrideRawDigitsAndKeepSelectedModesIndependent() {
        load(backup(
            backupRow(1, "2026-12-14 12:00", "이마트", cardId = 1),
            backupRow(2, "2026-12-14 12:00", "이마트", cardId = 2),
            backupRow(3, "2026-12-14 12:01", "이마트", cardId = 2, cancel = true),
        ))
        val selection = choices()
        selection.getJSONArray("cards").put(obj("key" to "2", "mode" to "personal"))
        val results = store.confirmImport(selection, { _, _ -> fail("연결되지 않았어요.") }, now)
        assertEquals(3, results.getInt("added"))
        store = Store(file)
        assertEquals(2, status().getInt("card_count"))
        assertEquals(1, status().getInt("pending"))
        assertEquals(3, items().map { it.getLong("id") }.distinct().size)
        val personal = items().filter { it.getString("card_name") == "제외 카드" }
        assertEquals(2, personal.size)
        assertTrue(personal.all { it.getString("share") == "personal" })
    }
}
