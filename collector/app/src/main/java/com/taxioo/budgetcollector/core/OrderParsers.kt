package com.taxioo.budgetcollector.core

import java.time.LocalDate
import java.time.OffsetDateTime

internal const val WON_NUMBER = """(?:\d{1,3}(?:,\d{3})+|\d+)"""
private val won = Regex("(-?$WON_NUMBER)원")
private val labelledWon = Regex("(.*?[^\\d,\\-])(-?$WON_NUMBER)원")
private val digits = Regex("\\d+")
private fun String.amount() = replace(",", "").toInt()
private fun String.wonValue() = won.matchEntire(this)?.groupValues?.get(1)?.amount()
private fun String.paymentText() = compact(this).replace('−', '-')
private fun String.cancelled() = "취소" in this || "반품" in this

private val reversal = Regex("""(?:주문|상품|결제|구매|부분|전체)?(?:취소|반품|교환|환불).*""")
private val naverReversalHeadings = setOf("취소정보", "반품정보", "교환정보", "환불정보")
/** Gift cards are sent to a phone number, so their private block has its own heading. */
internal val naverRecipient = setOf("배송지", "수신자정보")
internal val shipmentStates = setOf("구매확정", "배송완료", "배송중", "배송준비중", "상품준비중", "결제완료",
    "주문완료", "발송완료", "발송준비중", "배송시작", "구매결정")

internal fun ScreenNode.reversedOrder(naver: Boolean = false): Boolean {
    val status = compact(label)
    // A Naver status is a View. Buttons (and their text children) offer actions even on a normal order.
    if (cls.endsWith("Button")) return false
    // Other texts can merely mention these words, such as the "교환권" state of a gift card.
    if (naver && cls.substringAfterLast('.') != "View") return status in naverReversalHeadings
    if (!naver && clickable && (status.endsWith("신청") || status.endsWith("요청"))) return false
    return reversal.matches(status)
}

/** Used both during capture and on standalone fixture trees. Only headings end the private section. */
internal class OrderSection(private val source: String) {
    var recipient = false
        private set
    var stopped = false
        private set

    fun include(value: CharSequence): Boolean {
        if (stopped) return false
        // No string copies of intervening accessibility text. Only compare with the next headings.
        if (source == "naverpay" && recipient) {
            if (!"결제정보".contentEquals(value) && !"환불정보".contentEquals(value)) return false
            recipient = false
            return true
        }
        val label = value.toString().trim()
        if (source == "naverpay" && (label == Recipes.NAVER_END || label == "포인트혜택")) stopped = true
        if (recipient) {
            val status = compact(label)
            if (status != "결제정보" && status !in shipmentStates && !reversal.matches(status)) return false
            recipient = false
        }
        if ((source == "naverpay" && label in naverRecipient) || (source == "11st" && label == "배송정보")) recipient = true
        return !stopped
    }
}

/** Preserve the class of status fields, without flattening private fields or duplicating a web label. */
internal fun ScreenNode.orderFields(source: String): List<ScreenNode> {
    val section = OrderSection(source)
    val fields = mutableListOf<ScreenNode>()
    fun visit(node: ScreenNode) {
        if (section.stopped) return
        val label = node.label.trim()
        if (!section.include(label)) {
            if (!section.stopped) node.children.forEach(::visit)
            return
        }
        val summary = node.children.isNotEmpty() && "주문번호" in label && "결제정보" in label
        if (!summary && source == "naverpay" && (label.contains("광고") || node.desc?.contains("광고") == true ||
                node.cls.endsWith("Button") && reversal.matches(compact(label)))) return
        val start = fields.size
        val include = !summary && label.isNotEmpty()
        if (include) fields += node
        for (child in node.children) visit(child)
        if (include && fields.size > start + 1) {
            val nested = fields.subList(start + 1, fields.size)
            val key = compact(label)
            if (nested.any { compact(it.label) == key } || compact(nested.joinToString("") { it.label }) == key)
                fields.removeAt(start)
        }
    }
    visit(this)
    return fields
}

private fun ScreenNode.webSection(id: String): ScreenNode? {
    if (viewId == id) return this
    return children.firstNotNullOfOrNull { it.webSection(id) }
}

