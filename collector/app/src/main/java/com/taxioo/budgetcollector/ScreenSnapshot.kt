package com.taxioo.budgetcollector

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.taxioo.budgetcollector.core.Bounds
import com.taxioo.budgetcollector.core.CoupangParser
import com.taxioo.budgetcollector.core.EmartParser
import com.taxioo.budgetcollector.core.OrderSection
import com.taxioo.budgetcollector.core.Recipes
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
        fun read(root: AccessibilityNodeInfo, flex: Boolean = false, detailSource: String? = null): ScreenSnapshot? {
            val native = IdentityHashMap<ScreenNode, AccessibilityNodeInfo>()
            val paths = IdentityHashMap<ScreenNode, List<Int>>()
            val owned = mutableListOf<AccessibilityNodeInfo>()
            var count = 0
            var stopped = false
            val section = when (detailSource) {
                "naverpay", "11st" -> OrderSection(detailSource)
                else -> null
            }
            fun convert(node: AccessibilityNodeInfo, path: List<Int>): ScreenNode? {
                owned += node
                val visible = node.isVisibleToUser
                if (flex && !visible) {
                    // Remove it from failure cleanup so a later exception cannot recycle it twice.
                    owned.removeAt(owned.lastIndex).recycle()
                    return null
                }
                check(++count <= 5000 && path.size <= 60)
                // Naver's address button and request lists are siblings of the next heading.
                // Never obtain their descendants. Probe only for the heading in the intervening Views.
                if (detailSource == "naverpay" && section?.recipient == true &&
                    (node.className.toString().endsWith("Button") || node.className.toString().endsWith("ListView"))) {
                    owned.removeAt(owned.lastIndex).recycle()
                    return null
                }
                val label = section?.let { node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription }
                val keep = section?.include(label ?: "") != false
                if (section?.stopped == true) stopped = true
                fun safeValue(value: CharSequence?) = if (detailSource == "emart") EmartParser.safeText(value) else value?.toString()
                val text = if (keep) safeValue(node.text) else null
                val desc = if (keep) safeValue(node.contentDescription) else null
                // Keep the boundary heading, then stop before obtaining colleagues' nodes.
                if (flex && FlexScreen.isHeading(ScreenNode(text = text, desc = desc), FlexScreen.COLLEAGUES)) stopped = true
                if (detailSource == "gmarket" && text == Recipes.GMARKET_END ||
                    detailSource == "coupang" && text == Recipes.COUPANG_END) stopped = true
                val children = mutableListOf<ScreenNode>()
                var skipRecipient = false
                for (index in 0 until node.childCount) {
                    if (stopped) break
                    val child = node.getChild(index) ?: continue
                    // After the receipt button, never descend into the address/request Views.
                    if (skipRecipient) {
                        if (!child.className.toString().endsWith("TextView") ||
                            !CoupangParser.shipmentHeading(child.text?.toString().orEmpty())) {
                            child.recycle()
                            continue
                        }
                        skipRecipient = false
                    }
                    val field = convert(child, path + children.size) ?: continue
                    children += field
                    if (detailSource == "coupang" && field.cls.endsWith("Button") &&
                        field.label == CoupangParser.RECEIPT_BUTTON) skipRecipient = true
                }
                if (!keep && children.isEmpty()) {
                    owned.removeAt(owned.lastIndex).recycle()
                    return null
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
