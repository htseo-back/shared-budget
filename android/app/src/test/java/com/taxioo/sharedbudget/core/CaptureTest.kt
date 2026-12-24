package com.taxioo.sharedbudget.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CaptureTest : StoreFixture() {
    private val now = date.atTime(12, 0)
    private fun hints() = store.cards().getJSONArray("unknown").objects()

    @Test fun onlyPaymentFactsAndLastFourDigitsPersist() {
        store.saveCard(card())
        val text = "[Web발신]\n" + notice(merchant = "테스트가게 승인번호87654321") +
            "\n1234-****-****-1234 누적987,654원"
        assertEquals("added", store.ingest(text, "sms", now).status)
        val saved = file.readText()
        for (part in listOf("[Web발신]", "홍*동", "87654321", "****", "987,654", "일시불", "\"raw\"", "\"balance\"")) {
            assertFalse(saved.contains(part))
        }
        val row = state().getJSONArray("payments").getJSONObject(0)
        assertEquals(setOf("id", "paid_at", "amount", "merchant", "cancel", "card_id", "source",
            "import_ref", "share", "rule", "by", "dedupe_key"), row.keys().asSequence().toSet())
        assertTrue(row.getString("merchant").contains("테스트가게"))
        assertEquals("1234", state().getJSONArray("cards").getJSONObject(0).getString("last4"))
        assertEquals(now.stamp(), status().getString("last_captured_at"))
        assertFalse(File(file.path + ".tmp").exists())
    }

    @Test fun unregisteredCardStoresHintOnlyAndRegistrationClearsIt() {
        repeat(2) {
            val result = store.ingest(notice(merchant = "미등록가게"), "noti", now.plusMinutes(it.toLong()))
            assertEquals(IngestResult("unknown_card"), result)
        }
        store = Store(file)
        assertTrue(items().isEmpty())
        assertTrue(status().isNull("last_captured_at"))
        assertFalse(file.readText().contains("미등록가게"))
        assertEquals(0, state().getJSONArray("payments").length())
        val hint = hints().single()
        assertEquals(setOf("issuer", "last4", "count", "last_seen"), hint.keys().asSequence().toSet())
        assertEquals("신한카드", hint.getString("issuer"))
        assertEquals("1234", hint.getString("last4"))
        assertEquals(2, hint.getInt("count"))
        store.saveCard(card("5678"))
        assertEquals(1, hints().size)
        store.saveCard(card())
        assertTrue(hints().isEmpty())
        assertTrue(items().isEmpty())
    }

    @Test fun unregisteredListKeepsTenMostRecentCards() {
        val issuers = listOf("신한", "현대", "삼성", "우리", "비씨", "국민", "농협", "롯데", "하나", "기업", "씨티")
        issuers.forEachIndexed { i, issuer ->
            store.ingest(notice().replace("신한", issuer), "noti", now.plusMinutes(i.toLong()))
        }
        assertEquals(10, hints().size)
        assertEquals("씨티카드", hints().first().getString("issuer"))
        assertFalse(hints().any { it.getString("issuer") == "신한카드" })
    }

    @Test fun digitsDistinguishCardsAndNoDigitsRequireASingleIssuerMatch() {
        store.saveCard(card())
        assertEquals("added", store.ingest(notice(last4 = null), "noti", now).status)
        store.saveCard(card("5678", "personal", "테스트 두 번째 카드"))
        assertEquals("unknown_card", store.ingest(notice(last4 = null), "sms", now).status)
        val a = store.ingest(notice(merchant = "롯데마트"), "noti", now)
        val b = store.ingest(notice(merchant = "롯데마트", last4 = "5678"), "sms", now)
        assertEquals("테스트 카드", item(a.paymentId!!).getString("card_name"))
        assertEquals("shared", item(a.paymentId!!).getString("share"))
        assertEquals("테스트 두 번째 카드", item(b.paymentId!!).getString("card_name"))
        assertEquals("personal", item(b.paymentId!!).getString("share"))
        assertEquals(3, items().size)
    }

    @Test fun merchantIsNotAnIssuerKeywordAndCardsWithoutKeywordsCanMatchDigits() {
        store.saveCard(card(keywords = "롯데"))
        assertEquals("unknown_card", store.ingest(notice(merchant = "롯데마트"), "sms", now).status)
        store.saveCard(card("5678", keywords = null))
        assertEquals("added", store.ingest(notice(last4 = "5678"), "sms", now).status)
        assertEquals("unknown_card", store.ingest(notice(last4 = null), "sms", now).status)
    }

    @Test fun crossSourceFiveMinuteMatchPairsOnlyOnceAndSurvivesRestart() {
        store.saveCard(card())
        val first = store.ingest(notice(), "noti", now)
        val sms = store.ingest(notice("12/14 12:05", "테스트가게 본점"), "sms", now.plusMinutes(5))
        assertEquals(IngestResult("duplicate", first.paymentId), sms)
        store = Store(file)
        assertEquals(sms, store.ingest(notice("12/14 12:05", "테스트가게 본점"), "sms", now.plusMinutes(5)))
        assertEquals("duplicate", store.ingest(notice(), "noti", now).status)
        assertEquals("added", store.ingest(notice("12/14 12:03"), "sms", now.plusMinutes(3)).status)
        assertEquals(2, items().size)
    }

    @Test fun sameSourceAndAmountWithinFiveMinutesDoesNotCollapseDistinctPurchases() {
        store.saveCard(card())
        val first = ingest("12/14 12:00")
        val second = ingest("12/14 12:01")
        assertNotEquals(first, second)
        assertEquals(2, status().getInt("pending"))
        for (minute in listOf("00", "01")) {
            val result = store.ingest(notice("12/14 12:$minute", "롯데마트"), "sms", now)
            assertEquals("duplicate", result.status)
        }
        assertEquals(2, items().size)
    }

    @Test fun repeatedTextWithoutTimeOnlyMatchesWithinTenMinutesEvenAcrossSourcesAndRestart() {
        store.saveCard(card())
        val text = notice("")
        val first = store.ingest(text, "noti", now)
        store = Store(file)
        for ((minutes, source) in listOf(2L to "noti", 10L to "sms")) {
            assertEquals(IngestResult("duplicate", first.paymentId), store.ingest(text, source, now.plusMinutes(minutes)))
        }
        assertEquals("added", store.ingest(text, "noti", now.plusMinutes(11)).status)
        assertEquals(2, items().size)
    }

    @Test fun sameMinuteUsesNormalizedMerchantWithoutLosingTheNextPurchase() {
        store.saveCard(card())
        val first = store.ingest(notice(merchant = "TEST 가게"), "noti", now)
        val duplicate = IngestResult("duplicate", first.paymentId)
        assertEquals(duplicate, store.ingest(notice(merchant = "test가게"), "noti", now))
        assertEquals(duplicate, store.ingest(notice(merchant = "Test 가게"), "sms", now))
        assertEquals("added", store.ingest(notice("12/14 12:01", "test가게"), "sms", now).status)
        assertEquals("added", store.ingest(notice(merchant = "TEST 가게", cancel = true), "noti", now).status)
        assertEquals(3, items().size)
    }

    @Test fun cancellationDifferentMerchantAndSixMinuteGapAreSeparatePayments() {
        store.saveCard(card())
        store.ingest(notice(), "sms", now)
        for (text in listOf(notice(cancel = true), notice(merchant = "다른가게"), notice("12/14 12:06"),
            notice().replace("12,000", "11,000"))) {
            assertEquals("added", store.ingest(text, "noti", now).status)
        }
        assertEquals("duplicate", store.ingest(notice(merchant = ""), "noti", now).status)
        assertEquals(5, items().size)
    }

    @Test fun ignoresBankAdsUnknownSourcesAndIrrelevantMessages() {
        store.saveCard(card())
        for (text in listOf(null, " ", "안녕하세요", "[광고]" + notice(), "신한카드 자동이체 1,000원 잔액2,000원")) {
            assertEquals("ignored", store.ingest(text, "sms", now).status)
        }
        assertEquals("ignored", store.ingest(notice(), "import", now).status)
        assertEquals("ignored", store.ingest(notice(), "other", now).status)
        assertTrue(hints().isEmpty())
        assertTrue(items().isEmpty())
        assertFalse(store.isSourceEnabled("invalid.package"))
        assertEquals(9, Store.SOURCES.size)
        for (pkg in Store.SOURCES.keys) assertTrue(store.isSourceEnabled(pkg))
    }

    @Test fun unreadableFileIsPreservedWithoutPartiallyLoadingData() {
        store.saveCard(card())
        val broken = state().put("work_days", "invalid").toString()
        file.writeText(broken)
        store = Store(file)
        assertEquals(broken, File(file.path + ".broken").readText())
        assertEquals(0, status().getInt("card_count"))
        assertTrue(items().isEmpty())
    }

    @Test fun hiddenCountCoversOnlyRecentWeekAndSurvivesRestart() {
        val current = nowSeoul()
        store.noteHidden(current.minusDays(8))
        store.noteHidden(current.minusDays(6))
        store.noteHidden(current)
        store = Store(file)
        assertEquals(2, status().getInt("hidden_count"))
    }
}
