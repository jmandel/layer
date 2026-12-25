package dev.mandel.layer.helm

/** One program. Only shorten the automatic screen suffix, never anything explicitly printed. */
internal class ScreenReport {
    var full = false
    private var mode = "auto"

    fun mode(name: String) {
        require(name in setOf("auto", "full", "summary")) { "Use auto, full or summary" }
        mode = name
    }

    fun receipt(said: String, before: String, now: String, still: Boolean, popped: String, failed: Boolean): String? {
        if (full || mode == "full" || before.isBlank() || failed || popped.isNotEmpty() || hasSensitiveControl(now)) return null
        val notice = when {
            still && before == now -> "Your screen reads the same as before."
            mode == "summary" && before != now -> {
                val previous = before.lines().toSet()
                val changes = now.lineSequence().filter { it.isNotBlank() && it !in previous }.take(8).joinToString("\n").take(800)
                val summary = "Screen changed. Use ui.see() for the full view.\n$changes".dropLastWhile { it.isHighSurrogate() }
                if (summary.length >= now.length) return null
                summary
            }
            else -> return null
        }
        return "$said\n\n$notice".trim()
    }

    companion object {
        private val sensitive = Regex("""(?i)\b(error|failed|confirm|confirmation|allow|deny|permission|are you sure|cancel|approve|dialog|delete|pay|purchase)\b""")

        /** Ignore long document bodies inside `holds "..."` so ordinary prose doesn't disable summary mode. */
        private fun hasSensitiveControl(now: String): Boolean = now.lineSequence().any { line ->
            val target = if (line.length > 200 && " holds \"" in line) line.substringBefore(" holds \"") else line
            sensitive.containsMatchIn(target)
        }
    }
}
