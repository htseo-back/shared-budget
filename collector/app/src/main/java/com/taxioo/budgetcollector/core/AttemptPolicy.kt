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
class AttemptPolicy(private val clock: Clock = Clock.systemUTC()) {
    fun expired(payment: Payment) = expired(payment.paidAt.toInstant())
    fun expired(paidAt: Instant) = clock.instant().isAfter(paidAt.plus(Duration.ofDays(3)))
    fun unreadable(paidAt: Instant, attemptCount: Int) = attemptCount > 0 && expired(paidAt)
    fun deviceReady(lastScreenLockedAt: Instant?) = lastScreenLockedAt == null ||
        !clock.instant().isBefore(lastScreenLockedAt.plus(Duration.ofHours(1)))
    fun eligible(payment: Payment, status: StoreStatus, lastAttempt: Instant?): Boolean {
        val now = clock.instant()
        val store = StoreMatcher.storeOf(payment.merchant) ?: return false
        if (!StoreMatcher.shop(store).supported || !status.enabled || status.state in setOf(StoreState.DISABLED, StoreState.NOT_READY)) return false
        if (expired(payment) || now.isBefore(payment.paidAt.toInstant().plus(Duration.ofMinutes(10)))) return false
        if (lastAttempt != null && now.isBefore(lastAttempt.plus(Duration.ofHours(1)))) return false
        if (status.pauseUntil != null && now.isBefore(status.pauseUntil)) return false
        return status.openedOn != now.atZone(SEOUL).toLocalDate() || status.openedCount < 12
    }
    fun pauseUntil(state: String): Instant? = when (state) {
        StoreState.LOGIN -> clock.instant().plus(Duration.ofHours(6))
        StoreState.BLOCKED -> clock.instant().plus(Duration.ofHours(24))
        StoreState.LAYOUT -> clock.instant().plus(Duration.ofHours(1))
        else -> null
    }
    fun classify(root: ScreenNode?, expected: String): String {
        val labels = root?.texts().orEmpty()
        if (labels.any { expected.isNotBlank() && it.contains(expected) }) return StoreState.OK
        if (labels.any { s -> listOf("보안문자", "자동입력", "비정상", "인증").any { it in s } }) return StoreState.BLOCKED
        if (labels.any { "로그인" in it }) return StoreState.LOGIN
        return StoreState.LAYOUT
    }
}
