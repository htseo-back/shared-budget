package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Base64

class WorkflowTest {
    private val date = LocalDate.of(2026, 12, 14)
    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var s: Store
    private var cardId = 0L
    private fun obj(vararg pairs: Pair<String, Any?>) = JSONObject().apply { pairs.forEach { (k, v) -> putN(k, v) } }
    private fun code() = "SB1." + Base64.getUrlEncoder().withoutPadding().encodeToString(
        obj("u" to "https://budget.example.invalid", "k" to "test-public-key", "t" to "test-token").toString().toByteArray())
    private fun card(mode: String) = obj("name" to "테스트 카드", "keywords" to "신한", "last4" to "1234", "mode" to mode)
    private fun ingest(merchant: String = "식당", time: String = "12:00", cancel: Boolean = false, amount: String = "12,000"): Long =
        s.ingest("신한카드(1234)${if (cancel) "승인취소" else "승인"} 홍*동 ${amount}원(일시불)12/14 $time $merchant",
            "noti", date.atTime(21, 0)).paymentId!!
    private fun item(id: Long) = s.payments(45, date).getJSONArray("items").objects().first { it.getLong("id") == id }
    private fun choose(id: Long, share: String, remember: Boolean = false) = s.updatePayment(id, share, remember)
    private fun external(id: Long) = "sb-" + JSONObject(file.readText()).getString("install_id") + "-$id"

    private class Transport : LedgerTransport {
        val events = mutableListOf<String>()
        val remote = mutableMapOf<String, LedgerPayment>()
        val reports = mutableListOf<JSONObject>()
        val fromDates = mutableListOf<LocalDate>()
        var sendResponse: LedgerResponse? = null
        var withdrawResponse: LedgerResponse? = null
        var reportResponse = LedgerResponse(200, "ok")
        var workResponse = LedgerResponse(200, days = emptyList())
        var loseSendResponse = false
        override fun send(connection: LedgerConnection, payment: LedgerPayment): LedgerResponse {
            events.add("send:${payment.externalId}")
            sendResponse?.let { return it }
            val existing = remote.putIfAbsent(payment.externalId, payment)
            if (loseSendResponse) throw IOException("private response")
            return LedgerResponse(200, if (existing == null) "added" else "duplicate")
        }
        override fun withdraw(connection: LedgerConnection, externalId: String): LedgerResponse {
            events.add("withdraw:$externalId")
            withdrawResponse?.let { return it }
            return LedgerResponse(200, if (remote.remove(externalId) == null) "missing" else "removed")
        }
        override fun reportStatus(connection: LedgerConnection, appVersion: String, pendingReview: Int): LedgerResponse {
            reports.add(JSONObject().put("app_version", appVersion).put("pending_review", pendingReview))
            return reportResponse
        }
        override fun workDays(connection: LedgerConnection, from: LocalDate): LedgerResponse {
            fromDates.add(from)
            return workResponse
        }
    }

    @Before fun setUp() {
        dir = Files.createTempDirectory("shared-rules").toFile()
        file = File(dir, "finance.json")
        s = Store(file)
        s.ensureStartDate(date)
        cardId = s.saveCard(card("rules"))
    }
    @After fun tearDown() { dir.deleteRecursively() }

    @Test fun eveningResolvesHeldOnlyAndPreservesEarlyRulesAndUserDecisionsAcrossRestart() {
        val work = ingest()
        val late = ingest(time = "20:00")
        val delivery = ingest("배민", "12:01")
        val online = ingest("네이버페이", "12:02")
        val small = ingest("CU", "12:03", amount = "9,900")
        val user = ingest("나의식당", "12:04")
        choose(user, "shared")
        assertEquals(2, s.status(JSONObject()).getInt("held_count"))
        s = Store(file)
        s.settleEvening(date.atTime(21, 0))
        assertEquals("work", item(work).getString("rule"))
        assertEquals("personal", item(work).getString("share"))
        assertEquals("unknown", item(late).getString("rule"))
        assertEquals("review", item(late).getString("share"))
        assertEquals("delivery", item(delivery).getString("rule"))
        assertEquals("online", item(online).getString("rule"))
        assertEquals("cvs_small", item(small).getString("rule"))
        assertEquals("user", item(user).getString("by"))
        assertEquals("shared", item(user).getString("share"))
        assertEquals(0, s.status(JSONObject()).getInt("held_count"))
        assertEquals(2, s.status(JSONObject()).getInt("review_count"))
        s = Store(file)
        assertEquals("personal", item(work).getString("share"))
    }

