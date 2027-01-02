package dev.mandel.layer.helm

/**
 * Pure presentation projections for folded thinking blocks and after-the-fact turn/step timings.
 *
 * Keeps `LazyColumn` at one item per [Entry] while folding intermediate [Entry.Kind.THINKING]
 * rows into the [Entry.Kind.TOOL] or turn-terminal entry they belong to — eliminating repeated
 * "Thought about it" rows without losing inspectability.
 */
internal data class AttachedThought(
    val text: String,
    val durationMs: Long? = null,
)

internal data class ThinkingFold(
    /** THINKING entry IDs folded into a sibling TOOL or turn footer (render `Unit` inline). */
    val hiddenThinkingIds: Set<String> = emptySet(),
    /** Folded thinking attached to a TOOL entry (by tool Entry.id), shown inside its expanded drawer. */
    val forTool: Map<String, List<AttachedThought>> = emptyMap(),
    /** Folded thinking attached to a turn's terminal entry (by terminal Entry.id), shown from AnswerActions. */
    val forTurnEnd: Map<String, List<AttachedThought>> = emptyMap(),
)

internal data class TurnTimingSummary(
    val thinkMs: Long,
    val toolMs: Long,
    val hasThink: Boolean,
    val hasTools: Boolean,
) {
    /** Compact muted timing summary placed beside a finished turn (e.g. `16s think · 2s tools`). */
    val label: String? get() {
        val parts = ArrayList<String>(2)
        if (hasThink) parts += "${formatStepDuration(thinkMs)} think"
        if (hasTools) parts += "${formatStepDuration(toolMs)} tools"
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}

internal data class TurnTimings(
    /** Monotonic tool execution duration (ms) keyed by tool Entry.id from `turn_traces`. */
    val toolMsByEntryId: Map<String, Long> = emptyMap(),
    /** Summed monotonic model turn duration (ms) keyed by Entry.turn from `turn_traces`. */
    val modelMsByTurnId: Map<String, Long> = emptyMap(),
) {
    fun toolLabel(entryId: String): String? = toolMsByEntryId[entryId]?.let(::formatStepDuration)

    fun turnSummary(path: List<Entry>, ownerIndex: Int, endInclusive: Int): TurnTimingSummary? {
        if (endInclusive < 0 || endInclusive >= path.size) return null
        val from = (ownerIndex + 1).coerceAtLeast(0)
        if (from > endInclusive) return null
        val turns = LinkedHashSet<String>()
        var toolTotal = 0L
        var anyTool = false
        for (i in from..endInclusive) {
            val e = path[i]
            if (e.turn.isNotEmpty()) turns += e.turn
            if (e.kind == Entry.Kind.TOOL && e.tool?.name != Compactor.NAME && e.tool?.name != Questions.NAME) {
                toolMsByEntryId[e.id]?.let {
                    toolTotal += it
                    anyTool = true
                }
            }
        }
        var modelTotal = 0L
        var anyModel = false
        for (t in turns) {
            modelMsByTurnId[t]?.let {
                modelTotal += it
                anyModel = true
            }
        }
        if (!anyModel && !anyTool) return null
        return TurnTimingSummary(modelTotal, toolTotal, hasThink = anyModel, hasTools = anyTool)
    }

    companion object {
        val EMPTY = TurnTimings()

        fun from(traces: List<TurnTrace>): TurnTimings {
            if (traces.isEmpty()) return EMPTY
            val tools = HashMap<String, Long>()
            val models = HashMap<String, Long>()
            for (tr in traces) {
                val ms = tr.durationMs?.takeIf { it >= 0L } ?: continue
                when (tr.kind) {
                    "tool" -> if (tr.entryId.isNotEmpty()) tools[tr.entryId] = ms
                    "model" -> if (tr.turnId.isNotEmpty()) models[tr.turnId] = (models[tr.turnId] ?: 0L) + ms
                }
            }
            return TurnTimings(tools, models)
        }
    }
}

/** Compact tabular duration for individual steps and turn footers (`<1s`, `2s`, `1m 04s`). */
internal fun formatStepDuration(ms: Long): String {
    val safe = ms.coerceAtLeast(0L)
    if (safe < 1_000L) return "<1s"
    val totalSec = (safe + 500L) / 1_000L
    if (totalSec < 60L) return "${totalSec}s"
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    if (mins < 60L) return "${mins}m ${secs.toString().padStart(2, '0')}s"
    val hours = mins / 60L
    return "${hours}h ${mins % 60L}m"
}

/**
 * Folds finished [Entry.Kind.THINKING] entries into their following [Entry.Kind.TOOL] (same turn)
 * or into the turn's terminal entry when followed by [Entry.Kind.SAY].
 *
 * Keeps live streaming thinking and standalone/interrupted thinking visible inline.
 */
internal fun foldThinking(
    path: List<Entry>,
    live: Boolean,
    timings: TurnTimings = TurnTimings.EMPTY,
): ThinkingFold {
    if (path.isEmpty()) return ThinkingFold()
    val hidden = HashSet<String>()
    val forTool = HashMap<String, MutableList<AttachedThought>>()
    val forTurnEnd = HashMap<String, MutableList<AttachedThought>>()

    fun turnEndIndex(from: Int): Int {
        var idx = from
        while (idx + 1 < path.size && path[idx + 1].kind != Entry.Kind.OWNER) idx++
        return idx
    }

    for (i in path.indices) {
        val e = path[i]
        if (e.kind != Entry.Kind.THINKING || e.text.isBlank()) continue
        // Live thinking at the tail stays visible so the user sees the streaming 2-line preview.
        if (live && i == path.lastIndex) continue

        // Find the first non-silent destination entry within this owner-turn.
        var j = i + 1
        var targetTool: Entry? = null
        var sawSay = false
        while (j < path.size) {
            val next = path[j]
            if (next.kind == Entry.Kind.OWNER || next.kind == Entry.Kind.MESSAGE) break
            if (next.kind == Entry.Kind.THINKING && next.text.isBlank()) { j++; continue }
            if (next.kind == Entry.Kind.TOOL && next.tool?.name == Compactor.NAME) { j++; continue }

            val sameTurn = e.turn.isNotEmpty() && next.turn == e.turn
            when (next.kind) {
                Entry.Kind.TOOL -> {
                    if (next.tool?.name != Questions.NAME && sameTurn) {
                        targetTool = next
                    }
                    break
                }
                Entry.Kind.SAY -> {
                    if (next.text.isNotBlank()) sawSay = true
                    break
                }
                Entry.Kind.THINKING -> {
                    // Another thinking block follows; keep scanning within the same owner-turn.
                    j++
                    continue
                }
                else -> break
            }
        }

        val attached = AttachedThought(
            text = e.text,
            durationMs = e.turn.takeIf { it.isNotEmpty() }?.let { timings.modelMsByTurnId[it] },
        )
        when {
            targetTool != null -> {
                hidden += e.id
                forTool.getOrPut(targetTool.id) { ArrayList(1) }.add(attached)
            }
            sawSay -> {
                val endEntry = path[turnEndIndex(i)]
                // If the turn is still live and not finished with a visible AnswerActions footer, keep visible until SAY arrives.
                hidden += e.id
                forTurnEnd.getOrPut(endEntry.id) { ArrayList(1) }.add(attached)
            }
        }
    }

    return ThinkingFold(hidden, forTool, forTurnEnd)
}
