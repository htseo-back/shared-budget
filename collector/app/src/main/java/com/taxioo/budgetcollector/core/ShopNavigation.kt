package com.taxioo.budgetcollector.core

/** Re-run every selector immediately before acting, including popup and row checks. */
object ShopNavigation {
    private const val AD_CLOSE = "Close Message"
    private fun ScreenNode.idIs(name: String) = viewId?.substringAfterLast('/') == name
    private fun ScreenNode.isView() = cls.substringAfterLast('.') == "View"
    private val period = Regex("""최근\s*\d+\s*(?:개월|일|년)""")

    private fun nativeNodes(root: ScreenNode): List<ScreenNode> {
        if (root.cls.endsWith("WebView")) return emptyList()
        return listOf(root) + root.children.flatMap(::nativeNodes)
    }

    private fun bottomTab(node: ScreenNode, root: ScreenNode): Boolean {
        val screen = root.bounds ?: return false
        val box = node.bounds ?: return false
        return SafeTap.onScreen(node, root) && box.y >= screen.top + (screen.bottom - screen.top) * 2 / 3
    }

    fun naverMy(root: ScreenNode): Boolean = !popupPresent(root, "naverpay") && nativeNodes(root).any {
        it.label == Recipes.NAVER_TAB && !it.clickable && SafeTap.onScreen(it, root) && !bottomTab(it, root)
    }

    fun title(root: ScreenNode, source: String, text: String): Boolean {
        if (source == "naverpay" || source == "11st") {
            if (text == Recipes.ORDER_LIST) return orderList(root, source)
            if (source == "11st" && text == Recipes.ELEVEN_MY)
                return root.nodes().any { it.label == text && SafeTap.onScreen(it, root) }
            if (text != Recipes.ORDER_DETAIL) return false
            val labels = root.orderFields(source).map { it.label.trim() }
            if ("주문번호" !in labels) return false
            return if (source == "naverpay") "주문상품" in labels && labels.any { NaverPayParser.timestamp.matches(it) }
            else "배송정보" in labels && "결제정보" in labels
        }
        val id = if (source == "coupang") "text_main_title" else "tv_title"
        return root.nodes().any { it.idIs(id) && it.cls.endsWith("TextView") &&
            it.text == text && SafeTap.onScreen(it, root) }
    }

    fun orderList(root: ScreenNode, source: String): Boolean =
        if (source == "naverpay" || source == "11st") listContainer(root, source) != null
        else title(root, source, Recipes.ORDER_LIST) ||
            (source == "coupang" && root.nodes().any {
                it.idIs("order-list-scroll-root") || it.label == Recipes.COUPANG_MANAGE && it.clickable
            } && RowFinder.orders(root, source) != null)

    /** The earlier tapping step to repeat when its page is still open; null once the next page has opened. */
    fun repeatStep(root: ScreenNode, source: String, steps: List<Step>, index: Int): Int? {
        val previous = steps.getOrNull(index - 1) ?: return null
        if (previous is Step.TapLabel && steps.getOrNull(index) == Step.VerifyOrderList)
            return (index - 1).takeIf { !orderList(root, source) && target(root, source, previous.label) != null }
        if (previous is Step.FindRow && (source == "naverpay" || source == "11st"))
            return (index - 1).takeIf { !title(root, source, Recipes.ORDER_DETAIL) && orderList(root, source) }
        val page = when (previous) {
            is Step.FindRow -> Recipes.ORDER_LIST
            Step.OpenCoupangDetail -> Recipes.COUPANG_MANAGE
            else -> return null
        }
        return (index - 1).takeIf { title(root, source, page) }
    }

    fun adPresent(root: ScreenNode) = root.nodes().any {
        (it.idIs("popup_parent") || it.label == "Close Button") && SafeTap.onScreen(it, root)
    }

    fun adClose(root: ScreenNode) = root.nodes().filter {
        SafeTap.adClose(it) && SafeTap.popupClose(it, root)
    }.singleOrNull()

    /** Naver and 11st show full-screen ads in the same container, drawn over a page that stays in the tree. */
    private fun ad(node: ScreenNode) = node.viewId?.endsWith("com_braze_inappmessage_html") == true
    private fun couponImage(node: ScreenNode) = node.cls.substringAfterLast('.') == "Image" && node.label == "닫기"

    fun popupPresent(root: ScreenNode, source: String): Boolean = when (source) {
        "coupang" -> adPresent(root) || coupangNotice(root) != null
        "naverpay" -> root.nodes().any { ad(it) && SafeTap.onScreen(it, root) }
        "11st" -> root.nodes().any { (ad(it) || couponImage(it)) && SafeTap.onScreen(it, root) }
        else -> false
    }

