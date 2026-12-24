package com.taxioo.sharedbudget.core

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class SharedRulesTest {
    private val date = LocalDate.of(2026, 12, 14) // 월요일
    private val noon = date.atTime(12, 0)
    private fun classify(name: String, amount: Long = 12_000, mode: String? = "rules", evening: Boolean = false,
                         at: LocalDateTime = noon, day: WorkDay? = null) =
        SharedRules.classify(mode, name, amount, at, evening = evening, workDay = day)

    @Test fun cardsWithoutModeAreNotEligible() {
        assertNull(classify("롯데마트", mode = null))
        assertNull(classify("배민", mode = "invalid"))
    }

    @Test fun personalModeOverridesGrocerySoloMemoryAndOnlineButAsksAboutDelivery() {
        for (name in listOf("롯데마트", "쿠팡", "약국", "네이버페이", "식당")) {
            assertEquals(name, ShareDecision("personal", "personal_card"), classify(name, mode = "personal"))
        }
        for (name in SharedRules.DELIVERY) {
            assertEquals(name, ShareDecision("review", "personal_card_delivery"), classify(name, mode = "personal"))
        }
    }

    @Test fun rulesModeGroceryAndWowCoupangAreShared() {
        for (name in listOf("롯데마트 테스트점", "이마트", "노브랜드", "롯데프레시", "GS THE FRESH", "쿠 팡")) {
            assertEquals(name, ShareDecision("shared", "grocery"), classify(name))
        }
        assertEquals(ShareDecision("personal", "cvs_small"), classify("이마트24", 9_900))
        for (name in listOf("쿠팡 와우 멤버십", "쿠팡멤버쉽", "쿠팡와우", "Coupang WOW membership")) {
            assertEquals(name, ShareDecision("shared", "wow_membership"), classify(name))
        }
    }

    @Test fun soloDefaultsAndCustomListsNormalizeWhitespaceAndCase() {
        for (name in SharedRules.SOLO) assertEquals(name, ShareDecision("personal", "solo"), classify("$name 테스트점"))
        assertEquals(ShareDecision("personal", "solo"), SharedRules.classify("rules", "My Gym", 1000, noon, solo = listOf("mygym")))
        assertEquals(ShareDecision("shared", "grocery"), SharedRules.classify("rules", "동네 청과", 1000, noon, grocery = listOf("동네청과")))
        assertEquals("abc", SharedRules.normalize(" A\tB\u00a0C "))
    }

    @Test fun rulesModeDeliveryAndWowEatsRemainSharedEvenDuringWork() {
        for (name in SharedRules.DELIVERY) {
            assertEquals(name, ShareDecision("shared", "delivery"), classify(name))
            assertEquals(name, ShareDecision("shared", "delivery"), classify(name, evening = true))
        }
    }

    @Test fun exactMerchantMemoryPrecedesOnlineAndWorkButNotGroceryOrSolo() {
        fun memory(name: String, share: String) = MerchantMemory(SharedRules.normalize(name), name, share, "2026-12-14T12:00:00+09:00")
        val memories = listOf(memory("식당", "shared"), memory("네이버페이", "personal"), memory("롯데마트", "personal"), memory("약국", "shared"))
            .associateBy { it.key }
        fun decision(name: String) = SharedRules.classify("rules", name, 12000, noon, memory = memories, evening = true)
        assertEquals(ShareDecision("shared", "memory"), decision("식 당"))
        assertEquals(ShareDecision("personal", "memory"), decision("네이버페이"))
        assertEquals(ShareDecision("shared", "grocery"), decision("롯데마트"))
        assertEquals(ShareDecision("personal", "solo"), decision("약국"))
        assertEquals(ShareDecision("personal", "work"), decision("다른 식당"))
    }

    @Test fun onlineRemainsReviewDuringWork() {
        for (name in SharedRules.ONLINE) {
            assertEquals(name, ShareDecision("review", "online"), classify(name))
            assertEquals(name, ShareDecision("review", "online"), classify(name, evening = true))
        }
    }

    @Test fun paymentServiceNamesRemainOnlineWithWhitespaceAndCaseVariants() {
        for (name in listOf("토스페이", "토스 페이먼츠_가게", "나이스페이", "나이스 페이먼츠",
            "NICE 페이먼츠", "nicepay", "카카오 페이")) {
            assertEquals(name, ShareDecision("review", "online"), classify(name))
            assertEquals(name, ShareDecision("review", "online"), classify(name, evening = true))
        }
    }

    @Test fun ordinaryStoreNamesDoNotMatchPaymentServices() {
        for (name in listOf("이삭토스트 OO점", "나이스 치킨", "카카오 카페", "카카오T 택시")) {
            assertEquals(name, ShareDecision("held", "work"), classify(name))
            assertEquals(name, ShareDecision("personal", "work"), classify(name, evening = true))
            assertEquals(name, ShareDecision("review", "unknown"),
                classify(name, at = date.atTime(20, 0), evening = true))
        }
    }

    @Test fun cuMatchesOnlyEnglishPrefixOrKoreanName() {
        for (name in listOf("CU", "cu 테스트점", "Cu테스트점", " CU\u00a0테스트점 ", "씨유 테스트점", "편의점 씨유 테스트점")) {
            assertEquals(name, ShareDecision("personal", "cvs_small"), classify(name, 9_900))
            assertEquals(name, ShareDecision("personal", "cvs_small"),
                classify(name, 9_900, at = date.atTime(20, 0), evening = true))
            assertEquals(name, ShareDecision("held", "work"), classify(name, 10_000))
        }
    }

    @Test fun cuInsideEnglishMerchantNameDoesNotMakeItAConvenienceStore() {
        for (name in listOf("La Cucina", "Trattoria Cucina", "FOCUS COFFEE")) {
            assertEquals(name, ShareDecision("held", "work"), classify(name, 9_900))
            assertEquals(name, ShareDecision("personal", "work"), classify(name, 9_900, evening = true))
            assertEquals(name, ShareDecision("review", "unknown"),
                classify(name, 9_900, at = date.atTime(20, 0), evening = true))
        }
    }

    @Test fun storePaymentsWaitUntilEveningAndThenUseWorkBeforeUnknown() {
        assertEquals(ShareDecision("held", "work"), classify("식당"))
        assertEquals(ShareDecision("personal", "work"), classify("식당", evening = true))
        assertEquals(ShareDecision("held", "work"), classify("식당", at = date.atTime(20, 0)))
        assertEquals(ShareDecision("review", "unknown"), classify("식당", at = date.atTime(20, 0), evening = true))
        for (name in SharedRules.CVS) {
            assertEquals(name, ShareDecision("personal", "cvs_small"), classify(name, 9_900))
            assertEquals(name, ShareDecision("held", "work"), classify(name, 12_000))
            assertEquals(name, ShareDecision("review", "unknown"), classify(name, 12_000, at = date.atTime(20, 0), evening = true))
            assertEquals(name, ShareDecision("held", "work"), classify(name, 10_000))
        }
    }

    @Test fun missingRecordsUseWeekdaysAndHolidaysButOfficeOnWeekendStillCounts() {
        val fallback = SharedRules.workSchedule(date, null)
        assertEquals("fallback", fallback.source)
        assertEquals(listOf(WorkWindow(date.atTime(8, 0), date.atTime(19, 0))), fallback.windows)
        assertEquals(fallback, SharedRules.workSchedule(date, WorkDay(date, "none")))
        assertEquals("off", SharedRules.workSchedule(date, null, setOf(date)).source)
        for (weekend in listOf(date.minusDays(1), date.minusDays(2))) {
            assertTrue(SharedRules.workSchedule(weekend, null).windows.isEmpty())
            assertEquals("flex", SharedRules.workSchedule(weekend, WorkDay(weekend, "office", weekend.atTime(9, 0), weekend.atTime(17, 0))).source)
        }
        assertFalse(fallback.windows.single().contains(date.atTime(7, 59)))
        assertTrue(fallback.windows.single().contains(date.atTime(8, 0)))
        assertFalse(fallback.windows.single().contains(date.atTime(19, 0)))
    }

    @Test fun officeEndIsAtLeastNineteenAndInProgressUsesNineteen() {
        val early = WorkDay(date, "office", date.atTime(8, 4), date.atTime(17, 4))
        assertEquals(date.atTime(19, 0), SharedRules.workSchedule(date, early).windows.single().end)
        val late = early.copy(end = date.atTime(20, 30))
        assertEquals(date.atTime(20, 30), SharedRules.workSchedule(date, late).windows.single().end)
        val ongoing = early.copy(kind = "in_progress", end = null)
        assertEquals(date.atTime(19, 0), SharedRules.workSchedule(date, ongoing).windows.single().end)
        assertEquals(ShareDecision("personal", "work"), classify("식당", evening = true, at = date.atTime(18, 30), day = early))
        assertEquals(ShareDecision("personal", "work"), classify("식당", evening = true, at = date.atTime(20, 0), day = late))
    }

    @Test fun remoteAndAllDayLeaveHaveNoWorkWindow() {
        val office = WorkDay(date, "office", date.atTime(9, 0), date.atTime(18, 0))
        for (day in listOf(office.copy(kind = "remote"), office.copy(leaves = listOf(WorkLeave(allDay = true))),
            WorkDay(date, "none", leaves = listOf(WorkLeave(allDay = true))))) {
            assertEquals(WorkSchedule(date, "off", emptyList()), SharedRules.workSchedule(date, day))
            assertEquals(ShareDecision("review", "unknown"), classify("식당", evening = true, day = day))
            assertEquals(ShareDecision("personal", "cvs_small"), classify("CU", 9_900, evening = true, day = day))
        }
    }

    @Test fun hourlyLeaveIsSubtractedIncludingOverlapsAndFallback() {
        val leaves = listOf(WorkLeave(start = date.atTime(11, 0), end = date.atTime(13, 0)),
            WorkLeave(start = date.atTime(12, 0), end = date.atTime(14, 0)),
            WorkLeave(start = date.atTime(18, 0), end = date.atTime(23, 0)))
        val day = WorkDay(date, "office", date.atTime(9, 0), date.atTime(18, 0), leaves)
        assertEquals(listOf(WorkWindow(date.atTime(9, 0), date.atTime(11, 0)), WorkWindow(date.atTime(14, 0), date.atTime(18, 0))),
            SharedRules.workSchedule(date, day).windows)
        assertEquals(ShareDecision("review", "unknown"), classify("식당", evening = true, day = day))
        assertEquals(ShareDecision("personal", "work"), classify("식당", evening = true, at = date.atTime(14, 0), day = day))
        assertFalse(SharedRules.workSchedule(date, WorkDay(date, "none", leaves = leaves)).windows.any { it.contains(noon) })
    }

    @Test fun cancellationFollowsNearestOriginalIncludingPendingAndUserChoices() {
        val original = SharePayment(1, 7, 12000, "식 당", noon)
        val cancel = original.copy(id = 9, merchant = "식당", at = noon.plusDays(2), cancel = true)
        for (share in listOf("review", "held", "shared", "personal")) {
            assertEquals(ShareDecision(share, "cancel_follow"), SharedRules.followCancellation(cancel, listOf(original),
                mapOf(1L to ShareDecision(share, "user", "user"))))
        }
        val recent = original.copy(id = 2, at = noon.plusDays(1))
        assertEquals("shared", SharedRules.followCancellation(cancel, listOf(original, recent),
            mapOf(1L to ShareDecision("personal", "solo"), 2L to ShareDecision("shared", "user", "user"))).share)
    }

    @Test fun cancellationDoesNotMatchWrongCardAmountMerchantFutureOrOlderThanNinetyDays() {
        val original = SharePayment(1, 7, 12000, "식당", noon)
        val cancel = original.copy(id = 2, at = noon.plusDays(90), cancel = true)
        val decisions = mapOf(1L to ShareDecision("shared", "grocery"))
        assertEquals("shared", SharedRules.followCancellation(cancel, listOf(original), decisions).share)
        for (candidate in listOf(original.copy(cardId = 8), original.copy(amount = 1), original.copy(merchant = "다른가게"),
            original.copy(at = noon.minusSeconds(1)), original.copy(at = cancel.at.plusSeconds(1)), original.copy(cancel = true))) {
            assertEquals("review", SharedRules.followCancellation(cancel, listOf(candidate), decisions).share)
        }
        assertEquals(ShareDecision("review", "cancel_follow"), SharedRules.followCancellation(cancel, emptyList(), decisions))
    }

    @Test fun alarmsAndOffsetPaymentsUseSeoulRegardlessOfDeviceZone() {
        val utcBefore = date.atTime(11, 59).atZone(ZoneOffset.UTC)
        assertEquals(date.atTime(21, 0), SharedRules.nextEvening(utcBefore).toLocalDateTime())
        assertEquals(date.plusDays(1).atTime(21, 0), SharedRules.nextEvening(utcBefore.plusMinutes(1)).toLocalDateTime())
        assertEquals(noon, SharedRules.seoulTime("2026-12-14T03:00:00Z"))
        assertEquals(noon, SharedRules.seoulTime("2026-12-14 12:00"))
    }
}
