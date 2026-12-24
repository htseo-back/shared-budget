package com.taxioo.sharedbudget

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.taxioo.sharedbudget.core.SharedRules
import java.time.ZonedDateTime

class EveningReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        schedule(context)
        if (intent.action != ACTION_EVENING) return
        val pending = goAsync()
        val app = App.of(context)
        app.worker.execute {
            try { app.runEvening() }
            finally { pending.finish() }
        }
    }

    companion object {
        private const val ACTION_EVENING = "com.taxioo.sharedbudget.SHARED_BUDGET_EVENING"

        fun schedule(context: Context) {
            val next = SharedRules.nextEvening(ZonedDateTime.now(SharedRules.SEOUL))
            val intent = Intent(context, EveningReceiver::class.java).setAction(ACTION_EVENING)
            val alarm = PendingIntent.getBroadcast(context, 21, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            context.getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toInstant().toEpochMilli(), alarm)
        }
    }
}