    private fun buttons(area: ScreenNode, root: ScreenNode) =
        area.nodes().filter { it.cls.endsWith("Button") && it.clickable && SafeTap.onScreen(it, root) }

    /** An event notice over 마이쿠팡. Its own web layer holds exactly this pair of buttons. */
    private fun coupangNotice(root: ScreenNode): ScreenNode? =
        root.nodes().filter { it.idIs("portal") && SafeTap.onScreen(it, root) }.singleOrNull()?.takeIf { portal ->
            val labels = buttons(portal, root).map { it.label }
            labels.count { it == "닫기" } == 1 && labels.count { it == "7일간 보지 않기" } == 1
        }

    /** The layer drawn over a live page: the ad's page (its container is an unlabeled button) or the Coupang notice. */
    fun adArea(root: ScreenNode, source: String): ScreenNode? = when (source) {
        "coupang" -> coupangNotice(root)
        "naverpay", "11st" -> root.nodes().singleOrNull { ad(it) && SafeTap.onScreen(it, root) }
            ?.nodes()?.firstOrNull { it.cls.endsWith("WebView") }
        else -> null
    }

    /** Only the layer itself can receive this touch, so the page behind it must not veto the button. */
    private fun closable(button: ScreenNode, area: ScreenNode, root: ScreenNode): Boolean {
        val box = button.bounds ?: return false
        val nodes = root.nodes()
        val above = nodes.drop(nodes.indexOfFirst { it === area } + area.nodes().size)
        return above.none { it.clickable && it.bounds?.contains(box.x, box.y) == true } &&
            SafeTap.allowed(button, root) && SafeTap.coordinateAllowed(button, area)
    }

    fun popupClose(root: ScreenNode, source: String): ScreenNode? {
        if (source == "coupang") {
            val notice = coupangNotice(root) ?: return adClose(root)
            return buttons(notice, root).single { it.label == "닫기" }.takeIf { closable(it, notice, root) }
        }
        if (source != "naverpay" && source != "11st") return null
        if (root.nodes().any { ad(it) && SafeTap.onScreen(it, root) }) {
            val ad = adArea(root, source) ?: return null
            val buttons = buttons(ad, root)
            val label = when {
                buttons.any { it.label == AD_CLOSE } -> AD_CLOSE
                buttons.any { it.label == "하루 동안 보지 않기" } -> "닫기"
                else -> return null
            }
            return buttons.singleOrNull { it.label == label && closable(it, ad, root) }
        }
        if (source != "11st" || !title(root, source, Recipes.ELEVEN_MY)) return null
        val image = root.nodes().singleOrNull { couponImage(it) && SafeTap.onScreen(it, root) } ?: return null
        val web = root.nodes().lastOrNull { it.cls.endsWith("WebView") && SafeTap.onScreen(it, root) &&
            image in it.nodes() } ?: return null
        val box = image.bounds ?: return null
        val screen = root.bounds ?: return null
        val width = box.right - box.left
        val height = box.bottom - box.top
        if (image.clickable || image.children.isNotEmpty() || width !in 48..100 || height !in 48..100 ||
            kotlin.math.abs(width - height) > 16 || box.y > screen.y) return null
        return image.takeIf { SafeTap.popupClose(it, root) && SafeTap.coordinateAllowed(it, web, root) }
    }

    fun needsTouch(label: String) = label == Recipes.ORDER_LIST || label == Recipes.ELEVEN_LIST

