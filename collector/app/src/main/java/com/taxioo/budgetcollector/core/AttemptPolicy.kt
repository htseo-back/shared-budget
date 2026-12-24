package com.taxioo.budgetcollector.core

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

object StoreState {
    const val OK = "ok"
    const val LOGIN = "login_required"
    const val BLOCKED = "blocked"
    const val LAYOUT = "layout_changed"
    const val NOT_READY = "not_ready"
    const val DISABLED = "disabled"
    val values = setOf(OK, LOGIN, BLOCKED, LAYOUT, NOT_READY, DISABLED)
}
data class StoreStatus(
    val enabled: Boolean, val state: String, val pauseUntil: Instant? = null,
    val lastOkAt: Instant? = null, val openedOn: LocalDate? = null, val openedCount: Int = 0,
    val note: String = "",
)
data class PaymentAttempt(val count: Int = 0, val last: Instant? = null, val dateMisses: Int = 0) {
    fun missed(source: String) = count >= AttemptPolicy.MAX_ATTEMPTS || isOrderShop(source) && dateMisses >= 2
}

class AttemptPolicy(private val clock: Clock = Clock.systemUTC()) {
    companion object {
        const val WINDOW_DAYS = 35L
        const val MAX_ATTEMPTS = 6
    }
    fun expired(payment: Payment) = expired(payment.paidAt.toInstant())
    fun expired(paidAt: Instant) = clock.instant().isAfter(paidAt.plus(Duration.ofDays(WINDOW_DAYS)))
    fun unreadable(paidAt: Instant, attemptCount: Int) = attemptCount > 0 && expired(paidAt)
    fun deviceReady(lastScreenLockedAt: Instant?) = lastScreenLockedAt == null ||
        !clock.instant().isBefore(lastScreenLockedAt.plus(Duration.ofHours(1)))
    fun eligible(payment: Payment, status: StoreStatus, lastAttempt: Instant?, dateMisses: Int = 0, attemptCount: Int = 0): Boolean {
        val now = clock.instant()
        val store = StoreMatcher.storeOf(payment.merchant) ?: return false
        if (!StoreMatcher.shop(store).supported || !status.enabled || status.state in setOf(StoreState.DISABLED, StoreState.NOT_READY)) return false
        if (PaymentAttempt(attemptCount, lastAttempt, dateMisses).missed(store)) return false
        if (expired(payment) || now.isBefore(payment.paidAt.toInstant().plus(Duration.ofMinutes(10)))) return false
        val hours = if (attemptCount < 3) 1L else 6L
        if (lastAttempt != null && now.isBefore(lastAttempt.plus(Duration.ofHours(hours)))) return false
        if (status.pauseUntil != null && now.isBefore(status.pauseUntil)) return false
        return status.openedOn != now.atZone(SEOUL).toLocalDate() || status.openedCount < 12
    }
    fun nextPayment(pending: List<Payment>, statuses: Map<String, StoreStatus>, attempts: Map<String, PaymentAttempt>): Payment? =
        pending.filter { payment ->
            val source = StoreMatcher.storeOf(payment.merchant) ?: return@filter false
            val attempt = attempts[payment.id] ?: PaymentAttempt()
            eligible(payment, statuses[source] ?: return@filter false, attempt.last, attempt.dateMisses, attempt.count)
        }.minWithOrNull(compareBy<Payment> { attempts[it.id]?.count ?: 0 }
            .thenByDescending { it.paidAt.toInstant() }.thenBy { it.id })
    fun pauseUntil(state: String): Instant? = when (state) {
        StoreState.LOGIN -> clock.instant().plus(Duration.ofHours(6))
        StoreState.BLOCKED -> clock.instant().plus(Duration.ofHours(24))
        StoreState.LAYOUT -> clock.instant().plus(Duration.ofHours(1))
        else -> null
    }
    // Product names say "GAP인증", "KC인증", ...: only the wording of a verification screen means blocked.
    private val verificationWords = listOf("보안문자", "자동입력", "비정상", "본인인증", "휴대폰인증", "휴대전화인증", "문자인증",
        "간편인증", "추가인증", "보안인증", "인증번호", "인증하기", "인증요청", "인증필요", "인증이필요", "인증후", "인증을", "인증해")
    private fun verification(label: String): Boolean {
        val text = compact(label)
        return text == "인증" || verificationWords.any { it in text }
    }
    fun classify(root: ScreenNode?, expected: String): String {
        val labels = root?.texts().orEmpty()
        if (labels.any { expected.isNotBlank() && it.contains(expected) }) return StoreState.OK
        if (labels.any(::verification)) return StoreState.BLOCKED
        if (labels.any { "로그인" in it }) return StoreState.LOGIN
        return StoreState.LAYOUT
    }
}
