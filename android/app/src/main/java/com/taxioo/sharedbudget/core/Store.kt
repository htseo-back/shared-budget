package com.taxioo.sharedbudget.core

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean

class InputError(message: String) : IllegalArgumentException(message)
data class IngestResult(val status: String, val paymentId: Long? = null)

internal fun JSONObject.putN(key: String, value: Any?): JSONObject = put(key, value ?: JSONObject.NULL)
internal fun JSONObject.str(key: String) = opt(key) as? String
internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
internal fun parseObject(text: String): JSONObject {
    val reader = JSONTokener(text)
    val result = reader.nextValue() as? JSONObject ?: throw InputError("요청 형식을 확인해 주세요.")
    if (reader.nextClean() != '\u0000') throw InputError("요청 형식을 확인해 주세요.")
    return result
}

internal fun today(): LocalDate = LocalDate.now(SharedRules.SEOUL)
internal fun nowSeoul(): LocalDateTime = LocalDateTime.now(SharedRules.SEOUL)
internal fun LocalDateTime.stamp(): String = format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
internal val MODES = listOf("rules", "personal")
private const val CODE_ERROR = "연결 코드가 맞지 않아요. 장부에서 새로 만든 코드를 붙여 넣어 주세요."
private const val NETWORK_ERROR = "인터넷 연결을 확인해 주세요. 변경은 보관했고 다음에 다시 보내요."
private const val SERVER_ERROR = "장부에 보내지 못했어요. 변경은 보관했고 다음에 다시 보내요."

