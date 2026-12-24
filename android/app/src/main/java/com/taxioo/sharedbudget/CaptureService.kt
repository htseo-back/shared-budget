package com.taxioo.sharedbudget

import android.app.Notification
import android.content.res.Configuration
import android.content.res.Resources
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.taxioo.sharedbudget.core.SharedRules
import java.time.Instant
import java.time.LocalDateTime
import java.util.Locale

class CaptureService : NotificationListenerService() {
    private val recent = object : LinkedHashMap<Pair<String, Int>, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Int>, Long>?) = size > 50
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val app = App.of(this)
        val pkg = sbn.packageName
        if (!app.store.isSourceEnabled(pkg)) return
        val notice = sbn.notification
        if (notice.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT) != 0) return
        val extras = notice.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val text = listOf(title, body).filter { it.isNotBlank() }.joinToString("\n")
        if (text.isEmpty()) return

        // 카드 앱이 다음 결제에도 같은 알림 번호를 쓸 수 있다.
        val key = sbn.key to text.hashCode()
        val posted = sbn.postTime
        synchronized(recent) {
            val previous = recent[key]
            if (previous != null && posted - previous in 0L..600_000L) return
            recent[key] = posted
        }
        app.worker.execute {
            if (!app.store.isSourceEnabled(pkg)) return@execute
            val now = LocalDateTime.ofInstant(Instant.ofEpochMilli(posted), SharedRules.SEOUL)
            if (body.trim() in hiddenTexts || title.trim() in hiddenTexts) {
                app.store.noteHidden(now)
            } else if (app.store.ingest(text, "noti", now).status == "added") {
                app.requestSync()
            }
        }
    }

    private val hiddenTexts: Set<String> by lazy {
        val texts = mutableSetOf("민감한 알림 콘텐츠 숨김", "Sensitive notification content hidden")
        val system = Resources.getSystem()
        val id = system.getIdentifier("redacted_notification_message", "string", "android")
        if (id != 0) {
            texts.add(system.getString(id).trim())
            for (locale in listOf(Locale.KOREAN, Locale.ENGLISH)) {
                val config = Configuration(system.configuration).apply { setLocale(locale) }
                runCatching { texts.add(createConfigurationContext(config).getString(id).trim()) }
            }
        }
        texts
    }
}