    fun target(root: ScreenNode, source: String, label: String): ScreenNode? {
        val nodes = root.nodes()
        fun ScreenNode.ready() = SafeTap.onScreen(this, root) && SafeTap.allowed(this, root)
        if (source == "coupang" && adPresent(root)) return null
        if (source == "coupang" && label != Recipes.COUPANG_OPEN_DETAIL &&
            title(root, source, Recipes.COUPANG_MANAGE)) return null
        return when {
            source == "naverpay" && popupPresent(root, source) -> null
            source == "naverpay" && label == Recipes.NAVER_TAB ||
                source == "11st" && label == Recipes.ELEVEN_TAB -> nativeNodes(root).singleOrNull { tab ->
                tab.clickable && !tab.cls.endsWith("ToggleButton") && bottomTab(tab, root) && tab.ready() &&
                    (tab.label == label || tab.label.isBlank() && tab.children.any {
                        !it.clickable && it.label == label && SafeTap.onScreen(it, root) })
            }
            source == "naverpay" && label == Recipes.NAVER_LIST && naverMy(root) -> nativeNodes(root).singleOrNull {
                it.cls.substringAfterLast('.') == "Button" && it.clickable &&
                    (it.label == label || it.label.startsWith("$label 알림")) && it.ready()
            }
            source == "11st" && label == Recipes.ELEVEN_LIST -> {
                if (!title(root, source, Recipes.ELEVEN_MY) || popupPresent(root, source)) return null
                val target = nodes.singleOrNull { it.isView() && it.clickable && it.label == label && it.ready() }
                    ?: return null
                target.takeIf { nodes.any { web -> web.cls.endsWith("WebView") && SafeTap.onScreen(web, root) &&
                    target in web.nodes() && SafeTap.coordinateAllowed(target, web, root) } }
            }
            source == "coupang" && label == Recipes.COUPANG_TAB -> nodes.filter { tab ->
                tab.idIs("gnb_tab_layout") && tab.cls.endsWith("RelativeLayout") && tab.clickable && tab.ready() &&
                    tab.children.any { !it.clickable && it.idIs("ib_tab") && it.cls.endsWith("ImageView") &&
                        it.desc == label && SafeTap.onScreen(it, root) }
            }.singleOrNull()
            source == "coupang" && label == Recipes.ORDER_LIST -> {
                val shortcut = nodes.singleOrNull { it.idIs("header-order-list") && !it.clickable && SafeTap.onScreen(it, root) }
                    ?: return null
                shortcut.children.singleOrNull { !it.clickable && it.cls.endsWith("TextView") && it.text == label && it.ready() &&
                    SafeTap.coordinateAllowed(it, shortcut, root) }
            }
            source == "coupang" && label == Recipes.COUPANG_OPEN_DETAIL -> {
                if (!title(root, source, Recipes.COUPANG_MANAGE)) return null
                nodes.singleOrNull { it.cls.endsWith("TextView") && it.text == label && it.ready() &&
                    (it.clickable || SafeTap.coordinateAllowed(it, root)) }
            }
            source == "gmarket" && label == Recipes.GMARKET_TAB -> nodes.singleOrNull {
                it.idIs("btn_my_g") && it.cls.endsWith("ImageButton") && it.clickable && it.label == label && it.ready()
            }
            source == "gmarket" && label == Recipes.ORDER_LIST -> nodes.singleOrNull { view ->
                view.clickable && view.cls.substringAfterLast('.') == "View" && view.ready() &&
                    view.children.any { !it.clickable && it.cls.endsWith("TextView") && it.text == label &&
                        SafeTap.onScreen(it, root) }
            }
            else -> null
        }
    }

    // The WebViews also contain horizontal filter strips and recommendation carousels.
    fun listContainer(root: ScreenNode, source: String): ScreenNode? {
        val nodes = root.nodes().filter { !it.checkable && !it.editable && SafeTap.onScreen(it, root) }
        return when (source) {
            "naverpay", "11st" -> nodes.lastOrNull { web ->
                if (!web.cls.endsWith("WebView")) return@lastOrNull false
                val fields = web.nodes()
                if (source == "naverpay") fields.any { it.label == Recipes.NAVER_HEADER } &&
                    fields.any { it.idIs("__next") || it.idIs("gnb-gnb") }
                else fields.any { it.label == "배송상품" } && fields.any { period.matches(it.label) }
            }
            "coupang" -> nodes.singleOrNull { it.idIs("order-list-scroll-root") }
            "gmarket" -> nodes.lastOrNull { it.cls.endsWith("WebView") && it.nodes().any { child -> child.idIs("box__order") } }
            else -> null
        }
    }

    fun rowVisible(root: ScreenNode, source: String, target: ScreenNode): Boolean {
        if (!SafeTap.onScreen(target, root)) return false
        if (source == "coupang") {
            val y = target.bounds?.y ?: return true
            return root.nodes().none { bar ->
                bar.idIs("search-order-ipt") && SafeTap.onScreen(bar, root) &&
                    bar.bounds?.let { y in it.top until it.bottom } == true
            }
        }
        // The floating native bar also covers the gaps between its individual buttons.
        if (source != "naverpay") return true
        val y = target.bounds?.y ?: return false
        return nativeNodes(root).none { tab ->
            (tab.clickable || tab.label == Recipes.NAVER_TAB) && bottomTab(tab, root) &&
                tab.bounds?.let { y >= it.top } == true
        }
    }

    fun scrollContainer(root: ScreenNode, source: String, step: Step): ScreenNode? {
        if (step is Step.FindRow) return listContainer(root, source)?.takeIf { it.scrollable }
        if (source != "coupang" || step != Step.OpenCoupangDetail ||
            !title(root, source, Recipes.COUPANG_MANAGE)) return null
        return root.nodes().singleOrNull {
            it.cls.endsWith("WebView") && it.scrollable && !it.checkable && !it.editable && SafeTap.onScreen(it, root)
        }
    }
}
