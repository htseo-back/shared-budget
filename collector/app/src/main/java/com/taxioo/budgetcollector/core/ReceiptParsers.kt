package com.taxioo.budgetcollector.core

import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

interface ReceiptParser { fun parse(root: ScreenNode): Receipt? }
private fun money(value: String): Int = value.replace(",", "").trim().toInt()
internal fun seoul(value: String, pattern: String): OffsetDateTime =
    LocalDateTime.parse(value, DateTimeFormatter.ofPattern(pattern.replace("yyyy", "uuuu"))
        .withResolverStyle(ResolverStyle.STRICT)).atZone(SEOUL).toOffsetDateTime()

class LotteMartParser : ReceiptParser {
    override fun parse(root: ScreenNode): Receipt? = try { read(root)?.takeIf { it.valid() } } catch (_: Exception) { null }
    private fun read(root: ScreenNode): Receipt? {
        val popup = root.nodes().filter { it.viewId?.substringAfterLast('/') == "receiptOfflineDetailPopup" }
        val all = (if (popup.isEmpty()) root else popup.single()).parserTexts()
        if (all.any { it.startsWith("스마트영수증 ") && it != Recipes.LOTTE_DETAIL }) return null
        // The receipt identity can be printed below the private card/points section.
        // Only this exact numeric identity is extracted there; it is hashed before transmission.
        val boundary = all.indexOfFirst { it.startsWith("결제금액") }
        if (boundary < 0) return null
        val footer = all.drop(boundary + 1)
        val rawKey = footer.firstOrNull { it.matches(Regex("\\d{26}")) } ?: return null
        val text = all.take(boundary + 1) + footer.takeWhile { !it.startsWith("청구액") }
            .filter { it.startsWith("단수할인") }
        val store = text.firstOrNull { it.startsWith("롯데쇼핑(주)") }?.removePrefix("롯데쇼핑(주)")?.trim() ?: return null
        val stamp = text.firstNotNullOfOrNull { Regex("^\\[등록] (\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2})").find(it)?.groupValues?.get(1) } ?: return null
        val lines = mutableListOf<ReceiptLine>()
        var pendingName: String? = null
        var lastItem: Int? = null
        var items: Int? = null
        var discounts: Int? = null
        var paid: Int? = null
        val item = Regex("^\\d{3}\\s+\\*?(.+)$")
        val prices = Regex("""^(?:\*?(?:\d{8,}|\[중량]\s*($WON_NUMBER(?:\.\d+)?\s*(?:kg|g)))\s+)?($WON_NUMBER)\s+([1-9]\d{0,3})\s+($WON_NUMBER)$""")
        val barcode = Regex("""\*?\d+(?:\s+\d+)*""")
        val discount = Regex("^\\[([^]]+)]\\s*(.*?)\\s+(-[\\d,]+)$")
        for (s in text) {
            if (pendingName != null) {
                val p = prices.matchEntire(s)?.groupValues
                if (p == null) {
                    if (barcode.matches(s)) continue
                    return null
                }
                val number = lines.size + 1
                val weight = compact(p[1])
                val name = if (weight.isEmpty()) pendingName else "$pendingName $weight"
                lines += ReceiptLine(number, "item", name, money(p[4]), money(p[2]), p[3].toInt())
                lastItem = number
                pendingName = null
                continue
            }
            val title = item.matchEntire(s)
            if (title != null && items == null) {
                pendingName = title.groupValues[1].trim()
                continue
            }
            if (s.removePrefix("*").startsWith("[중량]")) return null
            val d = if (items == null) discount.matchEntire(s) else null
            if (d != null) {
                if (lastItem == null) return null
                lines += ReceiptLine(lines.size + 1, "discount", "${d.groupValues[1]} ${d.groupValues[2]}".trim(), money(d.groupValues[3]), appliesTo = lastItem)
                continue
            }
            fun total(label: String) = Regex("^$label\\s+(-?[\\d,]+)$").matchEntire(s)?.groupValues?.get(1)?.let(::money)
            total("합\\s*계")?.let { if (items != null) return null; items = it }
            total("자사할인")?.let { if (discounts != null) return null; discounts = it }
            total("결제금액")?.let { if (paid != null) return null; paid = it }
            total("단수할인")?.let { lines += ReceiptLine(lines.size + 1, "adjust", "단수할인", it) }
        }
        if (pendingName != null) return null
        return Receipt("lottemart", store, seoul(stamp, "yyyy-MM-dd HH:mm"), lines,
            items ?: return null, discounts ?: 0, 0,
            Math.toIntExact(lines.filter { it.kind == "adjust" }.sumOf { it.amount.toLong() }), paid ?: return null, rawKey)
    }
}