internal data class Card(val id: Long, val name: String, val keywords: String?, val last4: String?, val mode: String) {
    val numbers = last4.orEmpty().split(", ").filter { it.isNotEmpty() }
    val words = keywords.orEmpty().split(',', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    fun json() = JSONObject().put("id", id).put("name", name).putN("keywords", keywords)
        .putN("last4", last4).put("mode", mode)

    companion object {
        fun read(id: Long, data: JSONObject, mode: String? = data.str("mode")): Card {
            val name = data.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw InputError("카드 이름을 입력해 주세요.")
            if (mode == null || mode !in MODES) throw InputError("카드 사용 방식을 골라 주세요.")
            if (!data.isNull("keywords") && data.opt("keywords") !is String) throw InputError("카드 키워드를 확인해 주세요.")
            val keywords = data.str("keywords")?.trim()?.ifEmpty { null }
            val digits = if (data.isNull("last4")) "" else data.str("last4")?.trim()
                ?: throw InputError("카드 끝자리를 확인해 주세요.")
            val numbers = if (digits.isEmpty()) emptyList() else digits.split(',').map { it.trim() }.distinct()
            if (numbers.any { !it.matches(Regex("[0-9]{4}")) }) {
                throw InputError("끝자리는 숫자 네 자리씩 쉼표로 나눠 입력해 주세요.")
            }
            return Card(id, name, keywords, numbers.joinToString(", ").ifEmpty { null }, mode)
        }
    }
}

internal fun cardOf(cards: Collection<Card>, digits: String?, method: String?, raw: String?, merchant: String?): Card? {
    // 가게 이름에 들어간 카드사 이름은 카드 식별에 쓰지 않는다.
    val header = if (merchant.isNullOrBlank()) raw.orEmpty() else raw.orEmpty().replace(merchant, " ")
    val hay = (method.orEmpty() + " " + header).lowercase()
    fun named(card: Card) = card.words.any { it in hay }
    if (digits != null) {
        cards.filter { digits in it.numbers && (it.words.isEmpty() || named(it)) }.singleOrNull()?.let { return it }
    }
    return cards.filter { named(it) && (it.numbers.isEmpty() || digits == null) }.singleOrNull()
}

// 가게명에 붙은 승인번호나 마스킹된 카드번호가 파일·장부에 따라가지 않게 한다.
private val privateNumber = Regex("""(?:승인번호\s*)?(?:\d[ *\-]*){4,}|\*{2,}\d*""")
internal fun merchantName(value: String?): String? = value?.let {
    privateNumber.replace(it.take(256), " ").replace(Regex("\\s+"), " ").trim().take(100).ifEmpty { null }
}

internal class Payment(
    val facts: SharePayment, val source: String, val importRef: String? = null,
    var dedupeKey: String? = null, var decision: ShareDecision? = null,
) {
    val id get() = facts.id
    val cardId get() = facts.cardId
    val day get() = facts.at.toLocalDate()

    fun sameNotice(incoming: SharePayment, digest: String): Boolean {
        if (cardId != incoming.cardId) return false
        if (Duration.between(facts.at, incoming.at).abs() <= Duration.ofMinutes(10) &&
            dedupeKey?.contains("=$digest") == true) return true
        return facts.amount == incoming.amount && facts.cancel == incoming.cancel &&
            facts.at.truncatedTo(ChronoUnit.MINUTES) == incoming.at.truncatedTo(ChronoUnit.MINUTES) &&
            SharedRules.normalize(facts.merchant) == SharedRules.normalize(incoming.merchant)
    }

    fun canPair(source: String, incoming: SharePayment): Boolean {
        if (this.source == source || dedupeKey?.contains("$source=") == true) return false
        if (cardId != incoming.cardId || facts.amount != incoming.amount || facts.cancel != incoming.cancel) return false
        val distance = Duration.between(facts.at, incoming.at).abs()
        val merchant = SharedRules.normalize(facts.merchant)
        val other = SharedRules.normalize(incoming.merchant)
        if (this.source == "import" && dedupeKey == null) {
            return distance <= Duration.ofMinutes(3) && merchant == other
        }
        return distance <= Duration.ofMinutes(5) && (merchant in other || other in merchant)
    }

    fun details() = JSONObject().put("id", id).put("paid_at", facts.at.stamp()).put("amount", facts.amount)
        .putN("merchant", facts.merchant).put("cancel", facts.cancel).putN("share", decision?.share)
        .putN("rule", decision?.rule).putN("by", decision?.by)

    fun json() = details().put("card_id", cardId).put("source", source).putN("import_ref", importRef)
        .putN("dedupe_key", dedupeKey)

    companion object {
        fun read(row: JSONObject): Payment {
            val facts = SharePayment(row.getLong("id"), row.getLong("card_id"), row.getLong("amount"),
                row.str("merchant"), SharedRules.seoulTime(row.getString("paid_at")), row.getBoolean("cancel"))
            val source = row.getString("source")
            require(source in setOf("sms", "noti", "import") && facts.amount in 1..Int.MAX_VALUE.toLong())
            val decision = row.str("share")?.let {
                require(it in setOf("shared", "personal", "held", "review"))
                ShareDecision(it, row.getString("rule"), row.getString("by"))
            }
            return Payment(facts, source, row.str("import_ref"), row.str("dedupe_key"), decision)
        }
    }
}

internal class UnknownCard(val issuer: String, val last4: String?, val count: Int, val seen: LocalDateTime) {
    fun json() = JSONObject().put("issuer", issuer).putN("last4", last4).put("count", count).put("last_seen", seen.stamp())
}

private fun keywords(data: JSONObject, key: String): List<String> {
    val values = data.optJSONArray(key) ?: throw InputError("가게 목록을 확인해 주세요.")
    if (values.length() > 100) throw InputError("가게는 100개까지 입력할 수 있어요.")
    return (0 until values.length()).map {
        val text = (values.opt(it) as? String)?.trim() ?: throw InputError("가게 이름을 글자로 입력해 주세요.")
        if (text.codePointCount(0, text.length) > 30) throw InputError("가게 이름은 30자까지 입력할 수 있어요.")
        text
    }.filter { SharedRules.normalize(it).isNotEmpty() }.distinctBy { SharedRules.normalize(it) }
}

internal class BudgetState {
    var installId = ByteArray(4).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    var nextCard = 1L
    var nextPayment = 1L
    var startDate: LocalDate? = null
    val cards = linkedMapOf<Long, Card>()
    val payments = linkedMapOf<Long, Payment>()
    val unknown = mutableListOf<UnknownCard>()
    val disabled = mutableSetOf<String>()
    val hidden = mutableListOf<LocalDateTime>()
    var lastCapturedAt: String? = null

    var grocery = emptyList<String>()
    var solo = emptyList<String>()
    val memory = linkedMapOf<String, MerchantMemory>()
    val workDays = mutableMapOf<LocalDate, WorkDay>()
    var workSyncedAt: String? = null
    var workAttemptedAt: String? = null
    var holidays = emptySet<LocalDate>()

    var code: String? = null
    var connection: LedgerConnection? = null
    var blockedFingerprint: String? = null
    var lastSentAt: String? = null
    var lastError: String? = null
    val outbox = linkedSetOf<Long>()
    val sent = linkedSetOf<Long>()
    val withdrawals = linkedSetOf<Long>()
    val uncertain = linkedSetOf<Long>()
    var revision = 1L
    var reported = 0L
    var pendingReview = 0

    fun externalId(id: Long) = "sb-$installId-$id"
    fun active(p: Payment) = startDate?.let { p.day >= it } ?: true
    fun count(share: String) = payments.values.count { it.decision?.share == share && active(it) }