    @Test fun cancellationWaitsForOriginalThenFollowsUserOrEveningButItsOwnUserChoiceWins() {
        val original = ingest()
        val cancel = ingest(time = "12:01", cancel = true)
        assertEquals("held", item(cancel).getString("share"))
        assertEquals("cancel_follow", item(cancel).getString("rule"))
        choose(original, "shared")
        assertEquals("shared", item(cancel).getString("share"))
        choose(original, "personal")
        assertEquals("personal", item(cancel).getString("share"))
        choose(cancel, "shared")
        s.saveCard(card("personal"), cardId)
        s.settleEvening(date.atTime(21, 0))
        assertEquals("user", item(cancel).getString("rule"))
        assertEquals("shared", item(cancel).getString("share"))
        assertEquals("personal", item(original).getString("share"))
        s = Store(file)
        assertEquals("user", item(cancel).getString("by"))
    }

    @Test fun unrelatedSourceEditsDoNotReopenSettledWorkPayments() {
        val tx = ingest()
        s.settleEvening(date.atTime(21, 0))
        s.noteHidden()
        s.setSource(Store.SOURCES.keys.first(), false)
        assertEquals("personal", item(tx).getString("share"))
        assertEquals("work", item(tx).getString("rule"))
        assertEquals(0, s.status(JSONObject()).getInt("held_count"))
    }

    @Test fun orphanCancelIsReviewAndOriginalImportedLaterResolvesIt() {
        val cancel = ingest("롯데마트", "12:02", cancel = true)
        assertEquals("review", item(cancel).getString("share"))
        ingest("롯데마트", "12:01")
        assertEquals("shared", item(cancel).getString("share"))
        assertEquals(2, s.status(JSONObject()).getInt("pending"))
    }

    @Test fun officeCancelFollowsEveningAndOnlineCancelStaysReview() {
        ingest()
        val cancel = ingest(time = "12:01", cancel = true)
        ingest("네이버페이", "12:02")
        val online = ingest("네이버페이", "12:03", cancel = true)
        s.settleEvening(date.atTime(21, 0))
        assertEquals("personal", item(cancel).getString("share"))
        assertEquals("review", item(online).getString("share"))
    }

    @Test fun memorySurvivesRestartAndForgetReclassifiesRulesWithoutOverwritingUser() {
        val first = ingest("우리 가게")
        choose(first, "shared", remember = true)
        s = Store(file) { date.atTime(20, 59) }
        val remembered = ingest("우리가게", "12:01")
        assertEquals("memory", item(remembered).getString("rule"))
        assertEquals("shared", item(remembered).getString("share"))
        val entry = s.rules(date).getJSONArray("memory").getJSONObject(0)
        assertEquals("우리가게", entry.getString("key"))
        assertEquals("우리 가게", entry.getString("merchant"))
        assertTrue(entry.getString("updated_at").contains("T"))
        s.forgetMemory("우리가게")
        assertEquals("held", item(remembered).getString("share"))
        assertEquals("user", item(first).getString("by"))
        assertEquals(0, s.rules(date).getJSONArray("memory").length())
        s.settleEvening(date.atTime(21, 0))
        s.forgetMemory("우리가게")
        s.updateRules(JSONObject())
        assertEquals("personal", item(remembered).getString("share"))
    }

