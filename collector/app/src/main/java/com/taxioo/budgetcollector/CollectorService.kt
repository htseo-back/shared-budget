package com.taxioo.budgetcollector

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.taxioo.budgetcollector.core.*
import java.time.OffsetDateTime
import java.time.YearMonth
import kotlin.random.Random

data class CollectionResult(val receipt: Receipt? = null, val state: String = StoreState.LAYOUT,
    val screenLocked: Boolean = false, val dateMissing: Boolean = false, val otherOrder: Boolean = false,
    val paymentOnly: Boolean = false, val photos: List<ProductPhoto> = emptyList()) {
    override fun toString() = "CollectionResult(redacted)"
}
class WorkCollectionResult(val days: List<WorkDay>? = null, val state: String = StoreState.LAYOUT, val screenLocked: Boolean = false)
class CollectorService : AccessibilityService() {
    companion object {
        const val WAKE_ID = "wake_id"
        @Volatile var active: CollectorService? = null; private set
    }
    private val handler = Handler(Looper.getMainLooper())
    private interface ActiveRun {
        val wakeId: Long
        fun start()
        fun cancel(screenLocked: Boolean = false)
    }
    private var run: ActiveRun? = null
    override fun onServiceConnected() { active = this; CollectorScheduler.schedule(this) }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* Read a fresh tree at each recipe step. */ }
    override fun onInterrupt() { run?.cancel() }
    override fun onDestroy() {
        run?.cancel()
        if (active === this) active = null
        super.onDestroy()
    }
    fun collect(payment: Payment, source: String, dryRun: Boolean, done: (CollectionResult) -> Unit) {
        if (run != null) { done(CollectionResult()); return }
        val task = RecipeRun(payment, source, dryRun, done)
        run = task
        task.prepare()
    }
    fun collectShopTest(source: String, done: (CollectionResult) -> Unit) {
        if (run != null || !hasShopTest(source)) { done(CollectionResult()); return }
        val task = RecipeRun(null, source, dryRun = true, done = done)
        run = task
        task.prepare()
    }
    fun readyToCollect(wakeId: Long) { run?.takeIf { it.wakeId == wakeId }?.start() }
    fun wakeFailed(wakeId: Long) { run?.takeIf { it.wakeId == wakeId }?.cancel(screenLocked = true) }
    fun collectWorkDays(done: (WorkCollectionResult) -> Unit) {
        if (run != null) { done(WorkCollectionResult()); return }
        val task = FlexRun(done)
        run = task
        task.prepare()
    }
    private inner class RecipeRun(
        val payment: Payment?, val source: String, val dryRun: Boolean, val done: (CollectionResult) -> Unit,
    ) : ActiveRun {
        override val wakeId = SystemClock.elapsedRealtimeNanos()
        private val store = Store(this@CollectorService)
        private val connection = if (payment != null) store.connection() else null
        private val orderRoute = isOrderShop(source)
        private val previousAttempts = payment?.let(store::attemptCount) ?: 0
        private val candidates = CandidateGuard()
        private val limit = Recipes.maxRunMs(source)
        private val steps = Recipes.forStore(source)
        private val packageName = StoreMatcher.shop(source).packageName
        private val buffer = DetailBuffer(source)
        private val eatsBuffer = if (source == "coupangeats") CoupangEatsDetailBuffer() else null
        private val policy = AttemptPolicy()
        private val startedAt = SystemClock.elapsedRealtime()
        private var started = false
        private var ended = false
        private var index = 0
        private var stepAt = startedAt
        private var scrolls = 0
        private val currentMonth = YearMonth.now(SEOUL)
        private var monthSteps = 0
        private var expectedMonth: YearMonth? = null
        private var closedPopups = 0
        private var retriedShortcut = false
        private var repeatedTaps = 0
        private var selectedAt: OffsetDateTime? = null
        private var capture: PhotoCapture? = null
        private var confirmed: Receipt? = null
        private val timeout = Runnable { endCaptureOrFail() }
        private val tick = Runnable { advance() }
        fun prepare() {
            handler.postDelayed(timeout, limit - 500)
            try {
                // The manual test starts in the foreground. Avoid WakeActivity's persistent wake state.
                if (payment == null) {
                    if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) cancel(screenLocked = true)
                    else start()
                    return
                }
                startActivity(Intent(this@CollectorService, WakeActivity::class.java)
                    .putExtra(WAKE_ID, wakeId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) { finish(CollectionResult()) }
        }
        override fun cancel(screenLocked: Boolean) = endCaptureOrFail(screenLocked)
        private fun endCaptureOrFail(screenLocked: Boolean = false) {
            val receipt = confirmed
            if (receipt == null) finish(CollectionResult(screenLocked = screenLocked))
            else capture?.finish() ?: finish(CollectionResult(receipt, StoreState.OK))
        }
        private fun collectPhotos(receipt: Receipt) {
            confirmed = receipt
            if (Build.VERSION.SDK_INT < 30 || !isOrderShop(source)) return endCaptureOrFail()
            val deadline = minOf(startedAt + limit - 500, SystemClock.elapsedRealtime() + Recipes.MAX_PHOTO_MS)
            try {
                capture = PhotoCapture(this@CollectorService, handler, receipt, deadline,
                    { !ended && active === this@CollectorService && allowed() }, ::snapshot) { photos ->
                    capture = null
                    finish(CollectionResult(receipt, StoreState.OK, photos = photos))
                }
                capture?.start()
            } catch (_: Exception) { endCaptureOrFail() }
        }
        override fun start() {
            if (started || ended) return
            if (!allowed()) { finish(CollectionResult(state = StoreState.DISABLED)); return }
            // Count only after waking unlocked, before opening the shop.
            if (payment != null) store.attempted(payment, source, countPayment = !dryRun)
            started = true
            handler.postDelayed(tick, 800)
        }
        private fun allowed(): Boolean {
            if (!store.enabled(source)) return false
            if (payment == null) return dryRun && hasShopTest(source)
            return connection != null &&
                store.connection()?.let { it.url == connection.url && it.key == connection.key && it.token == connection.token } == true
        }
        private fun snapshot(): ScreenSnapshot? {
            val root = rootInActiveWindow ?: return null
            if (root.packageName?.toString() != packageName) {
                @Suppress("DEPRECATION") root.recycle()
                return null
            }
            val step = steps.getOrNull(index)
            return ScreenSnapshot.read(root, detailSource = source.takeIf {
                source == "emart" || orderRoute && (step is Step.WaitFor && step.text == Recipes.ORDER_DETAIL || step is Step.ReadDetail)
            })
        }
        private fun later(delay: Long = 400) { handler.removeCallbacks(tick); handler.postDelayed(tick, delay) }
        private fun afterTap() = Random.nextLong(Recipes.MIN_TAP_DELAY_MS, Recipes.MAX_TAP_DELAY_MS + 1)
        private fun next(delay: Long = afterTap()) {
            Diagnostics.step(index + 1, true)
            index++; stepAt = SystemClock.elapsedRealtime(); scrolls = 0; closedPopups = 0
            if (index >= steps.size) finish(CollectionResult()) else later(delay)
        }
        private fun waiting(root: ScreenNode?, expected: String, timeoutMs: Long = 15000) {
            val state = policy.classify(root, expected)
            if (state == StoreState.LOGIN || state == StoreState.BLOCKED || SystemClock.elapsedRealtime() - stepAt >= timeoutMs)
                finish(CollectionResult(state = if (state == StoreState.OK) StoreState.LAYOUT else state))
            else later()
        }
        private fun advance() {
            if (ended) return
            if (!allowed() || SystemClock.elapsedRealtime() - startedAt >= limit - 500) { finish(CollectionResult()); return }
            try {
                when (val step = steps.getOrNull(index)) {
                    is Step.Launch -> {
                        val intent = this@CollectorService.packageManager.getLaunchIntentForPackage(step.packageName)
                        if (intent == null) finish(CollectionResult())
                        else { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)); next() }
                    }
                    is Step.Back -> { performGlobalAction(GLOBAL_ACTION_BACK); next() }
                    null -> finish(CollectionResult())
                    else -> snapshot().use { shot ->
                        if (shot == null) { waiting(null, ""); return@use }
                        if (orderRoute) { advanceOrder(shot, step); return@use }
                        if (isMart(source)) { advanceMart(shot, step); return@use }
                        val payment = this.payment ?: return@use finish(CollectionResult())
                        when (step) {
                            is Step.TapLabel -> {
                                val target = labelTarget(shot.root, step.label)
                                if (target != null && tap(shot, target, shot.root) { labelTarget(it, step.label) }) next()
                                else if (!closePopup(shot)) waiting(shot.root, step.label)
                            }
                            is Step.WaitFor -> {
                                if (shot.root.texts().any { it.contains(step.text) }) next(400)
                                else if (!closePopup(shot) && !repeatTap(Recipes.repeatTab(shot.root, steps, index)))
                                    waiting(shot.root, step.text, step.timeoutMs)
                            }
                            is Step.FindRow -> {
                                val match = RowFinder.find(shot.root, source, payment)
                                if (match != null && tap(shot, match.target, match.row, match = match)) next()
                                else if (scrolls < step.maxScrolls && scroll(shot)) { scrolls++; later(afterTap()) }
                                else waiting(shot.root, "")
                            }
                            is Step.ScrollForward -> {
                                if (scrolls < step.max && scroll(shot)) { scrolls++; later(afterTap()) } else next()
                            }
                            is Step.ReadDetail -> {
                                val parser = Recipes.parser(source)!!
                                val merged = if (eatsBuffer != null) eatsBuffer.append(shot.root) else buffer.append(shot.root)
                                val receipt = parser.parse(shot.root) ?: merged?.let(parser::parse)
                                if (receipt != null && PaymentMatcher.matches(receipt, payment) &&
                                    (merged ?: shot.root).texts().any { it.contains(step.untilText) }) {
                                    Diagnostics.step(index + 1, true)
                                    finish(CollectionResult(receipt, StoreState.OK))
                                } else if (scrolls < 5 && scroll(shot)) { scrolls++; later(afterTap()) }
                                else waiting(shot.root, "")
                            }
                            else -> finish(CollectionResult())
                        }
                    }
                }
            } catch (_: Exception) { finish(CollectionResult()) }
        }
        private fun page(root: ScreenNode): ScreenNode? =
            if (source == "emart") MartNavigation.emartScreen(root) else root

        private fun advanceMart(shot: ScreenSnapshot, step: Step) {
            val root = page(shot.root) ?: return waiting(shot.root.takeIf { MartNavigation.topWeb(it) == null }, "")
            if (source == "emart" && root.cls.endsWith("AlertDialog")) {
                val close = MartNavigation.alertClose(root)
                if (step is Step.TapLabel && closedPopups < 2 && close != null &&
                    tap(shot, close, root, touch = true, select = MartNavigation::alertClose)) {
                    closedPopups++
                    later(afterTap())
                } else waiting(root, "")
                return
            }
            when (step) {
                is Step.TapLabel -> {
                    val tab = MartNavigation.tab(root, source)
                    val bar = if (source == "emart") MartNavigation.emartBar(root) else null
                    if (tab != null && tap(shot, tab, bar ?: root, touch = true, overlay = bar != null) {
                            MartNavigation.tab(it, source) }) next()
                    else if (source != "lottemart" || !closePopup(shot)) waiting(root, "")
                }
                is Step.WaitFor -> {
                    val listStep = steps.getOrNull(index + 1) is Step.FindRow
                    val ready = if (listStep) MartNavigation.month(root, source, currentMonth) != null &&
                        MartNavigation.listReady(root, source) else MartNavigation.detail(root, source) != null
                    if (ready) { repeatedTaps = 0; next(if (listStep) Recipes.WEB_SETTLE_MS else 400) }
                    else if (!repeatTap(MartNavigation.repeatStep(root, source, steps, index)))
                        waiting(root, "", step.timeoutMs)
                }
                is Step.FindRow -> findMart(shot, root, step)
                is Step.ReadDetail -> {
                    val detail = MartNavigation.detail(root, source) ?: return waiting(root, "")
                    val parser = Recipes.parser(source) ?: return finish(CollectionResult())
                    val merged = if (source == "lottemart") buffer.append(detail) else null
                    val receipt = parser.parse(detail) ?: merged?.let(parser::parse)
                    if (receipt != null && sameOrderDate(selectedAt ?: return finish(CollectionResult()), receipt.purchasedAt)) {
                        // Both parsers require the payment total, a 26-digit ID and matching sums.
                        if (payment != null && !PaymentMatcher.matches(receipt, payment))
                            return finish(CollectionResult(otherOrder = true))
                        Diagnostics.step(index + 1, true)
                        finish(CollectionResult(receipt, StoreState.OK))
                    } else if (source == "lottemart" && scrolls < 5 && scroll(shot)) {
                        scrolls++
                        later(afterTap())
                    } else waiting(root, "")
                }
                else -> finish(CollectionResult())
            }
        }

        private fun findMart(shot: ScreenSnapshot, root: ScreenNode, step: Step.FindRow) {
            val shown = MartNavigation.month(root, source, currentMonth) ?: return waiting(root, "")
            if (!MartNavigation.listReady(root, source)) return waiting(root, "")
            val wanted = payment?.let { YearMonth.from(it.paidAt.atZoneSameInstant(SEOUL)) } ?: currentMonth
            val action = MartNavigation.monthAction(shown, wanted, currentMonth, monthSteps, expectedMonth,
                payment == null, MartNavigation.noPurchases(root, source))
            if (action == MartNavigation.MonthAction.WAIT) return waiting(root, "")
            if (action == MartNavigation.MonthAction.STOP) return finish(CollectionResult())
            if (action == MartNavigation.MonthAction.PREVIOUS) {
                if (candidates.started) return finish(CollectionResult())
                val previous = MartNavigation.previous(root, source) ?: return waiting(root, "")
                if (previous.label == step.previousMonth && tap(shot, previous, root, touch = true) {
                        if (MartNavigation.month(it, source, currentMonth) == shown &&
                            (payment != null || MartNavigation.noPurchases(it, source))) MartNavigation.previous(it, source) else null
                    }) {
                    expectedMonth = shown.minusMonths(1)
                    monthSteps++
                    scrolls = 0
                    stepAt = SystemClock.elapsedRealtime()
                    later(Recipes.WEB_SETTLE_MS)
                } else waiting(root, "")
                return
            }
            val match = MartNavigation.select(root, source, payment, previousAttempts, candidates)
            if (match != null && YearMonth.from(match.purchasedAt) == shown && SafeTap.onScreen(match.target, root)) {
                if (tap(shot, match.target, match.row, match = match, touch = true)) {
                    selectedAt = match.purchasedAt
                    next()
                } else waiting(root, "")
            } else if (match == null && candidates.started) finish(CollectionResult())
            else if (scrolls < step.maxScrolls && scrollToRow(shot, match)) { scrolls++; later(afterTap()) }
            else waiting(root, "")
        }

        /**
         * A WebView draws its buttons before they react, so an accepted tap can do nothing.
         * While the previous page is still open, go back to the step that taps it; that step checks its target again.
         */
        private fun repeatTap(back: Int?): Boolean {
            if (back == null || repeatedTaps >= 2 || SystemClock.elapsedRealtime() - stepAt < Recipes.WEB_REPEAT_MS) return false
            repeatedTaps++
            index = back; stepAt = SystemClock.elapsedRealtime(); scrolls = 0
            later()
            return true
        }
        /** Ads and event notices can appear over any page. While one is open, touch nothing but its close button. */
        private fun closeShopPopup(shot: ScreenSnapshot, step: Step): Boolean {
            val root = shot.root
            val ad = ShopNavigation.adArea(root, source)
            // The native Coupang start-up ad is closed by its own step below.
            if (isDateOnlyShop(source) && ad == null || !ShopNavigation.popupPresent(root, source)) return false
            val close = ShopNavigation.popupClose(root, source)
            if (closedPopups < 3 && close != null && tap(shot, close, ad ?: root, touch = true, overlay = ad != null) {
                    ShopNavigation.popupClose(it, source) }) {
                closedPopups++
                later(Recipes.WEB_SETTLE_MS)
            } else waiting(root, (step as? Step.TapLabel)?.label ?: Recipes.ORDER_LIST)
            return true
        }
        private fun advanceOrder(shot: ScreenSnapshot, step: Step) {
            val root = shot.root
            if (step !is Step.ReadDetail && closeShopPopup(shot, step)) return
            if (repeatTap(ShopNavigation.repeatStep(root, source, steps, index))) return
            when (step) {
                is Step.TapLabel -> {
                    if (step.label == Recipes.COUPANG_TAB && ShopNavigation.popupPresent(root, source)) {
                        val close = ShopNavigation.popupClose(root, source)
                        if (closedPopups < 2 && close != null && tap(shot, close, root) { ShopNavigation.popupClose(it, source) }) {
                            closedPopups++
                            later(afterTap())
                        } else waiting(root, step.label)
                        return
                    }
                    if (step.label == Recipes.NAVER_TAB && ShopNavigation.naverMy(root)) { next(400); return }
                    val target = ShopNavigation.target(root, source, step.label)
                    // All bottom tabs and the Naver Compose shortcut use native clicks.
                    if (target != null && tap(shot, target, root, touch = ShopNavigation.needsTouch(step.label)) {
                            ShopNavigation.target(it, source, step.label) }) next()
                    else waiting(root, step.label)
                }
                Step.VerifyOrderList -> {
                    if (ShopNavigation.orderList(root, source)) {
                        if (!isDateOnlyShop(source)) repeatedTaps = 0
                        next(Recipes.WEB_SETTLE_MS)
                        return
                    }
                    val state = policy.classify(root, "")
                    if (state == StoreState.LOGIN || state == StoreState.BLOCKED) {
                        finish(CollectionResult(state = state)); return
                    }
                    // Allow a WebView to settle before recovering from the promotion-page redirect.
                    if (source == "coupang" && !retriedShortcut && SystemClock.elapsedRealtime() - stepAt >= 5000) {
                        snapshot().use { fresh ->
                            if (fresh == null) { waiting(null, ""); return@use }
                            if (ShopNavigation.orderList(fresh.root, source)) { next(Recipes.WEB_SETTLE_MS); return@use }
                            if (!performGlobalAction(GLOBAL_ACTION_BACK)) { finish(CollectionResult()); return@use }
                            retriedShortcut = true
                            index-- // only the 주문내역 shortcut
                            stepAt = SystemClock.elapsedRealtime()
                            later(afterTap())
                        }
                    } else waiting(root, Recipes.ORDER_LIST)
                }
                is Step.FindRow -> findOrder(shot, step)
                Step.OpenCoupangDetail -> {
                    val label = Recipes.COUPANG_OPEN_DETAIL
                    val target = ShopNavigation.target(root, source, label)
                    if (target != null) {
                        if (tap(shot, target, root) { ShopNavigation.target(it, source, label) }) next()
                        else waiting(root, label)
                    } else if (scrolls < 5 && scroll(shot)) { scrolls++; later(afterTap()) }
                    else waiting(root, label)
                }
                is Step.WaitFor -> {
                    if (ShopNavigation.title(root, source, step.text)) {
                        next(if (isDateOnlyShop(source)) 400 else Recipes.WEB_SETTLE_MS)
                    } else waiting(root, step.text, step.timeoutMs)
                }
                is Step.ReadDetail -> {
                    // The complete WebView includes clipped items. Never buffer address fields.
                    if (!ShopNavigation.title(root, source, Recipes.ORDER_DETAIL) ||
                        root.nodes().none { it.label == step.untilText ||
                            source == "11st" && compact(it.label).startsWith(compact(step.untilText)) }) {
                        waiting(root, step.untilText); return
                    }
                    val receipt = Recipes.parser(source)?.parse(root)
                    val selected = selectedAt ?: return finish(CollectionResult())
                    if (receipt == null || !sameOrderDate(selected, receipt.purchasedAt)) {
                        finish(CollectionResult()); return
                    }
                    if (payment != null && !PaymentMatcher.matches(receipt, payment))
                        return finish(CollectionResult(otherOrder = true))
                    Diagnostics.step(index + 1, true)
                    collectPhotos(receipt)
                }
                else -> finish(CollectionResult())
            }
        }
        private fun sameOrderDate(selected: OffsetDateTime, actual: OffsetDateTime): Boolean {
            // The local test has no payment from which to infer the year of an old Naver order.
            if (source == "naverpay" && payment == null)
                return selected.month == actual.month && selected.dayOfMonth == actual.dayOfMonth
            return actual.toLocalDate() == selected.toLocalDate()
        }
        private fun checkDay(shot: ScreenSnapshot, orders: DatedOrders): CandidateGuard.State {
            if (!isDateOnlyShop(source) || payment == null) return CandidateGuard.State.READY
            val list = ShopNavigation.listContainer(shot.root, source) ?: return CandidateGuard.State.CHANGED
            val actions = shot.native(list)?.actionList ?: return CandidateGuard.State.CHANGED
            return orders.checkDay(payment, candidates,
                atStart = scrolls == 0 && actions.none { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD },
                atEnd = actions.none { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD })
        }
        private fun findOrder(shot: ScreenSnapshot, step: Step.FindRow) {
            val root = shot.root
            val orders = RowFinder.orders(root, source)
            if (orders == null || !ShopNavigation.orderList(root, source)) {
                waiting(root, Recipes.ORDER_LIST); return
            }
            if (source == "11st" && orders.empty && selectedAt == null) {
                if (payment == null) Diagnostics.step(index + 1, true)
                finish(CollectionResult(dateMissing = true))
                return
            }
            if (payment != null && !orders.contains(payment)) {
                if (candidates.started) return finish(CollectionResult())
                // Only a successfully read, descending list can prove absence. A scroll failure
                // or a scroll budget exhausted before reaching that date proves nothing.
                val list = ShopNavigation.listContainer(root, source)
                val atEnd = list?.let { shot.native(it) }?.actionList?.none {
                    it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } == true
                if (selectedAt == null && orders.confirmsMissing(payment, atEnd)) {
                    finish(CollectionResult(dateMissing = true))
                } else if (scrolls < step.maxScrolls && scroll(shot)) { scrolls++; later(afterTap()) }
                else waiting(root, Recipes.ORDER_LIST)
                return
            }
            when (checkDay(shot, orders)) {
                CandidateGuard.State.CHANGED -> return finish(CollectionResult())
                CandidateGuard.State.NEED_MORE -> {
                    if (scrolls < step.maxScrolls && scroll(shot)) { scrolls++; later(afterTap()) }
                    else waiting(root, Recipes.ORDER_LIST)
                    return
                }
                CandidateGuard.State.READY -> Unit
            }
            val turn = orders.turn(payment, previousAttempts, candidates)
            if (turn != 0) {
                if (scrolls < step.maxScrolls && scroll(shot, backward = turn < 0)) { scrolls++; later(afterTap()) }
                else waiting(root, Recipes.ORDER_LIST)
                return
            }
            val folded = orders.folded(payment, previousAttempts, candidates)
            if (folded != null) {
                if (ShopNavigation.rowVisible(root, source, folded.target)) {
                    if (unfolds < 3 && tap(shot, folded.target, folded.row, match = folded, touch = true)) {
                        unfolds++
                        candidates.unfolded(candidates.wanted(previousAttempts))
                        requestedRow = false
                        later(Recipes.WEB_SETTLE_MS)
                    } else waiting(root, Recipes.ORDER_LIST)
                } else if (scrolls < step.maxScrolls && scrollToRow(shot, folded)) { scrolls++; later(afterTap()) }
                else waiting(root, Recipes.ORDER_LIST)
                return
            }
            val match = orders.select(payment, previousAttempts, candidates) ?: return finish(CollectionResult())
            if (selectedAt != null && selectedAt != match.purchasedAt) return finish(CollectionResult())
            selectedAt = match.purchasedAt
            if (ShopNavigation.rowVisible(root, source, match.target)) {
                // Web buttons accept ACTION_CLICK but ignore it.
                if (tap(shot, match.target, match.row, match = match, touch = true)) next() else waiting(root, Recipes.ORDER_LIST)
            } else if (scrolls < step.maxScrolls && scrollToRow(shot, match)) { scrolls++; later(afterTap()) }
            else waiting(root, Recipes.ORDER_LIST)
        }
        private var requestedRow = false
        private var unfolds = 0
        private fun scrollToRow(shot: ScreenSnapshot, match: RowMatch?): Boolean {
            if (match == null || !isDateOnlyShop(source) && !isMart(source)) return scroll(shot)
            // Proving the end of a date can leave its first order above the visible area.
            if (!requestedRow) {
                requestedRow = true
                if (shot.native(match.target)?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id) == true)
                    return true
            }
            val bounds = match.target.bounds ?: return false
            val viewport = page(shot.root)?.bounds ?: return false
            return scroll(shot, backward = bounds.y < viewport.y)
        }
        private fun labelTarget(root: ScreenNode, label: String): ScreenNode? = SafeTap.labelTarget(root, label)
        private fun closePopup(shot: ScreenSnapshot): Boolean {
            if (closedPopups >= 2) return false
            fun close(root: ScreenNode) = root.nodes().firstOrNull { !SafeTap.adClose(it) && SafeTap.popupClose(it, root) }
            val node = close(shot.root) ?: return false
            if (!tap(shot, node, shot.root, select = ::close)) return false
            closedPopups++; later(afterTap()); return true
        }
        private fun tap(shot: ScreenSnapshot, target: ScreenNode, row: ScreenNode, match: RowMatch? = null, touch: Boolean = false,
                        overlay: Boolean = false, select: ((ScreenNode) -> ScreenNode?)? = null): Boolean {
            val scope = page(shot.root) ?: return false
            if (!SafeTap.onScreen(target, scope) || !SafeTap.allowed(target, scope)) return false
            val path = shot.path(target) ?: return false
            val rowPath = shot.path(row) ?: return false
            // Re-read before the action: a changed label/overlay must not reuse a stale target.
            return snapshot().use { fresh ->
                val node = fresh?.at(path) ?: return@use false
                val parent = fresh.at(rowPath) ?: return@use false
                val activePage = page(fresh.root) ?: return@use false
                if (node.label != target.label || node.clickable != target.clickable || node.viewId != target.viewId ||
                    node.bounds != target.bounds || !SafeTap.onScreen(node, activePage) || !SafeTap.allowed(node, activePage))
                    return@use false
                if (select != null && select(activePage) !== node) return@use false
                if (match != null) {
                    val matched = if (orderRoute) {
                        if (!isDateOnlyShop(source) && ShopNavigation.popupPresent(fresh.root, source) ||
                            !ShopNavigation.orderList(fresh.root, source) ||
                            !ShopNavigation.rowVisible(fresh.root, source, node)) return@use false
                        val orders = RowFinder.orders(fresh.root, source) ?: return@use false
                        if (checkDay(fresh, orders) != CandidateGuard.State.READY) return@use false
                        orders.folded(payment, previousAttempts, candidates)
                            ?: orders.select(payment, previousAttempts, candidates)
                    } else if (isMart(source)) {
                        if (MartNavigation.month(activePage, source, currentMonth) != YearMonth.from(match.purchasedAt))
                            return@use false
                        MartNavigation.select(activePage, source, payment, previousAttempts, candidates)
                    } else payment?.let { RowFinder.find(fresh.root, source, it) }
                    if (matched == null || match.purchasedAt != matched.purchasedAt) return@use false
                    // Baemin orders share a flat container; only the exact matched detail button identifies the order.
                    if (matched.target !== node || (source != "baemin" && matched.row !== parent)) return@use false
                }
                val native = fresh.native(node) ?: return@use false
                if (!native.isVisibleToUser || !native.isEnabled) return@use false
                val bounds = node.bounds ?: return@use false
                val metrics = resources.displayMetrics
                if (bounds.x !in 0 until metrics.widthPixels || bounds.y !in 0 until metrics.heightPixels) return@use false
                if (node.clickable && !touch) return@use native.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                // An ad or a fixed bar covers the page behind it; its row is then the whole ad or bar.
                if (!SafeTap.coordinateAllowed(node, parent, if (overlay) parent else activePage)) return@use false
                val pathGesture = Path().apply { moveTo(bounds.x.toFloat(), bounds.y.toFloat()) }
                dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(pathGesture, 0, 60)).build(), null, null)
            }
        }
        private fun scroll(shot: ScreenSnapshot, backward: Boolean = false): Boolean {
            val root = page(shot.root) ?: return false
            val area = if (isMart(source) && steps[index] is Step.ReadDetail)
                MartNavigation.detail(root, source) ?: return false else root
            val node = if (orderRoute) ShopNavigation.scrollContainer(root, source, steps[index])
                else if (!isMart(source) && steps[index] is Step.FindRow) RowFinder.deliveryList(root, source)
                else area.nodes().lastOrNull { it.scrollable && !it.checkable && !it.editable && it.visible &&
                    (source != "emart" || it === root || it === MartNavigation.list(root, source)) }
            val native = node?.let { shot.native(it) } ?: return false
            return native.isVisibleToUser && native.isEnabled && native.isScrollable &&
                native.performAction(if (backward) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
        fun finish(result: CollectionResult) {
            if (ended) return
            ended = true
            handler.removeCallbacks(tick); handler.removeCallbacks(timeout)
            buffer.clear()
            eatsBuffer?.clear()
            if (result.receipt == null && !result.otherOrder && !(payment == null && result.dateMissing)) {
                if (hasShopTest(source)) Diagnostics.shopFailure(index + 1, steps.getOrNull(index), result)
                else Diagnostics.step(index + 1, false)
            }
            performGlobalAction(GLOBAL_ACTION_HOME)
            handler.postDelayed({
                if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                if (run === this) run = null
                val isolated = steps.getOrNull(index) is Step.FindRow || selectedAt != null || steps.getOrNull(index) is Step.ReadDetail
                done(if (isolated && result.state == StoreState.LAYOUT) result.copy(paymentOnly = true) else result)
            }, 500)
        }
    }

    /** Shares the single screen lock with receipts, but has its own route and typed buffer. */
    private inner class FlexRun(val done: (WorkCollectionResult) -> Unit) : ActiveRun {
        override val wakeId = SystemClock.elapsedRealtimeNanos()
        private val store = Store(this@CollectorService)
        private val connection = store.connection()
        private val steps = FlexRecipe.steps
        private val startedAt = SystemClock.elapsedRealtime()
        private var started = false
        private var ended = false
        private var index = 0
        private var stepAt = startedAt
        private var scrolls = 0
        private var buffer: FlexWorkBuffer? = null
        private var collected: List<WorkDay>? = null
        private var failureReason: FlexFailure? = null
        private val timeout = Runnable { timedOut() }
        private val tick = Runnable { advance() }

        fun prepare() {
            handler.postDelayed(timeout, Recipes.MAX_RUN_MS - 500)
            try {
                startActivity(Intent(this@CollectorService, WakeActivity::class.java)
                    .putExtra(WAKE_ID, wakeId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) { finish(WorkCollectionResult()) }
        }
        override fun cancel(screenLocked: Boolean) = finish(WorkCollectionResult(screenLocked = screenLocked))
        override fun start() {
            if (started || ended) return
            if (!allowed()) { finish(WorkCollectionResult()); return }
            started = true
            later(800)
        }
        private fun allowed() = store.enabled(CollectorSources.FLEX) && connection != null &&
            store.connection()?.let { it.url == connection.url && it.key == connection.key && it.token == connection.token } == true
        private fun snapshot(): ScreenSnapshot? {
            val root = rootInActiveWindow ?: return null
            if (root.packageName?.toString() != CollectorSources.FLEX_PACKAGE) {
                @Suppress("DEPRECATION") root.recycle()
                return null
            }
            return ScreenSnapshot.read(root, flex = true)
        }
        private fun afterTap() = Random.nextLong(Recipes.MIN_TAP_DELAY_MS, Recipes.MAX_TAP_DELAY_MS + 1)
        private fun later(delay: Long = 400) { handler.removeCallbacks(tick); handler.postDelayed(tick, delay) }
        private fun next(delay: Long = afterTap()) {
            Diagnostics.step(index + 1, true)
            failureReason = null
            index++; stepAt = SystemClock.elapsedRealtime(); scrolls = 0
            if (index >= steps.size) finish(WorkCollectionResult(collected, if (collected != null) StoreState.OK else StoreState.LAYOUT))
            else later(delay)
        }
        private fun timedOut() {
            val step = steps.getOrNull(index)
            if (step is Step.WaitFor && step.text == "주기") failureReason = FlexFailure.PERIOD_TIMEOUT
            finish(WorkCollectionResult())
        }
        private fun waiting(root: ScreenNode?, expected: String, timeoutMs: Long = 15000) {
            val state = FlexScreen.classify(root, expected)
            if (state == StoreState.LOGIN || state == StoreState.BLOCKED) finish(WorkCollectionResult(state = state))
            else if (SystemClock.elapsedRealtime() - stepAt >= timeoutMs) timedOut()
            else later()
        }
        private fun advance() {
            if (ended) return
            if (!allowed()) { finish(WorkCollectionResult()); return }
            if (SystemClock.elapsedRealtime() - startedAt >= Recipes.MAX_RUN_MS - 500) { timedOut(); return }
            try {
                when (val step = steps.getOrNull(index)) {
                    is Step.Launch -> {
                        val intent = packageManager.getLaunchIntentForPackage(step.packageName)
                        if (intent == null) finish(WorkCollectionResult(state = StoreState.NOT_READY))
                        else {
                            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                            next()
                        }
                    }
                    Step.Back -> if (performGlobalAction(GLOBAL_ACTION_BACK)) next() else finish(WorkCollectionResult())
                    null -> finish(WorkCollectionResult())
                    else -> snapshot().use { shot ->
                        if (shot == null) {
                            if (step == Step.FlexWorkRow) failureReason = FlexFailure.WORK_ROW_MISSING
                            waiting(null, ""); return@use
                        }
                        when (step) {
                            Step.FlexScheduleTab -> if (tap(shot, FlexNavigation::scheduleTab)) next() else waiting(shot.root, "일정")
                            Step.FlexWorkRow -> if (tap(shot, FlexNavigation::workRow)) next() else waiting(shot.root, FlexScreen.MINE)
                            is Step.WaitFor -> if (FlexScreen.expected(shot.root, step.text)) next(400)
                                else waiting(shot.root, step.text, step.timeoutMs)
                            Step.ReadFlexSchedule -> {
                                val today = OffsetDateTime.now(SEOUL).toLocalDate()
                                val leaves = FlexParser.leaves(shot.root, today)
                                if (leaves == null) waiting(shot.root, FlexScreen.MINE)
                                else { buffer = FlexWorkBuffer(today, leaves); next(400) }
                            }
                            is Step.ReadFlexPeriod -> {
                                val days = buffer
                                if (days == null || !days.append(shot.root, OffsetDateTime.now(SEOUL))) {
                                    waiting(shot.root, "주기"); return@use
                                }
                                val result = days.result()
                                if (result != null) { collected = result; next() }
                                else if (scrolls < step.maxScrolls && scroll()) { scrolls++; later(afterTap()) }
                                else finish(WorkCollectionResult())
                            }
                            else -> finish(WorkCollectionResult())
                        }
                    }
                }
            } catch (_: Exception) { finish(WorkCollectionResult()) }
        }
        private fun rejectTap(reason: FlexFailure): Boolean {
            failureReason = reason
            return false
        }
        private fun tap(shot: ScreenSnapshot, select: (ScreenNode) -> ScreenNode?): Boolean {
            val step = steps[index]
            val target = select(shot.root) ?: return rejectTap(when {
                step == Step.FlexScheduleTab -> FlexFailure.TAB_MISSING
                FlexNavigation.workRowBlocked(shot.root) -> FlexFailure.UNSAFE
                else -> FlexFailure.WORK_ROW_MISSING
            })
            if (!target.clickable || !SafeTap.allowedForFlex(target, shot.root)) return rejectTap(FlexFailure.UNSAFE)
            val path = shot.path(target) ?: return rejectTap(FlexFailure.UNSAFE)
            // Re-select by purpose as well as path immediately before clicking.
            return snapshot().use { fresh ->
                val node = fresh?.at(path) ?: return@use rejectTap(FlexFailure.UNSAFE)
                if (select(fresh.root) !== node || !node.clickable || !SafeTap.allowedForFlex(node, fresh.root))
                    return@use rejectTap(FlexFailure.UNSAFE)
                val native = fresh.native(node) ?: return@use rejectTap(FlexFailure.UNAVAILABLE)
                if (!native.isVisibleToUser || !native.isEnabled) return@use rejectTap(FlexFailure.UNAVAILABLE)
                if (native.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return@use true

                val (x, y) = FlexNavigation.tapPoint(fresh.root, node, step) ?: return@use rejectTap(FlexFailure.UNSAFE)
                val metrics = resources.displayMetrics
                if (x !in 0 until metrics.widthPixels || y !in 0 until metrics.heightPixels)
                    return@use rejectTap(FlexFailure.UNSAFE)
                val pathGesture = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
                val stroke = GestureDescription.StrokeDescription(pathGesture, 0, 60)
                val accepted = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
                if (!accepted) failureReason = FlexFailure.TAP_REFUSED
                accepted
            }
        }
        private fun scroll(): Boolean = snapshot().use { fresh ->
            if (fresh == null || FlexScreen.classify(fresh.root, "주기") != StoreState.OK) return@use false
            val list = FlexNavigation.workList(fresh.root) ?: return@use false
            val native = fresh.native(list) ?: return@use false
            native.isVisibleToUser && native.isEnabled && native.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
        private fun finish(result: WorkCollectionResult) {
            if (ended) return
            ended = true
            handler.removeCallbacks(tick); handler.removeCallbacks(timeout)
            buffer?.clear(); buffer = null; collected = null
            if (result.days == null) Diagnostics.step(index + 1, false, failureReason)
            performGlobalAction(GLOBAL_ACTION_HOME)
            handler.postDelayed({
                if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                if (run === this) run = null
                done(result)
            }, 500)
        }
    }
}
