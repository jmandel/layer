package dev.mandel.layer.helm

/**
 * Finished steps next to each other, shown as one line until it's opened. [first] and [last] are places in the
 * chat's path, both of steps that show something. [key] stays the same while steps are added at the end.
 */
internal data class WorkRun(
    val first: Int, val last: Int, val key: String,
    /** What its highest-priority finished tool step was for, when that says something. */
    val title: String?,
    val headlineIcon: ToolIcon? = null,
    val tools: Int, val ms: Long,
) {
    /** The part that may be cut short, and the part that may not. */
    val label: Pair<String, String> get() {
        val time = workDuration(ms)
        return when {
            title != null && tools > 0 -> title to
                listOfNotNull((" + ${tools - 1} more").takeIf { tools > 1 }, time?.let { " · $it" }).joinToString("")
            tools > 0 -> (time?.let { "Worked for $it" } ?: "Worked") to " · ${pluralize(tools, "step")}"
            else -> (time?.let { "Thought for $it" } ?: "Thought about it") to ""
        }
    }
}

/** Null when it's too short to tell. */
internal fun workDuration(ms: Long): String? {
    val s = ms / 1000
    return when {
        s < 1 -> null
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m"
        else -> "${s / 3600}h ${s / 60 % 60}m"
    }
}

/** What draws nothing by itself, so steps on both sides of it are still next to each other. */
private val Entry.silent get() = kind == Entry.Kind.THINKING && text.isBlank() || tool?.name == Compactor.NAME

private fun Entry.finishedStep(recovered: Boolean) = when (kind) {
    Entry.Kind.THINKING -> true
    // One that was cut short, or failed with nothing to make up for it, stays where it can be seen.
    Entry.Kind.TOOL -> tool?.name != Questions.NAME &&
        (tool?.state == ToolRun.State.DONE || tool?.state == ToolRun.State.FAILED && recovered)
    else -> false
}

/**
 * For each entry of [path], whether the same turn got past it: a later tool step worked, or an answer came. In the
 * turn still going on, any later step will do, as the agent has moved on and may yet get there.
 */
private fun recoveries(path: List<Entry>, live: Boolean): BooleanArray {
    val result = BooleanArray(path.size)
    var going = live
    var recovered = false
    for (i in path.indices.reversed()) {
        val e = path[i]
        result[i] = recovered
        when (e.kind) {
            Entry.Kind.OWNER, Entry.Kind.MESSAGE -> { going = false; recovered = false }
            Entry.Kind.SAY -> if (e.text.isNotBlank()) recovered = true
            Entry.Kind.THINKING, Entry.Kind.TOOL -> if (!e.silent && (going || e.tool?.state == ToolRun.State.DONE)) recovered = true
            else -> Unit
        }
    }
    return result
}

/**
 * For each entry of [path], the run it's in, or null when it stands by itself. The list has exactly one element per
 * entry, and nothing is merged: the spine, reveal and scrolling all count on one list item per entry.
 * While the chat is [live], thinking at the very end is still going on.
 */
internal fun workRuns(path: List<Entry>, live: Boolean): List<WorkRun?> {
    val runs = arrayOfNulls<WorkRun>(path.size)
    val recovered = recoveries(path, live)
    val steps = mutableListOf<Int>()
    fun close() {
        // A single step already is one line.
        if (steps.size > 1) {
            val first = steps.first()
            val last = steps.last()
            val next = path.getOrNull(last + 1)?.takeUnless { it.kind == Entry.Kind.OWNER || it.kind == Entry.Kind.MESSAGE }
            val tools = steps.mapNotNull { path[it].tool }
            // Highest-priority finished tool step wins; within equal priority, pick the last one (the conclusion).
            val headline = tools.filter { it.state == ToolRun.State.DONE }
                .mapNotNull { t ->
                    val name = Tools.title(t).replace('\n', ' ').trim().takeUnless { it.isEmpty() || it == Tools.UNTITLED }
                        ?: return@mapNotNull null
                    val icon = ToolLogPresentation.classify(Tools.body(t), t.output, t.pictures.size)
                    Triple(icon.headlineRank, icon, name)
                }
                .fold(null as Triple<Int, ToolIcon, String>?) { best, cur ->
                    if (best == null || cur.first <= best.first) cur else best
                }
            val run = WorkRun(first, last, path[first].id,
                headline?.third,
                headline?.second,
                tools.size, ((next ?: path[last]).at - path[first].at).coerceAtLeast(0))
            for (i in first..last) runs[i] = run
        }
        steps.clear()
    }
    for ((i, e) in path.withIndex()) when {
        e.silent -> Unit
        e.finishedStep(recovered[i]) && !(live && i == path.lastIndex && e.kind == Entry.Kind.THINKING) -> steps += i
        else -> close()
    }
    close()
    return runs.asList()
}
