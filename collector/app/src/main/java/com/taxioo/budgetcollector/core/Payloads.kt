package com.taxioo.budgetcollector.core

import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

object Payloads {
    fun workDays(days: List<WorkDay>): JSONArray {
        require(days.size <= 40 && days.map { it.workDate }.distinct().size == days.size && days.all(WorkDay::valid)) {
            "근무 기록을 확인하지 못했어요"
        }
        fun iso(value: java.time.OffsetDateTime?): Any = value?.atZoneSameInstant(SEOUL)
            ?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) ?: JSONObject.NULL
        return JSONArray().also { out -> days.forEach { day ->
            out.put(JSONObject().put("work_date", day.workDate.toString()).put("kind", day.kind)
                .put("start_at", iso(day.startAt)).put("end_at", iso(day.endAt))
                .put("leaves", JSONArray().also { leaves -> day.leaves.forEach { leave ->
                    leaves.put(when (leave) {
                        WorkLeave.AllDay -> JSONObject().put("all_day", true)
                        is WorkLeave.Timed -> JSONObject().put("start", iso(leave.start)).put("end", iso(leave.end))
                    })
                } }))
        } }
    }
    fun receipt(receipt: Receipt): JSONObject {
        require(receipt.valid()) { "품목 합계를 확인하지 못했어요" }
        fun value(v: Any?) = v ?: JSONObject.NULL
        return JSONObject().put("source", receipt.source).put("store_label", receipt.storeLabel)
            .put("purchased_at", receipt.purchasedAt.atZoneSameInstant(SEOUL).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("items_total", receipt.itemsTotal).put("discount_total", receipt.discountTotal)
            .put("delivery_fee", receipt.deliveryFee).put("adjust_total", receipt.adjustTotal)
            .put("paid_amount", receipt.paidAmount).put("receipt_key", ReceiptKey.of(receipt.source, receipt.rawKey))
            .put("lines", JSONArray().also { out -> receipt.lines.forEach { line ->
                out.put(JSONObject().put("line_no", line.lineNo).put("kind", line.kind).put("name", line.name)
                    .put("unit_price", value(line.unitPrice)).put("quantity", value(line.quantity))
                    .put("amount", line.amount).put("applies_to", value(line.appliesTo)))
            } })
    }
    fun status(appVersion: String, pending: Int, unreadable: Int, stores: Map<String, StoreStatus>, screenLocked: Boolean): JSONObject {
        val output = JSONObject().put("app_version", appVersion.take(32)).put("pending", pending.coerceAtLeast(0))
            .put("unreadable", unreadable.coerceAtLeast(0)).put("screen_locked", screenLocked)
        val rows = JSONObject()
        // Older callers can still report just receipt stores. The collector supplies flex explicitly.
        val sources = StoreMatcher.stores + listOfNotNull(CollectorSources.flex.takeIf { stores.containsKey(it.id) })
        for (shop in sources) {
            val status = stores[shop.id] ?: StoreStatus(false, if (shop.supported) StoreState.DISABLED else StoreState.NOT_READY)
            require(status.state in StoreState.values) { "수집 상태를 확인하지 못했어요" }
            rows.put(shop.id, JSONObject().put("enabled", shop.supported && status.enabled)
                .put("state", if (!shop.supported) StoreState.NOT_READY else if (!status.enabled) StoreState.DISABLED else status.state)
                .put("last_ok_at", status.lastOkAt?.atZone(SEOUL)?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) ?: JSONObject.NULL)
                .put("note", status.note.filterNot { it.isISOControl() }.take(1000).let {
                    if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it
                }))
        }
        output.put("stores", rows)
        // Truncate notes first. Reserve room for PostgreSQL jsonb's spaces after separators.
        while (output.toString().toByteArray(Charsets.UTF_8).size > 3500 || jsonbBytes(output.toString()) > 4096) {
            val longest = sources.maxByOrNull { rows.getJSONObject(it.id).getString("note").length }!!
            val row = rows.getJSONObject(longest.id)
            val note = row.getString("note")
            check(note.isNotEmpty()) { "수집 상태가 너무 커요" }
            row.put("note", note.dropLast(Character.charCount(note.codePointBefore(note.length))))
        }
        return output
    }
    internal fun jsonbBytes(json: String): Int {
        var inString = false
        var escaped = false
        var extra = 0
        for (c in json) {
            if (escaped) { escaped = false; continue }
            if (c == '\\' && inString) { escaped = true; continue }
            if (c == '"') inString = !inString
            else if (!inString && (c == ':' || c == ',')) extra++
        }
        return json.toByteArray(Charsets.UTF_8).size + extra
    }
}
