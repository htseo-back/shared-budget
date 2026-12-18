package com.taxioo.budgetcollector

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.taxioo.budgetcollector.core.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class FlexFailure(val message: String) {
    TAB_MISSING("하단 탭을 찾지 못함"),
    WORK_ROW_MISSING("근무 줄을 찾지 못함"),
    UNSAFE("안전 검사에 막힘"),
    UNAVAILABLE("보이지 않거나 비활성 상태"),
    TAP_REFUSED("클릭과 터치 모두 거절됨"),
    PERIOD_TIMEOUT("근무 목록 대기 시간 초과"),
}

/** Only fixed messages and step numbers; never attach an exception or screen to diagnostics. */
object Diagnostics {
    const val SCREEN_LOCKED_MESSAGE = "화면 잠금 때문에 쇼핑 앱을 열지 못했어요. 이 폰의 화면 잠금을 '없음'이나 '밀어서 잠금 해제'로 바꿔 주세요."
    @Volatile var message = "연결 코드를 넣고 접근성을 켜 주세요."
    @Volatile var steps: List<String> = emptyList()
    @Synchronized fun step(number: Int, success: Boolean, reason: FlexFailure? = null) {
        val result = when {
            success -> "성공"
            reason == null -> "실패"
            else -> "실패(${reason.message})"
        }
        steps = (steps + "${number}단계 $result").takeLast(20)
    }
}
object CollectorCoordinator {
    private val busy = AtomicBoolean(false)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun request(context: Context, dryRun: Boolean = false) {
        if (!busy.compareAndSet(false, true)) { Diagnostics.message = "이미 확인하고 있어요."; return }
        val app = context.applicationContext
        val store = Store(app)
        val connection = store.connection()
        if (connection == null) {
            Diagnostics.message = if (store.disconnected()) "연결 코드가 끊겼어요" else "웹앱에서 만든 수집 폰 연결 코드를 넣어 주세요."
            busy.set(false); return
        }
        Diagnostics.steps = emptyList()
        try { Cycle(app, store, connection, dryRun).start() }
        catch (_: Exception) { Diagnostics.message = "확인을 시작하지 못했어요."; busy.set(false) }
    }