    @Test fun revisingDecisionsAtOrAfterNineDoesNotReopenThemButNewPaymentsStillWait() {
        var now = date.atTime(20, 59)
        s = Store(file) { now }
        val manual = ingest("우리 가게")
        choose(manual, "shared", remember = true)
        val remembered = ingest("우리 가게", "12:01")
        val late = ingest("동네 식당", "20:00")
        val cancel = ingest("동네 식당", "20:01", cancel = true)
        s.updateRules(obj("solo" to JSONArray(listOf("동네 식당"))))
        assertEquals("personal", item(late).getString("share"))
        now = date.atTime(21, 0)
        s.updateRules(obj("solo" to JSONArray()))
        assertEquals("review", item(late).getString("share"))
        assertEquals("review", item(cancel).getString("share"))
        s.forgetMemory("우리가게")
        assertEquals("personal", item(remembered).getString("share"))
        assertEquals("work", item(remembered).getString("rule"))
        now = now.plusDays(1)
        s.saveCard(card("personal"), cardId)
        s.saveCard(card("rules"), cardId)
        assertEquals("review", item(late).getString("share"))
        assertEquals("user", item(manual).getString("by"))
        assertEquals("held", item(ingest("새 가게", "20:30")).getString("share"))
    }

    @Test fun memoriesAndCustomListsSurviveCommitRestart() {
        val grocery = listOf("동네 청과", "이웃 정육")
        val solo = listOf("내 운동", "동네 공예")
        s.updateRules(obj("grocery" to JSONArray(grocery), "solo" to JSONArray(solo)))
        val shared = ingest("우리 가게")
        val personal = ingest("동네 공방", "12:01")
        choose(shared, "shared", remember = true)
        choose(personal, "personal", remember = true)

        val expectedMemory = s.rules(date).getJSONArray("memory").objects().associate { entry ->
            assertTrue(entry.getString("updated_at").contains("T"))
            entry.getString("key") to listOf(entry.getString("merchant"), entry.getString("share"), entry.getString("updated_at"))
        }
        assertEquals(setOf("우리가게", "동네공방"), expectedMemory.keys)
        assertEquals(listOf("우리 가게", "shared"), expectedMemory.getValue("우리가게").take(2))
        assertEquals(listOf("동네 공방", "personal"), expectedMemory.getValue("동네공방").take(2))

        fun assertRules(rules: JSONObject) {
            fun keywords(key: String): List<String> {
                val array = rules.getJSONArray(key)
                return (0 until array.length()).map { array.getString(it) }
            }
            assertEquals(grocery, keywords("grocery"))
            assertEquals(solo, keywords("solo"))
            val memory = rules.getJSONArray("memory").objects()
            assertEquals(2, memory.size)
            assertEquals(expectedMemory, memory.associate {
                it.getString("key") to listOf(it.getString("merchant"), it.getString("share"), it.getString("updated_at"))
            })
        }
        fun assertNewPayments(time: String) {
            for ((merchant, expected) in listOf(
                "우리가게" to ShareDecision("shared", "memory"),
                "동네공방" to ShareDecision("personal", "memory"),
                "동네청과" to ShareDecision("shared", "grocery"),
                "이웃정육" to ShareDecision("shared", "grocery"),
                "내운동" to ShareDecision("personal", "solo"),
                "동네공예" to ShareDecision("personal", "solo"),
            )) {
                val payment = item(ingest(merchant, time))
                assertEquals(merchant, expected.share, payment.getString("share"))
                assertEquals(merchant, expected.rule, payment.getString("rule"))
                assertEquals(merchant, "rule", payment.getString("by"))
            }
            assertEquals("user", item(shared).getString("by"))
            assertEquals("user", item(personal).getString("by"))
        }

        assertRules(JSONObject(file.readText()))
        s = Store(file)
        assertRules(s.rules(date))
        assertNewPayments("12:02")
        s = Store(file)
        assertRules(s.rules(date))
        assertNewPayments("12:03")
    }

