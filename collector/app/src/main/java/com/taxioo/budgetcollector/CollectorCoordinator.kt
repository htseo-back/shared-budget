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
    fun step(number: Int, success: Boolean, reason: FlexFailure? = null) = record(number, success, reason?.message)
    fun shopFailure(number: Int, step: Step?, result: CollectionResult) {
        val reason = when {
            result.screenLocked -> "화면 잠김"
            result.state == StoreState.LOGIN -> "로그인 필요"
            result.state == StoreState.BLOCKED -> "앱에서 확인 필요"
            result.state == StoreState.DISABLED -> "가게 꺼짐"
            result.dateMissing -> "결제에 맞는 주문 없음"
            step is Step.Launch -> "앱을 열지 못함"
            step is Step.FindRow -> "주문을 하나로 확인하지 못함"
            step is Step.ReadDetail -> "품목과 결제 합계를 확인하지 못함"
            step is Step.VerifyOrderList -> "주문 목록을 확인하지 못함"
            else -> "안전하게 다음 화면을 열지 못함"
        }
        record(number, false, reason)
    }
    @Synchronized private fun record(number: Int, success: Boolean, reason: String?) {
        val result = when {
            success -> "성공"
            reason == null -> "실패"
            else -> "실패($reason)"
        }
        steps = (steps + "${number}단계 $result").takeLast(20)
    }
}
object CollectorCoordinator {
    private val busy = AtomicBoolean(false)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private fun testSuccess(result: CollectionResult): String {
        val receipt = result.receipt ?: return ""
        val count = receipt.lines.count { it.kind == "item" }
        val photos = if (isOrderShop(receipt.source)) " 사진 ${result.photos.size}/${count}장." else ""
        return "길찾기와 품목 합계를 확인했어요.$photos 장부에는 보내지 않았어요."
    }