private class OrderLines {
    private val lines = mutableListOf<ReceiptLine>()
    fun item(name: String, amount: Int, quantity: Int) {
        lines += ReceiptLine(lines.size + 1, "item", name, amount,
            unitPrice = if (amount % quantity == 0) amount / quantity else null, quantity = quantity)
    }
    fun add(kind: String, label: String, amount: Int) {
        if (amount != 0) lines += ReceiptLine(lines.size + 1, kind, label, amount)
    }
    fun total(kind: String) = Math.toIntExact(lines.filter { it.kind == kind }.sumOf { it.amount.toLong() })
    fun receipt(source: String, day: LocalDate, rawKey: String, card: Int, totalPaid: Int): Receipt? {
        return receipt(source, StoreMatcher.shop(source).label, day.atStartOfDay(SEOUL).toOffsetDateTime(),
            rawKey, card, totalPaid)
    }
    fun receipt(source: String, store: String, at: OffsetDateTime, rawKey: String, card: Int, totalPaid: Int): Receipt? {
        val adjust = total("adjust")
        if (card.toLong() - adjust != totalPaid.toLong()) return null
        return Receipt(source, store, at,
            lines, total("item"), -total("discount"), total("delivery"), adjust, card, rawKey).takeIf { it.valid() }
    }
}

class CoupangParser : ReceiptParser {
    companion object {
        const val RECEIPT_BUTTON = "카드영수증 보기"
        // Recipient Views sit between the receipt button and the first shipment heading.
        fun shipmentHeading(label: String): Boolean {
            val text = compact(label)
            return text.cancelled() || text in shipmentStates
        }
    }

    override fun parse(root: ScreenNode): Receipt? = try { read(root) } catch (_: Exception) { null }

    private val price = Regex("($WON_NUMBER)원([1-9]\\d{0,3})개")
    private val separatePrice = Regex("($WON_NUMBER)원")
    private val rocket = Regex("^(?:(?:ROCKET|LOGO)(?:_[A-Z]+)*(?:\\s+|$))+")
    private val cardLabel = Regex(".*카드.*/(?:일시불|[1-9]\\d*개월)")
    private val cash = Regex("(쿠팡캐시|쿠페이머니)(?:사용|결제|사용금액)?")
    private class Product(val name: String, val price: Int, val quantity: Int)

    private fun read(root: ScreenNode): Receipt? {
        val page = root.webSection("__next")?.children ?: return null
        val button = page.indexOfFirst { it.cls.endsWith("Button") && it.label == RECEIPT_BUTTON }
        if (button < 0) return null
        val header = page.take(button).flatMap { it.parserTexts() }
        val info = header.indexOf("결제 정보")
        if (info < 0) return null
        val identity = header.take(info)
        val stamp = identity.singleOrNull { it.endsWith(" 주문") } ?: return null
        val day = RowFinder.orderDay(stamp.removeSuffix(" 주문"), "coupang") ?: return null
        val key = identity.indices.singleOrNull { identity[it] == "주문번호" } ?: return null
        val rawKey = identity.getOrNull(key + 1)?.takeIf { digits.matches(it) } ?: return null

        var products: Int? = null
        var delivery: Int? = null
        var card: Int? = null
        var total: Int? = null
        val adjustments = mutableListOf<ReceiptLine>()
        var i = info + 1
        while (i < header.size) {
            val text = header[i++].paymentText()
            // A future reward is neither a discount nor a payment.
            if (text == "쿠팡캐시적립예정") {
                val reward = header.getOrNull(i++)?.paymentText()?.wonValue() ?: return null
                if (reward < 0) return null
                continue
            }
            val pair = labelledWon.matchEntire(text)?.groupValues ?: return null
            val label = pair[1]
            val amount = pair[2].amount()
            when {
                label == "상품가격" -> { if (products != null || amount < 0) return null; products = amount }
                label == "배송비" -> { if (delivery != null || amount < 0) return null; delivery = amount }
                label == "총결제금액" -> { if (total != null) return null; total = amount }
                cardLabel.matches(label) -> { if (card != null) return null; card = amount }
                amount == 0 -> continue
                cash.matches(label) -> adjustments += ReceiptLine(0, "adjust",
                    if (label.startsWith("쿠팡캐시")) "쿠팡캐시 사용" else "쿠페이 머니 사용", -kotlin.math.abs(amount))
                "할인" in label || "쿠폰" in label ->
                    adjustments += ReceiptLine(0, "discount", label, -kotlin.math.abs(amount))
                else -> return null
            }
        }

        // Do not flatten the recipient subtree. Only a shipment's name/price siblings form an item.
        val start = (button + 1 until page.size).firstOrNull {
            page[it].cls.endsWith("TextView") && shipmentHeading(page[it].label)
        } ?: return null
        val end = (start until page.size).firstOrNull { page[it].cls.endsWith("View") &&
            page[it].children.any { child -> child.label == Recipes.COUPANG_END } } ?: return null
        val items = mutableListOf<Product>()
        val shipments = page.subList(start, end)
        for (group in shipments) {
            if (group.cls.endsWith("Button")) continue // e.g. the return action is not a return status.
            if (group.label.cancelled()) return null
        }
        // The name and price may be direct siblings of the shipment heading or wrapped in a product View.
        for (fields in listOf(shipments) + shipments.filterNot { it.cls.endsWith("Button") }.map { it.children }) {
            for ((index, field) in fields.withIndex()) {
                if (!field.cls.endsWith("TextView")) continue
                val text = compact(field.label)
                if (text.cancelled()) return null
                val joined = if (separatePrice.matches(text)) {
                    val count = fields.getOrNull(index + 1)?.takeIf { it.cls.endsWith("TextView") } ?: return null
                    text + compact(count.label)
                } else text
                val match = price.matchEntire(joined)?.groupValues
                if (match == null) {
                    if (joined != text || text.firstOrNull()?.isDigit() == true && '원' in text && text.endsWith("개")) return null
                    continue
                }
                val title = fields.getOrNull(index - 1) ?: return null
                if (title.cls.endsWith("Button") || title.cls.endsWith("TextView") || shipmentHeading(title.label)) return null
                val names = title.children.filter { it.cls.endsWith("TextView") }
                val name = if (names.isEmpty()) title.label else names.singleOrNull()?.label ?: return null
                val clean = name.trim().replaceFirst(rocket, "").trim()
                if (clean.isEmpty()) return null
                items += Product(clean, match[1].amount(), match[2].toInt())
            }
        }
        val gross = (products ?: return null).toLong()
        val net = gross + adjustments.filter { it.kind == "discount" }.sumOf { it.amount.toLong() }
        val displayed = items.sumOf { it.price.toLong() }
        // Prefer exact line totals. Retain the legacy unit-price interpretation only for a proven gross sum.
        val discounted = displayed != gross && displayed == net
        val unitPrices = displayed != gross && !discounted
        if (unitPrices && (net != gross || items.sumOf { it.price.toLong() * it.quantity } != gross)) return null
        val lines = OrderLines()
        for (item in items) {
            val amount = if (unitPrices) Math.multiplyExact(item.price, item.quantity) else item.price
            lines.item(item.name, amount, item.quantity)
        }
        lines.add("delivery", "배송비", delivery ?: return null)
        for (line in adjustments) if (!discounted || line.kind != "discount") lines.add(line.kind, line.name, line.amount)
        return lines.receipt("coupang", day, rawKey, card ?: return null, total ?: return null)
    }
}

