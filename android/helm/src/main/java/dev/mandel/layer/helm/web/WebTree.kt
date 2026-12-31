package dev.mandel.layer.helm.web

import com.google.re2j.Pattern
import org.json.JSONArray
import org.json.JSONObject

internal fun webRef(value: Any): String? = when (value) {
    is Number -> value.toLong().takeIf { it > 0 && it.toDouble() == value.toDouble() }?.let { "@$it" }
    is String -> value.takeIf { it.matches(Regex("@[0-9]+")) }
    else -> null
}

internal fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
internal data class AxFrame(val id: String, val nodes: JSONArray, val owner: Int? = null)
internal sealed interface WebTarget {
    data class Node(val frameId: String, val backendDOMNodeId: Int, val generation: Long) : WebTarget
    data class Css(val selector: String) : WebTarget
    data class Point(val x: Double, val y: Double) : WebTarget
}

internal fun stale(ref: String): Nothing = error("stale ref $ref — call web.see(tab) for fresh refs")

private val valueInputs = setOf("textbox", "searchbox", "combobox", "spinbutton")
private val controls = valueInputs + setOf("link", "button", "checkbox", "radio",
    "switch", "option", "tab", "menuitem", "slider", "listbox", "togglebutton")
private val wrappers = setOf("generic", "none", "presentation", "rootwebarea", "webarea", "paragraph",
    "group", "section", "listitem", "inlinetextbox", "linebreak")
private val containers = setOf("rootwebarea", "webarea", "dialog", "alertdialog", "heading", "region",
    "main", "form", "paragraph", "group", "section", "listitem",
    "article", "banner", "navigation", "complementary", "contentinfo", "document", "list", "table")
private val whitespace = Regex("\\s+")
private val secret = Regex("password|passcode|passphrase|secret|credit.?card|card number|cvv|cvc|one.time|\\b(pin|otp|ssn)\\b", RegexOption.IGNORE_CASE)
private fun JSONObject.ax(key: String) = optJSONObject(key)?.optString("value").orEmpty().trim()

private data class Row(val depth: Int, val role: String, val name: String, val label: String,
                       val node: WebTarget.Node?, val interactive: Boolean, val ref: String?) {
    val line = "  ".repeat(depth.coerceAtMost(8)) + (ref?.let { "$it " } ?: "") + label
}

