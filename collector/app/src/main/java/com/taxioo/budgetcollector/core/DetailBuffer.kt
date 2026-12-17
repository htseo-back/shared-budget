package com.taxioo.budgetcollector.core

/** Joins overlapping pages only. Ambiguous/non-overlapping pages fail closed. Memory only. */
class DetailBuffer(private val source: String) {
    private var texts = emptyList<String>()
    fun append(root: ScreenNode): ScreenNode? {
        val page = root.parserTexts(skipAds = source == "naverpay")
        if (page.isEmpty()) return null
        if (texts.isEmpty()) texts = page
        else if (page != texts) {
            var matchStart = -1
            var matchSize = 0
            for (start in page.indices) {
                val limit = minOf(texts.size, page.size - start)
                for (size in limit downTo 3) {
                    if (texts.takeLast(size) == page.subList(start, start + size)) {
                        if (size > matchSize) { matchStart = start; matchSize = size }
                        break
                    }
                }
            }
            if (matchStart < 0) return null
            texts = texts + page.drop(matchStart + matchSize)
        }
        if (texts.size > 4000 || texts.sumOf { it.length } > 131072) { texts = emptyList(); return null }
        return ScreenNode(children = texts.map { ScreenNode(text = it) })
    }
    fun clear() { texts = emptyList() }
}
