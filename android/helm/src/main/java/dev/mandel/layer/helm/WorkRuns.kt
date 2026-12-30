package dev.mandel.layer.helm

/**
 * Finished steps next to each other, shown as one line until it's opened. [first] and [last] are places in the
 * chat's path, both of steps that show something. [key] stays the same while steps are added at the end.
 */
internal data class WorkRun(
    val first: Int, val last: Int, val key: String,
    /** What its last tool step was for, when that says something. */
    val title: String?,
    val tools: Int, val ms: Long,
) {
    /** The part that may be cut short, and the part that may not. */
    val label: Pair<String, String> get() {
        val time = workDuration(ms)
        return when {
            title != null && tools <= 3 -> title to
                listOfNotNull((" + ${tools - 1} more").takeIf { tools > 1 }, time?.let { " · $it" }).joinToString("")
            tools > 0 -> (time?.let { "Worked for $it" } ?: "Worked") to " · ${pluralize(tools, "tool")}"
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

private val Entry.finishedStep get() = when (kind) {
    Entry.Kind.THINKING -> true
    // One that failed or was cut short stays where it can be seen.
    Entry.Kind.TOOL -> tool?.state == ToolRun.State.DONE && tool.name != Questions.NAME
    else -> false
}

/**
 * For each entry of [path], the run it's in, or null when it stands by itself. The list has exactly one element per
 * entry, and nothing is merged: the spine, reveal and scrolling all count on one list item per entry.
 * While the chat is [live], thinking at the very end is still going on.
 */
internal fun workRuns(path: List<Entry>, live: Boolean): List<WorkRun?> {
    val runs = arrayOfNulls<WorkRun>(path.size)
    val steps = mutableListOf<Int>()
    fun close() {
        // A single step already is one line.
        if (steps.size > 1) {
            val first = steps.first()
            val last = steps.last()
            val next = path.getOrNull(last + 1)?.takeUnless { it.kind == Entry.Kind.OWNER || it.kind == Entry.Kind.MESSAGE }
            val tools = steps.mapNotNull { path[it].tool }
            val run = WorkRun(first, last, path[first].id,
                tools.lastOrNull()?.let(Tools::title)?.replace('\n', ' ')?.trim()?.takeUnless { it.isEmpty() || it == Tools.UNTITLED },
                tools.size, ((next ?: path[last]).at - path[first].at).coerceAtLeast(0))
            for (i in first..last) runs[i] = run
        }
        steps.clear()
    }
    for ((i, e) in path.withIndex()) when {
        e.silent -> Unit
        e.finishedStep && !(live && i == path.lastIndex && e.kind == Entry.Kind.THINKING) -> steps += i
        else -> close()
    }
    close()
    return runs.asList()
}
