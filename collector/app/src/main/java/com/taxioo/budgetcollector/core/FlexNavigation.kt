package com.taxioo.budgetcollector.core

object FlexNavigation {
    private fun path(root: ScreenNode, target: ScreenNode): List<ScreenNode>? {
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
                parent.children.count { it.desc?.trim() in setOf("오늘", "일정", "할 일", "더 보기") } >= 3
            } ?: return@filter false
            val bar = tabs.bounds?.takeIf { it.valid } ?: return@filter false
            bar.top >= screen.top + (screen.bottom - screen.top) * 3 / 4 && bar.bottom <= screen.bottom &&
                bar.right - bar.left >= (screen.right - screen.left) * 3 / 4 &&
                box.top >= bar.top && box.bottom <= bar.bottom && box.left >= bar.left && box.right <= bar.right
        }
        return matches.singleOrNull()
    }

    fun workRow(root: ScreenNode): ScreenNode? {
        val heading = FlexScreen.ownPrefix(root).firstOrNull { FlexScreen.isHeading(it, FlexScreen.MINE) } ?: return null
        val list = path(root, heading)?.dropLast(1)?.lastOrNull { it.scrollable && !it.cls.endsWith("ViewPager") } ?: return null
        // Only the first clickable group in the schedule list; never the floating work card.
        val row = list.children.firstOrNull { it.clickable } ?: return null
        if (path(row, heading) != null || !SafeTap.allowedForFlex(row, root)) return null
        val box = row.bounds ?: return null
        val title = heading.bounds ?: return null
        if (!box.valid || box.bottom > title.top) return null
        return row.takeIf { candidate -> candidate.nodes().any { node ->
            listOfNotNull(node.text, node.desc).any { "근무" in it }
        } }
    }

    fun workList(root: ScreenNode): ScreenNode? = FlexScreen.ownPrefix(root).lastOrNull {
        it.scrollable && !it.checkable && !it.editable && FlexParser.rows(it).isNotEmpty()
    }
}
