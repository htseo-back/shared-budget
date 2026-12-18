package com.taxioo.budgetcollector.core

/** Screen content stays in memory. Never include nodes in logs or exception messages. */
class ScreenNode(
    val cls: String = "", val text: String? = null, val desc: String? = null,
    val viewId: String? = null, val clickable: Boolean = false,
    val scrollable: Boolean = false, val checkable: Boolean = false,
    val editable: Boolean = false, val children: List<ScreenNode> = emptyList(),
    val bounds: Bounds? = null,
    val visible: Boolean = true,
) {
    val label: String get() = text?.takeIf { it.isNotBlank() } ?: desc.orEmpty()
    fun nodes(): List<ScreenNode> = listOf(this) + children.flatMap { it.nodes() }
    fun texts(): List<String> = nodes().map { it.label.trim() }.filter { it.isNotEmpty() }
    override fun toString() = "ScreenNode(redacted)"
}

data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val valid get() = right > left && bottom > top
    val x get() = left + (right - left) / 2
    val y get() = top + (bottom - top) / 2
    fun contains(x: Int, y: Int) = valid && x >= left && x < right && y >= top && y < bottom
}

internal fun compact(text: String) = text.filterNot { it.isWhitespace() }

/** Prefer children over an aggregate accessibility label, without deduplicating repeated items. */
internal fun ScreenNode.parserTexts(skipAds: Boolean = false): List<String> {
    fun read(node: ScreenNode): Pair<List<String>, List<String>> {
        val children = node.children.map { read(it) }
        val raw = children.flatMap { it.first }
        val nested = children.flatMap { it.second }
        val label = node.label.trim()
        val key = compact(label)
        val aggregate = label.isEmpty() || raw.any { compact(it) == key } ||
            (raw.isNotEmpty() && compact(raw.joinToString("")) == key) ||
            (nested.isNotEmpty() && compact(nested.joinToString("")) == key)
        val all = if (label.isEmpty()) raw else listOf(label) + raw
        // A full-page summary may include an ad along with the receipt. Drop that
        // duplicate summary, while still discarding individual advertising groups.
        val wholeReceipt = aggregate && raw.contains("주문상품") && raw.contains("결제정보")
        if (skipAds && !wholeReceipt && listOfNotNull(node.text, node.desc).any { it.contains("광고") })
            return all to emptyList()
        return all to if (aggregate) nested else listOf(label) + nested
    }
    return read(this).second
}