class GmarketParser : ReceiptParser {
    override fun parse(root: ScreenNode): Receipt? = try { read(root) } catch (_: Exception) { null }

    private val price = Regex("결제금액/([1-9]\\d{0,3})개($WON_NUMBER)원")
    private val shipping = Regex("\\(($WON_NUMBER)원\\)$")
    private val cardLabel = Regex(".*카드.*\\((?:일시불|[1-9]\\d*개월)\\)")
    private val maskedNumber = Regex("(?:\\[카드]|[\\d*•Xx-]*[*•Xx][\\d*•Xx-]*)")
    private val points = Regex("(스마일캐시|(?:스마일|G마켓)?포인트)(?:사용|결제|사용금액)?")
    private class Product(val name: String, val sale: Int, val net: Int, val quantity: Int, val delivery: Int)

    private fun product(row: ScreenNode): Product? {
        // The action buttons (including 반품신청) are separate from the status and product fields.
        val prices = row.children.singleOrNull { it.cls.endsWith("ListView") } ?: return null
        val blocks = row.children.takeWhile { it !== prices }
        if (blocks.any { block -> block.nodes().any { !it.cls.endsWith("Button") && it.label.cancelled() } }) return null
        val seller = blocks.firstOrNull()?.nodes()?.firstOrNull { it.cls.endsWith("TextView") }?.label?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val fields = blocks.drop(1).singleOrNull { block -> block.nodes().any { it.label == "주문번호 복사하기" } }
            ?.nodes() ?: return null
        val copy = fields.indices.singleOrNull { fields[it].label == "주문번호 복사하기" } ?: return null
        val title = fields.take(copy).singleOrNull { it.cls.endsWith("TextView") } ?: return null
        val name = title.label.trim().removePrefix(seller).trim().takeIf { it.isNotEmpty() } ?: return null
        val shippingFields = fields.drop(copy + 1).filter { it.cls.endsWith("TextView") && "원)" in compact(it.label) }
        val delivery = if (shippingFields.isEmpty()) 0 else {
            val field = shippingFields.singleOrNull() ?: return null
            shipping.find(compact(field.label))?.groupValues?.get(1)?.amount() ?: return null
        }

        val amounts = prices.parserTexts().map { it.paymentText() }
        val sale = amounts.firstOrNull()?.takeIf { it.startsWith("판매가") }
            ?.removePrefix("판매가")?.wonValue() ?: return null
        val paid = price.matchEntire(amounts.last())?.groupValues ?: return null
        val net = paid[2].amount()
        var discounts = 0L
        for (entry in amounts.drop(1).dropLast(1)) {
            val pair = labelledWon.matchEntire(entry)?.groupValues ?: return null
            if ("할인" !in pair[1] && "쿠폰" !in pair[1]) return null
            discounts += kotlin.math.abs(pair[2].amount().toLong())
        }
        if (sale - discounts != net.toLong()) return null
        return Product(name, sale, net, paid[1].toInt(), delivery)
    }

