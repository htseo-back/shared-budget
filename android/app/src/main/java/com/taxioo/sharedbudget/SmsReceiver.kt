package com.taxioo.sharedbudget

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val app = App.of(context)
        if (!app.granted(Manifest.permission.RECEIVE_SMS)) return
        val pending = goAsync()
        app.worker.execute {
            try {
                if (!app.granted(Manifest.permission.RECEIVE_SMS)) return@execute
                val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return@execute
                for (messages in parts.filterNotNull().groupBy { it.originatingAddress }.values) {
                    val text = messages.joinToString("") { it.messageBody.orEmpty() }
                    if (app.store.ingest(text, "sms").status == "added") app.requestSync()
                }
            } finally {
                pending.finish()
            }
        }
    }
}