    /** One cycle owns both the screen and wake lock until flex, shopping, and reporting finish. */
    private class Cycle(context: Context, val store: Store, val connection: ConnectionCode, val dryRun: Boolean) {
        private val api = Api(connection)
        private val finished = AtomicBoolean(false)
        private val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BudgetCollector:check")
        private var flexTried = false
        private var pendingCount = 0
        private fun current() = store.connection()?.let {
            it.url == connection.url && it.token == connection.token && it.key == connection.key
        } == true
        private fun finish() {
            if (!finished.compareAndSet(false, true)) return
            if (wake.isHeld) wake.release()
            busy.set(false)
        }
        private fun failure(e: Exception) {
            if (current() && e is ApiFailure && e.disconnected) store.disconnect()
            Diagnostics.message = if (e is ApiFailure) e.message.orEmpty() else "확인을 마치지 못했어요. 잠시 뒤 다시 확인해 주세요."
        }
        fun start() {
            // Up to two bounded screen runs plus the existing RPC timeouts.
            wake.acquire(330000)
            io.execute {
                try { flexThenShopping() } catch (e: Exception) { failure(e); finish() }
            }
        }
        private fun flexThenShopping() {
            if (!current()) { finish(); return }
            val due = store.flexAttemptDue() || (dryRun && store.enabled(CollectorSources.FLEX))
            if (!due || !AttemptPolicy().deviceReady(store.lastScreenLockedAt())) { shopping(); return }
            val service = CollectorService.active
            if (service == null) {
                store.state(CollectorSources.FLEX, StoreState.NOT_READY, "접근성을 켜 주세요")
                shopping(); return
            }
            flexTried = true
            Diagnostics.message = "flex에서 내 근무 기록을 확인하고 있어요."
            main.post {
                if (!current() || CollectorService.active !== service || !store.enabled(CollectorSources.FLEX)) {
                    io.execute { shopping() }; return@post
                }
                try {
                    if (!dryRun) store.attemptedFlex()
                    service.collectWorkDays { result ->
                        io.execute {
                            try {
                                if (current() && store.enabled(CollectorSources.FLEX)) {
                                    if (result.screenLocked) {
                                        Diagnostics.message = Diagnostics.SCREEN_LOCKED_MESSAGE
                                    } else if (result.days != null && result.state == StoreState.OK) {
                                        if (dryRun) Diagnostics.message = "flex 길찾기와 근무 기록을 확인했어요. 장부에는 보내지 않았어요."
                                        else {
                                            val saved = api.putWorkDays(result.days)
                                            if (current() && store.enabled(CollectorSources.FLEX)) {
                                                if (saved) {
                                                    store.state(CollectorSources.FLEX, StoreState.OK)
                                                    Diagnostics.message = "장부에 근무 기록을 보냈어요."
                                                } else {
                                                    store.state(CollectorSources.FLEX, StoreState.LAYOUT, "근무 기록 일부를 저장하지 못했어요")
                                                    Diagnostics.message = "근무 기록 일부를 저장하지 못했어요. 다음 시도 시간에 다시 확인할게요."
                                                }
                                            }
                                        }
                                    } else {
                                        store.state(CollectorSources.FLEX, result.state, statusMessage(result.state, CollectorSources.FLEX))
                                        Diagnostics.message = statusMessage(result.state, CollectorSources.FLEX)
                                    }
                                }
                            } catch (e: Exception) {
                                if (current()) store.state(CollectorSources.FLEX, StoreState.NOT_READY, "장부에 근무 기록을 보내지 못했어요")
                                failure(e)
                            }
                            // The service callback arrives only after home/lock and releasing its run.
                            shopping()
                        }
                    }
                } catch (e: Exception) {
                    io.execute { failure(e); shopping() }
                }
            }
        }
        private fun shopping() {
            if (!current()) { finish(); return }
            try {
                if (!flexTried) Diagnostics.message = "장부에서 기다리는 결제를 확인하고 있어요."
                val pending = api.pendingPayments()
                if (!current()) { finish(); return }
                store.remember(pending)
                pendingCount = pending.size
                val policy = AttemptPolicy()
                val deviceReady = policy.deviceReady(store.lastScreenLockedAt())
                val next = if (!deviceReady) null else pending.firstOrNull { payment ->
                    val source = StoreMatcher.storeOf(payment.merchant)
                    source != null && policy.eligible(payment, store.status(source), store.lastAttempt(payment))
                }
                val service = CollectorService.active
                if (service == null || next == null) {
                    if (!flexTried) Diagnostics.message = when {
                        !deviceReady -> Diagnostics.SCREEN_LOCKED_MESSAGE
                        service == null -> "접근성을 켜 주면 수집할 수 있어요."
                        else -> "지금 확인할 결제가 없어요. 잠시 뒤 다시 확인할게요."
                    }
                    reportAndFinish(); return
                }
                val source = StoreMatcher.storeOf(next.merchant)!!
                main.post {
                    if (!current() || CollectorService.active !== service || !store.enabled(source)) {
                        io.execute { reportAndFinish() }; return@post
                    }
                    try {
                        service.collect(next, source, dryRun) { result ->
                            io.execute {
                                try {
                                    if (current() && store.enabled(source)) handleReceipt(next, source, result)
                                } catch (e: Exception) { failure(e) }
                                reportAndFinish()
                            }
                        }
                    } catch (e: Exception) { io.execute { failure(e); reportAndFinish() } }
                }
            } catch (e: Exception) { failure(e); finish() }
        }
        private fun handleReceipt(payment: Payment, source: String, result: CollectionResult) {
            if (result.screenLocked) {
                Diagnostics.message = Diagnostics.SCREEN_LOCKED_MESSAGE
            } else if (result.receipt != null && PaymentMatcher.matches(result.receipt, payment)) {
                if (dryRun) Diagnostics.message = "길찾기와 품목 합계를 확인했어요. 장부에는 보내지 않았어요."
                else {
                    val status = api.submit(payment, result.receipt)
                    if (!current() || !store.enabled(source)) return
                    when (status) {
                        "added", "duplicate" -> {
                            store.completed(payment); pendingCount--
                            store.state(source, StoreState.OK)
                            Diagnostics.message = "장부에 품목을 붙였어요."
                        }
                        "not_found" -> { store.completed(payment); pendingCount--; Diagnostics.message = "이미 정리되었거나 지난 결제예요." }
                        else -> {
                            store.state(source, StoreState.LAYOUT, "결제와 품목을 맞추지 못했어요")
                            Diagnostics.message = "결제와 품목을 맞추지 못했어요. 나중에 다시 확인할게요."
                        }
                    }
                }
            } else {
                store.state(source, result.state, statusMessage(result.state))
                Diagnostics.message = statusMessage(result.state)
            }
        }
        private fun reportAndFinish() {
            try {
                if (!dryRun && current()) api.report(Payloads.status("0.1.0", pendingCount, store.unreadable(),
                    store.statuses().mapValues {
                        if (CollectorService.active == null && it.value.enabled) it.value.copy(note = "접근성을 켜 주세요") else it.value
                    }, screenLocked = store.screenLocked()))
            } catch (e: Exception) { failure(e) } finally { finish() }
        }
    }

    fun statusMessage(state: String, source: String? = null): String {
        if (source == CollectorSources.FLEX) return when (state) {
            StoreState.LOGIN -> "flex 앱에서 로그인해 주세요."
            StoreState.BLOCKED -> "flex 앱에서 확인이 필요해요."
            StoreState.LAYOUT -> "근무 화면을 읽지 못했어요. 저녁 재시도 시간에 다시 확인할게요."
            StoreState.NOT_READY -> "flex 앱·접근성·장부 연결을 확인해 주세요."
            StoreState.DISABLED -> "꺼져 있어요"
            else -> "매일 20:30에 확인해요. 실패하면 20:45·21:00에 다시 확인해요."
        }
        return when (state) {
            StoreState.LOGIN -> "쇼핑 앱에서 로그인해 주세요. 6시간 뒤 다시 확인할게요."
            StoreState.BLOCKED -> "쇼핑 앱에서 확인이 필요해요. 하루 쉬고 다시 확인할게요."
            StoreState.LAYOUT -> "화면을 읽지 못했어요. 한 시간 뒤 다시 확인할게요."
            StoreState.NOT_READY -> "준비 중"
            StoreState.DISABLED -> "꺼져 있어요"
            else -> "확인할 수 있어요"
        }
    }
}