    /** Local route only. Never start a Cycle, read a connection, or call an RPC here. */
    fun requestShopTest(context: Context, source: String) {
        if (!hasShopTest(source)) { Diagnostics.message = "길찾기 시험을 지원하지 않는 가게예요."; return }
        if (!busy.compareAndSet(false, true)) { Diagnostics.message = "이미 확인하고 있어요."; return }
        val app = context.applicationContext
        val name = StoreMatcher.shop(source).label
        Diagnostics.steps = emptyList()
        Diagnostics.message = "$name 길찾기를 확인하고 있어요."
        main.post {
            var wake: PowerManager.WakeLock? = null
            fun finish(message: String) {
                Diagnostics.message = message
                wake?.let { if (it.isHeld) it.release() }
                busy.set(false)
            }
            try {
                val service = CollectorService.active
                if (service == null) { finish("$name 1단계 실패(접근성을 켜 주세요)"); return@post }
                wake = app.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BudgetCollector:shopTest")
                    .apply { acquire(Recipes.maxRunMs(source) + 1000) }
                service.collectShopTest(source) { result ->
                    val last = Diagnostics.steps.lastOrNull() ?: "1단계 실패(시험을 시작하지 못함)"
                    result.photos.forEach(ProductPhoto::clear)
                    finish(when {
                        source == "11st" && result.dateMissing -> "11번가 주문 목록까지 열었어요. 최근 6개월 주문이 없어 상세는 확인하지 못했어요."
                        result.receipt != null && result.state == StoreState.OK ->
                            "$name ${testSuccess(result)}" + if (Store(app).endRest(source)) " 쉬던 수집도 다시 시작해요." else ""
                        else -> "$name $last"
                    })
                }
            } catch (_: Exception) { finish("$name 1단계 실패(시험을 시작하지 못함)") }
        }
    }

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
        private var pending = emptyList<Payment>()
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
            // Order deadline includes photos. Allow four base RPCs, three photo batches with a retry, and cleanup.
            wake.acquire(Recipes.MAX_RUN_MS + Recipes.MAX_ORDER_RUN_MS + (4 + PhotoUpload.MAX_CALLS) * 30000L + 30000L)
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
                store.startOverAfterUpdate(BuildConfig.VERSION_CODE)
                if (!flexTried) Diagnostics.message = "장부에서 기다리는 결제를 확인하고 있어요."
                pending = api.pendingPayments()
                if (!current()) { finish(); return }
                store.remember(pending)
                val policy = AttemptPolicy()
                val deviceReady = policy.deviceReady(store.lastScreenLockedAt())
                val next = if (!deviceReady) null else policy.nextPayment(pending, store.statuses(), store.attempts())
                val service = CollectorService.active
                if (service == null || next == null) {
                    if (!flexTried) Diagnostics.message = when {
                        !deviceReady -> Diagnostics.SCREEN_LOCKED_MESSAGE
                        service == null -> "접근성을 켜 주면 수집할 수 있어요."
                        else -> "지금 확인할 결제가 없어요. 잠시 뒤 다시 확인할게요."
                    }
                    reportAndFinish(); return
                }
                if (!dryRun && !store.ledgerReady()) {
                    if (api.photosReady(next)) store.setLedgerReady()
                    else {
                        Diagnostics.message = "장부에 사진 표가 아직 없어 기다리고 있어요. Supabase에서 새 schema.sql을 실행해 주세요."
                        reportAndFinish(); return
                    }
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
                                finally { result.photos.forEach(ProductPhoto::clear) }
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
            } else if (result.otherOrder) {
                Diagnostics.message = "열어 본 주문과 결제가 일치하지 않아요."
            } else if (result.dateMissing && isOrderShop(source)) {
                val count = if (dryRun) 0 else store.dateMiss(payment)
                val range = if (source == "naverpay") "결제 시각 전후 한 시간 안에" else "같은 날짜에"
                Diagnostics.message = if (count >= 2) "$range 주문이 두 번 모두 없어 이 결제는 직접 입력해 주세요."
                    else "$range 주문이 없어 나중에 한 번 더 확인할게요."
            } else if (result.receipt != null && PaymentMatcher.matches(result.receipt, payment)) {
                if (dryRun) Diagnostics.message = testSuccess(result)
                else {
                    val ledger = PaymentMatcher.forLedger(result.receipt, payment)
                    val status = api.submit(payment, ledger)
                    if (!current() || !store.enabled(source)) return
                    if (status in setOf("added", "duplicate", "not_found")) {
                        store.completed(payment)
                        pending = pending.filterNot { it.id == payment.id }
                    }
                    when (status) {
                        "added", "duplicate" -> {
                            store.state(source, StoreState.OK)
                            val saved = PhotoUpload.send(status, result.photos) { batch ->
                                if (!current() || !store.enabled(source)) return@send null
                                try { api.putPhotos(payment, ledger, batch) }
                                catch (e: ApiFailure) {
                                    if (e.disconnected && current()) store.disconnect()
                                    if (e.missing || e.disconnected) null else throw e
                                }
                            }
                            Diagnostics.message = "장부에 품목을 붙였어요." + if (saved > 0) " 사진 ${saved}장도 보냈어요." else ""
                        }
                        "not_found" -> Diagnostics.message = "이미 정리되었거나 지난 결제예요."
                        else -> {
                            Diagnostics.message = "결제와 품목을 맞추지 못했어요. 나중에 다시 확인할게요."
                        }
                    }
                }
            } else if (result.paymentOnly) {
                Diagnostics.message = "이 결제에 맞는 품목을 확인하지 못했어요."
            } else {
                store.state(source, result.state, statusMessage(result.state))
                Diagnostics.message = statusMessage(result.state)
            }
        }
        private fun reportAndFinish() {
            try {
                if (!dryRun && current()) {
                    val missed = store.missedIds(pending)
                    api.report(Payloads.status(BuildConfig.VERSION_NAME, pending.size, store.unreadable() + missed.size,
                        store.statuses().mapValues {
                            if (CollectorService.active == null && it.value.enabled) it.value.copy(note = "접근성을 켜 주세요") else it.value
                        }, screenLocked = store.screenLocked(), missed = missed))
                }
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
