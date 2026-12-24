package com.taxioo.budgetcollector.core

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime

class RowMatch(val row: ScreenNode, val target: ScreenNode, val purchasedAt: OffsetDateTime)

/** In-memory evidence across scrolling, retries and the final re-read. Never retain bounds or log labels. */
internal class CandidateGuard {
    enum class State { NEED_MORE, READY, CHANGED }
    private var seen: List<List<String>>? = null
    private var complete = false
    val started get() = seen != null

    fun check(rows: List<List<ScreenNode>>, startKnown: Boolean, endKnown: Boolean): State {
        val keys = rows.map { row -> row.flatMap { listOf(it.viewId.orEmpty(), it.cls, it.label) } }
        val old = seen
        if (keys.isEmpty() || old == null && !startKnown ||
            old != null && (keys.take(old.size) != old || complete && old != keys)) return State.CHANGED
        seen = keys
        if (complete || endKnown) {
            complete = true
            return State.READY
        }
        return State.NEED_MORE
    }
}

/** All date headers count, including collapsed orders and nodes clipped by a WebView. */
internal class DatedOrders(private val root: ScreenNode, private val source: String, private val cards: List<Card>,
                           private val endMarker: Boolean = false) {
    // A Naver header lacks the year. Resolve it only once we know the reference payment.
    class Card(val day: LocalDate?, val nodes: List<ScreenNode>, val naverAmount: Long? = null)
    private val item = Regex("($WON_NUMBER)원/([1-9]\\d{0,3})개")
    val empty get() = cards.isEmpty()

    fun contains(day: LocalDate) = cards.any { it.day == day }
    fun checkDay(payment: Payment, guard: CandidateGuard, atStart: Boolean, atEnd: Boolean): CandidateGuard.State {
        val day = payment.paidAt.atZoneSameInstant(SEOUL).toLocalDate()
        return guard.check(cards.filter { it.day == day }.map(::ownNodes),
            atStart || cards.any { it.day?.isAfter(day) == true },
            atEnd || cards.any { it.day?.isBefore(day) == true })
    }
    /** The last loaded card also holds the page's footer, which changes when older orders are appended. */
    private fun ownNodes(card: Card): List<ScreenNode> {
        val end = card.nodes.indexOfLast {
            when (source) {
                "coupang" -> it.cls.endsWith("Button") && it.label == Recipes.COUPANG_MANAGE
                "11st" -> it.detailLink(Recipes.ELEVEN_DETAIL)
                else -> it.clickable && it.label == Recipes.ORDER_DETAIL
            }
        }
        return if (end < 0) card.nodes else card.nodes.take(end + 1)
    }
    fun confirmsMissing(day: LocalDate, atEnd: Boolean): Boolean = !contains(day) &&
        (atEnd || endMarker || cards.lastOrNull()?.day?.isBefore(day) == true) && cards.all { card ->
            // Even collapsed Coupang orders expose the menu beside their date.
            if (source == "coupang") card.nodes.any { it.cls.endsWith("Button") && it.clickable }
            else if (source == "11st") card.nodes.any { it.detailLink(Recipes.ELEVEN_DETAIL) } && netAmount(card) != null
            else card.nodes.any { it.label == Recipes.ORDER_DETAIL && it.clickable }
        }

    private fun naverTimes(paidAt: OffsetDateTime): List<OffsetDateTime>? =
        cards.map { RowFinder.naverTime(it.nodes.first().label, paidAt) ?: return null }

    private fun inRange(time: OffsetDateTime, payment: Payment) =
        Duration.between(time, payment.paidAt).abs() <= Duration.ofMinutes(60)

    fun contains(payment: Payment): Boolean = if (source == "naverpay")
        naverTimes(payment.paidAt)?.any { inRange(it, payment) } == true
    else contains(payment.paidAt.atZoneSameInstant(SEOUL).toLocalDate())

    fun confirmsMissing(payment: Payment, atEnd: Boolean): Boolean {
        if (source != "naverpay") return confirmsMissing(payment.paidAt.atZoneSameInstant(SEOUL).toLocalDate(), atEnd)
        val times = naverTimes(payment.paidAt) ?: return false
        return times.zipWithNext().none { (a, b) -> a < b } && times.none { inRange(it, payment) } &&
            (atEnd || times.last().isBefore(payment.paidAt.minusHours(1))) &&
            cards.all { it.naverAmount != null && it.nodes.any { n -> n.detailLink(Recipes.NAVER_DETAIL) } }
    }

    private fun naverOrder(payment: Payment?): RowMatch? {
        val times = naverTimes(payment?.paidAt ?: OffsetDateTime.now(SEOUL)) ?: return null
        val index = if (payment == null) 0 else {
            val groups = cards.indices.filter { inRange(times[it], payment) }.groupBy { times[it] }.values
            val group = if (groups.size == 1) groups.single() else groups.singleOrNull { indices ->
                indices.sumOf { cards[it].naverAmount ?: return null } == payment.amount.toLong()
            } ?: return null
            group.first()
        }
        val card = cards[index]
        val target = card.nodes.singleOrNull { it.detailLink(Recipes.NAVER_DETAIL) } ?: return null
        return match(card, target, times[index])
    }

    private fun netAmount(card: Card): Long? {
        val amounts = card.nodes.filter { it.cls.endsWith("TextView") || source == "11st" && it.children.isEmpty() }.mapNotNull { node ->
            val text = compact(node.label)
            if ("원/" !in text) return@mapNotNull null
            val match = item.matchEntire(text) ?: return null
            match.groupValues[1].replace(",", "").toIntOrNull()?.toLong() ?: return null
        }
        return amounts.takeIf { it.isNotEmpty() }?.sum()
    }

    /** A null payment is the explicit, local-only navigation test. Newest first, including ties. */
    fun select(payment: Payment?, attemptCount: Int = 0): RowMatch? {
        if (empty || payment != null && payment.amount <= 0) return null
        if (source == "naverpay") return naverOrder(payment)
        val card = if (payment == null) cards.first() else {
            val day = payment.paidAt.atZoneSameInstant(SEOUL).toLocalDate()
            val sameDay = cards.filter { it.day == day }
            if (isDateOnlyShop(source) && sameDay.isNotEmpty()) {
                // The list's product prices do not prove the card amount. Only the detail can do that.
                sameDay[attemptCount.coerceAtLeast(0) % sameDay.size]
            } else if (sameDay.size > 1 && source == "11st") {
                sameDay.filter { (netAmount(it) ?: return null) == payment.amount.toLong() }.singleOrNull()
            } else sameDay.singleOrNull()
        } ?: return null
        val target = when (source) {
            "coupang" -> card.nodes.firstOrNull { it.cls.endsWith("Button") && it.label == Recipes.COUPANG_MANAGE }
            "11st" -> card.nodes.firstOrNull { it.detailLink(Recipes.ELEVEN_DETAIL) }
            else -> card.nodes.singleOrNull { it.clickable && it.label == Recipes.ORDER_DETAIL }
        } ?: return null
        val day = card.day ?: return null
        return match(card, target, day.atStartOfDay(SEOUL).toOffsetDateTime())
    }

    private fun match(card: Card, target: ScreenNode, at: OffsetDateTime): RowMatch? {
        if (!target.clickable || !SafeTap.allowed(target, root)) return null
        val row = RowFinder.commonParent(root, listOf(card.nodes.first(), target)) ?: return null
        return RowMatch(row, target, at)
    }
}

