package dev.mandel.layer.helm.web

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun ax(id: Int, role: String, name: String = "", vararg children: Int) =
    json("nodeId" to id.toString(), "backendDOMNodeId" to id, "role" to json("value" to role),
        "name" to json("value" to name), "childIds" to JSONArray(children.map { it.toString() }))

internal fun nodes(vararg items: JSONObject) = JSONArray(listOf(ax(10000, "RootWebArea", "",
    *items.map { it.getInt("backendDOMNodeId") }.toIntArray())) + items)

class WebTreeTest {
    @Test fun regexBudgetSpansAllRows() {
        val name = "a".repeat(60000) + "!"
        val tree = WebSnapshot(listOf(AxFrame("main", nodes(*Array(5) { ax(it + 1, "button", name) }))), 0)
        val error = assertThrows(IllegalStateException::class.java) { tree.findAll("/(a+)+$/") }
        assertEquals("Regex too complex", error.message)
    }

    @Test fun framesWrappersStatesAndSecrets() {
        val props = JSONArray().put(json("name" to "checked", "value" to json("value" to true)))
            .put(json("name" to "expanded", "value" to json("value" to false)))
            .put(json("name" to "disabled", "value" to json("value" to true)))
        val root = nodes(ax(1, "main", "", 2), ax(2, "generic", "", 3).put("ignored", true),
            ax(3, "heading", "Account", 4), ax(4, "StaticText", "Account"),
            ax(5, "Iframe"), ax(6, "checkbox", "Remember").put("properties", props))
        val child = nodes(ax(7, "textbox", "Password", 8).put("value", json("value" to "secret")),
            ax(8, "StaticText", "secret"), ax(9, "link", "Reset"))
        val tree = WebSnapshot(listOf(AxFrame("parent", root), AxFrame("child", child, 5)), 1)
        val output = tree.render()
        assertFalse(output.contains("secret"))
        assertFalse(output.contains("generic"))
        assertTrue(output.contains("textbox Password [redacted]"))
        assertTrue(output.contains("checkbox Remember checked collapsed disabled"))
        assertTrue(output.contains("heading Account"))
        assertTrue(output.indexOf("Reset") < output.indexOf("Remember"))
        assertEquals(1, Regex("Account").findAll(output).count())
        assertEquals(WebTarget.Node("child", 9, 1), tree.resolve("Reset"))
        assertTrue(tree.render(within = "@1").contains("Account"))
        assertFalse(tree.render(within = "@1").contains("Reset"))
    }

    @Test fun compactionAndUnclippedSearch() {
        val labels = listOf("Label", "Label", "Label", "A", "B", "A", "B", "A", "B") +
            List(100) { "Paragraph number $it" } + listOf("Needle", "After")
        val tree = WebSnapshot(listOf(AxFrame("main", nodes(*labels.mapIndexed { i, s ->
            ax(i + 1, "StaticText", s)
        }.toTypedArray()))), 0)
        assertTrue(tree.render().startsWith("Label ×3\nA · B ×3"))
        assertFalse(tree.render(60).contains("Needle"))
        for (query in listOf("NEEDLE", "/n.eDle/i", "/Needle/")) {
            val output = tree.render(50, around = query)
            assertTrue(output.contains("Needle"))
            assertTrue(output.contains("After"))
        }
    }

    @Test fun unifiedQueriesAndGeneration() {
        val tree = WebSnapshot(listOf(AxFrame("f", nodes(ax(1, "link", "My cart"), ax(2, "heading", "Cart"),
            ax(3, "button", "Cart now"), ax(4, "button", "Cart")))), 42)
        assertEquals(listOf(4, 2, 3, 1), tree.findAll("cart").map { (it as WebTarget.Node).backendDOMNodeId })
        assertEquals(tree.resolve("@4"), tree.resolve(json("role" to "button", "name" to "cart")))
        assertEquals(WebTarget.Css("#a"), tree.resolve(json("css" to "#a")))
        assertEquals(WebTarget.Point(4.0, 5.0), tree.resolve(json("x" to 4, "y" to 5)))
        assertEquals("stale ref @1 — call web.see(tab) for fresh refs",
            assertThrows(IllegalStateException::class.java) { tree.resolve("@1", 43) }.message)
    }
}