    @Test fun cardModeChangesReclassifyRulesButRetainUserChoices() {
        val auto = ingest("롯데마트")
        val manual = ingest("식당", "12:01")
        choose(manual, "shared")
        s.saveCard(card("personal"), cardId)
        assertEquals("personal_card", item(auto).getString("rule"))
        assertEquals("personal", item(auto).getString("share"))
        assertEquals("shared", item(manual).getString("share"))
        s.saveCard(card("rules"), cardId)
        assertEquals("shared", item(auto).getString("share"))
        assertEquals("user", item(manual).getString("by"))
    }

    @Test fun resetWithdrawsSentAndUncertainPaymentsBeforeResendingRestoredGroceries() {
        s = Store(file) { date.atTime(21, 0) }
        s.setConnection(code())
        val t = Transport().apply {
            workResponse = LedgerResponse(200, days = listOf(WorkDay(date, "remote", date.atTime(9, 0), date.atTime(18, 0))))
        }
        s.syncWorkDaysAt(t, date.atTime(20, 0).atZone(SharedRules.SEOUL))
        s.updateRules(obj("grocery" to JSONArray(listOf("가상 장터"))))
        val grocery = ingest("가상 장터")
        val sent = ingest("가상 식당", "12:01")
        choose(sent, "shared")
        s.send(t)
        choose(grocery, "personal")
        s.send(t)
        assertFalse(item(grocery).getBoolean("sent"))
        assertTrue(item(sent).getBoolean("sent"))
        val uncertain = ingest("다른 가게", "12:02")
        choose(uncertain, "shared")
        t.loseSendResponse = true
        s.send(t)
        assertFalse(item(uncertain).getBoolean("sent"))
        assertTrue(external(uncertain) in t.remote)

        s.resetChoices()
        s = Store(file)
        assertEquals("off", s.rules(date).getJSONObject("work_today").getString("source"))
        assertEquals("review", item(sent).getString("share"))
        assertTrue(item(sent).getBoolean("sent"))
        t.loseSendResponse = false
        t.events.clear()
        s.send(t)
        assertEquals(listOf("withdraw:${external(sent)}", "withdraw:${external(uncertain)}", "send:${external(grocery)}"), t.events)
        assertFalse(item(sent).getBoolean("sent"))
        assertTrue(item(grocery).getBoolean("sent"))
        assertEquals(setOf(external(grocery)), t.remote.keys)
        assertEquals(0, s.status(JSONObject()).getInt("pending"))
    }

    @Test fun resetKeepsFailedWithdrawalAheadOfResendAcrossRestart() {
        s.updateRules(obj("grocery" to JSONArray(listOf("가상 장터"))))
        val tx = ingest("가상 장터")
        s.setConnection(code())
        val t = Transport()
        s.send(t)
        choose(tx, "personal")
        t.withdrawResponse = LedgerResponse(503)
        s.send(t)
        s.resetChoices()
        s = Store(file)
        val key = external(tx)
        t.events.clear()
        s.send(t)
        assertEquals(listOf("withdraw:$key"), t.events)
        t.withdrawResponse = null
        s.send(t)
        assertEquals(listOf("withdraw:$key", "withdraw:$key", "send:$key"), t.events)
        assertTrue(item(tx).getBoolean("sent"))
        assertEquals(0, s.status(JSONObject()).getInt("pending"))
    }

    @Test fun sentPaymentBecomesPersonalThenWithdrawsBeforeSendingAgainAfterRestart() {
        val tx = ingest("롯데마트")
        s.setConnection(code())
        val t = Transport()
        s.send(t)
        assertTrue(item(tx).getBoolean("sent"))
        choose(tx, "personal")
        assertEquals(1, s.status(JSONObject()).getInt("pending"))
        assertTrue(item(tx).getBoolean("sent")) // 철회 응답 전에는 장부에 남아 있다.
        s = Store(file)
        choose(tx, "shared")
        s.send(t)
        assertEquals(listOf("send:${external(tx)}", "withdraw:${external(tx)}", "send:${external(tx)}"), t.events)
        assertEquals(1, t.remote.size)
        assertTrue(item(tx).getBoolean("sent"))
        assertEquals(0, s.status(JSONObject()).getInt("pending"))
    }