private fun ScreenNode.detailLink(expected: String) =
    clickable && cls.substringAfterLast('.') == "View" && label == expected

object RowFinder {
    private val lotteDate = Regex("(\\d{4})\\.(\\d{2})\\.(\\d{2})\\([^)]*\\)\\s+(\\d{2}):(\\d{2}):(\\d{2})")
    private val naverDate = Regex("""(\d{1,2})\.(\d{1,2})\.\s+(\d{2}):(\d{2})\s+주문""")
    private val naverPrice = Regex("(?:총\\s*)?($WON_NUMBER)원")
    private val elevenDate = Regex("""(\d{4})/(\d{2})/(\d{2})""")
    private val elevenEnd = Regex("""\d{4}년(?:\s*\d{1,2}월)?""")
    private val baeminDate = Regex("^(\\d{1,2})\\.\\s*(\\d{1,2})\\s*\\([^)]*\\)(함께주문)?$")
    private val eatsDate = Regex("^(\\d{4})-(\\d{2})-(\\d{2})\\s+(오전|오후)\\s+(\\d{1,2}):(\\d{2})$")
    private val amount = Regex("^([\\d,]+)원$")
    private val coupangDate = Regex("(\\d{4})\\.\\s*(\\d{1,2})\\.\\s*(\\d{1,2})")
    private val gmarketDate = Regex("(\\d{4})\\.(\\d{2})\\.(\\d{2})")
    internal fun orderDay(text: String, source: String): LocalDate? {
        val date = when (source) {
            "coupang" -> coupangDate
            "11st" -> elevenDate
            else -> gmarketDate
        }
        val parts = date.matchEntire(text.trim())?.groupValues ?: return null
        return try { LocalDate.of(parts[1].toInt(), parts[2].toInt(), parts[3].toInt()) }
        catch (_: java.time.DateTimeException) { null }
    }