    fun removeRegisteredHints() {
        unknown.removeAll { cardOf(cards.values, it.last4, it.issuer, null, null) != null }
    }

    fun setDecision(p: Payment, decision: ShareDecision?) {
        if (p.decision != decision) {
            p.decision = decision
            revision++
        }
    }

    fun reclassify(p: Payment, now: LocalDateTime) {
        // 취소는 reconcile에서 바뀐 승인 결과를 따라간다.
        val decision = if (!active(p) || p.facts.cancel) null else {
            classify(p, cards.getValue(p.cardId).mode, evening = p.day.atTime(21, 0) <= now)
        }
        setDecision(p, decision)
    }

    fun invalidate(now: LocalDateTime, matches: (Payment) -> Boolean) {
        for (p in payments.values) {
            if (p.decision?.by != "rule" || p.facts.cancel || !matches(p)) continue
            reclassify(p, now)
        }
    }

    fun invalidateMerchant(key: String, now: LocalDateTime) {
        invalidate(now) { SharedRules.normalize(it.facts.merchant) == key }
    }

    fun classify(p: Payment, mode: String, evening: Boolean) = SharedRules.classify(
        mode, p.facts.merchant, p.facts.amount, p.facts.at, grocery, solo, memory, evening, workDays[p.day], holidays,
    )!!

    // 미리보기와 저장 모두 승인을 먼저 분류하고 취소는 그 결과를 따른다.
    fun decisions(
        rows: Collection<Payment>, modes: Map<Long, Card> = cards,
        refresh: (Payment) -> Boolean = { false }, evening: (Payment) -> Boolean = { false },
    ): Map<Long, ShareDecision> {
        val result = mutableMapOf<Long, ShareDecision>()
        val cancels = mutableListOf<Payment>()
        for (p in rows) {
            if (!active(p)) continue
            val old = p.decision
            when {
                old?.by == "user" -> result[p.id] = old
                p.facts.cancel -> cancels.add(p)
                old != null && !refresh(p) -> result[p.id] = old
                else -> result[p.id] = classify(p, modes.getValue(p.cardId).mode, evening(p))
            }
        }
        if (cancels.isEmpty()) return result
        // 시작일 전 결제는 장부에 없어서 취소를 연결할 때만 개인으로 본다.
        val originals = rows.filterNot { it.facts.cancel }.map {
            if (!active(it)) result[it.id] = ShareDecision("personal", "before_start")
            it.facts
        }.groupBy { Triple(it.cardId, it.amount, SharedRules.normalize(it.merchant)) }
        for (p in cancels) {
            val key = Triple(p.cardId, p.facts.amount, SharedRules.normalize(p.facts.merchant))
            result[p.id] = SharedRules.followCancellation(p.facts, originals[key].orEmpty(), result)
        }
        return result
    }

    fun reconcile() {
        val decisions = decisions(payments.values)
        val desired = linkedSetOf<Long>()
        for (p in payments.values) {
            if (!active(p)) {
                if (p.decision?.by != "user") setDecision(p, null)
                continue
            }
            setDecision(p, decisions.getValue(p.id))
            if (p.decision?.share == "shared") desired.add(p.id)
        }
        val pending = count("review") + count("held")
        if (pending != pendingReview) {
            pendingReview = pending
            revision++
        }
        // 다시 공동으로 바뀌어도 예약한 철회를 먼저 끝낸다.
        withdrawals.addAll((sent + uncertain) - desired)
        outbox.retainAll(desired)
        outbox.addAll(desired.filter { it !in sent || it in withdrawals })
        outbox.removeAll { it in sent && it !in withdrawals }
    }

    fun memoryJson() = JSONArray(memory.values.sortedByDescending { it.updatedAt }.map {
        JSONObject().put("key", it.key).put("merchant", it.merchant).put("share", it.share).put("updated_at", it.updatedAt)
    })

    fun json() = JSONObject().put("version", 1).put("install_id", installId)
        .put("next_card", nextCard).put("next_payment", nextPayment).putN("start_date", startDate?.toString())
        .put("cards", JSONArray(cards.values.map { it.json() })).put("payments", JSONArray(payments.values.map { it.json() }))
        .put("unknown", JSONArray(unknown.map { it.json() })).put("disabled", JSONArray(disabled.toList()))
        .put("hidden", JSONArray(hidden.map { it.stamp() })).putN("last_captured_at", lastCapturedAt)
        .put("grocery", JSONArray(grocery)).put("solo", JSONArray(solo)).put("memory", memoryJson())
        .put("work_days", JSONArray(workDays.values.map { it.toJson() })).putN("work_synced_at", workSyncedAt)
        .putN("work_attempted_at", workAttemptedAt).putN("connection_code", code).putN("blocked_fingerprint", blockedFingerprint)
        .putN("last_sent_at", lastSentAt).putN("last_error", lastError)
        .put("outbox", JSONArray(outbox.toList())).put("sent", JSONArray(sent.toList()))
        .put("withdrawals", JSONArray(withdrawals.toList())).put("uncertain", JSONArray(uncertain.toList()))
        .put("status_revision", revision).put("reported_revision", reported)