    @Test fun failedWithdrawalPersistsAndCannotBeOvertakenByResend() {
        val tx = ingest("롯데마트")
        s.setConnection(code())
        val t = Transport()
        s.send(t)
        choose(tx, "personal")
        t.withdrawResponse = LedgerResponse(503)
        s.send(t)
        choose(tx, "shared")
        s = Store(file)
        s.send(t)
        assertEquals(1, t.events.count { it.startsWith("send:") })
        assertEquals(1, s.status(JSONObject()).getInt("pending"))
        t.withdrawResponse = null
        s.send(t)
        assertEquals(2, t.events.count { it.startsWith("send:") })
        assertEquals(0, s.status(JSONObject()).getInt("pending"))
    }

    @Test fun missingWithdrawalIsSuccessAndPersonalPaymentsNeverSendDetails() {
        val tx = ingest("롯데마트")
        val personal = ingest("약국", "12:01")
        s.setConnection(code())
        val t = Transport()
        s.send(t)
        choose(tx, "personal")
        t.remote.clear() // 서버에서 이미 사라진 경우도 성공
        s.send(t)
        assertEquals(listOf("send:${external(tx)}", "withdraw:${external(tx)}"), t.events)
        assertFalse(item(tx).getBoolean("sent"))
        assertFalse(item(personal).getBoolean("sent"))
        assertEquals(0, s.status(JSONObject()).getInt("pending"))
    }

    @Test fun ambiguousSendResponseIsWithdrawnIfUserChangesToPersonal() {
        val tx = ingest("롯데마트")
        s.setConnection(code())
        val t = Transport().apply { loseSendResponse = true }
        s.send(t)
        assertEquals(1, t.remote.size)
        assertFalse(item(tx).getBoolean("sent"))
        s = Store(file)
        choose(tx, "personal")
        s.send(t)
        assertTrue(t.remote.isEmpty())
        assertEquals(listOf("send:${external(tx)}", "withdraw:${external(tx)}"), t.events)
    }

    @Test fun userChangeWhileSendIsInFlightSchedulesWithdrawalWithoutHoldingStoreLock() {
        val tx = ingest("롯데마트")
        s.setConnection(code())
        var withdrawals = 0
        s.send(object : LedgerTransport {
            override fun send(connection: LedgerConnection, payment: LedgerPayment): LedgerResponse {
                val edit = Thread { choose(tx, "personal") }
                edit.start(); edit.join(2000)
                assertFalse(edit.isAlive)
                return LedgerResponse(200, "added")
            }
            override fun withdraw(connection: LedgerConnection, externalId: String): LedgerResponse {
                withdrawals++
                return LedgerResponse(200, "removed")
            }
        })
        assertEquals(1, withdrawals)
        assertFalse(item(tx).getBoolean("sent"))
    }

    @Test fun changingModeThenDeletingWithdrawsUsingOriginalInstallationId() {
        val id = ingest("롯데마트")
        s.setConnection(code())
        val t = Transport()
        val key = external(id)
        assertTrue(key.matches(Regex("sb-[0-9a-f]{8}-$id")))
        s.send(t)
        s.saveCard(card("personal"), cardId)
        s = Store(file)
        s.send(t)
        assertTrue(t.remote.isEmpty())
        s.saveCard(card("rules"), cardId)
        s.send(t)
        assertEquals(listOf("send:$key", "withdraw:$key", "send:$key"), t.events)
        s.deleteCard(cardId)
        assertEquals(0, s.payments(45, date).getJSONArray("items").length())
        s = Store(file)
        s.send(t)
        assertEquals("withdraw:$key", t.events.last())
        assertTrue(t.remote.isEmpty())
        assertEquals(key, external(id))
        s.saveCard(card("rules"))
        assertTrue(ingest("롯데마트") > id)
    }