    internal fun orders(root: ScreenNode, source: String): DatedOrders? {
        val all = when (source) {
            "naverpay" -> return naverOrders(root, ShopNavigation.listContainer(root, source) ?: return null)
            "11st" -> ShopNavigation.listContainer(root, source)?.nodes() ?: return null
            "coupang", "gmarket" -> {
                val listId = if (source == "coupang") "order-list-scroll-root" else "box__order"
                val lists = root.nodes().filter { it.viewId == listId }
                if (lists.size > 1) return null
                (lists.singleOrNull() ?: root).nodes()
            }
            else -> return null
        }
        val eleven = source == "11st"
        val nodes = if (eleven) all.takeWhile { !elevenEnd.matches(it.label.trim()) } else all
        val header = if (eleven) elevenDate else coupangDate
        val headers = nodes.indices.filter { nodes[it].cls.endsWith("TextView") && header.matches(nodes[it].label.trim()) }
        val empty = eleven && nodes.any { it.label == Recipes.ELEVEN_EMPTY }
        if (headers.isEmpty() != empty) return null
        if (eleven && nodes.take(headers.firstOrNull() ?: nodes.size).any { it.detailLink(Recipes.ELEVEN_DETAIL) })
            return null
        var previous: LocalDate? = null
        val cards = headers.mapIndexed { index, start ->
            val day = orderDay(nodes[start].label, source) ?: return null
            if (previous?.isBefore(day) == true) return null
            previous = day
            DatedOrders.Card(day, nodes.subList(start, headers.getOrNull(index + 1) ?: nodes.size))
        }
        return DatedOrders(root, source, cards, endMarker = empty || nodes.size < all.size)
    }

    internal fun naverTime(text: String, reference: OffsetDateTime): OffsetDateTime? {
        val parts = naverDate.matchEntire(text.trim())?.groupValues?.drop(1)?.map(String::toInt) ?: return null
        val year = reference.atZoneSameInstant(SEOUL).year
        return (year - 1..year + 1).mapNotNull {
            try { LocalDateTime.of(it, parts[0], parts[1], parts[2], parts[3]).atZone(SEOUL).toOffsetDateTime() }
            catch (_: java.time.DateTimeException) { null }
        }.minByOrNull { Duration.between(it, reference).abs() }
    }

