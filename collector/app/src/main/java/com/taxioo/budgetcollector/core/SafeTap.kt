package com.taxioo.budgetcollector.core

object SafeTap {
    val forbidden = listOf("삭제", "취소", "로그아웃", "탈퇴", "구매확정", "반품", "교환", "환불", "결제하기",
        "구매하기", "바로구매", "주문하기", "장바구니", "담기", "동의", "받기", "송금", "충전", "선물",
        "신청", "해지", "변경", "설정", "등록", "발급", "재주문", "다시주문", "같은메뉴", "바로주문", "찜", "리뷰", "문의")
    private val closeLabels = setOf("닫기", "창닫기", "오늘하루보지않기", "다시보지않기")
    val flexForbidden = listOf("출근", "퇴근", "정시", "근무등록", "휴가등록", "미팅", "추가", "수정",
        "요청", "승인", "저장", "제출", "보내기", "더보기", "periodworksetting")
    private fun unsafeWords(node: ScreenNode) = listOfNotNull(node.text, node.desc).any { s -> forbidden.any { it in compact(s) } }
    private fun input(node: ScreenNode) = node.checkable || node.editable ||
        listOf("CheckBox", "Switch", "RadioButton", "EditText").any { node.cls.endsWith(it) }
    fun allowed(node: ScreenNode): Boolean {
        if (input(node) || unsafeWords(node)) return false
        return node.children.filterNot { it.clickable }.all { allowed(it) }
    }
    fun allowed(node: ScreenNode, root: ScreenNode): Boolean {
        if (!allowed(node)) return false
        fun path(current: ScreenNode): List<ScreenNode>? {
            if (current === node) return listOf(current)
            for (child in current.children) path(child)?.let { return listOf(current) + it }
            return null
        }
        // A bare "보기" must not bypass the consent group that owns it.
        val ancestors = path(root) ?: return false
        if (ancestors.any { input(it) || unsafeWords(it) }) return false
        if (!node.clickable) {
            // A coordinate tap on a text child activates its nearest clickable owner.
            val owner = ancestors.dropLast(1).lastOrNull { it.clickable }
            if (owner != null && !allowed(owner)) return false
        }
        return true
    }
    fun popupClose(node: ScreenNode, root: ScreenNode = node) = compact(node.label) in closeLabels && allowed(node, root)
    fun labelTarget(root: ScreenNode, label: String): ScreenNode? {
        // Prefer the clickable owner of an exact label, through at most two non-clickable levels.
        val clickable = root.nodes().filter { node -> node.clickable && allowed(node, root) &&
            (node.label == label || node.children.any { child -> !child.clickable &&
                (child.label == label || child.children.any { !it.clickable && it.label == label }) }) }
        return clickable.lastOrNull() ?: root.nodes().lastOrNull { it.label == label && allowed(it, root) }
    }
    fun coordinateAllowed(node: ScreenNode, row: ScreenNode): Boolean {
        val box = node.bounds ?: return false
        if (!box.valid || row.bounds?.contains(box.x, box.y) != true) return false
        return row.nodes().none { other -> other !== node && other.clickable &&
            other.nodes().none { it === node } && other.bounds?.contains(box.x, box.y) == true }
    }
    /** flex cards are tainted even by separately clickable action buttons. */
    fun allowedForFlex(node: ScreenNode, root: ScreenNode = node): Boolean {
        fun unsafe(current: ScreenNode) = input(current) || listOfNotNull(current.text, current.desc).any { label ->
            val key = compact(label).lowercase(java.util.Locale.ROOT)
            (forbidden + flexForbidden).any { it in key }
        }
        val descendants = node.nodes()
        if (descendants.none { !it.text.isNullOrBlank() || !it.desc.isNullOrBlank() } || descendants.any(::unsafe)) return false
        fun path(current: ScreenNode): List<ScreenNode>? {
            if (current === node) return listOf(current)
            for (child in current.children) path(child)?.let { return listOf(current) + it }
            return null
        }
        val ancestors = path(root) ?: return false
        if (ancestors.any(::unsafe)) return false
        if (!node.clickable) {
            val owner = ancestors.dropLast(1).lastOrNull { it.clickable }
            if (owner != null && owner.nodes().any(::unsafe)) return false
        }
        return true
    }
}