    private fun read(root: ScreenNode): Receipt? {
        val page = root.webSection("content")?.children ?: return null
        val info = page.indexOfFirst { block -> block.children.any { it.label == "결제정보" } }
        if (info < 0) return null
        val end = (info + 1 until page.size).firstOrNull { i ->
            page[i].children.any { it.label == Recipes.GMARKET_END }
        } ?: return null
        val products = page.take(info).filter { it.cls.endsWith("ListView") }
            .flatMap { it.children }.map { product(it) ?: return null }
        if (products.isEmpty()) return null
        val lines = OrderLines()
        for (item in products) lines.item(item.name, item.net, item.quantity)
        val delivery = Math.toIntExact(products.sumOf { it.delivery.toLong() })
        lines.add("delivery", "배송비", delivery)

        val fields = page.subList(info, end).flatMap { it.parserTexts() }.map { it.paymentText() }
        if (fields.firstOrNull() != "결제정보") return null
        val key = fields.getOrNull(1)?.takeIf { it.startsWith("장바구니번호") } ?: return null
        val rawKey = key.removePrefix("장바구니번호").takeIf { digits.matches(it) } ?: return null
        if (fields.getOrNull(2) != "주문일" || fields.getOrNull(4) != "결제방식") return null
        val day = RowFinder.orderDay(fields[3], "gmarket") ?: return null
        var card: Int? = null
        var total: Int? = null
        var gross: Int? = null
        var discounts: Int? = null
        var i = 5
        while (i < fields.size) {
            val text = fields[i++]
            if (text == "반품/교환비용충전안내") continue
            val pair = labelledWon.matchEntire(text)?.groupValues
            val label = pair?.get(1) ?: text
            if (cardLabel.matches(label) && pair == null && fields.getOrNull(i)?.matches(maskedNumber) == true) i++
            val amount = pair?.get(2)?.amount() ?: fields.getOrNull(i++)?.wonValue() ?: return null
            when {
                label == "총결제금액" -> { if (total != null) return null; total = amount }
                label == "총상품금액" -> { if (gross != null) return null; gross = amount }
                label == "총할인금액" -> { if (discounts != null) return null; discounts = amount }
                cardLabel.matches(label) -> { if (card != null) return null; card = amount }
                points.matches(label) -> lines.add("adjust",
                    if (label.startsWith("스마일캐시")) "스마일캐시 사용" else "포인트 사용", -kotlin.math.abs(amount))
                else -> return null
            }
        }
        val totalPaid = total ?: return null
        val sale = products.sumOf { it.sale.toLong() }
        val net = lines.total("item").toLong()
        if (sale != (gross ?: return null).toLong() ||
            sale - net != kotlin.math.abs((discounts ?: return null).toLong()) ||
            net + delivery != totalPaid.toLong()) return null
        return lines.receipt("gmarket", day, rawKey, card ?: return null, totalPaid)
    }
}

class ElevenStParser : ReceiptParser {
    override fun parse(root: ScreenNode): Receipt? = try { read(root) } catch (_: Exception) { null }

    private val price = Regex("($WON_NUMBER)원/([1-9]\\d{0,3})개")
    private val timestamp = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")
    private val adjustments = listOf("포인트", "머니", "캐시")
    private val badges = setOf("슈팅셀러", "슈팅배송", "오늘발송", "무료배송")