class NaverPayParser : ReceiptParser {
    companion object {
        internal val timestamp = Regex("""\d{4}\.\d{2}\.\d{2}\. \d{2}:\d{2}:\d{2}""")
    }
    override fun parse(root: ScreenNode): Receipt? = try { read(root)?.takeIf { it.valid() } } catch (_: Exception) { null }
    private fun read(root: ScreenNode): Receipt? {
        val fields = root.orderFields("naverpay")
        val text = fields.map { it.label.trim() }
        if (text.any { compact(it) == "환불정보" }) return null
        val stamp = text.firstOrNull { timestamp.matches(it) } ?: return null
        val keyIndex = text.indexOf("주문번호")
        if (keyIndex < 0) return null
        val rawKey = text.getOrNull(keyIndex + 1)?.takeIf { it.matches(Regex("\\d{14,20}")) } ?: return null
        val start = text.indexOf("주문상품")
        val end = text.indexOf("결제정보")
        if (start < 0 || end <= start) return null
        if (fields.subList(start + 1, end).any { it.reversedOrder(naver = true) }) return null
        val products = text.subList(start + 1, end).takeWhile { it !in naverRecipient }
        val store = products.firstOrNull { it.startsWith("판매자명") }?.removePrefix("판매자명")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        // A seller can call an option "상품명" too. Only the text right after "옵션" is that choice.
        fun product(index: Int) = products[index].startsWith("상품명") && products.getOrNull(index - 1) != "옵션"
        val lines = mutableListOf<ReceiptLine>()
        var i = 0
        val price = Regex("($WON_NUMBER)원?")
        val count = Regex("""([1-9]\d{0,3})개""")
        while (i < products.size) {
            if (!product(i)) { i++; continue }
            val name = products[i].removePrefix("상품명").trim()
            i++
            // Android may expose both the parent label and the child label for the same item.
            while (i < products.size && products[i].startsWith("상품명") && compact(products[i].removePrefix("상품명")) == compact(name)) i++
            val stop = (i until products.size).firstOrNull(::product) ?: products.size
            val block = products.subList(i, stop)
            val p = block.indices.singleOrNull { block[it].startsWith("상품가격") } ?: return null
            val quantities = block.take(p)
            val quantity = quantities.indices.mapNotNull { index ->
                val field = quantities[index]
                val value = when {
                    quantities.getOrNull(index + 1) == "개" -> field + "개"
                    quantities.getOrNull(index - 1) == "수량" -> field
                    else -> return@mapNotNull null
                }
                count.matchEntire(value)?.groupValues?.get(1)?.toInt()
            }.singleOrNull() ?: return null
            val joined = block[p].removePrefix("상품가격").trim()
            var next = p + 1
            val displayed = if (joined.isEmpty()) block.getOrNull(next++) ?: return null else joined
            val first = price.matchEntire(displayed)?.groupValues?.get(1)?.let(::money) ?: return null
            if (block.getOrNull(next) == "원") next++
            val original = block.getOrNull(next)?.let { price.matchEntire(it)?.groupValues?.get(1)?.let(::money) }
            val amount = original ?: first
            lines += ReceiptLine(lines.size + 1, "item", name, amount,
                unitPrice = if (amount % quantity == 0) amount / quantity else null, quantity = quantity)
            i = stop
        }
        if (lines.isEmpty()) return null
        // Gift card orders have no reward section; the charge offer is the last thing before the ads.
        val payments = text.drop(end + 1).takeWhile { !it.startsWith("다음 주문 시") }
        val amountRegex = Regex("(-?$WON_NUMBER)원")
        fun following(index: Int): Int? {
            var n = index + 1
            while (payments.getOrNull(n) in listOf("안내 보기", "원")) n++
            return payments.getOrNull(n)?.let { amountRegex.matchEntire(compact(it).replace('−', '-'))?.groupValues?.get(1)?.let(::money) }
        }
        var items: Int? = null
        var paid: Int? = null
        for ((n, label) in payments.withIndex()) {
            when {
                label == "상품금액" -> { if (items != null) return null; items = following(n) ?: return null }
                label == "카드 간편결제" -> { if (paid != null) return null; paid = following(n) ?: return null }
                label.endsWith("할인") -> {
                    // Delivery promotions can be plain text between real payment fields.
                    val amount = following(n) ?: continue
                    lines += ReceiptLine(lines.size + 1, "discount", label, -kotlin.math.abs(amount))
                }
                label == "배송비" -> {
                    val amount = following(n) ?: return null
                    if (amount != 0) lines += ReceiptLine(lines.size + 1, "delivery", label, amount)
                }
                Regex("^(?:Npay |네이버페이 |네이버 )?(?:포인트|머니)(?: 사용| 결제)?$").matches(label) -> {
                    val amount = following(n) ?: return null
                    if (amount != 0) lines += ReceiptLine(lines.size + 1, "adjust", label, -kotlin.math.abs(amount))
                }
            }
        }
        fun total(kind: String) = Math.toIntExact(lines.filter { it.kind == kind }.sumOf { it.amount.toLong() })
        return Receipt("naverpay", store, seoul(stamp, "yyyy.MM.dd. HH:mm:ss"), lines,
            items ?: return null, -total("discount"), total("delivery"), total("adjust"), paid ?: return null, rawKey)
    }
}

