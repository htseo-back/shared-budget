package com.taxioo.budgetcollector

import android.content.Context
import com.taxioo.budgetcollector.core.*
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import org.json.JSONObject

/** Private preferences contain credentials and attempt metadata, never captured screen text. */
class Store(context: Context, private val clock: Clock = Clock.systemUTC()) {
    private val prefs = context.getSharedPreferences("collector", Context.MODE_PRIVATE)
    fun connection(): ConnectionCode? {
        if (prefs.getBoolean("disconnected", false)) return null
        return try { prefs.getString("connection", null)?.let(ConnectionCode::parse) } catch (_: Exception) { null }
    }
    fun disconnected() = prefs.getBoolean("disconnected", false)
    fun setConnection(code: String) {
        ConnectionCode.parse(code)
        val edit = prefs.edit().putString("connection", code).putBoolean("disconnected", false)
            .remove("payments").remove("unreadable")
        if (prefs.getString("connection", null) != code) {
            edit.remove("flex.ok").remove("flex.last_attempt").remove("flex.state").remove("flex.note")
        }
        edit.apply()
    }
    fun disconnect() { prefs.edit().putBoolean("disconnected", true).apply() }
    fun enabled(id: String) = CollectorSources.source(id).supported && prefs.getBoolean("$id.enabled", true)
    fun setEnabled(id: String, enabled: Boolean) {
        prefs.edit().putBoolean("$id.enabled", CollectorSources.source(id).supported && enabled).apply()
    }
    private fun instant(key: String): Instant? = try { prefs.getString(key, null)?.let(Instant::parse) } catch (_: Exception) { null }
    fun screenLocked() = prefs.getBoolean("screen_locked", false)
    fun lastScreenLockedAt(): Instant? = instant("screen_locked_at")
    fun recordWake(screenLocked: Boolean) {
        val edit = prefs.edit().putBoolean("screen_locked", screenLocked)
        if (screenLocked) edit.putString("screen_locked_at", clock.instant().toString())
        edit.commit()
    }
    fun status(id: String): StoreStatus {
        val shop = CollectorSources.source(id)
        val active = enabled(id)
        val state = if (!shop.supported) StoreState.NOT_READY else if (!active) StoreState.DISABLED
            else prefs.getString("$id.state", StoreState.OK)!!.takeIf { it in StoreState.values } ?: StoreState.OK
        return StoreStatus(active, state, instant("$id.pause"), instant("$id.ok"),
            try { prefs.getString("$id.day", null)?.let(LocalDate::parse) } catch (_: Exception) { null },
            prefs.getInt("$id.opened", 0), prefs.getString("$id.note", "").orEmpty())
    }
    fun statuses() = CollectorSources.all.associate { it.id to status(it.id) }
    fun flexAttemptDue() = FlexSchedule.attemptSlot(clock.instant(), enabled(CollectorSources.FLEX),
        instant("flex.last_attempt"), instant("flex.ok")) != null
    fun attemptedFlex() { prefs.edit().putString("flex.last_attempt", clock.instant().toString()).commit() }
    fun state(id: String, state: String, note: String = "") {
        require(state in StoreState.values)
        val edit = prefs.edit().putString("$id.state", state).putString("$id.note", note)
            .putString("$id.pause", if (id == CollectorSources.FLEX) null else AttemptPolicy(clock).pauseUntil(state)?.toString())
        if (state == StoreState.OK) edit.putString("$id.ok", clock.instant().toString())
        edit.apply()
    }
    private fun payments(): JSONObject = try { JSONObject(prefs.getString("payments", "{}")!!) } catch (_: Exception) { JSONObject() }
    fun lastAttempt(payment: Payment): Instant? = try { payments().optJSONObject(payment.id)?.optString("last")?.takeIf { it.isNotEmpty() }?.let(Instant::parse) } catch (_: Exception) { null }
    fun attempted(payment: Payment, source: String) {
        val rows = payments()
        val row = rows.optJSONObject(payment.id) ?: JSONObject().put("paid", payment.paidAt.toInstant().toString())
        row.put("last", clock.instant().toString()).put("count", row.optInt("count") + 1)
        rows.put(payment.id, row)
        val today = clock.instant().atZone(SEOUL).toLocalDate()
        val current = status(source)
        val count = if (current.openedOn == today) current.openedCount + 1 else 1
        prefs.edit().putString("payments", rows.toString()).putString("$source.day", today.toString())
            .putInt("$source.opened", count).commit()
    }
    fun completed(payment: Payment) {
        val rows = payments()
        rows.remove(payment.id)
        prefs.edit().putString("payments", rows.toString()).apply()
    }
    fun remember(pending: List<Payment>) {
        val rows = payments()
        val policy = AttemptPolicy(clock)
        val ids = pending.map { it.id }.toSet()
        var unreadable = prefs.getInt("unreadable", 0)
        val keys = rows.keys().asSequence().toList()
        for (id in keys) {
            val row = rows.getJSONObject(id)
            val paid = try { Instant.parse(row.getString("paid")) } catch (_: Exception) { rows.remove(id); continue }
            if (policy.expired(paid)) {
                if (policy.unreadable(paid, row.optInt("count"))) unreadable++
                rows.remove(id)
            } else if (id !in ids) rows.remove(id) // another collector or the web app handled it
        }
        for (payment in pending) {
            if (StoreMatcher.storeOf(payment.merchant)?.let { StoreMatcher.shop(it).supported } != true) continue
            if (!policy.expired(payment) && !rows.has(payment.id))
                rows.put(payment.id, JSONObject().put("paid", payment.paidAt.toInstant().toString()).put("count", 0))
        }
        prefs.edit().putString("payments", rows.toString()).putInt("unreadable", unreadable).apply()
    }
    fun unreadable() = prefs.getInt("unreadable", 0)
}
