package com.taxioo.budgetcollector

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.taxioo.budgetcollector.core.*
import java.io.ByteArrayOutputStream

/** Main-thread, single-flight capture. A failed or late capture can never invalidate the receipt. */
@TargetApi(30)
internal class PhotoCapture(
    private val service: AccessibilityService,
    private val handler: Handler,
    private val receipt: Receipt,
    private val deadline: Long,
    private val allowed: () -> Boolean,
    private val snapshot: () -> ScreenSnapshot?,
    private val done: (List<ProductPhoto>) -> Unit,
) {
    private class Frame(val windowId: Int, val display: Bounds, val crops: Map<Int, Bounds>)
    private val photos = mutableListOf<ProductPhoto>()
    private val finished = mutableSetOf<Int>()
    private val retry = mutableSetOf<Int>()
    private val moves = mutableMapOf<Int, Int>()
    private var stopped = false
    private var intervalRetried = false
    private val tick = Runnable { advance() }
    private val timeout = Runnable { finish() }
    private fun now() = SystemClock.elapsedRealtime()
    private fun live() = !stopped && now() < deadline && allowed()

    fun start() {
        handler.postDelayed(timeout, (deadline - now()).coerceAtLeast(0L))
        handler.post(tick)
    }

    fun finish() {
        if (stopped) return
        stopped = true
        handler.removeCallbacks(tick)
        handler.removeCallbacks(timeout)
        done(photos.toList())
        photos.clear()
    }

    private fun later(delay: Long) {
        if (now() + delay >= deadline) finish() else handler.postDelayed(tick, delay)
    }

    private fun advance() {
        try {
            if (!live() || photos.size >= PhotoRules.LIMIT) return finish()
            val wait = lastShot + PhotoRules.INTERVAL_MS - now()
            if (wait > 0) return later(wait)
            val before = frame(move = true) ?: return finish()
            if (before.crops.isEmpty()) return later(PhotoRules.SETTLE_MS)
            if (!live()) return finish()
            lastShot = now()
            service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        val cuts = mutableMapOf<Int, Bitmap>()
                        try {
                            try {
                                if (!live()) return finish()
                                val after = frame(move = false) ?: return finish()
                                if (before.windowId != after.windowId || before.display != after.display) return finish()
                                val full = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return finish()
                                try {
                                    for ((line, box) in before.crops) {
                                        if (after.crops[line] != box || !live()) {
                                            finished += line
                                            continue
                                        }
                                        val cut = crop(full, box)
                                        if (cut != null) cuts[line] = cut else finished += line
                                    }
                                } finally { full.recycle() }
                            } finally { buffer.close() }
                            // No screen buffer is held while the small crops are inspected or encoded.
                            for ((line, bitmap) in cuts) {
                                if (!live()) return finish()
                                val small = shrink(bitmap)
                                try {
                                    if (blank(small)) {
                                        if (!retry.add(line)) finished += line
                                    } else {
                                        encode(line, small)?.let { photos += it }
                                        finished += line
                                    }
                                } finally { if (small !== bitmap) small.recycle() }
                            }
                            intervalRetried = false
                            later(PhotoRules.SETTLE_MS)
                        } catch (_: Exception) { finish() }
                        catch (_: OutOfMemoryError) { finish() }
                        finally { cuts.values.forEach { it.recycle() } }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (stopped) return
                        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && !intervalRetried) {
                            intervalRetried = true
                            later(PhotoRules.INTERVAL_MS)
                        } else finish()
                    }
                })
        } catch (_: Exception) { finish() }
        catch (_: OutOfMemoryError) { finish() }
    }

    /** Return no live accessibility nodes. A move always invalidates every old coordinate. */
    private fun frame(move: Boolean): Frame? = snapshot()?.use { shot ->
        val root = shot.root
        val window = shot.native(root)?.windowId ?: return@use null
        val source = receipt.source
        if (!ShopNavigation.title(root, source, Recipes.ORDER_DETAIL) || ShopNavigation.popupPresent(root, source) ||
            Recipes.parser(source)?.parse(root) != receipt) return@use null

        val metrics = service.getSystemService(WindowManager::class.java).currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val screen = metrics.bounds
        val display = Bounds(screen.left + insets.left, screen.top + insets.top,
            screen.right - insets.right, screen.bottom - insets.bottom)
        val plan = PhotoFinder.plan(root, receipt)
        val crops = mutableMapOf<Int, Bounds>()
        val hidden = mutableMapOf<Int, ScreenNode>()
        for ((line, node) in plan.anchors.toSortedMap()) {
            if (line in finished) continue
            val box = plan.matches[line]?.let { PhotoRules.visibleCrop(root, it, display, plan.areas[line]) }
            if (box != null && shot.native(node)?.windowId == window) crops[line] = box
            else hidden[line] = node
        }
        val overlays = overlays(window) ?: return@use null
        val uncovered = PhotoRules.uncovered(crops, overlays)
        finished += crops.keys - uncovered.keys
        if (uncovered.isNotEmpty() || !move) return@use Frame(window, display,
            uncovered.entries.take(PhotoRules.LIMIT - photos.size).associate { it.toPair() })
        for ((line, target) in hidden) {
            val tries = moves.getOrDefault(line, 0)
            if (tries >= 4) { finished += line; continue }
            val native = shot.native(target) ?: continue
            if (native.windowId != window || !live()) return@use null
            moves[line] = tries + 1
            if (tries == 0 && native.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id))
                return@use Frame(window, display, emptyMap())
            val web = root.nodes().lastOrNull { it.cls.endsWith("WebView") && it.scrollable && it.visible &&
                !it.editable && !it.checkable && target in it.nodes() } ?: continue
            val bounds = target.bounds ?: continue
            val viewport = web.bounds ?: continue
            val direction = if (bounds.y < viewport.y) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            if (shot.native(web)?.performAction(direction) == true) return@use Frame(window, display, emptyMap())
            finished += line
        }
        null
    }

    @Suppress("DEPRECATION")
    private fun overlays(windowId: Int): List<Bounds>? {
        val windows = service.windows ?: return null // default display only
        try {
            val owner = windows.singleOrNull { it.id == windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.isActive && it.isFocused } ?: return null
            return windows.filter { it.id != windowId && it.layer >= owner.layer }.map {
                val rect = Rect()
                it.getBoundsInScreen(rect)
                Bounds(rect.left, rect.top, rect.right, rect.bottom).takeIf { b -> b.valid } ?: return null
            }
        } finally { windows.forEach { it.recycle() } }
    }

    private fun crop(full: Bitmap, box: Bounds): Bitmap? {
        if (!box.valid || box.left < 0 || box.top < 0 || box.right > full.width || box.bottom > full.height ||
            box.right - box.left >= full.width || box.bottom - box.top >= full.height) return null
        val part = Bitmap.createBitmap(full, box.left, box.top, box.right - box.left, box.bottom - box.top)
        return try { part.copy(Bitmap.Config.ARGB_8888, false) } finally { part.recycle() }
    }

    private fun shrink(bitmap: Bitmap): Bitmap {
        val (width, height) = PhotoRules.size(bitmap.width, bitmap.height)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun blank(bitmap: Bitmap): Boolean {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return PhotoRules.nearlySolid(pixels)
    }

    private fun encode(line: Int, bitmap: Bitmap): ProductPhoto? {
        val out = ByteArrayOutputStream()
        for (quality in listOf(80, 65, 50)) {
            if (!live()) return null
            out.reset()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
            if (out.size() <= 40000) return ProductPhoto(line, out.toByteArray()).takeIf { it.valid() }
        }
        return null
    }

    companion object {
        private var lastShot = -PhotoRules.INTERVAL_MS
    }
}