class BaeminParser : ReceiptParser {
    override fun parse(root: ScreenNode): Receipt? = try { read(root)?.takeIf { it.valid() } } catch (_: Exception) { null }
    private fun read(root: ScreenNode): Receipt? {
        val text = root.parserTexts()
        // The first labels are navigation tabs. Only the final payment section contains totals.
        val start = text.lastIndexOf("결제 정보")
        if (start < 0) return null
        val menuStart = text.subList(0, start).lastIndexOf("주문 메뉴")
        if (menuStart < 0) return null
        val end = (start + 1 until text.size).firstOrNull { text[it] in setOf("결제방법", "배달 정보") } ?: return null
        if (text[end] != "결제방법") return null
        val header = text.take(menuStart)
        val date = Regex("^주문일시\\s+(\\d{4})년\\s*(\\d{1,2})월\\s*(\\d{1,2})일\\s+(오전|오후)\\s+(\\d{1,2}):(\\d{2})$")
        val stamp = header.mapNotNull { date.matchEntire(it) }.singleOrNull()?.groupValues ?: return null
        val hour = stamp[5].toInt()
        if (hour !in 1..12) return null
        val purchasedAt = LocalDateTime.of(stamp[1].toInt(), stamp[2].toInt(), stamp[3].toInt(),
            hour % 12 + if (stamp[4] == "오후") 12 else 0, stamp[6].toInt()).atZone(SEOUL).toOffsetDateTime()
        val keyIndex = header.indices.filter { header[it].startsWith("주문번호 ") }.singleOrNull() ?: return null
        val rawKey = header[keyIndex].removePrefix("주문번호 ").trim().takeIf { it.isNotEmpty() } ?: return null
        val store = header.drop(keyIndex + 1).firstOrNull { it.isNotBlank() && it !in setOf("찜", "문의하기") } ?: return null
        val item = Regex("^(.+?)가격:\\s*\\(([\\d,]+)원\\)([\\d,]+)원(\\d+)개$")
        val lines = mutableListOf<ReceiptLine>()
        for (label in text.subList(menuStart + 1, start).takeWhile { it != "배달 정보" }) {
            val match = item.matchEntire(label) ?: continue
            val amount = money(match.groupValues[3])
            val quantity = match.groupValues[4].toInt()
            if (quantity <= 0) return null
            lines += ReceiptLine(lines.size + 1, "item", match.groupValues[1].trim(), amount,
                unitPrice = if (amount % quantity == 0) amount / quantity else null, quantity = quantity)
        }
        if (lines.isEmpty()) return null
        val payments = text.subList(start + 1, end)
        val price = Regex("^(-?[\\d,]+)원$")
        var items: Int? = null
        var discounts: Int? = null
        var delivery: Int? = null
        var paid: Int? = null
        var i = 0
        while (i < payments.size) {
            val label = payments[i++]
            while (payments.getOrNull(i) == label) i++
            val amount = payments.getOrNull(i)?.let { price.matchEntire(it)?.groupValues?.get(1)?.let(::money) }
            if (amount == null) {
                if (label in setOf("메뉴금액", "배달팁", "총 할인받은 금액", "결제금액")) return null
                continue
            }
            i++
            when (label) {
                "메뉴금액" -> { if (items != null) return null; items = amount }
                "배달팁" -> {
                    if (delivery != null || amount < 0) return null
                    delivery = amount
                    if (amount > 0) lines += ReceiptLine(lines.size + 1, "delivery", label, amount)
                }
                "총 할인받은 금액" -> {
                    if (discounts != null) return null
                    discounts = Math.toIntExact(kotlin.math.abs(amount.toLong()))
                }
                "결제금액" -> { paid = amount; break } // Ignore the promotional summary following the actual total.
                else -> if (amount < 0) {
                    val kind = if (Regex("포인트|머니|캐시|상품권").containsMatchIn(label)) "adjust" else "discount"
                    lines += ReceiptLine(lines.size + 1, kind, label, amount)
                }
            }
        }
        fun total(kind: String) = Math.toIntExact(lines.filter { it.kind == kind }.sumOf { it.amount.toLong() })
        val expectedDiscount = discounts ?: return null
        if (-total("discount").toLong() != expectedDiscount.toLong()) return null
        return Receipt("baemin", store, purchasedAt, lines, items ?: return null, expectedDiscount,
            total("delivery"), total("adjust"), paid ?: return null, rawKey)
    }
}

