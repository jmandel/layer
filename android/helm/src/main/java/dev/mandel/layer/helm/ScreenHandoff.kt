package dev.mandel.layer.helm

import org.json.JSONArray
import org.json.JSONObject

/** Pure policy for suggesting an inline handoff to the owner's main display. */
internal object HandoffHint {
    const val SECURE_ERROR_THRESHOLD = 2

    fun nextErrors(prior: Int, failed: Boolean, acted: Boolean, unchanged: Boolean): Int = when {
        failed || (acted && unchanged) -> prior + 1
        !unchanged -> 0
        else -> prior
    }

    fun shouldSuggest(secure: Boolean, errors: Int): Boolean = secure && errors >= SECURE_ERROR_THRESHOLD
}

/** One visible Accessibility element projected onto the private-screen wireframe. */
internal data class WireNode(
    val ref: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val label: String,
    val control: Boolean,
    val edit: Boolean,
    val focused: Boolean,
    val selected: Boolean,
    val off: Boolean,
)

/** Parses HelmServer.nodes() JSON into a clean, bounded list of on-screen controls and labels. */
internal fun parseWireframe(nodesJson: String, width: Int, height: Int, maxNodes: Int = 120): List<WireNode> {
    if (nodesJson.isBlank() || width <= 0 || height <= 0) return emptyList()
    val arr = runCatching { JSONArray(nodesJson) }.getOrNull() ?: return emptyList()
    val controls = ArrayList<WireNode>()
    val texts = ArrayList<WireNode>()
    val seen = HashSet<String>()
    val fullArea = width.toLong() * height.toLong()

    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        if (o.optInt("place", 0) != 0) continue
        val at = o.optJSONArray("at") ?: continue
        if (at.length() < 4) continue
        val l = at.optInt(0).coerceIn(0, width)
        val t = at.optInt(1).coerceIn(0, height)
        val r = at.optInt(2).coerceIn(0, width)
        val b = at.optInt(3).coerceIn(0, height)
        val w = r - l
        val h = b - t
        if (w < 8 || h < 8) continue

        val edit = o.optBoolean("edit")
        val checkable = o.has("checked")
        val can = o.optBoolean("can")
        val control = can || edit || checkable
        val label = firstLabel(o)
        if (label.isEmpty() && !edit) continue

        // Skip full-screen layout wrappers that merely mirror a page title.
        val area = w.toLong() * h.toLong()
        if (area * 10 > fullArea * 7 && !edit) continue

        val key = "${l / 12},${t / 12},${r / 12},${b / 12}:$label"
        if (!seen.add(key)) continue

        val node = WireNode(
            ref = o.optInt("ref"),
            left = l, top = t, right = r, bottom = b,
            label = label.ifEmpty { if (edit) "Text field" else "" },
            control = control,
            edit = edit,
            focused = o.optBoolean("focused"),
            selected = o.optBoolean("selected"),
            off = o.optBoolean("off"),
        )
        if (control) controls += node else texts += node
    }

    // Prioritize interactive controls, then fill remaining slots with headings/body text.
    val out = ArrayList<WireNode>(minOf(maxNodes, controls.size + texts.size))
    for (c in controls) {
        if (out.size >= maxNodes) break
        out += c
    }
    for (t in texts) {
        if (out.size >= maxNodes) break
        val insideControl = controls.any { c ->
            t.left >= c.left - 4 && t.top >= c.top - 4 && t.right <= c.right + 4 && t.bottom <= c.bottom + 4 &&
                c.label.contains(t.label, ignoreCase = true)
        }
        if (!insideControl) out += t
    }
    return out
}

private fun firstLabel(o: JSONObject): String = listOf("name", "text", "desc", "more", "hint")
    .firstNotNullOfOrNull { k -> o.optString(k).replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() } }
    .orEmpty()