    fun load(o: JSONObject) {
        require(o.getInt("version") == 1)
        installId = o.getString("install_id").also { require(it.matches(Regex("[a-f0-9]{8}"))) }
        startDate = o.str("start_date")?.let { LocalDate.parse(it) }
        for (row in o.getJSONArray("cards").objects()) {
            val card = Card.read(row.getLong("id"), row)
            require(card.id > 0 && cards.put(card.id, card) == null)
        }
        for (row in o.getJSONArray("payments").objects()) {
            val payment = Payment.read(row)
            require(payment.id > 0 && payment.cardId in cards && payments.put(payment.id, payment) == null)
        }
        for (row in o.getJSONArray("unknown").objects()) {
            unknown.add(UnknownCard(row.getString("issuer"), row.str("last4"), row.getInt("count"),
                SharedRules.seoulTime(row.getString("last_seen"))))
        }
        val apps = o.getJSONArray("disabled")
        for (i in 0 until apps.length()) disabled.add(apps.getString(i))
        val dates = o.getJSONArray("hidden")
        for (i in 0 until dates.length()) hidden.add(SharedRules.seoulTime(dates.getString(i)))
        lastCapturedAt = o.str("last_captured_at")
        grocery = keywords(o, "grocery")
        solo = keywords(o, "solo")
        for (row in o.getJSONArray("memory").objects()) {
            val entry = MerchantMemory(row.getString("key"), row.getString("merchant"), row.getString("share"), row.getString("updated_at"))
            require(entry.share in setOf("shared", "personal"))
            memory[entry.key] = entry
        }
        for (row in o.getJSONArray("work_days").objects()) {
            val day = workDayFromJson(row)
            workDays[day.date] = day
        }
        workSyncedAt = o.str("work_synced_at")
        workAttemptedAt = o.str("work_attempted_at")
        code = o.str("connection_code")
        connection = code?.let { LedgerConnection.parse(it) }
        blockedFingerprint = o.str("blocked_fingerprint")
        lastSentAt = o.str("last_sent_at")
        lastError = o.str("last_error")?.takeIf { it in setOf(CODE_ERROR, NETWORK_ERROR, SERVER_ERROR) }
        fun ids(key: String): List<Long> {
            val values = o.getJSONArray(key)
            return (0 until values.length()).map { values.getLong(it) }
        }
        outbox.addAll(ids("outbox"))
        sent.addAll(ids("sent"))
        withdrawals.addAll(ids("withdrawals"))
        uncertain.addAll(ids("uncertain"))
        nextCard = maxOf(o.getLong("next_card"), (cards.keys.maxOrNull() ?: 0L) + 1)
        val used = payments.keys + sent + withdrawals + uncertain + outbox
        nextPayment = maxOf(o.getLong("next_payment"), (used.maxOrNull() ?: 0L) + 1)
        revision = o.getLong("status_revision")
        reported = o.getLong("reported_revision")
        pendingReview = count("review") + count("held")
        reconcile()
    }
}

internal class MissingItem : Exception()

class Store(private val file: File, private val clock: () -> LocalDateTime = ::nowSeoul) {
    private val listeners = mutableListOf<() -> Unit>()
    private val sending = AtomicBoolean(false)
    private val reporting = AtomicBoolean(false)
    private val syncingWork = AtomicBoolean(false)
    private var pendingImport: ImportFile? = null
    private var state: BudgetState

    init {
        val loaded = if (!file.exists()) null else try {
            readState()
        } catch (_: Exception) {
            file.copyTo(File(file.path + ".broken"), overwrite = true)
            null
        }
        state = loaded ?: BudgetState()
        if (loaded == null) save()
    }

    private fun readState() = BudgetState().apply { load(parseObject(file.readText())) }

    private fun save() {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(state.json().toString())
        if (!tmp.renameTo(file)) throw IOException("결제를 저장하지 못했어요.")
    }

    fun addListener(l: () -> Unit) { synchronized(this) { listeners.add(l) } }
    fun removeListener(l: () -> Unit) { synchronized(this) { listeners.remove(l) } }

