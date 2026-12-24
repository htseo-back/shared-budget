package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class ApiTest : StoreFixture() {
    private var syncs = 0
    private var evenings = 0
    private var access = true
    private val refreshes = mutableListOf<Pair<Boolean, LocalDate?>>()
    private val pkg = Store.SOURCES.keys.first()
    private val now = today().atTime(12, 0)
    private val api by lazy {
        Api(store, {
            obj("version" to "1.1", "notification_access" to access, "post_notifications" to true,
                "calendar_permission" to false, "sms_permission" to true)
        }, installed = { it == pkg }, requestSync = { syncs++ },
            refreshWork = { force, from -> refreshes.add(force to from) },
            runEvening = { evenings++; store.settleEvening(now.withHour(21)) })
    }

    private fun call(method: String, url: String, input: JSONObject? = null): JSONObject {
        val previous = syncs
        val response = api.handle(method, url, input?.toString())
        assertEquals(url, 200, response.status)
        assertEquals(previous + (if (method == "GET") 0 else 1), syncs)
        assertFalse(response.body.toString().contains("SB1."))
        assertFalse(response.body.toString().contains("test-token"))
        return response.body as JSONObject
    }

    private fun reject(method: String, url: String, body: String?, expected: Int = 400) {
        val previous = syncs
        val response = api.handle(method, url, body)
        assertEquals(url, expected, response.status)
        assertEquals(previous, syncs)
        val result = response.body as JSONObject
        assertEquals(1, result.length())
        val message = result.getString("error")
        assertTrue(message.contains(Regex("[가-힣]")))
        assertFalse(message.contains("SB1."))
        assertFalse(message.contains("테스트가게"))
        assertFalse(message.contains("test-token"))
    }

    @Test fun deviceStatusConnectionRetryAndStartDate() {
        val status = call("GET", "/api/status")
        assertEquals(setOf("version", "setup_done", "connected", "host", "start_date", "pending", "sent_count",
            "last_sent_at", "last_error", "retry_blocked", "review_count", "held_count", "card_count",
            "chosen_count", "memory_count", "work_synced_at", "last_captured_at", "hidden_count",
            "notification_access", "post_notifications", "calendar_permission", "sms_permission"), status.keys().asSequence().toSet())
        assertEquals(0, status.getInt("chosen_count"))
        assertEquals(0, status.getInt("memory_count"))
        assertFalse(status.getBoolean("setup_done"))
        assertEquals(today().withDayOfMonth(1).toString(), status.getString("start_date"))
        val connected = call("PUT", "/api/connection", obj("code" to code()))
        assertFalse(connected.getBoolean("setup_done"))
        assertTrue(connected.getBoolean("connected"))
        assertEquals("budget.example.invalid", connected.getString("host"))
        call("POST", "/api/cards", card())
        assertTrue(call("POST", "/api/retry").getBoolean("setup_done"))
        access = false
        assertFalse(call("GET", "/api/status").getBoolean("setup_done"))
        val changed = call("PUT", "/api/start", obj("start_date" to "2024-12-14"))
        assertEquals("2024-12-14", changed.getString("start_date"))
        assertFalse(changed.getBoolean("calendar_permission"))
        val disconnected = call("DELETE", "/api/connection")
        assertFalse(disconnected.getBoolean("connected"))
        assertTrue(disconnected.isNull("host"))
    }

    @Test fun cardCrudUnknownHintsAndCounts() {
        store.ingest(notice(""), "sms", now)
        val hint = call("GET", "/api/cards").getJSONArray("unknown").objects().single()
        val forgotten = call("POST", "/api/cards/unknown/forget", obj("issuer" to hint.getString("issuer"), "last4" to "1234"))
        assertEquals(0, forgotten.getJSONArray("unknown").length())
        val created = call("POST", "/api/cards", card()).getJSONArray("items").objects().single()
        assertEquals(setOf("id", "name", "keywords", "last4", "mode", "count", "last_paid_at"),
            created.keys().asSequence().toSet())
        val id = created.getLong("id")
        assertEquals(0, created.getInt("count"))
        assertTrue(created.isNull("last_paid_at"))
        store.ingest(notice("", "롯데마트"), "noti", now)
        val card = call("PUT", "/api/cards/$id", card(mode = "personal")).getJSONArray("items").objects().single()
        assertEquals("personal", card.getString("mode"))
        assertEquals(1, card.getInt("count"))
        assertEquals(now.stamp(), card.getString("last_paid_at"))
        assertEquals(0, call("DELETE", "/api/cards/$id").getJSONArray("items").length())
        assertEquals(0, call("GET", "/api/payments").getJSONArray("items").length())
    }

    @Test fun paymentsRulesMemoryAndEvening() {
        call("POST", "/api/cards", card())
        val id = store.ingest(notice("", "테스트가게"), "noti", now).paymentId!!
        val before = call("GET", "/api/payments?days=45").getJSONArray("items").objects().single()
        assertEquals(setOf("id", "paid_at", "amount", "merchant", "card_name", "cancel", "share", "rule", "by", "sent"),
            before.keys().asSequence().toSet())
        assertEquals("held", before.getString("share"))
        val changed = call("PUT", "/api/payments/$id", obj("share" to "shared", "remember" to true))
        assertEquals("user", changed.getString("by"))
        assertFalse(changed.getBoolean("sent"))
        val rules = call("GET", "/api/rules")
        assertEquals(setOf("grocery", "solo", "grocery_base", "solo_base", "online", "delivery", "memory", "work_today"),
            rules.keys().asSequence().toSet())
        assertEquals(JSONArray(SharedRules.GROCERY).toString(), rules.getJSONArray("grocery_base").toString())
        assertEquals(JSONArray(SharedRules.SOLO).toString(), rules.getJSONArray("solo_base").toString())
        assertEquals(listOf(false to null), refreshes)
        val key = rules.getJSONArray("memory").objects().single().getString("key")
        val updated = call("PUT", "/api/rules", obj("solo" to JSONArray(listOf("테스트 취미"))))
        assertEquals("테스트 취미", updated.getJSONArray("solo").getString(0))
        val forgot = call("POST", "/api/memory/forget", obj("key" to key))
        assertEquals(0, forgot.getJSONArray("memory").length())
        store.ingest(notice("", "다른가게"), "noti", now.withHour(20))
        assertEquals(1, call("POST", "/api/evening").getInt("review_count"))
        assertEquals(1, evenings)
        assertEquals(1, store.reviewCount())
    }

    @Test fun undoAndResetSyncOnceAndReportRemainingChoicesAndShops() {
        store = Store(file) { now }
        store.saveCard(card())
        val id = store.ingest(notice("", "테스트가게"), "sms", now).paymentId!!
        val choice = obj("share" to "shared", "remember" to true)
        val chosen = call("PUT", "/api/payments/$id", choice)
        val kept = call("POST", "/api/payments/undo", obj("id" to id))
        assertEquals(chosen.keys().asSequence().toSet(), kept.keys().asSequence().toSet())
        assertEquals("rule", kept.getString("by"))
        assertEquals("memory", kept.getString("rule"))
        assertEquals(0, call("GET", "/api/status").getInt("chosen_count"))
        assertEquals(1, call("GET", "/api/status").getInt("memory_count"))
        reject("POST", "/api/payments/undo", obj("id" to id, "forget" to true).toString(), 404)
        val shopsOnly = call("POST", "/api/payments/reset")
        assertEquals(0, shopsOnly.getInt("payments"))
        assertEquals(1, shopsOnly.getInt("shops"))
        assertEquals("held", call("GET", "/api/payments").getJSONArray("items").objects().single().getString("share"))

        call("PUT", "/api/payments/$id", choice)
        val forgotten = call("POST", "/api/payments/undo", obj("id" to id, "forget" to true))
        assertEquals("held", forgotten.getString("share"))
        assertEquals(0, call("GET", "/api/status").getInt("memory_count"))
        call("PUT", "/api/payments/$id", choice)
        val reset = call("POST", "/api/payments/reset")
        assertEquals(setOf("payments", "shops"), reset.keys().asSequence().toSet())
        assertEquals(1, reset.getInt("payments"))
        assertEquals(1, reset.getInt("shops"))
        val empty = call("POST", "/api/payments/reset")
        assertEquals(0, empty.getInt("payments"))
        assertEquals(0, empty.getInt("shops"))
    }

    @Test fun invalidUndoAndResetRequestsLeaveChoicesAndMemoryUntouched() {
        store.saveCard(card())
        val id = store.ingest(notice(""), "sms", now).paymentId!!
        store.updatePayment(id, "shared", remember = true)
        val before = file.readText()
        val undo = "/api/payments/undo"
        val reset = "/api/payments/reset"
        for (body in listOf(null, "{}", """{"id":null}""", """{"id":"$id"}""", """{"id":true}""",
            """{"id":0}""", """{"id":-1}""", """{"id":1.5}""", """{"id":9223372036854775808}""",
            """{"id":$id,"forget":1}""", """{"id":$id,"forget":"false"}""", """{"id":$id,"forget":null}""",
            """{"id":$id,"remember":true}""")) {
            reject("POST", undo, body)
        }
        reject("POST", undo, obj("id" to Long.MAX_VALUE).toString(), 404)
        reject("POST", reset, obj("id" to id).toString())
        reject("PUT", undo, """{"share":"personal"}""", 404)
        reject("PUT", reset, """{"share":"personal"}""", 404)
        assertEquals(before, file.readText())
    }

    @Test fun explicitRetryUnblocksOneAttemptAndAnotherClientErrorBlocksAgain() {
        store.saveCard(card())
        store.ingest(notice("", "롯데마트"), "noti", now)
        store.setConnection(code())
        var attempts = 0
        val denied = LedgerTransport { _, _ -> attempts++; LedgerResponse(401) }
        repeat(2) { store.send(denied) }
        assertEquals(1, attempts)
        assertTrue(status().getBoolean("retry_blocked"))
        assertFalse(call("POST", "/api/retry").getBoolean("retry_blocked"))
        assertFalse(Store(file).status(JSONObject()).getBoolean("retry_blocked"))
        repeat(2) { store.send(denied) }
        assertEquals(2, attempts)
        assertTrue(status().getBoolean("retry_blocked"))
        call("POST", "/api/retry")
        store.send { _, _ -> LedgerResponse(200, "added") }
        assertEquals(0, status().getInt("pending"))
        assertTrue(status().isNull("last_error"))
    }

    @Test fun recentPaymentsUseSeoulDatesAndSortNewestFirstWithBoundedDateRange() {
        val today = now.toLocalDate()
        store.setStartDate(today.minusDays(60).toString())
        store.saveCard(card())
        for (days in listOf(0L, 44L, 45L, 1L)) store.ingest(notice(""), "sms", now.minusDays(days))
        fun times(days: Int) = call("GET", "/api/payments?days=$days").getJSONArray("items").objects().map { it.getString("paid_at") }
        assertEquals(listOf(now.stamp(), now.minusDays(1).stamp(), now.minusDays(44).stamp()), times(999))
        assertEquals(1, times(0).size)
        assertEquals(2, times(7).size)
    }

    @Test fun sourcesAreFixedAndOnlyRequestedPackageChangesAcrossRestart() {
        val sources = call("GET", "/api/sources").getJSONArray("items").objects()
        assertEquals(9, sources.size)
        assertEquals(pkg, sources.single { it.getBoolean("installed") }.getString("package"))
        val after = call("PUT", "/api/sources", obj("package" to pkg, "enabled" to false)).getJSONArray("items").objects()
        assertEquals(8, after.count { it.getBoolean("enabled") })
        assertFalse(Store(file).isSourceEnabled(pkg))
        call("PUT", "/api/sources", obj("package" to pkg, "enabled" to true))
        assertTrue(store.isSourceEnabled(pkg))
    }

    @Test fun importPreviewCancelAndConfirmRefreshTheChosenPeriod() {
        assertFalse(call("GET", "/api/import").getBoolean("ready"))
        val data = backup(backupRow(1, now.stamp())).toString()
        store.loadImport(data)
        assertTrue(call("GET", "/api/import").getBoolean("ready"))
        assertFalse(call("DELETE", "/api/import").getBoolean("ready"))
        call("PUT", "/api/connection", obj("code" to code()))
        store.loadImport(data)
        val preview = call("GET", "/api/import")
        val card = preview.getJSONArray("cards").objects().single()
        assertEquals(setOf("key", "name", "last4", "count", "registered_mode", "by_mode"), card.keys().asSequence().toSet())
        assertEquals(setOf("rules", "personal"), card.getJSONObject("by_mode").keys().asSequence().toSet())
        val result = call("POST", "/api/import", choices(card.getString("key")))
        assertEquals(1, result.getInt("added"))
        assertEquals(0, result.getInt("skipped"))
        assertEquals(listOf(true to today().withDayOfMonth(1)), refreshes)
        assertFalse(call("GET", "/api/import").getBoolean("ready"))
    }

    @Test fun allRoutesRejectMalformedJsonWithoutLeakingItOrSchedulingWork() {
        for (route in listOf("GET /api/status", "GET /api/cards", "POST /api/cards", "PUT /api/cards/1",
            "DELETE /api/cards/1", "POST /api/cards/unknown/forget", "GET /api/payments?days=45",
            "PUT /api/payments/1", "POST /api/payments/reset", "POST /api/payments/undo",
            "GET /api/rules", "PUT /api/rules", "POST /api/memory/forget",
            "POST /api/evening", "PUT /api/start", "PUT /api/connection", "DELETE /api/connection",
            "POST /api/retry", "GET /api/sources", "PUT /api/sources", "GET /api/import",
            "POST /api/import", "DELETE /api/import")) {
            val (method, path) = route.split(' ')
            for (body in listOf("{\"code\":\"${code()}\"", "[]", "{테스트가게", "{} garbage")) reject(method, path, body)
        }
        assertEquals(0, evenings)
        assertTrue(refreshes.isEmpty())
    }

    @Test fun missingIdsPackagesAndUnsupportedPathsReturn404() {
        reject("GET", "/api/unknown", null, 404)
        reject("POST", "/api/status", null, 404)
        for (id in listOf("123", "-1", "0", "oops", "999999999999999999999999999999")) {
            reject("PUT", "/api/cards/$id", card().toString(), 404)
            reject("DELETE", "/api/cards/$id", null, 404)
            reject("PUT", "/api/payments/$id", """{"share":"shared"}""", 404)
        }
        reject("PUT", "/api/sources", """{"package":"unknown","enabled":true}""", 404)
        reject("POST", "/api/cards/unknown/forget", """{"issuer":"신한카드","last4":"1234"}""", 404)
        store.loadImport(backup(backupRow(1, now.stamp())).toString())
        reject("POST", "/api/import", choices("other").toString(), 404)
    }

    @Test fun invalidFieldsDoNotChangeStoredValues() {
        val id = store.saveCard(card())
        val payment = store.ingest(notice(""), "sms", now).paymentId!!
        val before = file.readText()
        for (bad in listOf(card(mode = "unknown"), card(last4 = "123"), card(last4 = "1234567812345678"),
            card(last4 = "1234 5678 1234 5678"),
            card(name = "  "), card().put("keywords", JSONArray()))) {
            reject("POST", "/api/cards", bad.toString())
            reject("PUT", "/api/cards/$id", bad.toString())
        }
        reject("POST", "/api/cards", card().toString())
        reject("POST", "/api/cards/unknown/forget", """{"issuer":"잘못된 카드","last4":"12"}""")
        reject("PUT", "/api/payments/$payment", """{"share":"held"}""")
        reject("PUT", "/api/payments/$payment", """{"share":"shared","remember":"false"}""")
        reject("GET", "/api/payments?days=abc", null)
        reject("PUT", "/api/rules", """{"solo":[true]}""")
        reject("POST", "/api/memory/forget", "{}")
        reject("PUT", "/api/start", """{"start_date":"2026-02-29"}""")
        reject("PUT", "/api/connection", """{"code":"SB1.invalid"}""")
        reject("PUT", "/api/sources", obj("package" to pkg, "enabled" to "yes").toString())
        reject("POST", "/api/import", choices().toString())
        store.loadImport(backup(backupRow(1, now.stamp())).toString())
        reject("POST", "/api/import", choices(mode = "invalid").toString())
        reject("POST", "/api/import", """{"cards":[]}""")
        assertEquals(before, file.readText())
    }
}
