package com.taxioo.sharedbudget.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

data class ShareDecision(val share: String, val rule: String, val by: String = "rule")
data class MerchantMemory(val key: String, val merchant: String, val share: String, val updatedAt: String)
data class WorkLeave(val allDay: Boolean = false, val start: LocalDateTime? = null, val end: LocalDateTime? = null)
data class WorkDay(
    val date: LocalDate, val kind: String, val start: LocalDateTime? = null, val end: LocalDateTime? = null,
    val leaves: List<WorkLeave> = emptyList(), val readAt: String? = null,
)
data class WorkWindow(val start: LocalDateTime, val end: LocalDateTime) {
    fun contains(at: LocalDateTime) = at >= start && at < end
}
data class WorkSchedule(val date: LocalDate, val source: String, val windows: List<WorkWindow>)
data class SharePayment(
    val id: Long, val cardId: Long, val amount: Long, val merchant: String?, val at: LocalDateTime,
    val cancel: Boolean = false,
)

/** Android/저장소/네트워크와 독립적인 분류와 서울 시간 계산. */
object SharedRules {
    val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
    val GROCERY = listOf("롯데마트", "이마트", "노브랜드", "롯데프레시", "GS THE FRESH", "GS더프레시", "쿠팡")
    val SOLO = listOf("병원", "의원", "약국", "치과", "SKT", "KT", "LG U+", "넥슨", "테니스")
    val DELIVERY = listOf("배달의민족", "우아한형제들", "배민", "쿠팡이츠", "요기요", "coupangeats")
    // 일반 가게 이름(토스트·나이스 치킨·카카오 카페)과 겹치지 않게 결제 서비스명을 쓴다.
    val ONLINE = listOf("네이버페이", "지마켓", "G마켓", "Gmarket", "옥션", "11번가", "카카오페이", "토스페이", "토스페이먼츠",
        "KCP", "이니시스", "나이스페이", "NICE페이먼츠", "NICEPAY", "다날", "KG모빌리언스", "페이코", "NHN한국사이버결제")
    val CVS = listOf("GS25", "CU", "씨유", "세븐일레븐", "이마트24")

    fun normalize(name: String?): String = name.orEmpty().filterNot { it.isWhitespace() || Character.isSpaceChar(it) }
        .lowercase(Locale.ROOT)

    fun seoulTime(value: String): LocalDateTime {
        val text = value.replace(' ', 'T')
        return runCatching { OffsetDateTime.parse(text).atZoneSameInstant(SEOUL).toLocalDateTime() }
            .getOrElse { LocalDateTime.parse(text) }
    }

    fun nextEvening(now: ZonedDateTime): ZonedDateTime {
        val local = now.withZoneSameInstant(SEOUL)
        val tonight = local.toLocalDate().atTime(21, 0).atZone(SEOUL)
        return if (tonight > local) tonight else tonight.plusDays(1)
    }

    fun workSchedule(date: LocalDate, day: WorkDay?, holidays: Set<LocalDate> = emptySet()): WorkSchedule {
        val record = day?.takeIf { it.date == date }
        if (record?.leaves?.any { it.allDay } == true || record?.kind == "remote") {
            return WorkSchedule(date, "off", emptyList())
        }
        val evening = date.atTime(19, 0)
        val flex = record?.kind in setOf("office", "in_progress") && record?.start != null
        val base = if (flex) {
            WorkWindow(record!!.start!!, if (record.kind == "office") maxOf(record.end ?: evening, evening) else evening)
        } else {
            if (date.dayOfWeek in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) || date in holidays) {
                return WorkSchedule(date, "off", emptyList())
            }
            WorkWindow(date.atTime(8, 0), evening)
        }
        var windows = listOf(base).filter { it.start < it.end }
        for (leave in record?.leaves.orEmpty()) {
            val start = leave.start ?: continue
            val end = leave.end ?: continue
            if (end <= start) continue
            windows = windows.flatMap { w ->
                if (end <= w.start || start >= w.end) listOf(w)
                else listOf(WorkWindow(w.start, minOf(start, w.end)), WorkWindow(maxOf(end, w.start), w.end))
                    .filter { it.start < it.end }
            }
        }
        return WorkSchedule(date, if (flex) "flex" else "fallback", windows)
    }

    fun classify(
        mode: String?, merchant: String?, amount: Long, at: LocalDateTime,
        grocery: List<String> = emptyList(), solo: List<String> = emptyList(),
        memory: Map<String, MerchantMemory> = emptyMap(), evening: Boolean = false,
        workDay: WorkDay? = null, holidays: Set<LocalDate> = emptySet(),
    ): ShareDecision? {
        if (mode !in setOf("rules", "personal")) return null
        val name = normalize(merchant)
        fun matches(list: List<String>) = list.any { normalize(it).let { key -> key.isNotEmpty() && key in name } }
        val delivery = matches(DELIVERY)
        if (mode == "personal") return if (delivery) ShareDecision("review", "personal_card_delivery")
            else ShareDecision("personal", "personal_card")
        val membership = ("쿠팡" in name || "coupang" in name) &&
            listOf("멤버십", "멤버쉽", "membership", "와우", "wow").any { it in name } && !delivery
        // 이마트24와 쿠팡이츠/와우는 더 넓은 '이마트'/'쿠팡' 장보기 키워드에서 제외한다.
        val groceries = (GROCERY + grocery).any { keyword ->
            val key = normalize(keyword)
            key.isNotEmpty() && key in name && !(key == "이마트" && "이마트24" in name) &&
                !(key == "쿠팡" && (delivery || membership))
        }
        if (groceries) return ShareDecision("shared", "grocery")
        if (membership) return ShareDecision("shared", "wow_membership")
        if (matches(SOLO + solo)) return ShareDecision("personal", "solo")
        if (delivery) return ShareDecision("shared", "delivery")
        memory[name]?.let { return ShareDecision(it.share, "memory") }
        if (matches(ONLINE)) return ShareDecision("review", "online")
        if (evening && workSchedule(at.toLocalDate(), workDay, holidays).windows.any { it.contains(at) }) {
            return ShareDecision("personal", "work")
        }
        val convenienceStore = CVS.any {
            val key = normalize(it)
            if (key == "cu") name.startsWith(key) else key in name
        }
        if (amount < 10_000 && convenienceStore) return ShareDecision("personal", "cvs_small")
        return if (evening) ShareDecision("review", "unknown") else ShareDecision("held", "work")
    }

    /** 취소 시각 이전의 같은 카드·금액·가게 승인 중 가장 가까운 90일 이내 승인만 따른다. */
    fun followCancellation(cancel: SharePayment, originals: List<SharePayment>, decisions: Map<Long, ShareDecision>): ShareDecision {
        val original = originals.asSequence().filter {
            !it.cancel && it.cardId == cancel.cardId && it.amount == cancel.amount &&
                normalize(it.merchant) == normalize(cancel.merchant) && it.at <= cancel.at &&
                it.at >= cancel.at.minusDays(90)
        }.maxWithOrNull(compareBy<SharePayment> { it.at }.thenBy { it.id })
        return ShareDecision(original?.let { decisions[it.id]?.share } ?: "review", "cancel_follow")
    }
}