    private inline fun <T> change(block: BudgetState.() -> T): T = change(block) { it }

    // 취소의 응답도 원래 결제를 따라간 뒤의 값으로 만든다.
    private inline fun changePayment(block: BudgetState.() -> Payment): JSONObject = change(block) { item(it) }

    private inline fun <T, R> change(block: BudgetState.() -> T, read: BudgetState.(T) -> R): R {
        val (value, callbacks) = synchronized(this) {
            val result = state.block()
            state.reconcile()
            try {
                save()
            } catch (_: Exception) {
                state = readState()
                throw InputError("변경을 저장하지 못했어요. 저장 공간을 확인해 주세요.")
            }
            state.read(result) to listeners.toList()
        }
        callbacks.forEach { runCatching { it() } }
        return value
    }

    fun ensureStartDate(today: LocalDate = today()) {
        change {
            if (startDate != null) return
            startDate = today.withDayOfMonth(1)
        }
    }

    internal fun setStartDate(value: String?, today: LocalDate = today()) {
        val date = value?.takeIf { it.length == 10 }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        if (date == null || date < LocalDate.of(2020, 1, 1) || date > today.plusDays(366)) {
            throw InputError("시작 날짜를 확인해 주세요.")
        }
        change {
            if (startDate == date) return
            startDate = date
        }
    }

    fun isSourceEnabled(pkg: String): Boolean = synchronized(this) { pkg in APPS && pkg !in state.disabled }

    internal fun setSource(pkg: String, enabled: Boolean) {
        if (pkg !in APPS) throw MissingItem()
        change {
            if (enabled) disabled.remove(pkg) else disabled.add(pkg)
        }
    }

    fun noteHidden(now: LocalDateTime = nowSeoul()) {
        change {
            hidden.removeAll { it < now.minusDays(7) }
            hidden.add(now)
        }
    }

    fun reviewCount(): Int = synchronized(this) { state.count("review") }

    fun status(device: JSONObject): JSONObject {
        ensureStartDate()
        val now = nowSeoul()
        return synchronized(this) {
            with(state) {
                JSONObject().apply { for (key in device.keys()) put(key, device.get(key)) }
                    .put("setup_done", device.optBoolean("notification_access") && connection != null && cards.isNotEmpty())
                    .put("connected", connection != null).putN("host", connection?.host).putN("start_date", startDate?.toString())
                    .put("pending", (outbox + withdrawals).size).put("sent_count", sent.size)
                    .putN("last_sent_at", lastSentAt).putN("last_error", lastError)
                    .put("retry_blocked", connection?.let { it.fingerprint == blockedFingerprint } ?: false)
                    .put("review_count", count("review")).put("held_count", count("held")).put("card_count", cards.size)
                    .put("chosen_count", payments.values.count { it.decision?.by == "user" && active(it) })
                    .put("memory_count", memory.size)
                    .putN("work_synced_at", workSyncedAt).putN("last_captured_at", lastCapturedAt)
                    .put("hidden_count", hidden.count { it in now.minusDays(7)..now })
            }
        }
    }

    fun ingest(text: String?, source: String, now: LocalDateTime = nowSeoul()): IngestResult {
        if (source != "noti" && source != "sms") return IngestResult("ignored")
        val parsed = Parsing.parseMessage(text, now) ?: return IngestResult("ignored")
        val clean = Parsing.normalize(text)
        val digits = Parsing.cardDigits(clean)
        val at = SharedRules.seoulTime(parsed.occurredAt)
        val merchant = merchantName(parsed.counterparty)
        return change {
            if (startDate == null) startDate = now.toLocalDate().withDayOfMonth(1)
            val card = cardOf(cards.values, digits, parsed.method, clean, parsed.counterparty)
            if (card == null) {
                val old = unknown.find { it.issuer == parsed.method && it.last4 == digits }
                if (old != null) unknown.remove(old)
                unknown.add(0, UnknownCard(parsed.method, digits, (old?.count ?: 0) + 1, now))
                if (unknown.size > 10) unknown.removeAt(unknown.lastIndex)
                return@change IngestResult("unknown_card")
            }
            lastCapturedAt = now.stamp()
            // 글에 시각이 없으면 at은 매번 달라지므로 시간 범위는 지문과 따로 비교한다.
            val digest = MessageDigest.getInstance("SHA-256").digest("${card.id}|$clean".toByteArray())
                .joinToString("") { "%02x".format(it) }
            val key = "$source=$digest"
            // 문자 한 건을 비슷한 두 번의 앱 결제에 중복으로 붙이지 않는다.
            val facts = SharePayment(nextPayment, card.id, parsed.amount, merchant, at, parsed.cancel)
            val other = payments.values.firstOrNull { it.sameNotice(facts, digest) }
                ?: payments.values.asSequence().filter { it.canPair(source, facts) }
                    .minByOrNull { Duration.between(it.facts.at, at).abs() }
            if (other != null) {
                if (other.dedupeKey?.contains(key) != true) {
                    other.dedupeKey = other.dedupeKey?.let { "$it:$key" } ?: key
                }
                return@change IngestResult("duplicate", other.id)
            }
            nextPayment++
            payments[facts.id] = Payment(facts, source, dedupeKey = key)
            IngestResult("added", facts.id)
        }
    }

