package com.taxioo.budgetcollector.core

import java.time.Duration
import java.time.YearMonth

/** Mart receipts use monthly lists. No controls on a covered page participate in selection. */
internal object MartNavigation {
    private val lotteMonth = Regex("""(\d{1,2})월\s*구매내역""")
    private val emartMonth = Regex("""(\d{4})\.(\d{2})""")
    private val emartDate = Regex("""(\d{1,2})/(\d{1,2})\([월화수목금토일]\)\s*카드결제""")
    private val won = Regex("""($WON_NUMBER)\s*원""")
    private val reversed = listOf("취소", "환불", "반품", "교환")

    fun topWeb(root: ScreenNode) = root.nodes().lastOrNull { it.cls.endsWith("WebView") }
    private fun ScreenNode.idIs(id: String) = viewId?.substringAfterLast('/') == id
    private fun ScreenNode.reversed() = nodes().any { node ->
        listOfNotNull(node.text, node.desc).any { s -> reversed.any { it in compact(s) } }
    }

    /** The start-up notice is an AlertDialog inside the top page. A dialog of a covered page is ignored. */
    fun emartScreen(root: ScreenNode): ScreenNode? {
        fun dialog(node: ScreenNode): ScreenNode? {
            if (!node.visible || node.cls.endsWith("WebView")) return null
            if (node.cls.endsWith("AlertDialog")) return node
            return node.children.asReversed().firstNotNullOfOrNull(::dialog)
        }
        dialog(root)?.let { return it }
        val web = topWeb(root)?.takeIf { it.visible } ?: return null
        return web.children.asReversed().firstNotNullOfOrNull(::dialog) ?: web
    }

    fun alertClose(root: ScreenNode): ScreenNode? {
        val alert = emartScreen(root)?.takeIf { it.cls.endsWith("AlertDialog") } ?: return null
        return alert.nodes().singleOrNull {
            it.cls.substringAfterLast('.') == "Button" && it.label == "닫기" && it.clickable &&
                SafeTap.popupClose(it, alert)
        }
    }

    /** The bar is fixed above the page, so cards may lie behind it. Nothing clickable may lie over the tab. */
    fun emartBar(root: ScreenNode): ScreenNode? {
        val page = emartScreen(root)?.takeIf { it.cls.endsWith("WebView") } ?: return null
        val nodes = page.nodes()
        val at = nodes.indexOfLast { it.idIs("ern-bottom") }
        val bar = nodes.getOrNull(at)?.takeIf { it.visible } ?: return null
        val tab = tabIn(bar, page, Recipes.EMART_TAB, "emart") ?: return null
        val box = tab.bounds ?: return bar
        return bar.takeIf { nodes.drop(at + bar.nodes().size).none { it.clickable && it.visible &&
            it.bounds?.contains(box.x, box.y) == true } }
    }

    fun tab(root: ScreenNode, source: String): ScreenNode? {
        if (source != "emart") return tabIn(root, root, Recipes.LOTTE_TAB, source)
        val page = emartScreen(root) ?: return null
        return tabIn(emartBar(root) ?: return null, page, Recipes.EMART_TAB, source)
    }

    private fun tabIn(area: ScreenNode, page: ScreenNode, label: String, source: String): ScreenNode? {
        return area.nodes().singleOrNull { node ->
            node.cls.substringAfterLast('.') == "View" && node.clickable &&
                (node.label == label || source == "lottemart" && node.label.isBlank()) &&
                node.children.any { !it.clickable && it.cls.endsWith("TextView") && it.label == label } &&
                SafeTap.onScreen(node, page) && SafeTap.allowed(node, page)
        }
    }

