package dev.mandel.layer.helm

/** What a model is told of a program with no output. It says nothing to the owner, so it is never shown. */
internal const val PRINTED_NOTHING = "(It printed nothing.)"

/** One program. Only shorten the automatic screen suffix, never anything explicitly printed. */
internal class ScreenReport {
    var full = false
    private var navigated = false
    private var mode = "auto"
    private var scrollEnd: String? = null

    fun mode(name: String) {
        require(name in setOf("auto", "full", "summary", "none")) { "Use auto, full, summary or none" }
        mode = name
    }

    fun action(what: String, key: String, action: String) {
        if (what == "open" || what == "back" || what == "key" && key in setOf("back", "enter") ||
            what == "act" && action == "enter") {
            navigated = true
            scrollEnd = null
        }
    }

    /** Records whether the latest scroll hit the end of its container, independent of ticking clocks or counters. */
    fun scrolled(direction: String, result: String) {
        scrollEnd = if (result == "end") direction else null
    }

    fun scrollStatus(): String = scrollEnd?.let { "Scroll $it reached the end. Nothing moved." }.orEmpty()

    private fun prefix(said: String, popped: String): String = buildString {
        if (said.isNotEmpty()) append(said)
        val scrollNote = scrollStatus()
        if (scrollNote.isNotEmpty()) {
            if (isNotEmpty()) append("\n")
            append(scrollNote)
        }
        if (popped.isNotEmpty()) append(popped)
    }

    fun output(said: String, before: String, now: String, still: Boolean, popped: String): String {
        val heading = when {
            still -> "Your screen reads the same as before:"
            before == now -> "The words are the same as before, but the picture changed."
            else -> "Your screen now:"
        }
        return "${prefix(said, popped)}\n\n$heading\n$now".trim()
    }

    /** Null means use the stored output unchanged. */
    fun receipt(said: String, before: String, now: String, still: Boolean, popped: String, failed: Boolean): String? {
        val required = full || failed || popped.isNotEmpty() || hasSensitiveControl(now)
        val lead = prefix(said, popped)
        if (!required && mode != "full" && !(mode == "auto" && navigated)) {
            if (mode == "none") return lead.ifEmpty { PRINTED_NOTHING }
            if (before.isNotBlank() && still && before == now) return "$lead\n\nYour screen reads the same as before.".trim()
            if (mode == "summary" && before != now) {
                val previous = before.lines().toSet()
                val changes = now.lineSequence().filter { it.isNotBlank() && it !in previous }
                    .take(8).joinToString("\n", transform = ::clipField)
                val heading = if (before.isBlank()) "Screen summary" else "Screen changed"
                val summary = "$heading. Use ui.see() for the full view.\n$changes".take(800).dropLastWhile { it.isHighSurrogate() }
                if (summary.length < now.length) return "$lead\n\n$summary".trim()
            }
        }
        if (HOLDS !in now) return null
        val clipped = now.lineSequence().joinToString("\n", transform = ::clipField)
        return if (clipped == now) null else output(said, before, clipped, still, popped)
    }

    companion object {
        private const val HOLDS = " holds \""
        private val sentenceBreak = Regex("""[.!?]\s+\w""")
        private val field = Regex("""^\s*\[\d+] """)
        private val control = Regex("""^\[\d+] (button|on|off) """)
        private val sensitive = Regex("""(?i)\b(error|failed|confirm|confirmation|allow|deny|permission|are you sure|cancel|approve|delete|pay|purchase|place order)\b""")
        private val prompt = Regex("""(?i)^(?:(?:alert|dialog)[: ]+)?(?:are you sure|confirm(?:ation)?|allow|permission|approve|delete|pay|purchase(?=\?|$| confirmation)|do you want to|would you like to|(?:.+ )?wants to access)\b""")

        private fun hasSensitiveControl(now: String) = now.lineSequence().any {
            val label = it.substringBefore(HOLDS).trim()
            label.length <= 160 && !label.endsWith(" (disabled)") && !sentenceBreak.containsMatchIn(label) && when {
                control.containsMatchIn(label) -> sensitive.containsMatchIn(label)
                else -> prompt.containsMatchIn(label)
            }
        }

        // Reading leaves embedded quotes unescaped and appends focus/selection after the closing quote.
        private fun clipField(line: String): String {
            if (line.length <= 300 || !field.containsMatchIn(line)) return line
            val marker = line.indexOf(HOLDS)
            if (marker < 0) return line
            val start = marker + HOLDS.length
            val end = line.lastIndexOf('"').takeIf { it >= start } ?: line.length
            if (end - start <= 300) return line
            val prefix = line.take(start + 200).dropLastWhile { it.isHighSurrogate() }
            return "$prefix… (" + (end - start) + " chars; use ui.see() to read full)" + line.substring(end)
        }
    }
}
