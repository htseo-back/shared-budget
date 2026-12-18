package com.taxioo.budgetcollector

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.taxioo.budgetcollector.core.Bounds
import com.taxioo.budgetcollector.core.ScreenNode
import com.taxioo.budgetcollector.core.FlexScreen
import java.util.IdentityHashMap

@Suppress("DEPRECATION")
class ScreenSnapshot private constructor(
    val root: ScreenNode,
    private val native: IdentityHashMap<ScreenNode, AccessibilityNodeInfo>,
    private val paths: IdentityHashMap<ScreenNode, List<Int>>,
) : AutoCloseable {
    fun native(node: ScreenNode) = native[node]
    fun path(node: ScreenNode) = paths[node]
    fun at(path: List<Int>): ScreenNode? {
        var node = root
        for (index in path) node = node.children.getOrNull(index) ?: return null
        return node
    }
    override fun close() { native.values.forEach { it.recycle() }; native.clear(); paths.clear() }
    companion object {
        fun read(root: AccessibilityNodeInfo, flex: Boolean = false): ScreenSnapshot? {
            val native = IdentityHashMap<ScreenNode, AccessibilityNodeInfo>()
            val paths = IdentityHashMap<ScreenNode, List<Int>>()
            val owned = mutableListOf<AccessibilityNodeInfo>()
            var count = 0
            var stopped = false
            fun convert(node: AccessibilityNodeInfo, path: List<Int>): ScreenNode? {
                owned += node
                val visible = node.isVisibleToUser
                if (flex && !visible) {
                    // Remove it from failure cleanup so a later exception cannot recycle it twice.
                    owned.removeAt(owned.lastIndex).recycle()
                    return null
                }
                check(++count <= 5000 && path.size <= 60)
                val text = node.text?.toString()
                val desc = node.contentDescription?.toString()
                // Keep the boundary heading, then stop before obtaining colleagues' nodes.
                if (flex && FlexScreen.isHeading(ScreenNode(text = text, desc = desc), FlexScreen.COLLEAGUES)) stopped = true
                val children = mutableListOf<ScreenNode>()
                for (index in 0 until node.childCount) {
                    if (stopped) break
                    val child = node.getChild(index) ?: continue
                    convert(child, path + children.size)?.let { children += it }
                }
                val rect = Rect().also { node.getBoundsInScreen(it) }
                val model = ScreenNode(node.className?.toString().orEmpty(), text,
                    desc, node.viewIdResourceName, node.isClickable,
                    node.isScrollable, node.isCheckable, node.isEditable, children,
                    Bounds(rect.left, rect.top, rect.right, rect.bottom), visible = visible)
                native[model] = node
                paths[model] = path
                return model
            }
            return try { convert(root, emptyList())?.let { ScreenSnapshot(it, native, paths) } }
                catch (_: Exception) { owned.forEach { it.recycle() }; null }
        }
    }
}
