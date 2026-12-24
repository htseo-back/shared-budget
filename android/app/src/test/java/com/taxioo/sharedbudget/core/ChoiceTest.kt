package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ChoiceTest : StoreFixture() {
    private var now = date.atTime(20, 59)

    @Before fun prepareChoices() {
        store = Store(file) { now }
        store.ensureStartDate(date)
        store.saveCard(card())
    }

    @Test fun resetRestoresOriginalRulesAndKeepsCardsAndSettingsAcrossRestart() {
        store.setStartDate("2026-12-10", date)
        store.setConnection(code())
        store.updateRules(obj("grocery" to JSONArray(listOf("가상 장터")), "solo" to JSONArray(listOf("가상 공방"))))
        val first = ingest("12/14 12:00", "테스트 가게")
        val sameShop = ingest("12/14 12:01", "테스트가게")
        val grocery = ingest("12/14 12:02", "가상 장터")
        val solo = ingest("12/14 12:03", "가상 공방")
        val original = items().map { it.toString() }
        val cards = store.cards().toString()
        val rules = store.rules(date).toString()

        store.updatePayment(first, "shared", remember = true)
        store.updatePayment(grocery, "personal", remember = true)
        store.updatePayment(solo, "shared")
        assertEquals("memory", item(sameShop).getString("rule"))
        assertEquals(3, status().getInt("chosen_count"))
        assertEquals(2, status().getInt("memory_count"))

        var changes = 0
        store.addListener { changes++ }
        val result = store.resetChoices()
        assertEquals(1, changes)
        assertEquals(3, result.getInt("payments"))
        assertEquals(2, result.getInt("shops"))

        fun checkRestored() {
            assertEquals(original, items().map { it.toString() })
            assertEquals(cards, store.cards().toString())
            assertEquals(rules, store.rules(date).toString())
            assertEquals(0, store.rules(date).getJSONArray("memory").length())
            val status = status()
            assertEquals("2026-12-10", status.getString("start_date"))
            assertTrue(status.getBoolean("connected"))
            assertEquals(0, status.getInt("chosen_count"))
            assertEquals(0, status.getInt("memory_count"))
        }
        checkRestored()
        store = Store(file) { now }
        checkRestored()
    }

    @Test fun resetIncludesHiddenChoicesButStatusAndUndoRespectStartDate() {
        val old = ingest("12/13 20:00", "테스트 가게")
        store.updatePayment(old, "shared", remember = true)
        val current = ingest("12/14 09:00", "테스트가게")
        store.setStartDate(date.toString(), date)
        assertEquals(0, status().getInt("chosen_count"))
        assertEquals(1, status().getInt("memory_count"))
        val before = file.readText()
        assertTrue(runCatching { store.undoChoice(old, forget = true) }.exceptionOrNull() is MissingItem)
        assertEquals(before, file.readText())

        val reset = store.resetChoices()
        assertEquals(1, reset.getInt("payments"))
        assertEquals(1, reset.getInt("shops"))
        val hidden = state().getJSONArray("payments").objects().single { it.getLong("id") == old }
        for (key in listOf("share", "rule", "by")) assertTrue(hidden.isNull(key))
        assertEquals("held", item(current).getString("share"))
        store = Store(file) { now }
        store.setStartDate("2026-12-13", date)
        assertEquals("rule", item(old).getString("by"))
    }

    @Test fun resetUsesEachPaymentsEveningAndLeavesUnrelatedRulesAlone() {
        store.updateRules(obj("grocery" to JSONArray(listOf("가상 장터"))))
        val today = ingest("12/14 12:00", "테스트 가게")
        val remembered = ingest("12/13 20:00", "테스트가게")
        val work = ingest("12/11 12:00", "가상 식당")
        val grocery = ingest("12/11 17:00", "가상 장터")
        val unrelated = ingest("12/11 12:01", "다른 가게")
        store.updatePayment(today, "shared", remember = true)
        store.updatePayment(work, "shared")
        store.updatePayment(grocery, "personal")
        assertEquals("memory", item(remembered).getString("rule"))
        store.resetChoices()
        assertEquals("held", item(today).getString("share"))
        assertEquals("review", item(remembered).getString("share"))
        assertEquals("personal", item(work).getString("share"))
        assertEquals("shared", item(grocery).getString("share"))
        assertEquals("held", item(unrelated).getString("share"))

        now = date.atTime(21, 0)
        store.updatePayment(today, "shared")
        assertEquals("personal", store.undoChoice(today, forget = false).getString("share"))
    }

    @Test fun resetAndUndoReturnCancellationsToTheirOriginalPayment() {
        val original = ingest("12/14 12:00", "가상 가게")
        val following = ingest("12/14 12:01", "가상 가게", cancel = true)
        val overridden = ingest("12/14 12:02", "가상 가게", cancel = true)
        store.updatePayment(original, "shared")
        store.updatePayment(overridden, "personal")
        assertEquals("shared", item(following).getString("share"))
        assertEquals(2, store.resetChoices().getInt("payments"))
        for (id in listOf(following, overridden)) {
            assertEquals("held", item(id).getString("share"))
            assertEquals("cancel_follow", item(id).getString("rule"))
        }
        store.updatePayment(original, "personal")
        store.updatePayment(overridden, "shared")
        val undone = store.undoChoice(overridden, forget = true)
        assertEquals("cancel_follow", undone.getString("rule"))
        assertEquals("personal", undone.getString("share"))
        assertEquals(item(overridden).toString(), undone.toString())
        assertEquals("user", item(original).getString("by"))
    }

    @Test fun undoForgetsOnlyMatchingShopAndPreservesOtherManualChoices() {
        val first = ingest("12/14 12:00", "테스트 가게")
        val matching = ingest("12/14 12:01", "테스트가게")
        val manual = ingest("12/14 12:02", "테스트가게")
        val other = ingest("12/14 12:03", "다른 가게")
        store.updatePayment(first, "shared", remember = true)
        store.updatePayment(manual, "personal")
        store.updatePayment(other, "personal", remember = true)
        val kept = store.undoChoice(first, forget = false)
        assertEquals("memory", kept.getString("rule"))
        assertEquals("shared", kept.getString("share"))
        assertEquals("memory", item(matching).getString("rule"))
        assertEquals(2, status().getInt("memory_count"))

        store.updatePayment(first, "personal")
        val undone = store.undoChoice(first, forget = true)
        assertEquals("held", undone.getString("share"))
        assertEquals("held", item(matching).getString("share"))
        assertEquals("user", item(manual).getString("by"))
        assertEquals("personal", item(manual).getString("share"))
        assertEquals("다른가게", store.rules(date).getJSONArray("memory").objects().single().getString("key"))
        assertEquals(2, status().getInt("chosen_count"))
    }
}