    @Synchronized
    internal fun cards(): JSONObject = with(state) {
        val groups = payments.values.groupBy { it.cardId }
        JSONObject().put("items", JSONArray(cards.values.map { card ->
            val rows = groups[card.id].orEmpty()
            card.json().put("count", rows.size).putN("last_paid_at", rows.maxOfOrNull { it.facts.at }?.stamp())
        })).put("unknown", JSONArray(unknown.map { it.json() }))
    }

    internal fun saveCard(data: JSONObject, cardId: Long? = null): Long = change {
        if (cardId != null && cardId !in cards) throw MissingItem()
        val card = Card.read(cardId ?: nextCard, data)
        if (cards.values.any { it.id != card.id && it.numbers.any { n -> n in card.numbers } }) {
            throw InputError("이 끝자리는 다른 카드에 이미 등록돼 있어요.")
        }
        if (cardId == null) nextCard++
        val previous = cards.put(card.id, card)
        if (previous != null && previous.mode != card.mode) invalidate(clock()) { it.cardId == card.id }
        removeRegisteredHints()
        card.id
    }

    internal fun deleteCard(id: Long) {
        change {
            if (cards.remove(id) == null) throw MissingItem()
            payments.values.removeAll { it.cardId == id }
        }
    }

    internal fun forgetUnknown(issuer: String, last4: String?) {
        change {
            if (!unknown.removeAll { it.issuer == issuer && it.last4 == last4 }) throw MissingItem()
        }
    }

    private fun BudgetState.item(p: Payment) = p.details().put("merchant", p.facts.merchant ?: "카드 결제")
        .put("card_name", cards.getValue(p.cardId).name).put("sent", p.id in sent)

    @Synchronized
    internal fun payments(days: Int = 45, today: LocalDate = today()): JSONObject = with(state) {
        val from = today.minusDays(days.coerceIn(1, 45).toLong() - 1)
        val rows = payments.values.filter { active(it) && it.day in from..today }
            .sortedWith(compareByDescending<Payment> { it.facts.at }.thenByDescending { it.id })
        JSONObject().put("items", JSONArray(rows.map { item(it) }))
    }

    internal fun updatePayment(id: Long, share: String, remember: Boolean = false): JSONObject = changePayment {
        if (share !in setOf("shared", "personal")) throw InputError("공동 또는 개인을 골라 주세요.")
        val p = payments[id]?.takeIf { active(it) } ?: throw MissingItem()
        setDecision(p, ShareDecision(share, "user", "user"))
        val merchant = p.facts.merchant.orEmpty()
        val key = SharedRules.normalize(merchant)
        if (remember && key.isNotEmpty()) {
            memory[key] = MerchantMemory(key, merchant, share, LedgerPayment.sentAt())
            invalidateMerchant(key, clock())
        }
        p
    }

    internal fun resetChoices(): JSONObject = change {
        val now = clock()
        val shops = memory.size
        memory.clear()
        var chosen = 0
        for (p in payments.values) {
            val decision = p.decision ?: continue
            val userChoice = decision.by == "user"
            if (!userChoice && decision.rule != "memory") continue
            if (userChoice) chosen++
            reclassify(p, now)
        }
        JSONObject().put("payments", chosen).put("shops", shops)
    }

    internal fun undoChoice(id: Long, forget: Boolean): JSONObject = changePayment {
        val p = payments[id]?.takeIf { active(it) && it.decision?.by == "user" } ?: throw MissingItem()
        val now = clock()
        if (forget) {
            val key = SharedRules.normalize(p.facts.merchant)
            if (memory.remove(key) != null) invalidateMerchant(key, now)
        }
        reclassify(p, now)
        p
    }

