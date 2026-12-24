package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.Base64

abstract class StoreFixture {
    protected lateinit var directory: File
    protected lateinit var file: File
    protected lateinit var store: Store
    protected val date = LocalDate.of(2026, 12, 14)

    @Before fun openStore() {
        directory = Files.createTempDirectory("budget-test").toFile()
        file = File(directory, "budget.json")
        store = Store(file)
    }

    @After fun cleanUp() {
        directory.deleteRecursively()
    }

    protected fun obj(vararg fields: Pair<String, Any?>) = JSONObject().apply {
        for ((key, value) in fields) putN(key, value)
    }

    protected fun code(): String {
        val values = obj("u" to "https://budget.example.invalid", "k" to "test-key", "t" to "test-token")
        return "SB1." + Base64.getUrlEncoder().withoutPadding().encodeToString(values.toString().toByteArray())
    }

    protected fun card(
        last4: String? = "1234", mode: String = "rules", name: String = "테스트 카드", keywords: String? = "신한",
    ) = obj("last4" to last4, "mode" to mode, "name" to name, "keywords" to keywords)

    protected fun notice(
        at: String = "12/14 12:00", merchant: String = "테스트 가게", cancel: Boolean = false, last4: String? = "1234",
    ): String {
        val header = "신한카드" + (last4?.let { "($it)" } ?: "") + if (cancel) "승인취소" else "승인"
        return "$header 홍*동 12,000원(일시불)$at $merchant"
    }

    protected fun ingest(at: String, merchant: String = "롯데마트", cancel: Boolean = false): Long =
        store.ingest(notice(at, merchant, cancel), "noti", date.atTime(21, 0)).paymentId!!

    protected fun state() = JSONObject(file.readText())
    protected fun status() = store.status(JSONObject())
    protected fun items() = store.payments(45, date).getJSONArray("items").objects()
    protected fun item(id: Long) = items().single { it.getLong("id") == id }

    protected fun backupRow(
        id: Int, time: String, merchant: String = "테스트 가게", cardId: Int? = 1, cancel: Boolean = false,
    ) = obj("id" to id, "occurred_at" to time, "kind" to "card", "direction" to if (cancel) "in" else "out",
        "amount" to 12000, "counterparty" to merchant, "method" to "신한카드", "balance" to 987654321,
        "category" to "spend", "cancel" to cancel, "duplicate_of" to null, "source" to "sms",
        "card_id" to cardId, "raw" to "신한카드(1234) 승인 홍*동 원문표시", "card_name" to "사용하지 않는 이름")

    protected fun backup(vararg rows: JSONObject): JSONObject = obj(
        "app" to "my-asset", "version" to 1,
        "cards" to JSONArray().put(card().put("id", 1).put("memo", "옮기지 않는 메모"))
            .put(card("5678", name = "제외 카드").put("id", 2)),
        "transactions" to JSONArray(rows.toList()), "inbox" to JSONArray().put("원문표시"),
        "settings" to obj("shared_budget_code" to "받지 않는 연결"),
        "shared_budget" to obj("sent" to JSONArray(listOf(1, 2)), "start_date" to "2020-01-01"),
    )

    protected fun choices(key: String = "1", mode: String = "rules") =
        obj("cards" to JSONArray().put(obj("key" to key, "mode" to mode)))
}
