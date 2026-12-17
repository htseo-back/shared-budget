package com.taxioo.budgetcollector

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

class WakeActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeRequested = false
    private var wakeFinished = false
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT >= 27) { setTurnScreenOn(true); setShowWhenLocked(true) }
        else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onResume() {
        super.onResume()
        if (wakeRequested) return
        wakeRequested = true
        handler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val keyguard = getSystemService(KeyguardManager::class.java)
            when {
                !keyguard.isKeyguardLocked -> completeWake(false)
                keyguard.isKeyguardSecure -> completeWake(true)
                else -> try {
                    // Only dismiss a non-secure keyguard.
                    keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                        override fun onDismissSucceeded() { completeWake(false) }
                        override fun onDismissError() { completeWake(true) }
                        override fun onDismissCancelled() { completeWake(true) }
                    })
                } catch (_: Exception) { completeWake(true) }
            }
        }, 400)
    }
    private fun completeWake(screenLocked: Boolean) {
        if (wakeFinished || isFinishing || isDestroyed) return
        wakeFinished = true
        Store(this).recordWake(screenLocked)
        val wakeId = intent.getLongExtra(CollectorService.WAKE_ID, -1L)
        if (screenLocked) {
            Diagnostics.message = Diagnostics.SCREEN_LOCKED_MESSAGE
            CollectorService.active?.wakeFailed(wakeId)
        } else CollectorService.active?.readyToCollect(wakeId)
        finish()
    }
    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