    private fun naverOrders(root: ScreenNode, web: ScreenNode): DatedOrders? {
        fun marker(n: ScreenNode) = n.label == "추가상품" || naverDate.matches(n.label.trim())
        // No date belongs to an independently scrolling recommendation strip.
        val all = web.nodes()
        val carousels = all.filter { it.scrollable && it !== web }.flatMap {
            val strip = it.nodes()
            if (strip.none(::marker)) strip else emptyList()
        }.toSet()
        val nodes = all.filterNot { it in carousels }
        val headers = nodes.indices.filter { marker(nodes[it]) }
        if (headers.isEmpty() || nodes[headers.first()].label == "추가상품") return null
        val parents = nodes.flatMap { parent -> parent.children.map { it to parent } }.toMap()
        fun price(node: ScreenNode) = naverPrice.matchEntire(node.label.trim())?.groupValues?.get(1)
            ?.replace(",", "")?.toIntOrNull()?.toLong()
        val cards = mutableListOf<DatedOrders.Card>()
        for ((i, start) in headers.withIndex()) {
            val extra = nodes[start].label == "추가상품"
            // Prefer the smallest complete row. In a flat WebView, stop before a separate carousel.
            val fields = generateSequence(nodes[start]) { parents[it] }.map { it.nodes().filterNot(carousels::contains) }
                .takeWhile { group -> group.count(::marker) == 1 }
                .firstOrNull { group -> group.any { price(it) != null } &&
                    (extra || group.any { it.detailLink(Recipes.NAVER_DETAIL) }) }
                ?: nodes.subList(start, headers.getOrNull(i + 1) ?: nodes.size)
            val price = fields.mapNotNull(::price).distinct().singleOrNull()
            if (extra) {
                val previous = cards.removeAt(cards.lastIndex)
                val total = if (price == null || previous.naverAmount == null) null else price + previous.naverAmount
                cards += DatedOrders.Card(null, previous.nodes, total)
            } else {
                val target = fields.singleOrNull { it.detailLink(Recipes.NAVER_DETAIL) } ?: return null
                cards += DatedOrders.Card(null, listOf(nodes[start], target), price)
            }
        }
        return DatedOrders(root, "naverpay", cards)
    }

    fun time(text: String, source: String, payment: Payment): OffsetDateTime? = when {
        isDateOnlyShop(source) || source == "11st" -> orderDay(text, source)?.atStartOfDay(SEOUL)?.toOffsetDateTime()
        source == "naverpay" -> naverTime(text, payment.paidAt)
        source == "coupangeats" -> eatsTime(text)
        else -> lotteTime(text)
    }
    internal fun lotteTime(text: String): OffsetDateTime? = try {
        val m = lotteDate.matchEntire(text.trim())
        if (m == null) null else {
            val parts = m.groupValues.drop(1).map(String::toInt)
            val date = LocalDateTime.of(parts[0], parts[1], parts[2], parts[3], parts[4], parts[5])
            date.atZone(SEOUL).toOffsetDateTime()
        }
    } catch (_: Exception) { null }
    fun find(root: ScreenNode, source: String, payment: Payment, attemptCount: Int = 0): RowMatch? {
        if (isDateOnlyShop(source)) return orders(root, source)?.select(payment, attemptCount)
        if (source == "naverpay" || source == "11st") return orders(root, source)?.select(payment)?.takeIf {
            ShopNavigation.rowVisible(root, source, it.target) && SafeTap.coordinateAllowed(it.target, it.row, root)
        }
        if (source == "baemin") return baemin(root, payment)
        if (source == "coupangeats") return coupangEats(root, payment)
        return if (isMart(source)) MartNavigation.select(root, source, payment, attemptCount) else null
    }