private fun eatsPaymentPairs(root: ScreenNode): List<Pair<ScreenNode, ScreenNode>>? {
    val nodes = root.nodes()
    val parents = nodes.flatMap { parent -> parent.children.map { it to parent } }.toMap()
    return nodes.filter { it.viewId?.substringAfterLast('/') == "title" }.map { title ->
        val siblings = parents[title]?.children ?: return null
        if (siblings.count { it.viewId?.substringAfterLast('/') == "title" } != 1) return null
        val content = siblings.filter { it.viewId?.substringAfterLast('/') == "content" }.singleOrNull() ?: return null
        title to content
    }
}

class CoupangEatsParser : ReceiptParser {
    override fun parse(root: ScreenNode): Receipt? = try { read(root)?.takeIf { it.valid() } } catch (_: Exception) { null }
    private fun ScreenNode.hasId(id: String) = viewId == id || viewId?.endsWith("/$id") == true
    private val price = Regex("^(-?[\\d,]+)원$")
    private fun price(node: ScreenNode) = price.matchEntire(node.label.trim())?.groupValues?.get(1)?.let(::money)
    private class Option(val name: String, val amount: Int)
    private class Menu(val name: String, val amount: Int, val quantity: Int?, val options: List<Option>)

    private fun read(root: ScreenNode): Receipt? {
        val nodes = root.nodes()
        fun value(id: String) = nodes.filter { it.hasId(id) }.singleOrNull()?.label?.trim()?.takeIf { it.isNotEmpty() }
        val store = value("storeName") ?: return null
        val stamp = value("createdTime") ?: return null
        val pickup = value("pickupId")?.removePrefix("주문번호:")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val purchasedAt = seoul(stamp, "yyyy-MM-dd HH:mm")

        // Read only title/content pairs. Content-only address, masked card and fee rows are never line names.
        val pairs = eatsPaymentPairs(root) ?: return null
        val payments = mutableListOf<ReceiptLine>()
        var items: Int? = null
        var delivery: Int? = null
        var paid: Int? = null
        var totalPaid: Int? = null
        for ((node, content) in pairs) {
            val label = node.label.trim()
            val amount = price(content)
            when {
                label == "주문금액" -> { if (items != null) return null; items = amount ?: return null }
                label == "배달비" -> {
                    if (delivery != null || amount == null || amount < 0) return null
                    delivery = amount
                    if (amount > 0) payments += ReceiptLine(0, "delivery", label, amount)
                }
                label == "총 결제금액" -> { if (totalPaid != null) return null; totalPaid = amount ?: return null }
                label.endsWith("결제") && label.contains("카드") -> {
                    if (paid != null) return null
                    paid = amount ?: return null
                }
                label.endsWith("결제") -> {
                    if (amount == null) return null
                    payments += ReceiptLine(0, "adjust", label, Math.toIntExact(-kotlin.math.abs(amount.toLong())))
                }
                label.contains("할인") -> {
                    if (amount == null) return null
                    if (amount < 0) payments += ReceiptLine(0, "discount", label, amount)
                }
            }
        }
        val itemsTotal = items ?: return null
        val paidAmount = paid ?: return null
        val adjust = payments.filter { it.kind == "adjust" }.sumOf { it.amount.toLong() }
        if (paidAmount.toLong() - adjust != (totalPaid ?: return null).toLong()) return null

        val starts = nodes.indices.filter { nodes[it].hasId("menuName") }
        if (starts.isEmpty()) return null
        val menus = starts.mapIndexed { index, start ->
            if (nodes[start].label.isBlank()) return null
            val block = nodes.subList(start + 1, starts.getOrNull(index + 1) ?: nodes.size)
            val amount = block.filter { it.hasId("menuPrice") }.singleOrNull()?.let(::price) ?: return null
            if (amount < 0) return null
            val optionFields = block.filter { it.hasId("optionName") || it.hasId("optionPrice") }
            if (optionFields.size % 2 != 0) return null
            val options = optionFields.chunked(2).map { pair ->
                if (!pair[0].hasId("optionName") || !pair[1].hasId("optionPrice")) return null
                val optionAmount = price(pair[1]) ?: return null
                if (optionAmount < 0 || pair[0].label.isBlank()) return null
                Option(pair[0].label.trim(), optionAmount)
            }
            // A pack name such as "치즈볼 (5개)" is not an order quantity.
            val quantities = block.takeWhile { !it.hasId("optionName") && !it.hasId("title") }
                .mapNotNull { Regex("^(\\d+)개$").matchEntire(it.label.trim())?.groupValues?.get(1)?.toInt() }
            if (quantities.size > 1 || quantities.any { it <= 0 }) return null
            Menu(nodes[start].label.trim(), amount, quantities.singleOrNull(), options)
        }
        val menuTotal = menus.sumOf { it.amount.toLong() }
        val optionTotal = menus.sumOf { menu -> menu.options.sumOf { it.amount.toLong() } }
        val included = when (itemsTotal.toLong()) {
            menuTotal -> true
            menuTotal + optionTotal -> false
            else -> return null
        }
        val lines = mutableListOf<ReceiptLine>()
        for (menu in menus) {
            val names = menu.options.filter { included || it.amount == 0 }.map { it.name }
            val name = menu.name + if (names.isEmpty()) "" else " (${names.joinToString(", ")})"
            lines += ReceiptLine(lines.size + 1, "item", name, menu.amount,
                unitPrice = menu.quantity?.let { if (menu.amount % it == 0) menu.amount / it else null }, quantity = menu.quantity)
            if (!included) for (option in menu.options.filter { it.amount > 0 })
                lines += ReceiptLine(lines.size + 1, "item", option.name, option.amount)
        }
        for (line in payments) lines += line.copy(lineNo = lines.size + 1)
        fun total(kind: String) = Math.toIntExact(lines.filter { it.kind == kind }.sumOf { it.amount.toLong() })
        return Receipt("coupangeats", store, purchasedAt, lines, itemsTotal, -total("discount"), total("delivery"),
            Math.toIntExact(adjust), paidAmount, "$pickup|$stamp")
    }
}