    fun list(root: ScreenNode, source: String): ScreenNode? {
        if (source == "lottemart") {
            if (root.nodes().any { it.idIs("receiptOfflineDetailPopup") }) return null
            return root.nodes().singleOrNull { it.cls.endsWith("ListView") }
        }
        val web = emartScreen(root)?.takeIf { it.cls.endsWith("WebView") } ?: return null
        if (web.nodes().none { it.idIs("ern-header") && it.nodes().any { node ->
                node.cls.endsWith("TextView") && node.label == Recipes.EMART_LIST } }) return null
        return web.nodes().singleOrNull { it.cls.endsWith("ListView") && it.idIs("receipt_list") }
    }

    /** The page that was tapped is still open, so go back to the step that taps it. Null once the next page shows. */
    fun repeatStep(root: ScreenNode, source: String, steps: List<Step>, index: Int): Int? {
        if (steps.getOrNull(index) !is Step.WaitFor) return null
        val open = when (steps.getOrNull(index - 1)) {
            is Step.TapLabel -> tab(root, source) != null
            is Step.FindRow -> detail(root, source) == null && list(root, source) != null
            else -> false
        }
        return if (open) index - 1 else null
    }

    fun month(root: ScreenNode, source: String, current: YearMonth? = null): YearMonth? {
        val pattern = if (source == "emart") emartMonth else lotteMonth
        val page = if (source == "emart") emartScreen(root) ?: return null else root
        val parts = page.nodes().filter { it.cls.endsWith("TextView") }
            .mapNotNull { pattern.matchEntire(it.label.trim()) }.singleOrNull()?.groupValues ?: return null
        val month = parts.last().toInt()
        if (month !in 1..12) return null
        if (source == "emart") return YearMonth.of(parts[1].toInt(), month)
        current ?: return null
        return YearMonth.of(if (month > current.monthValue) current.year - 1 else current.year, month)
    }

    enum class MonthAction { WAIT, PREVIOUS, SELECT, STOP }
    fun monthAction(shown: YearMonth, target: YearMonth, current: YearMonth, steps: Int,
                    expected: YearMonth?, test: Boolean, empty: Boolean): MonthAction {
        if (expected != null && shown != expected) return MonthAction.WAIT
        if (shown > current) return MonthAction.STOP
        if (test) return when {
            shown == current && steps == 0 && empty -> MonthAction.PREVIOUS
            shown < current.minusMonths(1) || empty -> MonthAction.STOP
            else -> MonthAction.SELECT
        }
        return when {
            shown == target -> MonthAction.SELECT
            shown > target && steps < Recipes.MAX_MONTH_STEPS -> MonthAction.PREVIOUS
            else -> MonthAction.STOP
        }
    }

    fun previous(root: ScreenNode, source: String): ScreenNode? {
        val page = if (source == "emart") emartScreen(root) ?: return null else root
        if (source == "emart" && list(page, source) == null) return null
        return page.nodes().singleOrNull { node ->
            val expected = if (source == "emart") node.label == Recipes.EMART_PREVIOUS &&
                node.cls.substringAfterLast('.') == "View" && node.clickable
            else node.label == Recipes.LOTTE_PREVIOUS && node.cls.endsWith("Image")
            expected && SafeTap.onScreen(node, page) && SafeTap.allowed(node, page)
        }
    }

    fun detail(root: ScreenNode, source: String): ScreenNode? {
        val page = if (source == "emart") emartScreen(root)?.takeIf { it.cls.endsWith("WebView") }
            else root.nodes().singleOrNull { it.idIs("receiptOfflineDetailPopup") }
        val title = if (source == "emart") Recipes.EMART_DETAIL else Recipes.LOTTE_DETAIL
        return page?.takeIf { it.nodes().any { n -> n.cls.endsWith("TextView") && n.label == title } }
    }

    private fun amount(row: ScreenNode) = row.parserTexts().mapNotNull {
        won.matchEntire(it)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()
    }.singleOrNull()?.takeIf { it > 0 }

