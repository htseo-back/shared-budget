package com.taxioo.budgetcollector.core

import java.io.File
import org.json.JSONObject

internal object Fixtures {
    fun load(name: String): ScreenNode {
        val json = JSONObject(File(System.getProperty("fixtures.dir"), "$name.json").readText())
        return node(json.getJSONObject("root"))
    }
    private fun node(value: JSONObject): ScreenNode {
        fun string(key: String) = if (value.has(key) && !value.isNull(key)) value.getString(key) else null
        val children = value.optJSONArray("children")
        val bounds = value.optJSONArray("b")?.let {
            require(it.length() == 4)
            Bounds(it.getInt(0), it.getInt(1), it.getInt(2), it.getInt(3))
        }
        return ScreenNode(value.optString("cls"), string("text"), string("desc"), string("id"),
            value.optBoolean("clickable"), value.optBoolean("scrollable"), value.optBoolean("checkable"), value.optBoolean("editable"),
            if (children == null) emptyList() else (0 until children.length()).map { node(children.getJSONObject(it)) },
            bounds, visible = value.optBoolean("visible", true))
    }
    fun map(root: ScreenNode, change: (ScreenNode) -> ScreenNode): ScreenNode = change(ScreenNode(
        root.cls, root.text, root.desc, root.viewId, root.clickable, root.scrollable, root.checkable, root.editable,
        root.children.map { map(it, change) }, root.bounds, root.visible))
    fun text(root: ScreenNode, old: String, new: String) = map(root) { node ->
        ScreenNode(node.cls, node.text?.replace(old, new), node.desc?.replace(old, new), node.viewId,
            node.clickable, node.scrollable, node.checkable, node.editable, node.children, node.bounds, node.visible)
    }
    fun receipt(source: String): Receipt {
        val result = Recipes.parser(source)!!.parse(load("$source-detail"))
        check(result != null) { "fixture receipt did not validate" }
        return result
    }
}
