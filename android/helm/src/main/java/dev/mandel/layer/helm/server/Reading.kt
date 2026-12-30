package dev.mandel.layer.helm.server

import org.json.JSONObject

/**
 * What a screen's elements say. Every control and list gets a line of its own.
 * Text inside a control goes on the control's line, and all other text on
 * lines between, so each piece is there once and none is lost.
 */
class Reading(elements: List<El>) {
    private val tops = elements.map { it.redacted(json = false) }
    private class Page(val max: Int) {
        val out = StringBuilder()
        val passive = ArrayList<String>()
        fun flush() {
            if (passive.isEmpty()) return
            compact(passive).forEach { out.append(line(it)).append('\n') }
            passive.clear()
        }

        /** Each control's number, and where its line starts. */
        val starts = ArrayList<Pair<Int, Int>>()

        /** What fits, and what doesn't in so many words. */
        fun cut(): String {
            if (out.length <= max) return out.toString()
            val at = out.lastIndexOf("\n", max).let { if (it <= 0) max else it }
            val lost = starts.filter { it.second >= at }.map { it.first }
            val controls = if (lost.isEmpty()) "" else if (lost.size == 1) ", with [${lost[0]}]" else ", with ${lost.size} of the controls from [${lost.first()}] to [${lost.last()}]"
            return out.substring(0, at) + "\n(Cut here: ${out.length - at} more characters$controls. ui.all() has everything.)\n"
        }
    }

    private val on = Page(14_000)
    private val below = Page(4_000)
    private val found = ArrayList<El>()
    private var unnamed = 0

    init {
        for (e in tops) walk(e)
        on.flush()
        below.flush()
    }

    /** The controls and lists by their numbers in [text], from 1. */
    val items: List<El> get() = found

    val empty: Boolean get() = on.out.isEmpty() && below.out.isEmpty()

    /** Whether nothing here is in words. */
    val wordless: Boolean = tops.none(::worded)

    val text: String
        get() = on.cut() + if (below.out.isEmpty()) "" else "\nFurther down the page, not on your screen yet (tapping one scrolls to it):\n" + below.cut()

    /** What to do about what isn't in words, if anything isn't. */
    val note: String
        get() = when {
            wordless -> "(Nothing on this screen is in words. ui.ocr() reads what's drawn.)"
            unnamed > 0 -> "($unnamed ${if (unnamed == 1) "control has" else "controls have"} no words. ui.ocr() reads what's drawn.)"
            else -> ""
        }

    private fun worded(e: El): Boolean = e.label != null || !blank(e.hint) || e.kids.any(::worded)

    private fun walk(e: El) {
        if (e.place < 0 && e.kids.isEmpty()) return
        val page = if (e.place == 0) on else below
        val out = page.out
        val own = e.label
        if (e.place < 0 || !(e.control || e.scrolls)) {
            if (own != null && e.place >= 0) page.passive += own
            e.kids.forEach(::walk)
            return
        }
        page.flush()
        found += e
        page.starts += found.size to out.length
        out.append("[${found.size}] ").append(if (e.edit) "field" else if (e.checkable) (if (e.checked) "on" else "off") else if (e.control) "button" else "list")
        val value = if (e.edit && !e.hinting) e.text.orEmpty() else ""
        val name = if (e.edit) folded(e, listOf(e.more, e.desc, e.hint).firstOrNull { !blank(it) }.orEmpty(), value) else if (e.control) folded(e, own.orEmpty()) else own.orEmpty()
        if (name.isNotBlank()) out.append(if (e.edit) " \"${line(name)}\"" else " " + line(name))
        else if (e.control && value.isBlank()) {
            out.append(" (no words)")
            if (e.place == 0) unnamed++
        }
        if (name.isBlank() && e.id != null) out.append(" id:").append(e.id)
        if (e.edit) out.append(if (e.password) " (password)" else if (e.sensitive) " (private)" else if (value.isEmpty()) " (empty)" else " holds \"${line(value)}\"")
        if (!e.control && e.sideways) out.append(" (sideways)")
        e.displayState?.let { state ->
            val redundant = when (state.trim().lowercase()) {
                "on", "checked" -> e.checkable && e.checked
                "off", "unchecked", "not checked" -> e.checkable && !e.checked
                "selected" -> e.selected
                "focused" -> e.focused
                "disabled" -> !e.enabled
                else -> false
            }
            if (!redundant && !says(name, state) && !says(value, state)) out.append(" (${line(state)})")
        }
        if (e.selected) out.append(" (selected)")
        if (e.focused) out.append(" (focused)")
        if (!e.enabled) out.append(" (disabled)")
        out.append('\n')
        (if (e.control) listed(e) else e.kids).forEach(::walk)
    }

    /** The nearest elements inside that get lines of their own. */
    private fun listed(e: El): List<El> = e.kids.flatMap { if (it.control || it.scrolls) listOf(it) else listed(it) }