    private fun lotteRows(root: ScreenNode): List<RowMatch> {
        fun hasFields(row: ScreenNode): Boolean {
            val labels = row.parserTexts()
            return labels.any { RowFinder.lotteTime(it) != null } && labels.any { won.matches(it) }
        }
        val list = list(root, "lottemart") ?: root
        return list.nodes().filter { hasFields(it) && it.children.none(::hasFields) }.mapNotNull { row ->
            val labels = row.parserTexts()
            if (labels.count { it == "결제" } != 1 || row.reversed() || amount(row) == null) return@mapNotNull null
            val time = labels.mapNotNull(RowFinder::lotteTime).singleOrNull() ?: return@mapNotNull null
            val store = row.nodes().singleOrNull { it.children.isEmpty() && it.label.startsWith("롯데마트") }
                ?: return@mapNotNull null
            val target = if (row.clickable) row else store
            if (!SafeTap.allowed(target, root)) return@mapNotNull null
            RowMatch(row, target, time)
        }
    }

    private fun emartRows(web: ScreenNode, month: YearMonth): List<RowMatch> {
        val list = list(web, "emart") ?: return emptyList()
        return list.children.mapNotNull { row ->
            if (row.reversed() || row.children.size != 2) return@mapNotNull null
            val left = row.children.first()
            val right = row.children.last()
            if (!left.clickable || left.cls.substringAfterLast('.') != "View" || !SafeTap.allowed(left, web) ||
                left.children.any { it.clickable } || amount(right) == null || amount(row) != amount(right)) return@mapNotNull null
            val fields = left.children.filter { it.cls.endsWith("TextView") }
            if (fields.size != 2 || !fields.first().label.startsWith("이마트")) return@mapNotNull null
            if (left.label.isNotBlank() && compact(left.label) != compact(fields.joinToString("") { it.label }))
                return@mapNotNull null
            val stamp = emartDate.matchEntire(fields.last().label.trim())?.groupValues ?: return@mapNotNull null
            val day = stamp[2].toInt()
            if (month.monthValue != stamp[1].toInt() || !month.isValidDay(day)) return@mapNotNull null
            RowMatch(row, left, month.atDay(day).atStartOfDay(SEOUL).toOffsetDateTime())
        }
    }

    fun select(root: ScreenNode, source: String, payment: Payment?, attemptCount: Int = 0,
               guard: CandidateGuard? = null): RowMatch? {
        val web = if (source == "emart") emartScreen(root) ?: return null else root
        val rows = if (source == "emart") {
            val month = month(web, source) ?: return null
            emartRows(web, month)
        } else lotteRows(root)
        val candidates = if (payment == null) rows.take(1) else rows.filter {
            amount(it.row) == payment.amount && if (source == "emart")
                it.purchasedAt.toLocalDate() == payment.paidAt.atZoneSameInstant(SEOUL).toLocalDate()
            else Duration.between(it.purchasedAt, payment.paidAt).abs() <= Duration.ofMinutes(60)
        }
        if (candidates.isEmpty() || source == "lottemart" && candidates.size != 1) return null
        // The monthly WebView includes off-screen rows. Pin all matches before bringing one into view.
        if (guard != null && guard.check(candidates.map { it.row.nodes() }, true, true) != CandidateGuard.State.READY)
            return null
        val match = candidates[attemptCount.coerceAtLeast(0) % candidates.size]
        val target = match.target
        if (!target.clickable && target.bounds?.valid == true &&
            !SafeTap.coordinateAllowed(target, match.row, if (web.bounds == null) match.row else web)) return null
        return match
    }

    fun noPurchases(root: ScreenNode, source: String): Boolean {
        if (source == "lottemart" && root.texts().any { compact(it) == "총0건" }) return true
        val list = list(root, source) ?: return false
        return list.children.isEmpty() || list.children.all { it.reversed() ||
            it.texts().any { label -> "내역이 없" in label || "영수증이 없" in label } }
    }

    fun listReady(root: ScreenNode, source: String) = list(root, source) != null ||
        source == "lottemart" && noPurchases(root, source)
}