/** Keeps receipt field IDs across overlapping scroll pages, in memory only. */
class CoupangEatsDetailBuffer {
    private val fieldIds = setOf("storeName", "pickupId", "createdTime", "menuName", "menuPrice", "optionName", "optionPrice", "title", "content")
    private var fields = emptyList<ScreenNode>()
    fun append(root: ScreenNode): ScreenNode? {
        val pairedContents = (eatsPaymentPairs(root) ?: return null).map { it.second }.toSet()
        val page = root.nodes().mapNotNull { node ->
            val id = node.viewId?.substringAfterLast('/')
            val label = node.label.trim()
            if (label.isEmpty() || (id == "content" && node !in pairedContents) ||
                (id !in fieldIds && !Regex("^\\d+개$").matches(label))) null
            else ScreenNode(viewId = id, text = label)
        }
        if (page.isEmpty()) return null
        fun same(left: List<ScreenNode>, right: List<ScreenNode>) = left.size == right.size &&
            left.indices.all { left[it].viewId == right[it].viewId && left[it].label == right[it].label }
        if (fields.isEmpty()) fields = page
        else if (!same(fields, page)) {
            var matchStart = -1
            var matchSize = 0
            var ambiguous = false
            for (start in page.indices) {
                for (size in minOf(fields.size, page.size - start) downTo 3) {
                    if (same(fields.takeLast(size), page.subList(start, start + size))) {
                        if (size > matchSize) { matchStart = start; matchSize = size; ambiguous = false }
                        else if (size == matchSize) ambiguous = true
                        break
                    }
                }
            }
            if (matchStart < 0 || ambiguous) return null
            fields = fields + page.drop(matchStart + matchSize)
        }
        if (fields.size > 4000 || fields.sumOf { it.label.length } > 131072) { clear(); return null }
        val rows = mutableListOf<ScreenNode>()
        var i = 0
        while (i < fields.size) {
            val field = fields[i++]
            if (field.viewId == "title") {
                val content = fields.getOrNull(i++)?.takeIf { it.viewId == "content" } ?: return null
                rows += ScreenNode(children = listOf(field, content))
            } else rows += field
        }
        return ScreenNode(children = rows)
    }
    fun clear() { fields = emptyList() }
}
