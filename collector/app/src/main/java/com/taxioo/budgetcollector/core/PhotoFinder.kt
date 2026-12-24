package com.taxioo.budgetcollector.core

import kotlin.math.roundToInt

/** Only a crop may enter this object. The byte array is owned by the current collection run. */
class ProductPhoto(val lineNo: Int, internal val jpeg: ByteArray) {
    fun valid() = lineNo in 1..200 && jpeg.size in 100..40000 &&
        jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte() && jpeg[2] == 0xff.toByte()
    fun clear() = jpeg.fill(0)
    override fun toString() = "ProductPhoto(redacted)"
}

object PhotoRules {
    const val LIMIT = 30
    const val BATCH = 10
    const val INTERVAL_MS = 1100L
    const val SETTLE_MS = 550L

    fun size(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val scale = minOf(1.0, 240.0 / maxOf(width, height))
        return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
    }

    /** Reject placeholders even when a few pixels differ from their background. */
    fun nearlySolid(pixels: IntArray): Boolean {
        if (pixels.isEmpty()) return true
        for (shift in listOf(16, 8, 0)) {
            var sum = 0L
            var squares = 0L
            for (pixel in pixels) {
                val v = pixel shr shift and 255
                sum += v
                squares += v * v
            }
            val mean = sum.toDouble() / pixels.size
            if (squares.toDouble() / pixels.size - mean * mean > 64.0 &&
                pixels.count { kotlin.math.abs((it shr shift and 255) - mean) > 16 } > pixels.size / 100) return false
        }
        return true
    }

    fun overlaps(a: Bounds, b: Bounds) = a.valid && b.valid &&
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    fun uncovered(crops: Map<Int, Bounds>, overlays: List<Bounds>) = crops.filter { (line, box) ->
        overlays.none { overlaps(box, it) } && crops.none { (other, b) -> other != line && overlaps(box, b) }
    }

    private fun intersect(a: Bounds, b: Bounds) =
        Bounds(maxOf(a.left, b.left), maxOf(a.top, b.top), minOf(a.right, b.right), minOf(a.bottom, b.bottom))

    /** A WebView clips off-screen descendants to its edges, sometimes leaving a plausible partial square. */
    fun visibleCrop(root: ScreenNode, image: ScreenNode, display: Bounds, part: Bounds? = null): Bounds? {
        if (!image.visible || part == null && !PhotoFinder.usable(image)) return null
        val whole = image.bounds ?: return null
        val box = part ?: whole
        val web = root.nodes().lastOrNull { it.cls.endsWith("WebView") && image in it.nodes() } ?: return null
        if (!web.visible) return null
        val screen = intersect(root.bounds ?: return null, display)
        var area = intersect(screen, web.bounds ?: return null)
        fun excludeBars(node: ScreenNode) {
            if (node === web || !node.visible) return
            val b = node.bounds
            if (b != null && b.valid && (node.clickable || node.cls.endsWith("Toolbar") || node.cls.endsWith("TextView")) &&
                b.bottom - b.top < (screen.bottom - screen.top) / 4) {
                if (b.bottom <= screen.top + (screen.bottom - screen.top) / 4) area = area.copy(top = maxOf(area.top, b.bottom))
                if (b.top >= screen.bottom - (screen.bottom - screen.top) / 4) area = area.copy(bottom = minOf(area.bottom, b.top))
            }
            node.children.forEach(::excludeBars)
        }
        excludeBars(root)
        if (!area.valid || minOf(box.top, whole.top) <= area.top || box.bottom >= area.bottom ||
            box.left < area.left || box.right > area.right) return null
        // A floating control inside the page must never be mistaken for part of a photograph.
        if (web.nodes().any { it !== image && it.visible && (it.clickable || it.checkable || it.editable) &&
                it.bounds?.let { b -> overlaps(box, b) } == true && image !in it.nodes() }) return null
        return box
    }
}

object PhotoFinder {
    private val prefix = Regex("""^(?:\s*\[[^]]*]\s*)+""")
    private const val GMARKET_PRODUCT = "상품상세보기"
    private val generic = setOf("", "상품", "상품사진", "상품이미지", "제품사진", "제품이미지", "이미지", "사진",
        "상품썸네일", "image", "productimage", "thumbnail")
    private fun normalized(name: String) = name.trim().removePrefix("상품명").replaceFirst(prefix, "")
        .filter { it.isLetterOrDigit() }.lowercase()
    private fun image(node: ScreenNode) = node.cls.endsWith("Image") || node.cls.endsWith("ImageView")
    internal fun usable(node: ScreenNode): Boolean {
        if (!image(node)) return false
        val b = node.bounds ?: return false
        val width = b.right - b.left
        val height = b.bottom - b.top
        return width >= 100 && height >= 100 && width.toDouble() / height in 0.6..1.7
    }

