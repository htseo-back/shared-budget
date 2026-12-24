package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.util.ArrayDeque

internal class ImportFile private constructor(
    private val cards: Map<String, Card>, private val rows: Map<Long, List<SharePayment>>,
) {
    private val fileReferences = rows.values.asSequence().flatten().map { "my-asset-${it.id}" }.toSet()

    companion object {
        const val MAX_BYTES = 10 * 1024 * 1024

        private fun JSONObject.positiveId() = opt("id")?.toString()?.toLongOrNull()?.takeIf { it > 0 }

        fun parse(text: String): ImportFile {
            if (text.length > MAX_BYTES || text.toByteArray().size > MAX_BYTES) {
                throw InputError("백업 파일은 10MB까지 가져올 수 있어요.")
            }
            try {
                val data = parseObject(text)
                require(data.str("app") == "my-asset")
                val cards = linkedMapOf<String, Card>()
                val source = data.getJSONArray("cards")
                for (i in 0 until source.length()) {
                    val row = source.optJSONObject(i) ?: continue
                    val id = row.positiveId() ?: continue
                    if (id.toString() in cards) continue
                    val digits = row.str("last4") ?: (row.opt("last4") as? Number)?.toString().orEmpty()
                    row.put("last4", digits.split(Regex("[^0-9]+")).filter { it.length == 4 }.joinToString(", "))
                    cards[id.toString()] = try { Card.read(id, row, "rules") } catch (_: InputError) { continue }
                }

                // 원문은 카드 식별에만 쓰고 미리보기에는 결제에 필요한 값만 남긴다.
                val rows = mutableMapOf<Long, MutableList<SharePayment>>()
                val transactions = data.getJSONArray("transactions")
                val seen = mutableSetOf<Long>()
                for (i in 0 until transactions.length()) {
                    val tx = transactions.optJSONObject(i) ?: continue
                    if (tx.str("kind") != "card" || tx.str("category") == "ignore") continue
                    if (!tx.isNull("duplicate_of") && tx.opt("duplicate_of")?.toString() != "0") continue
                    val cancel = if (tx.isNull("cancel")) false else tx.opt("cancel")?.toString()?.toBooleanStrictOrNull() ?: continue
                    if (tx.str("direction") != "out" && !cancel) continue
                    val merchant = tx.str("counterparty")
                    val card = if (!tx.isNull("card_id")) {
                        cards[tx.opt("card_id")?.toString()]
                    } else {
                        val raw = tx.str("raw")
                        cardOf(cards.values, Parsing.cardDigits(raw), tx.str("method") ?: Parsing.issuer(raw), raw, merchant)
                    } ?: continue
                    val amount = tx.opt("amount")?.toString()?.toIntOrNull() ?: continue
                    if (amount <= 0) continue
                    val time = tx.str("occurred_at") ?: continue
                    val at = runCatching { SharedRules.seoulTime(time) }.getOrNull() ?: continue
                    val id = tx.positiveId() ?: continue
                    if (!seen.add(id)) continue
                    rows.getOrPut(card.id) { mutableListOf() }
                        .add(SharePayment(id, card.id, amount.toLong(), merchantName(merchant), at, cancel))
                }
                return ImportFile(cards, rows)
            } catch (_: Exception) {
                throw InputError("내 자산 앱에서 만든 백업 파일인지 확인해 주세요.")
            }
        }
    }

    private fun registered(state: BudgetState, card: Card): Card? {
        val matching = state.cards.values.filter { local ->
            if (card.numbers.isEmpty()) local.name == card.name && local.keywords == card.keywords
            else card.numbers.any { it in local.numbers }
        }
        if (matching.size > 1) throw InputError("끝자리가 여러 카드와 겹쳐요. 등록된 카드를 확인해 주세요.")
        return matching.singleOrNull()
    }

    private fun eligible(state: BudgetState, card: Card) =
        rows[card.id].orEmpty().filter { it.at.toLocalDate() >= state.startDate!! }

    fun choices(data: JSONObject, state: BudgetState): Map<String, String> {
        val items = data.optJSONArray("cards") ?: throw InputError("가져올 카드를 골라 주세요.")
        if (items.length() == 0) throw InputError("가져올 카드를 한 장 이상 골라 주세요.")
        val choices = linkedMapOf<String, String>()
        for (item in items.objects()) {
            val key = item.str("key") ?: throw InputError("가져올 카드를 확인해 주세요.")
            val card = cards[key] ?: throw MissingItem()
            if (eligible(state, card).isEmpty()) throw MissingItem()
            if (key in choices) throw InputError("같은 카드를 두 번 고를 수 없어요.")
            choices[key] = item.str("mode")?.takeIf { it in MODES } ?: throw InputError("카드 사용 방식을 골라 주세요.")
        }
        return choices
    }

    private class Plan(val card: Card, val added: List<Payment>, val skipped: Int) {
        fun counts() = JSONObject().apply {
            for (share in listOf("shared", "personal", "review", "held")) {
                put(share, added.count { it.decision?.share == share })
            }
        }
    }

    private fun plan(
        state: BudgetState, card: Card, candidates: List<SharePayment>, firstId: Long,
        references: Set<String>, now: LocalDateTime,
    ): Plan {
        val current = state.payments.values.filter { it.cardId == card.id }
        // 같은 원본 번호가 있는 결제는 먼저 짝을 정하고, 나머지는 시각 순으로 한 번씩만 쓴다.
        fun key(p: SharePayment) = Triple(p.amount, p.cancel, SharedRules.normalize(p.merchant))
        val times = mutableMapOf<Triple<Long, Boolean, String>, ArrayDeque<LocalDateTime>>()
        for (p in current.sortedBy { it.facts.at }) {
            if (p.importRef in fileReferences) continue
            times.getOrPut(key(p.facts)) { ArrayDeque() }.addLast(p.facts.at)
        }
        val matched = mutableSetOf<Long>()
        for (row in candidates.sortedBy { it.at }) {
            if ("my-asset-${row.id}" in references) {
                matched.add(row.id)
                continue
            }
            val nearby = times[key(row)] ?: continue
            val lower = row.at.minusMinutes(3)
            while (nearby.isNotEmpty() && nearby.first < lower) nearby.removeFirst()
            if (nearby.isNotEmpty() && nearby.first <= row.at.plusMinutes(3)) {
                nearby.removeFirst()
                matched.add(row.id)
            }
        }
        val added = mutableListOf<Payment>()
        for (row in candidates) {
            if (row.id in matched) continue
            added.add(Payment(row.copy(id = firstId + added.size, cardId = card.id), "import", "my-asset-${row.id}"))
        }
        val changed = state.cards[card.id]?.mode != card.mode
        val decisions = state.decisions(current + added, mapOf(card.id to card),
            refresh = { changed }, evening = { it.day.atTime(21, 0) <= now })
        for (p in added) p.decision = decisions.getValue(p.id)
        return Plan(card, added, candidates.size - added.size)
    }

    fun preview(state: BudgetState, now: LocalDateTime): JSONObject {
        val references = state.payments.values.mapNotNull { it.importRef }.toSet()
        val items = JSONArray()
        for ((key, card) in cards) {
            val candidates = eligible(state, card)
            if (candidates.isEmpty()) continue
            val local = registered(state, card)
            val target = local ?: card.copy(id = state.nextCard)
            val byMode = JSONObject()
            var count = 0
            for (mode in MODES) {
                val plan = plan(state, target.copy(mode = mode), candidates, state.nextPayment, references, now)
                count = plan.added.size
                byMode.put(mode, plan.counts())
            }
            items.put(JSONObject().put("key", key).put("name", card.name).putN("last4", card.last4)
                .put("count", count).putN("registered_mode", local?.mode).put("by_mode", byMode))
        }
        return JSONObject().put("ready", true).put("start_date", state.startDate.toString()).put("cards", items)
    }

    fun applyTo(state: BudgetState, choices: Map<String, String>, now: LocalDateTime): JSONObject {
        val references = state.payments.values.mapNotNull { it.importRef }.toSet()
        var nextCard = state.nextCard
        var nextPayment = state.nextPayment
        val plans = mutableListOf<Plan>()
        for ((key, mode) in choices) {
            val card = cards.getValue(key)
            val candidates = eligible(state, card)
            if (candidates.isEmpty()) throw InputError("시작 날짜와 가져올 카드를 다시 확인해 주세요.")
            val target = (registered(state, card) ?: card.copy(id = nextCard++)).copy(mode = mode)
            if (plans.any { it.card.id == target.id || it.card.numbers.any { n -> n in target.numbers } }) {
                throw InputError("같은 카드로 연결되는 항목은 하나만 골라 주세요.")
            }
            val plan = plan(state, target, candidates, nextPayment, references, now)
            nextPayment += plan.added.size
            plans.add(plan)
        }
        // 모든 선택의 검사와 분류를 마친 다음에만 실제 카드와 결제를 바꾼다.
        for (plan in plans) {
            val card = plan.card
            val previous = state.cards.put(card.id, card)
            if (previous != null && previous.mode != card.mode) state.invalidate(now) { it.cardId == card.id }
            for (p in plan.added) state.payments[p.id] = p
        }
        state.nextCard = nextCard
        state.nextPayment = nextPayment
        state.removeRegisteredHints()
        if (plans.any { it.added.isNotEmpty() }) state.revision++
        return JSONObject().put("added", plans.sumOf { it.added.size }).put("skipped", plans.sumOf { it.skipped })
    }
}
