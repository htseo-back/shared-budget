package com.taxioo.budgetcollector.core

object FlexNavigation {
    private fun path(root: ScreenNode, target: ScreenNode): List<ScreenNode>? {
        if (!root.visible) return null
        if (root === target) return listOf(root)
        for (child in root.children) path(child, target)?.let { return listOf(root) + it }
        return null
    }

    fun scheduleTab(root: ScreenNode): ScreenNode? {
        val screen = root.bounds?.takeIf { it.valid } ?: return null
        val matches = FlexScreen.ownPrefix(root).filter { node ->
            if (!node.clickable || node.desc?.trim() != "일정" || !SafeTap.allowedForFlex(node, root)) return@filter false
            val box = node.bounds?.takeIf { it.valid } ?: return@filter false
            val tabs = path(root, node)?.dropLast(1)?.lastOrNull { parent ->
                parent.children.count { it.visible && it.desc?.trim() in setOf("오늘", "일정", "할 일", "더 보기") } >= 3
            } ?: return@filter false
            val bar = tabs.bounds?.takeIf { it.valid } ?: return@filter false
            bar.top >= screen.top + (screen.bottom - screen.top) * 3 / 4 && bar.bottom <= screen.bottom &&
                bar.right - bar.left >= (screen.right - screen.left) * 3 / 4 &&
                box.top >= bar.top && box.bottom <= bar.bottom && box.left >= bar.left && box.right <= bar.right
        }
        return matches.singleOrNull()
    }

    private fun heading(root: ScreenNode) =
        FlexScreen.ownPrefix(root).firstOrNull { FlexScreen.isHeading(it, FlexScreen.MINE) }

    private fun listAncestor(root: ScreenNode, node: ScreenNode) =
        // A short day fits on the screen, and its list is then no longer reported as scrollable.
        path(root, node)?.dropLast(1)?.lastOrNull {
            (it.scrollable || it.cls.endsWith("RecyclerView")) && !it.cls.endsWith("ViewPager")
        }

    private fun workRowCandidate(root: ScreenNode): ScreenNode? {
        val heading = heading(root) ?: return null
        val list = listAncestor(root, heading) ?: return null
        // Only the first clickable group in the schedule list; never the floating work card.
        val row = list.children.firstOrNull { it.visible && it.clickable } ?: return null
        if (path(row, heading) != null) return null
        val box = row.bounds ?: return null
        val title = heading.bounds ?: return null
        if (!box.valid || box.bottom > title.top) return null
        return row.takeIf { candidate -> FlexScreen.ownPrefix(candidate).any { node ->
            listOfNotNull(node.text, node.desc).any { "근무" in it || "휴가" in it || "휴게" in it }
        } }
    }

    fun workRow(root: ScreenNode) = workRowCandidate(root)?.takeIf { SafeTap.allowedForFlex(it, root) }

    // A rejected row must stay out of the selector, even when we report why it failed.
    fun workRowBlocked(root: ScreenNode) = workRowCandidate(root)?.let { !SafeTap.allowedForFlex(it, root) } == true

    /** Only for a target re-selected and safety-checked on this same snapshot. */
    fun tapPoint(root: ScreenNode, node: ScreenNode, step: Step): Pair<Int, Int>? {
        val box = node.bounds?.takeIf { it.valid } ?: return null
        val list = listAncestor(root, node) ?: return null
        val x = box.x
        val y = box.y
        if (list.bounds?.contains(x, y) != true || root.bounds?.contains(x, y) != true) return null
        if (step == Step.FlexWorkRow) {
            val title = heading(root)?.bounds?.takeIf { it.valid } ?: return null
            if (y >= title.top) return null
        }
        return x to y
    }

    fun workList(root: ScreenNode): ScreenNode? = FlexScreen.ownPrefix(root).lastOrNull {
        it.scrollable && !it.checkable && !it.editable && FlexParser.rows(it).isNotEmpty()
    }
}
