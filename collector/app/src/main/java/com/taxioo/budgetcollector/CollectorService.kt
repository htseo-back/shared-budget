package com.taxioo.budgetcollector

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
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
import kotlin.random.Random

class CollectionResult(val receipt: Receipt? = null, val state: String = StoreState.LAYOUT, val screenLocked: Boolean = false)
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
    fun readyToCollect(wakeId: Long) { run?.takeIf { it.wakeId == wakeId }?.start() }
    fun wakeFailed(wakeId: Long) { run?.takeIf { it.wakeId == wakeId }?.cancel(screenLocked = true) }
    fun collectWorkDays(done: (WorkCollectionResult) -> Unit) {
        if (run != null) { done(WorkCollectionResult()); return }
        val task = FlexRun(done)
        run = task
        task.prepare()
    }
    private inner class RecipeRun(
        val payment: Payment, val source: String, val dryRun: Boolean, val done: (CollectionResult) -> Unit,
    ) : ActiveRun {
        override val wakeId = SystemClock.elapsedRealtimeNanos()
        private val store = Store(this@CollectorService)
        private val connection = store.connection()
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
        private var previousMonth = false
        private var closedPopups = 0
        private val timeout = Runnable { finish(CollectionResult()) }
        private val tick = Runnable { advance() }
        fun prepare() {
            handler.postDelayed(timeout, Recipes.MAX_RUN_MS - 500)
            try {
                startActivity(Intent(this@CollectorService, WakeActivity::class.java)
                    .putExtra(WAKE_ID, wakeId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) { finish(CollectionResult()) }
        }
        override fun cancel(screenLocked: Boolean) = finish(CollectionResult(screenLocked = screenLocked))
        override fun start() {
            if (started || ended) return
            if (!allowed()) { finish(CollectionResult()); return }
            // Count only after waking unlocked, before opening the shop.
            store.attempted(payment, source)
            started = true
            handler.postDelayed(tick, 800)
        }
        private fun allowed(): Boolean = store.enabled(source) && connection != null &&
            store.connection()?.let { it.url == connection.url && it.key == connection.key && it.token == connection.token } == true
        private fun snapshot(): ScreenSnapshot? {
            val root = rootInActiveWindow ?: return null
            if (root.packageName?.toString() != packageName) {
                @Suppress("DEPRECATION") root.recycle()
                return null
            }
            return ScreenSnapshot.read(root)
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
            if (!allowed() || SystemClock.elapsedRealtime() - startedAt >= Recipes.MAX_RUN_MS - 500) { finish(CollectionResult()); return }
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
                        when (step) {
                            is Step.TapLabel -> {
                                val target = labelTarget(shot.root, step.label)
                                if (target != null && tap(shot, target, shot.root)) next()
                                else if (!closePopup(shot)) waiting(shot.root, step.label)
                            }
                            is Step.WaitFor -> {
                                if (shot.root.texts().any { it.contains(step.text) }) next(400)
                                else if (!closePopup(shot)) waiting(shot.root, step.text, step.timeoutMs)
                            }
                            is Step.FindRow -> {
                                val match = RowFinder.find(shot.root, source, payment)
                                if (match != null && tap(shot, match.target, match.row, matchPayment = true)) next()
                                else if (scrolls < step.maxScrolls && scroll(shot)) { scrolls++; later(afterTap()) }
                                else if (step.previousMonth != null && !previousMonth) {
                                    val target = labelTarget(shot.root, step.previousMonth)
                                    if (target != null && tap(shot, target, shot.root)) { previousMonth = true; scrolls = 0; later(afterTap()) }
                                    else waiting(shot.root, "")
                                } else waiting(shot.root, "")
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
        private fun labelTarget(root: ScreenNode, label: String): ScreenNode? = SafeTap.labelTarget(root, label)
        private fun closePopup(shot: ScreenSnapshot): Boolean {
            if (closedPopups >= 2) return false
            val node = shot.root.nodes().firstOrNull { SafeTap.popupClose(it, shot.root) } ?: return false
            if (!tap(shot, node, shot.root)) return false
            closedPopups++; later(afterTap()); return true
        }
        private fun tap(shot: ScreenSnapshot, target: ScreenNode, row: ScreenNode, matchPayment: Boolean = false): Boolean {
            if (!SafeTap.allowed(target, shot.root)) return false
            val path = shot.path(target) ?: return false
            val rowPath = shot.path(row) ?: return false
            // Re-read before the action: a changed label/overlay must not reuse a stale target.
            return snapshot().use { fresh ->
                val node = fresh?.at(path) ?: return@use false
                val parent = fresh.at(rowPath) ?: return@use false
                if (node.label != target.label || node.clickable != target.clickable || !SafeTap.allowed(node, fresh.root)) return@use false
                if (matchPayment) {
                    val matched = RowFinder.find(fresh.root, source, payment) ?: return@use false
                    // Baemin orders share a flat container; only the exact matched detail button identifies the order.
                    if (matched.target !== node || (source != "baemin" && matched.row !== parent)) return@use false
                }
                val native = fresh.native(node) ?: return@use false
                if (!native.isVisibleToUser || !native.isEnabled) return@use false
                if (node.clickable) return@use native.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!SafeTap.coordinateAllowed(node, parent)) return@use false
                val bounds = node.bounds ?: return@use false
                val metrics = resources.displayMetrics
                if (bounds.x !in 0 until metrics.widthPixels || bounds.y !in 0 until metrics.heightPixels) return@use false
                val pathGesture = Path().apply { moveTo(bounds.x.toFloat(), bounds.y.toFloat()) }
                dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(pathGesture, 0, 60)).build(), null, null)
            }
        }
        private fun scroll(shot: ScreenSnapshot): Boolean {
            val node = shot.root.nodes().lastOrNull { it.scrollable && !it.checkable && !it.editable && shot.native(it)?.isVisibleToUser == true } ?: return false
            return shot.native(node)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
        }
        fun finish(result: CollectionResult) {
            if (ended) return
            ended = true
            handler.removeCallbacks(tick); handler.removeCallbacks(timeout)
            buffer.clear()
            eatsBuffer?.clear()
            if (result.receipt == null) Diagnostics.step(index + 1, false)
            performGlobalAction(GLOBAL_ACTION_HOME)
            handler.postDelayed({
                if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                if (run === this) run = null
                done(result)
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
