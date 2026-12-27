package dev.mandel.layer.helm

/** Independently selectable parts of one conversation turn for copying or text sub-selection. */
internal enum class TurnPart(val label: String) {
    PROMPT("Prompt"),
    THINKING("Thinking"),
    STEPS("Steps"),
    ANSWER("Answer"),
}

/** Pure extracted sections of a turn (from an owner prompt through the end of Helm's reply). */
internal data class TurnSlice(
    val prompt: String = "",
    val thinking: String = "",
    val steps: String = "",
    val answer: String = "",
) {
    val available: List<TurnPart> = buildList {
        if (prompt.isNotBlank()) add(TurnPart.PROMPT)
        if (thinking.isNotBlank()) add(TurnPart.THINKING)
        if (steps.isNotBlank()) add(TurnPart.STEPS)
        if (answer.isNotBlank()) add(TurnPart.ANSWER)
    }

    val isEmpty: Boolean get() = available.isEmpty()

    /** Default selection for the sub-selection sheet: the answer if present, otherwise everything available. */
    fun defaultSelection(): Set<TurnPart> =
        if (answer.isNotBlank()) setOf(TurnPart.ANSWER) else available.toSet()

    fun wholeTurn(): String = format(available.toSet())

    fun format(selected: Set<TurnPart>): String {
        val active = available.filter { it in selected }
        if (active.isEmpty()) return ""
        if (active.size == 1) return textFor(active.single())
        return active.joinToString("\n\n") { part ->
            val heading = when (part) {
                TurnPart.PROMPT -> "**You**"
                TurnPart.THINKING -> "**Thinking**"
                TurnPart.STEPS -> "**Steps**"
                TurnPart.ANSWER -> "**Assistant**"
            }
            "$heading\n${textFor(part)}"
        }
    }

    private fun textFor(part: TurnPart): String = when (part) {
        TurnPart.PROMPT -> prompt
        TurnPart.THINKING -> thinking
        TurnPart.STEPS -> steps
        TurnPart.ANSWER -> answer
    }

    companion object {
        fun singlePrompt(text: String): TurnSlice = TurnSlice(prompt = text.trim())

        fun from(path: List<Entry>, questionIndex: Int, endIndex: Int): TurnSlice {
            val prompt = path.getOrNull(questionIndex)
                ?.takeIf { it.kind == Entry.Kind.OWNER }
                ?.text?.trim().orEmpty()
            val start = (if (questionIndex >= 0) questionIndex + 1 else 0).coerceAtMost(path.size)
            val end = (endIndex + 1).coerceIn(start, path.size)
            val response = path.subList(start, end)

            val thinking = response
                .filter { it.kind == Entry.Kind.THINKING && it.text.isNotBlank() }
                .joinToString("\n\n") { it.text.trim() }

            val steps = response.mapNotNull { e ->
                if (e.kind != Entry.Kind.TOOL) return@mapNotNull null
                val t = e.tool ?: return@mapNotNull null
                if (t.name == Compactor.NAME || t.name == Questions.NAME) return@mapNotNull null
                formatToolStep(t)
            }.joinToString("\n\n")

            val answer = response.mapNotNull { e ->
                when (e.kind) {
                    Entry.Kind.SAY -> e.text.trim().takeIf { it.isNotEmpty() }
                    Entry.Kind.TOOL -> e.tool?.questions?.fallback?.trim()?.takeIf { it.isNotEmpty() }
                    Entry.Kind.PROBLEM -> e.text.trim().takeIf { it.isNotEmpty() && it != Agent.STOPPED }
                    else -> null
                }
            }.joinToString("\n\n")

            return TurnSlice(prompt = prompt, thinking = thinking, steps = steps, answer = answer)
        }

        private fun formatToolStep(t: ToolRun): String = buildString {
            append("### ").append(Tools.title(t))
            val body = Tools.body(t).trim()
            if (body.isNotEmpty()) {
                append("\n```js\n").append(body).append("\n```")
            }
            val out = t.output.trim()
            if (out.isNotEmpty()) {
                append("\nOutput:\n").append(out)
            }
        }
    }
}

internal fun chatTranscript(path: List<Entry>, answersOnly: Boolean = false): String {
    val parts = mutableListOf<String>()
    var prompt = -1
    fun appendTurn(end: Int) {
        val turn = TurnSlice.from(path, prompt, end)
        val text = if (answersOnly) turn.answer else turn.wholeTurn()
        if (text.isNotBlank()) parts += text
    }
    for ((index, entry) in path.withIndex()) {
        if (entry.kind == Entry.Kind.OWNER || entry.kind == Entry.Kind.MESSAGE) {
            appendTurn(index - 1)
            if (!answersOnly && entry.kind == Entry.Kind.MESSAGE) parts += "@${entry.sender}: ${entry.text}"
            prompt = index
        }
    }
    appendTurn(path.lastIndex)
    return parts.joinToString("\n\n")
}
