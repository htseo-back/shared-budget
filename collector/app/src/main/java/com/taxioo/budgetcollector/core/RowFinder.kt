package com.taxioo.budgetcollector.core

import java.time.Duration
import java.time.LocalDateTime
import java.time.OffsetDateTime

class RowMatch(val row: ScreenNode, val target: ScreenNode, val purchasedAt: OffsetDateTime)
object RowFinder {
    private val lotteDate = Regex("(\\d{4})\\.(\\d{2})\\.(\\d{2})\\([^)]*\\)\\s+(\\d{2}):(\\d{2}):(\\d{2})")
    private val naverDate = Regex("(\\d{2})\\.\\s*(\\d{2})\\.\\s*(\\d{2}):(\\d{2})\\s*결제")
    private val baeminDate = Regex("^(\\d{1,2})\\.\\s*(\\d{1,2})\\s*\\([^)]*\\)(함께주문)?$")
    private val eatsDate = Regex("^(\\d{4})-(\\d{2})-(\\d{2})\\s+(오전|오후)\\s+(\\d{1,2}):(\\d{2})$")
    private val amount = Regex("^([\\d,]+)원$")
    fun time(text: String, source: String, payment: Payment): OffsetDateTime? = if (source == "coupangeats") eatsTime(text) else try {
        val m = (if (source == "lottemart") lotteDate else naverDate).matchEntire(text.trim())
        if (m == null) null else {
            val parts = m.groupValues.drop(1).map(String::toInt)
            val date = if (source == "lottemart") LocalDateTime.of(parts[0], parts[1], parts[2], parts[3], parts[4], parts[5])
                else LocalDateTime.of(payment.paidAt.atZoneSameInstant(SEOUL).year, parts[0], parts[1], parts[2], parts[3])
            date.atZone(SEOUL).toOffsetDateTime()
        }
    } catch (_: Exception) { null }
    fun find(root: ScreenNode, source: String, payment: Payment): RowMatch? {
        if (source == "baemin") return baemin(root, payment)
        if (source == "coupangeats") return coupangEats(root, payment)
        fun matching(node: ScreenNode): OffsetDateTime? {
            val texts = node.parserTexts()
            val hasAmount = texts.any { it.replace(",", "").replace(" ", "") == "${payment.amount}원" }
            if (!hasAmount) return null
            // 시간 범위 밖의 구매도 세어 여러 구매가 담긴 컨테이너를 제외한다.
            val rowTime = texts.mapNotNull { time(it, source, payment) }.singleOrNull() ?: return null
            return rowTime.takeIf {
                Duration.between(it, payment.paidAt).abs() <= Duration.ofMinutes(60)
            }
        }
        val candidates = root.nodes().mapNotNull { node -> matching(node)?.let { node to it } }
            .filter { (node, _) -> node.children.none { matching(it) != null } }
        // Ambiguous same-amount purchases are left for another attempt, never guessed.
        if (candidates.size != 1) return null
        val (row, rowTime) = candidates.single()
        if (row.clickable && SafeTap.allowed(row, root)) return RowMatch(row, row, rowTime)
        val target = row.nodes().firstOrNull { node ->
            val label = node.label
            label.isNotBlank() && node.children.isEmpty() && label.any { it.isLetter() } &&
                !Regex("^-?[0-9,]+\\s*원$").matches(label) && time(label, source, payment) == null &&
                label !in setOf("결제", "배송중", "배송완료", "내일배송") &&
                !label.contains("도착") && SafeTap.allowed(node, root) &&
                (node.bounds == null || SafeTap.coordinateAllowed(node, row))
        } ?: return null
        return RowMatch(row, target, rowTime)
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

    private fun commonParent(root: ScreenNode, nodes: List<ScreenNode>): ScreenNode? {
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
            (!target.clickable && target.bounds != null && !SafeTap.coordinateAllowed(target, row))) return null
        return RowMatch(row, target, stamp)
    }
}