    @Test fun statusReportsOnlyVersionAndClampedPendingCountAndTracksConcurrentChanges() {
        val tx = ingest()
        ingest("네이버페이", "12:01")
        ingest("약국", "12:02")
        s.setConnection(code())
        val t = Transport()
        s.report(t, "1.1")
        assertEquals(setOf("app_version", "pending_review"), t.reports.single().keys().asSequence().toSet())
        assertEquals(2, t.reports.single().getInt("pending_review"))
        assertNull(s.reportRevision())
        s.report(t, "1.1")
        assertEquals(1, t.reports.size)
        choose(tx, "shared")
        s.report(object : LedgerTransport {
            override fun send(connection: LedgerConnection, payment: LedgerPayment) = LedgerResponse(500)
            override fun reportStatus(connection: LedgerConnection, appVersion: String, pendingReview: Int): LedgerResponse {
                choose(tx, "personal")
                return LedgerResponse(200, "ok")
            }
        }, "1.1")
        assertNotNull(s.reportRevision())
        s = Store(file)
        s.report(t, "1.1")
        assertEquals(1, t.reports.last().getInt("pending_review"))
        assertNull(s.reportRevision())
    }

    @Test fun pendingStatusIsCappedAt999() {
        ingest("네이버페이")
        val backup = JSONObject(file.readText())
        val template = backup.getJSONArray("payments").getJSONObject(0).toString()
        backup.put("payments", JSONArray((1..1001).map { JSONObject(template).put("id", it) }))
        file.writeText(backup.toString())
        s = Store(file)
        s.setConnection(code())
        val t = Transport()
        s.report(t, "1.1")
        assertEquals(999, t.reports.single().getInt("pending_review"))
    }

    @Test fun failedStatusReportRemainsDirtyAcrossRestartAndSuccessfulRetryClearsError() {
        ingest()
        s.setConnection(code())
        val t = Transport().apply { reportResponse = LedgerResponse(503) }
        s.report(t, "1.1")
        s = Store(file)
        assertNotNull(s.reportRevision())
        assertFalse(s.status(JSONObject()).isNull("last_error"))
        t.reportResponse = LedgerResponse(200, "ok")
        s.report(t, "1.1")
        assertEquals(2, t.reports.size)
        assertNull(s.reportRevision())
        assertTrue(s.status(JSONObject()).isNull("last_error"))
    }

    @Test fun workFetchIsThrottledAcrossRestartAndFailureRetainsCacheForEvening() {
        s.setConnection(code())
        val t = Transport().apply { workResponse = LedgerResponse(200, days = listOf(WorkDay(date, "remote", date.atTime(9, 0), date.atTime(18, 0)))) }
        val now = date.atTime(20, 0).atZone(SharedRules.SEOUL)
        s.syncWorkDaysAt(t, now = now)
        assertEquals(listOf(date.minusDays(7)), t.fromDates)
        assertEquals("off", s.rules(date).getJSONObject("work_today").getString("source"))
        val synced = s.status(JSONObject()).getString("work_synced_at")
        s = Store(file)
        s.syncWorkDaysAt(t, now = now.plusMinutes(9))
        assertEquals(1, t.fromDates.size)
        t.workResponse = LedgerResponse(503)
        s.syncWorkDaysAt(t, now = now.plusMinutes(10))
        assertEquals(2, t.fromDates.size)
        assertEquals(synced, s.status(JSONObject()).getString("work_synced_at"))
        val tx = ingest()
        s.syncWorkDaysAt(t, force = true, now = now.plusMinutes(11))
        assertEquals(3, t.fromDates.size)
        s.settleEvening(date.atTime(21, 0))
        assertEquals("review", item(tx).getString("share"))
    }