    /** Images to crop and approximate scroll targets are deliberately separate. An area is the picture inside its node. */
    class Plan(val matches: Map<Int, ScreenNode>, val anchors: Map<Int, ScreenNode>, val areas: Map<Int, Bounds> = emptyMap())
    fun find(root: ScreenNode, receipt: Receipt) = plan(root, receipt).matches

    /**
     * Gmarket draws the product picture without exposing any node for it. Its place is fixed: the square at the left
     * of the product link, before the title. Stay inside that square so that no text can enter the crop.
     */
    private fun pictureArea(link: ScreenNode, title: ScreenNode): Bounds? {
        val box = link.bounds?.takeIf { it.valid } ?: return null
        val width = (title.bounds ?: return null).left - box.left
        val side = (width * 0.8).toInt()
        val margin = (width * 0.015).roundToInt()
        if (width !in 125..400 || box.bottom - box.top < side + 2 * margin) return null
        return Bounds(box.left + margin, box.top + margin, box.left + margin + side, box.top + margin + side)
    }

    fun plan(root: ScreenNode, receipt: Receipt): Plan {
        val fields = fields(root, receipt.source)
        if (fields.isEmpty()) return Plan(emptyMap(), emptyMap())
        val items = receipt.lines.filter { it.kind == "item" }.groupBy { normalized(it.name) }.filterKeys { it.isNotEmpty() }
        val tree = root.nodes()
        val webAreas = tree.filter { it.cls.endsWith("WebView") }.mapNotNull { it.bounds }
        val pictures = fields.filter { node ->
            if (!image(node)) return@filter false
            val box = node.bounds ?: return@filter false
            // Flattened images count towards duplicate-name ordering, but are never valid crops.
            usable(node) || !box.valid || box.right - box.left >= 100 && webAreas.any {
                box.top <= it.top || box.bottom >= it.bottom
            }
        }.sortedBy { it.bounds?.top }
        val names = fields.filter { !image(it) && !it.cls.endsWith("Button") && it.label.isNotBlank() }
        val titles = names.filter { node -> node.children.none { normalized(it.label) == normalized(node.label) } }
            .associateWith { normalized(it.label) }
        val labels = pictures.associateWith { normalized(it.label) }
        val anonymous = pictures.filter { labels[it] in generic }
        val parents = tree.flatMap { parent -> parent.children.map { it to parent } }.toMap()
        // Count titles once per ancestor. A whole receipt/list is never a product block.
        val counts = mutableMapOf<ScreenNode, Int>()
        val titleGroups = titles.keys.groupBy { node ->
            val title = titles.getValue(node)
            if (receipt.source == "gmarket" && title !in items) items.keys.singleOrNull { title.endsWith(it) } else title
        }
        for (title in items.keys.flatMap { titleGroups[it].orEmpty() }) {
            for (owner in generateSequence(parents[title]) { parents[it] }) counts[owner] = (counts[owner] ?: 0) + 1
        }
        fun productBlock(node: ScreenNode): ScreenNode? = generateSequence(parents[node]) { parents[it] }
            .takeWhile { it !== root && !it.cls.endsWith("WebView") && !it.cls.endsWith("ListView") }
            .lastOrNull { counts[it] == 1 && it.children.none { child ->
                child.label in setOf("주문상품", "결제정보", Recipes.COUPANG_END) } }
        val blocks = anonymous.associateWith(::productBlock)
        val matches = mutableMapOf<Int, ScreenNode>()
        val anchors = mutableMapOf<Int, ScreenNode>()
        val fallback = mutableMapOf<Int, ScreenNode>()
        val areas = mutableMapOf<Int, Bounds>()
        val exact = items.keys.associateWith { key -> pictures.filter { labels[it] == key } }
        val partial = pictures.filter { labels[it] !in generic && labels[it] !in items }.associateWith { node ->
            val value = labels.getValue(node)
            items.keys.filter { key ->
                minOf(value.length, key.length) >= 8 && (value in key || key in value)
            }
        }
        for ((key, lines) in items) {
            val direct = exact.getValue(key)
            val possible = if (direct.isNotEmpty()) direct else partial.filterValues { key in it }.keys.toList()
            if (possible.isNotEmpty()) {
                if (possible.size != lines.size || possible.any { (partial[it]?.size ?: 1) > 1 }) continue
                lines.zip(possible).forEach { (line, node) -> anchors[line.lineNo] = node }
                continue
            }
            val text = titleGroups[key].orEmpty().sortedBy { it.bounds?.top }
            if (text.size != lines.size) continue
            for ((line, title) in lines.zip(text)) {
                val link = if (receipt.source == "gmarket") parents[title]?.children?.singleOrNull {
                    it.clickable && it.label == GMARKET_PRODUCT } else null
                if (link != null && anonymous.none { it in parents.getValue(title).nodes() }) {
                    anchors[line.lineNo] = link
                    pictureArea(link, title)?.let { matches[line.lineNo] = link; areas[line.lineNo] = it }
                    continue
                }
                val box = title.bounds ?: continue
                val block = productBlock(title)
                val choices = anonymous.filter { candidate ->
                    val b = candidate.bounds ?: return@filter false
                    val beside = b.valid && box.valid && b.top < box.bottom && box.top < b.bottom &&
                        b.right <= box.left && box.left - b.right <= b.right - b.left
                    beside || block != null && blocks[candidate] === block
                }
                if (choices.size == 1) fallback[line.lineNo] = choices.single()
                else if (choices.isEmpty() && !box.valid && anonymous.any { it.bounds?.valid == false })
                    anchors[line.lineNo] = title
            }
        }
        for ((line, node) in fallback) if (fallback.values.count { it === node } == 1) anchors[line] = node
        for ((line, node) in anchors) if (usable(node)) matches[line] = node
        return Plan(matches, anchors, areas)
    }