    private fun read(root: ScreenNode): Receipt? {
        val fields = root.orderFields("11st")
        val labels = fields.map { it.label.trim() }
        val key = labels.indexOf("주문번호")
        val delivery = labels.indexOf("배송정보")
        val info = labels.indexOf("결제정보")
        if (key < 0 || delivery <= key + 1 || info <= delivery + 1) return null
        val rawKey = labels[key + 1].takeIf { it.matches(Regex("\\d{14,20}")) } ?: return null
        val end = (delivery + 1 until info).firstOrNull { labels[it] == "이런 상품은 어때요?" } ?: info
        val products = labels.subList(delivery + 1, end)
        if (products.isEmpty() || compact(products.first()) !in shipmentStates ||
            fields.subList(delivery + 1, end).any { it.reversedOrder() }) return null
        val seller = products.indexOf("판매자")
        val store = if (seller < 0) "11번가" else products.getOrNull(seller + 1) ?: return null
        val lines = OrderLines()
        var lastPrice = 0
        for ((i, text) in products.withIndex()) {
            val value = compact(text)
            if ("원/" !in value) continue
            val parts = price.matchEntire(value)?.groupValues ?: return null
            var name = i - 1
            while (name > lastPrice && (products[name].startsWith("[옵션]") || products[name] in badges)) name--
            if (name <= lastPrice || compact(products[name]) in shipmentStates || products[name] == "판매자") return null
            lines.item(products[name], parts[1].amount(), parts[2].toInt())
            lastPrice = i
        }
        if (lastPrice == 0) return null
        return payment(labels.drop(info + 1), lines, store, rawKey)
    }

    // A payment label and amount can be exposed as siblings or as a single accessible label.
    private class Row(val label: String, val amount: Int, val start: Int, val after: Int)

    private fun payment(fields: List<String>, lines: OrderLines, store: String, rawKey: String): Receipt? {
        val rows = mutableListOf<Row>()
        var i = 0
        while (i < fields.size) {
            val start = i
            val text = fields[i++].paymentText()
            val joined = labelledWon.matchEntire(text)?.groupValues
            val label = joined?.get(1) ?: text
            val amount = joined?.get(2)?.amount() ?: fields.getOrNull(i)?.paymentText()?.wonValue()?.also { i++ }
            if (amount == null) {
                if (text.wonValue() != null) return null
                continue
            }
            rows += Row(label, amount, start, i)
        }
        val initial = fields.indexOfFirst { it.paymentText().startsWith("최초결제금액") }
        val end = rows.indexOfFirst { it.label == "최종결제금액" }
        if (initial < 0 || end < 0) return null
        val summary = rows.take(end)
        val gross = summary.singleOrNull { it.label == "상품금액" } ?: return null
        val discount = summary.singleOrNull { it.label == "총할인금액" } ?: return null
        if (initial >= gross.start || gross.start >= discount.start || gross.amount < 0 || discount.amount > 0) return null
        val shipping = summary.filter { it.label == "배송비" }
        if (shipping.size > 1 || summary.any { it.label !in setOf("최초결제금액", "상품금액", "총할인금액", "배송비") &&
                it.amount != 0 }) return null
        val fee = shipping.firstOrNull()?.amount ?: 0
        val total = rows[end].amount
        val net = gross.amount.toLong() + discount.amount
        if (fee < 0 || net < 0 || net + fee != total.toLong()) return null
        when (lines.total("item").toLong()) {
            net -> Unit // The line amounts already include the instant discount.
            gross.amount.toLong() -> lines.add("discount", "총 할인금액", discount.amount)
            else -> return null
        }
        lines.add("delivery", "배송비", fee)

        var card: Int? = null
        var paidAt: OffsetDateTime? = null
        for (index in end + 1 until rows.size) {
            val row = rows[index]
            val adjustment = adjustments.firstOrNull { it in row.label }
            when {
                row.label.endsWith("카드") -> {
                    if (card != null || row.amount <= 0) return null
                    val block = fields.subList(row.after, rows.getOrNull(index + 1)?.start ?: fields.size)
                    val info = block.indexOf("결제정보")
                    val stamp = block.indices.singleOrNull { timestamp.matches(block[it]) } ?: return null
                    // The card description between the heading and the timestamp is never a line or a key.
                    if (info < 0 || stamp <= info + 1) return null
                    paidAt = seoul(block[stamp], "yyyy-MM-dd HH:mm:ss")
                    card = row.amount
                }
                adjustment != null -> lines.add("adjust", "$adjustment 사용", Math.toIntExact(-kotlin.math.abs(row.amount.toLong())))
                row.amount != 0 -> return null
            }
        }
        return lines.receipt("11st", store, paidAt ?: return null, rawKey, card ?: return null, total)
    }
}
