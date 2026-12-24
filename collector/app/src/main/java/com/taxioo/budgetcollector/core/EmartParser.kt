package com.taxioo.budgetcollector.core

/** One fixed-width TextView. Keep the payment boundary and the last receipt ID, never the card/member footer. */
class EmartParser : ReceiptParser {
    companion object {
        private val target = Regex("""(?m)^[ \t]*결[ \t]*제[ \t]*대[ \t]*상[ \t]*금[ \t]*액[ \t]+($WON_NUMBER)[ \t]*\r?$""")
        private val identity = Regex("""(?m)^[ \t]*(\d{26})[ \t]*\r?$""")
        private val stamp = Regex("""^\[구\s*매]\s*(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2})(?:\s+POS:.*)?$""")
        private val reversal = Regex("""\[(?:반\s*품|환\s*불|취\s*소)]""")
        private val item = Regex("""^\d{2}\*?\s+(.+)$""")
        private val price = Regex("""^\d{13}\s+($WON_NUMBER)\s+([1-9]\d{0,3})\s+($WON_NUMBER)$""")
        private val discount = Regex("""^(.+?)\s+-($WON_NUMBER)$""")
        private val tax = Regex("""(?:\(\*\))?(?:면세물품|과세물품|부가세)($WON_NUMBER)""")
        private val sum = Regex("""합\s*계\s+($WON_NUMBER)""")
        private val tender = Regex("""(상품권|포인트)\s*사용\s+-?($WON_NUMBER)""")

        internal fun safeText(value: CharSequence?): String? {
            value ?: return null
            if ('\n' !in value) return value.toString()
            val end = target.find(value) ?: return null
            val key = identity.findAll(value, end.range.last + 1).lastOrNull() ?: return null
            return value.subSequence(0, end.range.last + 1).toString() + "\n" + key.groupValues[1]
        }
    }

    override fun parse(root: ScreenNode): Receipt? = try {
        val page = MartNavigation.topWeb(root) ?: root
        val body = page.nodes().filter { it.cls.endsWith("TextView") || it.cls.isEmpty() }
            .mapNotNull { safeText(it.text) }.singleOrNull { '\n' in it }
        body?.let(::read)?.takeIf(Receipt::valid)
    } catch (_: Exception) { null }

    private fun read(body: String): Receipt? {
        if (reversal.containsMatchIn(body)) return null
        val rows = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val label = rows.first().substringBefore("T:", "").trim()
        if (!label.startsWith("이마트")) return null
        val purchase = rows.indices.singleOrNull { stamp.matches(rows[it]) } ?: return null
        val purchasedAt = seoul(stamp.matchEntire(rows[purchase])!!.groupValues[1]
            .replace(Regex("""\s+"""), " "), "yyyy-MM-dd HH:mm")
        val header = rows.indices.singleOrNull { compact(rows[it]) == "상품명단가수량금액" } ?: return null
        if (header <= purchase) return null
        fun money(value: String) = value.replace(",", "").toInt()
        val paid = money(target.matchEntire(rows[rows.lastIndex - 1])?.groupValues?.get(1) ?: return null)
        val lines = mutableListOf<ReceiptLine>()
        var lastItem: Int? = null
        var subtotal: Int? = null
        var summary = false
        var i = header + 1
        while (i < rows.size - 2) {
            val row = rows[i++]
            if (row.all { it == '-' }) continue
            if (subtotal != null) {
                // Only explicit usages above the payment boundary may explain a lower card charge.
                val fields = tender.matchEntire(row)?.groupValues ?: return null
                lines += ReceiptLine(lines.size + 1, "adjust", fields[1] + " 사용", -money(fields[2]))
                continue
            }
            if (tax.matches(compact(row))) { summary = true; continue }
            val total = sum.matchEntire(row)
            if (total != null) { subtotal = money(total.groupValues[1]); continue }
            if (summary || "[중량]" in row) return null
            val title = item.matchEntire(row)
            if (title != null) {
                val fields = price.matchEntire(rows[i++])?.groupValues ?: return null
                lastItem = lines.size + 1
                lines += ReceiptLine(lastItem, "item", title.groupValues[1].trim(),
                    money(fields[3]), money(fields[1]), fields[2].toInt())
            } else {
                val fields = discount.matchEntire(row)?.groupValues ?: return null
                if (lastItem == null || fields[1].none { it.isLetter() }) return null
                lines += ReceiptLine(lines.size + 1, "discount", fields[1], -money(fields[2]), appliesTo = lastItem)
            }
        }
        fun total(kind: String) = Math.toIntExact(lines.filter { it.kind == kind }.sumOf { it.amount.toLong() })
        val items = total("item")
        val discounts = Math.negateExact(total("discount"))
        if (items - discounts != subtotal) return null
        return Receipt("emart", label, purchasedAt, lines, items, discounts, 0, total("adjust"), paid, rows.last())
    }
}