    private fun fields(root: ScreenNode, source: String): List<ScreenNode> {
        if (!isOrderShop(source)) return emptyList()
        val nodes = mutableListOf<ScreenNode>()
        fun visit(node: ScreenNode) {
            if (listOfNotNull(node.text, node.desc).any {
                    ("광고" in it || "추천상품" in compact(it)) && "주문번호" !in it
                }) {
                // A standalone heading can introduce a flat list of siblings, not just a nested ad.
                if (node.children.isEmpty() && !image(node)) nodes += node
                return
            }
            nodes += node
            node.children.forEach(::visit)
        }
        visit(root)
        if (source == "gmarket") {
            val content = nodes.singleOrNull { it.viewId == "content" } ?: return emptyList()
            val info = content.children.indexOfFirst { block -> block.children.any { it.label == "결제정보" } }
            if (info < 0) return emptyList()
            val allowed = content.children.take(info).filter { it.cls.endsWith("ListView") }
                .flatMap { it.children }.filter { row -> row.nodes().any { it.label == "주문번호 복사하기" } }
                .flatMap { it.nodes() }.toSet()
            return nodes.filter { it in allowed }
        }
        val from = when (source) {
            "coupang" -> {
                val button = nodes.indexOfFirst { it.label == CoupangParser.RECEIPT_BUTTON }
                nodes.indices.firstOrNull { it > button && CoupangParser.shipmentHeading(nodes[it].label) } ?: return emptyList()
            }
            "11st" -> {
                val delivery = nodes.indexOfFirst { it.label == "배송정보" }
                if (delivery < 0) return emptyList()
                nodes.indices.firstOrNull { it > delivery && compact(nodes[it].label) in shipmentStates } ?: return emptyList()
            }
            else -> nodes.indexOfFirst { it.label == "주문상품" }
        }
        if (from < 0) return emptyList()
        val end = if (source == "coupang") Recipes.COUPANG_END else "결제정보"
        val until = (from + 1 until nodes.size).firstOrNull { nodes[it].label == end } ?: return emptyList()
        return nodes.subList(from + 1, until).takeWhile { node ->
            node.label != "이런 상품은 어때요?" && node.label !in naverRecipient &&
                listOfNotNull(node.text, node.desc).none { "추천상품" in compact(it) || "광고" in it }
        }
    }
}

/** null stops the upload (missing RPC or a changed device). Other failures get one retry. */
internal object PhotoUpload {
    const val MAX_CALLS = (PhotoRules.LIMIT / PhotoRules.BATCH) * 2
    fun send(status: String, photos: List<ProductPhoto>, put: (List<ProductPhoto>) -> Int?): Int {
        var saved = 0
        try {
            if (status != "added") return 0
            for (batch in photos.take(PhotoRules.LIMIT).chunked(PhotoRules.BATCH)) {
                val count = try { put(batch) } catch (_: Exception) {
                    try { put(batch) } catch (_: Exception) { return saved }
                } ?: return saved
                if (count !in 0..batch.size) return saved
                saved += count
                batch.forEach(ProductPhoto::clear)
            }
            return saved
        } finally { photos.forEach(ProductPhoto::clear) }
    }
}