    @Synchronized
    internal fun rules(today: LocalDate = today()): JSONObject = with(state) {
        val work = SharedRules.workSchedule(today, workDays[today], holidays)
        val hm = DateTimeFormatter.ofPattern("HH:mm")
        JSONObject().put("grocery", JSONArray(grocery)).put("solo", JSONArray(solo))
            .put("grocery_base", JSONArray(SharedRules.GROCERY)).put("solo_base", JSONArray(SharedRules.SOLO))
            .put("online", JSONArray(SharedRules.ONLINE)).put("delivery", JSONArray(SharedRules.DELIVERY))
            .put("memory", memoryJson()).put("work_today", JSONObject().put("date", today.toString()).put("source", work.source)
                .put("windows", JSONArray(work.windows.map {
                    JSONObject().put("start", it.start.format(hm)).put("end", it.end.format(hm))
                })))
    }

    internal fun updateRules(data: JSONObject) {
        change {
            val newGrocery = if (data.has("grocery")) keywords(data, "grocery") else grocery
            val newSolo = if (data.has("solo")) keywords(data, "solo") else solo
            if (newGrocery == grocery && newSolo == solo) return
            grocery = newGrocery
            solo = newSolo
            invalidate(clock()) { true }
        }
    }

    internal fun forgetMemory(key: String) {
        val normalized = SharedRules.normalize(key)
        if (normalized.isEmpty()) throw InputError("기억한 가게를 골라 주세요.")
        change {
            if (memory.remove(normalized) == null) return
            invalidateMerchant(normalized, clock())
        }
    }

    fun setHolidays(dates: Set<LocalDate>) {
        val callbacks = synchronized(this) {
            if (state.holidays == dates) return
            state.holidays = dates.toSet()
            listeners.toList()
        }
        callbacks.forEach { runCatching { it() } }
    }

    fun settleEvening(now: LocalDateTime = nowSeoul()) {
        change {
            for (p in payments.values) {
                if (p.decision?.share == "held" && !p.facts.cancel && p.facts.at <= now && active(p)) {
                    setDecision(p, classify(p, cards.getValue(p.cardId).mode, evening = true))
                }
            }
            revision++
        }
    }

    fun setConnection(code: String?) {
        val parsed = code?.let { LedgerConnection.parse(it) }
        change {
            if (connection?.fingerprint != parsed?.fingerprint) {
                revision++
                workDays.clear()
                workSyncedAt = null
                workAttemptedAt = null
            }
            this.code = code?.trim()
            connection = parsed
            lastError = if (parsed != null && parsed.fingerprint == blockedFingerprint) CODE_ERROR else null
        }
    }

    private fun BudgetState.failure(response: LedgerResponse?, target: LedgerConnection) {
        lastError = when {
            response == null -> NETWORK_ERROR
            response.httpStatus in 400..499 -> {
                blockedFingerprint = target.fingerprint
                CODE_ERROR
            }
            else -> SERVER_ERROR
        }
    }

    private class Attempt(val target: LedgerConnection, val id: Long, val externalId: String, val payment: LedgerPayment?)

    private fun BudgetState.target() = connection?.takeUnless { it.fingerprint == blockedFingerprint }

    internal fun retry() {
        change {
            if (blockedFingerprint == null || blockedFingerprint != connection?.fingerprint) return
            blockedFingerprint = null
            lastError = null
            workAttemptedAt = null
            revision++
        }
    }

    fun send(transport: LedgerTransport) {
        if (!sending.compareAndSet(false, true)) return
        try {
            while (true) {
                val attempt = synchronized(this) {
                    val target = state.target() ?: return
                    val withdrawal = state.withdrawals.firstOrNull()
                    val id = withdrawal ?: state.outbox.firstOrNull() ?: return
                    val externalId = state.externalId(id)
                    val payment = if (withdrawal != null) null else {
                        // 응답을 잃거나 앱이 종료돼도 나중에 철회할 수 있게 요청 전에 저장한다.
                        state.uncertain.add(id)
                        save()
                        LedgerPayment.from(state.payments.getValue(id).facts, externalId)
                    }
                    Attempt(target, id, externalId, payment)
                }
                val response = try {
                    if (attempt.payment == null) transport.withdraw(attempt.target, attempt.externalId)
                    else transport.send(attempt.target, attempt.payment)
                } catch (_: Exception) { null }
                val accepted = if (attempt.payment == null) response?.withdrawn == true else response?.accepted == true
                change {
                    val same = connection?.fingerprint == attempt.target.fingerprint
                    if (!accepted) {
                        if (!same) return
                        failure(response, attempt.target)
                    } else {
                        uncertain.remove(attempt.id)
                        if (attempt.payment == null) {
                            withdrawals.remove(attempt.id)
                            sent.remove(attempt.id)
                        } else {
                            outbox.remove(attempt.id)
                            sent.add(attempt.id)
                            lastSentAt = LedgerPayment.sentAt()
                        }
                        if (same) lastError = null
                    }
                }
                if (!accepted) return
            }
        } finally {
            sending.set(false)
        }
    }