internal class WebSnapshot(
    frames: List<AxFrame>, val generation: Long,
    private val reference: (WebTarget.Node) -> String = run {
        var index = 0
        { _: WebTarget.Node -> "@${++index}" }
    }
) {
    private val rows = mutableListOf<Row>()
    private val visited = mutableSetOf<String>()

    init {
        val children = frames.filter { it.owner != null }.associateBy { it.owner }
        fun frame(tree: AxFrame, depth: Int, callDepth: Int) {
            if (callDepth > 256 || !visited.add(tree.id)) return
            val nodes = tree.nodes.objects().associateBy { it.getString("nodeId") }
            val seen = mutableSetOf<String>()
            fun walk(id: String, level: Int, ancestor: String, hidden: Boolean, stackDepth: Int) {
                if (stackDepth > 256) return
                val raw = nodes[id] ?: return
                if (!seen.add(id)) return
                val role = raw.ax("role").lowercase()
                val labelText = raw.ax("name")
                val props = raw.optJSONArray("properties")?.objects().orEmpty().associate {
                    it.optString("name") to it.ax("value")
                }
                val backend = raw.optInt("backendDOMNodeId")
                val node = if (backend > 0) WebTarget.Node(tree.id, backend, generation) else null
                val interactive = role in controls || props["focusable"] == "true"
                val passive = role == "statictext" || role == "text"
                val value = raw.ax("value")
                val sensitive = role !in containers && (props["protected"] == "true" || raw.optBoolean("protected") ||
                    raw.optBoolean("sensitive") || props["password"] == "true" || props["sensitive"] == "true" ||
                    value.isNotEmpty() && secret.containsMatchIn(value) ||
                    role in valueInputs && secret.containsMatchIn("$labelText $role ${raw.ax("description")} ${props["autocomplete"]} " +
                        "${props["type"]} ${props["inputType"]} ${raw.optString("inputType")}"))
                val name = if (sensitive && value.isNotEmpty()) labelText.replace(value, "[redacted]") else labelText
                val show = !raw.optBoolean("ignored") && !hidden && role !in setOf("inlinetextbox", "linebreak") &&
                    (role !in wrappers || name.isNotBlank() || interactive && role == "generic") &&
                    !(role in setOf("rootwebarea", "webarea")) &&
                    !(passive && (name.isEmpty() || name == ancestor))
                if (show) {
                    val ref = if (node != null && !passive) reference(node) else null
                    val label = buildList {
                        if (!passive) add(role)
                        if (name.isNotEmpty()) add(name)
                        if (sensitive && (value.isNotEmpty() || interactive)) add("[redacted]")
                        else if (value.isNotEmpty() && value != name) add(value)
                        for (state in listOf("checked", "selected", "expanded", "disabled", "pressed", "level")) {
                            val v = props[state] ?: continue
                            when {
                                v == "true" -> add(state)
                                state == "expanded" -> add("collapsed")
                                state != "disabled" -> add("$state=$v")
                            }
                        }
                    }.joinToString(" ").replace(whitespace, " ")
                    rows += Row(level, role, name, label, node, interactive, ref)
                }
                val next = if (show) level + 1 else level
                val ids = raw.optJSONArray("childIds")
                for (i in 0 until (ids?.length() ?: 0)) walk(ids!!.getString(i), next,
                    if (show) name else ancestor, hidden || sensitive && role in valueInputs, stackDepth + 1)
                children[backend]?.let { frame(it, next, stackDepth + 1) }
            }
            nodes.keys.forEach { walk(it, depth, "", false, callDepth) }
        }
        frames.forEach { frame(it, 0, 0) }
    }

    // RE2J guarantees linear-time matching with zero catastrophic backtracking.
    private class QueryRegex(private val pattern: Pattern) {
        fun containsMatchIn(text: String) = find(text) != null
        fun find(text: String): Int? = pattern.matcher(text).run { if (find()) start() else null }
    }

    private fun queryRegex(text: String): QueryRegex? {
        val pattern = Regex("^/(.*)/([gimsu]*)$").matchEntire(text)
        return pattern?.let {
            val flags = it.groupValues[2].filter { flag -> flag in "ims" }
            check(text.length <= 4096) { "Regex too complex" }
            QueryRegex(Pattern.compile((if (flags.isEmpty()) "" else "(?$flags)") + it.groupValues[1]))
        }
    }

    private fun matches(query: Any): List<Row> {
        val spec = query as? JSONObject
        val text = spec?.optString("name") ?: webRef(query) ?: query.toString()
        if (spec == null && text.matches(Regex("@[0-9]+"))) {
            return listOf(rows.firstOrNull { it.ref == text } ?: stale(text))
        }
        val role = spec?.optString("role").orEmpty()
        require(text.isNotBlank() || role.isNotBlank()) { "Missing target" }
        val regex = queryRegex(text)
        return rows.filter { it.node != null && (role.isEmpty() || role.equals(it.role, true)) &&
            (regex?.containsMatchIn(it.name) ?: it.name.contains(text, true)) }.sortedWith(compareBy<Row> {
            when {
                text.isEmpty() || it.name.equals(text, true) -> 0
                it.name.startsWith(text, true) -> 1
                else -> 2
            }
        }.thenByDescending { it.interactive })
    }

    fun findAll(query: Any): List<WebTarget> {
        if (query is JSONObject) {
            if (query.has("css")) return listOf(WebTarget.Css(query.getString("css")))
            if (query.has("x")) return listOf(WebTarget.Point(query.getDouble("x"), query.getDouble("y")))
        }
        return matches(query).map { it.node!! }
    }

    fun describe(target: WebTarget.Node) = rows.first { it.node == target }.line.trim()
    fun resolve(target: Any, currentGeneration: Long = generation): WebTarget {
        if (currentGeneration != generation) webRef(target)?.let { stale(it) }
        return findAll(target).firstOrNull() ?: error("No matching element")
    }

    fun render(maxChars: Int = 12_000, within: String? = null, around: String? = null): String {
        require(maxChars >= 0)
        val scope = if (within == null) rows else {
            val root = matches(within).firstOrNull() ?: error("No matching element")
            val index = rows.indexOf(root)
            listOf(root) + rows.drop(index + 1).takeWhile { it.depth > root.depth }
        }
        val lines = mutableListOf<String>()
        var i = 0
        while (i < scope.size) {
            var count = 1
            var width = 1
            for (size in 1..2) {
                var j = i
                while (j < scope.size && scope[j].ref == null && !scope[j].interactive &&
                    scope[j].line == scope[i + (j - i) % size].line) j++
                if ((j - i) / size >= 3) {
                    count = (j - i) / size
                    width = size
                    break
                }
            }
            lines += scope[i].line + (if (width == 2) " · " + scope[i + 1].line.trim() else "") +
                (if (count > 1) " ×$count" else "")
            i += count * width
        }
        if (around == null) return lines.joinToString("\n").take(maxChars)
        val regex = queryRegex(around)
        val hits = lines.indices.filter { regex?.containsMatchIn(lines[it]) ?: lines[it].contains(around, true) }
        val context = hits.flatMap { (it - 2..it + 2).filter(lines.indices::contains) }.distinct()
        val rendered = context.joinToString("\n") { lines[it] }
        val offset = hits.firstOrNull()?.let { hit ->
            val line = lines[hit]
            context.takeWhile { it < hit }.sumOf { lines[it].length + 1 } +
                (regex?.find(line) ?: line.indexOf(around, ignoreCase = true))
        } ?: 0
        return rendered.drop((offset - maxChars / 3).coerceIn(0, (rendered.length - maxChars).coerceAtLeast(0))).take(maxChars)
    }
}
