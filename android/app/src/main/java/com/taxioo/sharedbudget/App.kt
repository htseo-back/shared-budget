package com.taxioo.sharedbudget

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.taxioo.sharedbudget.core.Api
import com.taxioo.sharedbudget.core.HttpLedgerTransport
import com.taxioo.sharedbudget.core.InputError
import com.taxioo.sharedbudget.core.SharedRules
import com.taxioo.sharedbudget.core.Store
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

class App : Application() {
    lateinit var store: Store
        private set
    lateinit var api: Api
        private set
    val version by lazy { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() }
    private val transport = HttpLedgerTransport()
    internal val worker = AppWorker { store.send(transport) }
    private val handler = Handler(Looper.getMainLooper())
    private var scheduledRevision: Long? = null
    private val report = Runnable { worker.execute { store.report(transport, version) } }
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onCreate() {
        super.onCreate()
        store = Store(File(filesDir, "budget.json"))
        store.ensureStartDate()
        api = Api(store, ::device, installed = { pkg ->
            runCatching { packageManager.getApplicationInfo(pkg, 0) }.isSuccess
        }, requestSync = ::requestSync, refreshWork = ::refreshWork, runEvening = {
            if (!worker.await { runEvening() }) throw InputError("저녁 정리가 늦어지고 있어요. 잠시 후 다시 확인해 주세요.")
        })
        store.addListener { scheduleReport() }
        notifications?.createNotificationChannel(
            NotificationChannel(REVIEW_CHANNEL, "공동생활비 확인", NotificationManager.IMPORTANCE_DEFAULT),
        )
        EveningReceiver.schedule(this)
    }

    fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun notificationAccess(): Boolean {
        val service = ComponentName(this, CaptureService::class.java)
        if (Build.VERSION.SDK_INT >= 27) return notifications?.isNotificationListenerAccessGranted(service) == true
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == service }
    }

    private fun canNotify() = (Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)) &&
        notifications?.areNotificationsEnabled() == true

    fun device(): JSONObject = JSONObject()
        .put("version", version)
        .put("notification_access", notificationAccess())
        .put("post_notifications", canNotify())
        .put("calendar_permission", granted(Manifest.permission.READ_CALENDAR))
        .put("sms_permission", granted(Manifest.permission.RECEIVE_SMS))

    fun requestSync() {
        worker.requestSync()
        scheduleReport(retry = true)
    }

    private fun scheduleReport(retry: Boolean = false) {
        handler.post {
            val revision = store.reportRevision() ?: return@post
            if (!retry && scheduledRevision == revision) return@post
            scheduledRevision = revision
            handler.removeCallbacks(report)
            handler.postDelayed(report, 5_000)
        }
    }

    private fun refreshWork(force: Boolean, from: LocalDate?) {
        val refresh = {
            store.setHolidays(HolidayCalendar.read(this, LocalDate.now(SharedRules.SEOUL)))
            store.syncWorkDays(transport, force, from)
        }
        // 규칙 화면은 저장된 값부터 보여 주고, 가져오기는 최대 20초 뒤 저장된 값으로 진행한다.
        if (force) worker.await(action = refresh) else worker.execute(refresh)
    }

    fun runEvening() {
        refreshWork(true, null)
        store.settleEvening()
        requestSync()
        val count = store.reviewCount()
        val manager = notifications ?: return
        if (count == 0) {
            manager.cancel(REVIEW_ID)
            return
        }
        if (!canNotify()) return
        val intent = Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_REVIEW, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(this, REVIEW_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, REVIEW_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("확인할 결제 ${count}건")
            .setContentText("공동생활비인지 확인해 주세요.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(REVIEW_ID, notification)
    }

    companion object {
        private const val REVIEW_CHANNEL = "shared_budget_review"
        private const val REVIEW_ID = 21
        fun of(context: Context) = context.applicationContext as App
    }
}