    @Synchronized
    fun reportRevision(): Long? = state.revision.takeIf { it != state.reported && state.target() != null }

    fun report(transport: LedgerTransport, appVersion: String) {
        if (!reporting.compareAndSet(false, true)) return
        try {
            val (target, version, count) = synchronized(this) {
                val version = reportRevision() ?: return
                Triple(state.connection!!, version, state.pendingReview.coerceIn(0, 999))
            }
            val response = try {
                transport.reportStatus(target, appVersion.take(40), count)
            } catch (_: Exception) { null }
            change {
                if (connection?.fingerprint != target.fingerprint) return
                if (response?.reported == true) {
                    reported = version
                    if (target.fingerprint != blockedFingerprint) lastError = null
                } else failure(response, target)
            }
        } finally {
            reporting.set(false)
        }
    }

    fun syncWorkDays(transport: LedgerTransport, force: Boolean = false, from: LocalDate? = null) {
        syncWorkDaysAt(transport, ZonedDateTime.now(SharedRules.SEOUL), force, from)
    }

    internal fun syncWorkDaysAt(
        transport: LedgerTransport, now: ZonedDateTime, force: Boolean = false, from: LocalDate? = null,
    ) {
        if (!syncingWork.compareAndSet(false, true)) return
        try {
            val local = now.withZoneSameInstant(SharedRules.SEOUL)
            val today = local.toLocalDate()
            val since = (from ?: today.minusDays(7)).coerceIn(today.minusDays(45), today)
            val target = synchronized(this) {
                val target = state.target() ?: return
                val last = state.workAttemptedAt?.let { runCatching { ZonedDateTime.parse(it) }.getOrNull() }
                if (!force && last != null && Duration.between(last, local).seconds in 0..599) return
                state.workAttemptedAt = local.toOffsetDateTime().toString()
                save()
                target
            }
            val response = try { transport.workDays(target, since) } catch (_: Exception) { null }
            change {
                if (connection?.fingerprint != target.fingerprint) return
                if (response?.httpStatus == 200 && response.days != null) {
                    workDays.keys.removeAll { it < today.minusDays(45) || it in since..today }
                    response.days.filter { it.date in since..today }.forEach { workDays[it.date] = it }
                    workSyncedAt = local.toOffsetDateTime().toString()
                    if (target.fingerprint != blockedFingerprint) lastError = null
                } else failure(response, target)
            }
        } finally {
            syncingWork.set(false)
        }
    }

    fun loadImport(text: String) {
        ensureStartDate()
        synchronized(this) {
            pendingImport = null
            pendingImport = ImportFile.parse(text)
        }
    }

    @Synchronized
    internal fun importPreview(now: LocalDateTime = clock()): JSONObject =
        pendingImport?.preview(state, now) ?: JSONObject().put("ready", false)

    @Synchronized
    internal fun cancelImport() {
        pendingImport = null
    }

    internal fun confirmImport(
        data: JSONObject, refreshWork: (Boolean, LocalDate?) -> Unit, now: LocalDateTime = clock(),
    ): JSONObject {
        val (backup, choices, from) = synchronized(this) {
            val backup = pendingImport ?: throw InputError("먼저 백업 파일을 골라 주세요.")
            val choices = backup.choices(data, state)
            val today = now.toLocalDate()
            val from = state.startDate?.coerceIn(today.minusDays(45), today)?.takeIf { state.connection != null }
            Triple(backup, choices, from)
        }
        if (from != null) refreshWork(true, from)
        return change {
            if (pendingImport !== backup) throw InputError("가져올 파일을 다시 확인해 주세요.")
            val result = backup.applyTo(this, choices, now)
            pendingImport = null
            result
        }
    }

    companion object {
        private val APPS = linkedMapOf(
            "com.shcard.smartpay" to "신한 SOL페이",
            "com.kbcard.cxh.appcard" to "KB Pay",
            "kr.co.samsungcard.mpocket" to "삼성카드",
            "com.hyundaicard.appcard" to "현대카드",
            "com.lcacApp" to "롯데카드",
            "com.hanaskcard.paycla" to "하나Pay",
            "com.wooricard.smartapp" to "우리카드",
            "com.ibk.cdp" to "IBK 카드",
            "nh.smart.nhallonepay" to "NH pay",
        )
        val SOURCES: LinkedHashMap<String, String> get() = LinkedHashMap(APPS)
    }
}