    @Test fun workResponseParsingPreservesSeoulAndLeavesAndRejectsMalformedRows() {
        val row = obj("work_date" to date.toString(), "kind" to "office", "start_at" to "2026-12-14T00:00:00Z",
            "end_at" to "2026-12-14T17:04:00+09:00", "leaves" to JSONArray().put(obj("start" to "2026-12-14T12:00:00+09:00", "end" to "2026-12-14T13:00:00+09:00")))
        val day = workDayFromJson(row)
        assertEquals(date.atTime(9, 0), day.start)
        assertEquals(day, workDayFromJson(day.toJson()))
        assertEquals(2, SharedRules.workSchedule(date, day).windows.size)
        assertTrue(runCatching { workDayFromJson(JSONObject(row.toString()).put("kind", "unknown")) }.isFailure)
        assertTrue(runCatching { workDayFromJson(JSONObject(row.toString()).putN("start_at", null)) }.isFailure)
    }

    @Test fun everyNewRpcStopsAfterInvalidDeviceCodeUntilReplacement() {
        for (operation in listOf("withdraw", "report", "work")) {
            s = Store(File(dir, "$operation.json"))
            cardId = s.saveCard(card("rules"))
            val tx = ingest("롯데마트")
            s.setConnection(code())
            val t = Transport()
            s.send(t)
            when (operation) {
                "withdraw" -> { choose(tx, "personal"); t.withdrawResponse = LedgerResponse(401); s.send(t) }
                "report" -> { t.reportResponse = LedgerResponse(401); s.report(t, "1.1") }
                else -> { t.workResponse = LedgerResponse(401); s.syncWorkDays(t) }
            }
            assertTrue(operation, s.status(JSONObject()).getBoolean("retry_blocked"))
            val before = Triple(t.events.size, t.reports.size, t.fromDates.size)
            s.setConnection(code())
            s.send(t); s.report(t, "1.1"); s.syncWorkDays(t, force = true)
            assertEquals(before, Triple(t.events.size, t.reports.size, t.fromDates.size))
        }
    }

    @Test fun rulesValidationIsAtomicNormalizesDuplicatesAndAddsToDefaults() {
        s.updateRules(obj("solo" to JSONArray(listOf(" 내 운동 ", "내운동", "")),
            "grocery" to JSONArray(listOf("동네청과"))))
        val rules = s.rules(date)
        assertEquals(1, rules.getJSONArray("solo").length())
        assertEquals("내 운동", rules.getJSONArray("solo").getString(0))
        assertEquals("solo", item(ingest("내운동")).getString("rule"))
        assertEquals("grocery", item(ingest("동네청과", "12:01")).getString("rule"))
        assertEquals("grocery", item(ingest("롯데마트", "12:02")).getString("rule"))
        for (bad in listOf(JSONArray(List(101) { "가게$it" }), JSONArray(listOf("가".repeat(31))), JSONArray(listOf(3)))) {
            assertTrue(runCatching { s.updateRules(obj("solo" to JSONArray(), "grocery" to bad)) }.exceptionOrNull() is InputError)
            assertEquals(1, s.rules(date).getJSONArray("solo").length())
        }
        s = Store(file)
        assertEquals(1, s.rules(date).getJSONArray("grocery").length())
    }

    @Test fun workSyncBoundsAndConnectionChangeDuringResponse() {
        s.setConnection(code())
        val now = date.atTime(20, 0).atZone(SharedRules.SEOUL)
        val t = Transport()
        s.syncWorkDaysAt(t, now, true, date.minusDays(100))
        assertEquals(date.minusDays(45), t.fromDates.single())
        s.syncWorkDaysAt(object : LedgerTransport {
            override fun send(connection: LedgerConnection, payment: LedgerPayment) = LedgerResponse(500)
            override fun workDays(connection: LedgerConnection, from: LocalDate): LedgerResponse {
                val reader = Thread { s.setConnection(null) }
                reader.start()
                reader.join(2000)
                assertFalse(reader.isAlive)
                return LedgerResponse(200, days = listOf(WorkDay(date, "office", date.atTime(9, 0), date.atTime(17, 0))))
            }
        }, now, true)
        assertTrue(s.status(JSONObject()).isNull("work_synced_at"))
        assertEquals("fallback", s.rules(date).getJSONObject("work_today").getString("source"))
    }
}