    private fun baemin(root: ScreenNode, payment: Payment): RowMatch? {
        if (payment.amount <= 0) return null
        val nodes = root.nodes()
        val starts = nodes.indices.filter { nodes[it].label.trim() == Recipes.BAEMIN_LIST }
        val paidDate = payment.paidAt.atZoneSameInstant(SEOUL).toLocalDate()
        val candidates = starts.mapIndexedNotNull { index, start ->
            val segment = nodes.subList(start, starts.getOrNull(index + 1) ?: nodes.size)
            val texts = segment.map { it.label.trim() }
            val date = texts.mapNotNull { baeminDate.matchEntire(it) }.singleOrNull() ?: return@mapIndexedNotNull null
            if (date.groupValues[3].isNotEmpty() || date.groupValues[1].toInt() != paidDate.monthValue ||
                date.groupValues[2].toInt() != paidDate.dayOfMonth) return@mapIndexedNotNull null
            val labelIndex = texts.indexOf("결제금액")
            if (labelIndex < 0) return@mapIndexedNotNull null
            val end = (labelIndex + 1 until texts.size).firstOrNull { texts[it].startsWith("배달팁") }
                ?: return@mapIndexedNotNull null
            val lastAmount = texts.subList(labelIndex + 1, end).lastOrNull { amount.matches(it) }
                ?.removeSuffix("원")?.replace(",", "")?.toIntOrNull()
            if (lastAmount != payment.amount) null else segment
        }
        val segment = candidates.singleOrNull() ?: return null
        val target = segment.first()
        if (!target.clickable || !target.cls.endsWith("Button") || !SafeTap.allowed(target, root)) return null
        val row = commonParent(root, segment) ?: return null
        return RowMatch(row, target, paidDate.atStartOfDay(SEOUL).toOffsetDateTime())
    }

    internal fun commonParent(root: ScreenNode, nodes: List<ScreenNode>): ScreenNode? {
        val parents = mutableMapOf<ScreenNode, ScreenNode>()
        fun visit(node: ScreenNode) {
            for (child in node.children) { parents[child] = node; visit(child) }
        }
        visit(root)
        var common = nodes.firstOrNull() ?: return null
        for (node in nodes) {
            val ancestors = generateSequence(node) { parents[it] }.toSet()
            while (common !in ancestors) common = parents[common] ?: return null
        }
        return common
    }

    private fun eatsTime(text: String): OffsetDateTime? = try {
        eatsDate.matchEntire(text.trim())?.groupValues?.let { parts ->
            val hour = parts[5].toInt()
            if (hour !in 1..12) null else LocalDateTime.of(parts[1].toInt(), parts[2].toInt(), parts[3].toInt(),
                hour % 12 + if (parts[4] == "오후") 12 else 0, parts[6].toInt()).atZone(SEOUL).toOffsetDateTime()
        }
    } catch (_: Exception) { null }

    private fun coupangEats(root: ScreenNode, payment: Payment): RowMatch? {
        if (payment.amount <= 0) return null
        fun details(node: ScreenNode): Pair<OffsetDateTime, Int>? {
            val texts = node.parserTexts()
            val stamp = texts.mapNotNull(::eatsTime).singleOrNull() ?: return null
            val price = texts.filter { amount.matches(it) }.singleOrNull()
                ?.removeSuffix("원")?.replace(",", "")?.toIntOrNull() ?: return null
            return stamp to price
        }
        val nodes = root.nodes()
        val cards = nodes.filter { it.viewId?.endsWith("order_history_previous_card") == true }
        fun complete(node: ScreenNode) = details(node) != null && node.nodes().any { it.label == "영수증" }
        val rows = if (cards.isNotEmpty()) cards else nodes.filter { node ->
            complete(node) && node.children.none { complete(it) }
        }
        val candidates = rows.mapNotNull { row ->
            val (stamp, price) = details(row) ?: return@mapNotNull null
            if (price >= payment.amount && Duration.between(stamp, payment.paidAt).abs() <= Duration.ofMinutes(10))
                row to stamp else null
        }
        val (row, stamp) = candidates.singleOrNull() ?: return null
        val target = row.nodes().filter { it.label == "영수증" }.singleOrNull() ?: return null
        if (!SafeTap.allowed(target, root) ||
            (!target.clickable && target.bounds != null && !SafeTap.coordinateAllowed(target, row, if (root.bounds == null) row else root))) return null
        return RowMatch(row, target, stamp)
    }
}