    /** A control's own words, then the text in it that they leave out. */
    private fun folded(e: El, own: String, value: String = "", condense: Boolean = true): String {
        val passive = ArrayList<String>()
        val parts = ArrayList<String>()
        if (own.isNotBlank()) parts += own
        fun flush() {
            if (passive.isEmpty()) return
            parts.addAll(if (condense) compactLongDuplicates(compact(passive)) else passive)
            passive.clear()
        }
        fun add(x: El, said: List<String>) {
            for (k in x.kids) {
                if (k.control || k.scrolls) {
                    flush()
                    continue
                }
                val l = k.label
                if (l != null && said.none { says(it, l) }) passive += l
                add(k, if (l == null) said else said + l)
            }
        }
        add(e, listOf(own, value))
        flush()
        return parts.joinToString(" · ")
    }

    /** Every element, as JSON with only what isn't usual. [keep] gives each its ref. */
    fun json(keep: (El) -> Int): String {
        val out = ArrayList<String>()
        fun add(e: El, parent: Int) {
            val ref = keep(e)
            out += encode(e, ref, parent)
            for (k in e.kids) add(k, ref)
        }
        for (e in tops) add(e.redacted(json = true), 0)
        return out.joinToString(",\n", "[", "]")
    }

    fun describe(e: El, ref: Int, parent: Int): String = encode(e.redacted(json = true), ref, parent)

    private fun encode(e: El, ref: Int, parent: Int): String = buildString {
        fun put(name: String, v: String?) { if (!v.isNullOrEmpty()) append(",\"$name\":").append(JSONObject.quote(v)) }
        fun flag(name: String, on: Boolean) { if (on) append(",\"$name\":true") }
        append("{\"ref\":$ref,\"in\":$parent,\"at\":[${e.at.left},${e.at.top},${e.at.right},${e.at.bottom}]")
        put("class", e.type)
        put("text", e.text)
        put("desc", e.desc)
        put("hint", e.hint)
        put("state", e.displayState)
        put("more", e.more)
        put("role", e.role)
        put("id", e.id)
        if (parent == 0) put("app", e.app)
        // Not what's in a list: looking for a row's words would find the list first.
        if (e.control || e.scrolls) put("name", if (!e.control || e.edit && e.label != null) e.label else folded(e, e.label.orEmpty(), condense = false))
        flag("password", e.password)
        flag("can", e.can)
        flag("holds", e.holds)
        flag("edit", e.edit)
        flag("scrolls", e.scrolls)
        flag("sideways", e.sideways)
        if (e.checkable) append(",\"checked\":${e.checked}")
        flag("selected", e.selected)
        flag("focused", e.focused)
        flag("off", !e.enabled)
        if (e.place != 0) append(",\"place\":${e.place}")
        append('}')
    }

    private companion object {
        val SPACES = Regex("[\\s\\u00a0\\u202f]+")
        fun line(s: String) = s.replace('\n', ' ').trim()

        /** Only adjacent repetitions count. Keep the spelling of the first occurrence. */
        fun compact(parts: List<String>): List<String> {
            if (parts.size < 3) return parts
            val keys = parts.map { it.replace(SPACES, " ").trim().lowercase() }
            fun count(start: Int, width: Int): Int {
                var end = start + width
                while (end + width <= keys.size && keys[end] == keys[start] &&
                    (width == 1 || keys[end + 1] == keys[start + 1])) end += width
                return (end - start) / width
            }
            return buildList {
                var i = 0
                nextPart@ while (i < parts.size) {
                    for (width in 1..2) {
                        if (i + 3 * width > parts.size) break
                        val repeats = count(i, width)
                        if (repeats < 3) continue
                        val pattern = parts.subList(i, i + width).joinToString(" · ") { it.trim() }
                        add("$pattern ×$repeats")
                        i += width * repeats
                        continue@nextPart
                    }
                    add(parts[i++])
                }
            }
        }

        /** Collapse exact adjacent duplicates of long phrases (>= 24 chars) inside a control segment. */
        fun compactLongDuplicates(parts: List<String>): List<String> {
            if (parts.size < 2) return parts
            val out = ArrayList<String>(parts.size)
            var prevKey: String? = null
            for (part in parts) {
                val key = part.replace(SPACES, " ").trim().lowercase()
                if (key.length >= 24 && key == prevKey) continue
                out += part
                prevKey = key
            }
            return out
        }

        /** Whether [part] is in [whole] as words of its own: "5" isn't in "15 left". */
        fun says(whole: String, part: String): Boolean {
            val w = whole.replace(SPACES, " ")
            val p = part.replace(SPACES, " ").trim()
            var i = w.indexOf(p, ignoreCase = true)
            while (i >= 0) {
                val end = i + p.length
                if ((i == 0 || !w[i - 1].isLetterOrDigit() || !p.first().isLetterOrDigit()) && (end == w.length || !w[end].isLetterOrDigit() || !p.last().isLetterOrDigit())) return true
                i = w.indexOf(p, i + 1, ignoreCase = true)
            }
            return false
        }
    }
}
