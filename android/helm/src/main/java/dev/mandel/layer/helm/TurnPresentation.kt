package dev.mandel.layer.helm

import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure presentation projections for folded thinking blocks, per-turn time & cost accounting,
 * and after-the-fact ledger formatting.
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
    /** Folded thinking attached to a turn's terminal entry (by terminal Entry.id), shown in the Turn Ledger. */
    val forTurnEnd: Map<String, List<AttachedThought>> = emptyMap(),
)

internal data class TurnAccounting(
    val modelMs: Long,
    val hasModel: Boolean,
    /** True when the turn produced visible reasoning text ("think"), false otherwise ("model"). */
    val hasReasoning: Boolean,
    val toolMs: Long,
    val toolCalls: Int,
    val retryMs: Long,
    val retries: Int,
    val costMicrosUsd: Long?,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cachedTokens: Long?,
    val identity: String?,
) {
    val modelLabel: String get() = if (hasReasoning) "think" else "model"
    val showWait: Boolean get() = retries > 0 && retryMs >= 1_000L
    val totalMs: Long get() = modelMs + toolMs + if (showWait) retryMs else 0L
    val categoryCount: Int get() = (if (hasModel) 1 else 0) + (if (toolCalls > 0) 1 else 0) + (if (showWait) 1 else 0)

    /** Compact integer-second time portion of the collapsed footer receipt (e.g. `14s model · 4s tools`). */
    val footerTimeLabel: String? get() {
        val parts = ArrayList<String>(2)
        if (hasModel) parts += "${formatStepDuration(modelMs)} $modelLabel"
        if (toolCalls > 0) parts += "${formatStepDuration(toolMs)} tools"
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** Formatted cost (`<1¢`, `14¢`, `$1.23`), or null when unknown/subscription. */
    val costLabel: String? get() = formatCost(costMicrosUsd)

    /** Rounded cache-hit percentage when cached tokens are present and input tokens > 0. */
    val cacheHitPercent: Int? get() {
        val inp = inputTokens ?: return null
        val cached = cachedTokens ?: return null
        if (inp <= 0L || cached <= 0L) return null
        return ((cached.toDouble() / inp.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
    }

    val hasTokens: Boolean get() = (inputTokens != null && inputTokens > 0L) || (outputTokens != null && outputTokens > 0L)
}

internal data class TurnTimings(
    /** Monotonic tool execution duration (ms) keyed by tool Entry.id from `turn_traces`. */
    val toolMsByEntryId: Map<String, Long> = emptyMap(),
    /** Summed monotonic model duration (ms) keyed by Entry.turn (successful + retry attempts). */
    val modelMsByTurnId: Map<String, Long> = emptyMap(),
    /** Raw model traces grouped by turnId for rich per-turn ledger accounting. */
    val modelTracesByTurnId: Map<String, List<TurnTrace>> = emptyMap(),
) {
    fun toolDurationMs(entryId: String): Long? = toolMsByEntryId[entryId]

    fun toolDrawerHeader(entryId: String): String? =
        toolMsByEntryId[entryId]?.let { "Ran ${formatLedgerSeconds(it)}" }

    fun turnAccounting(
        path: List<Entry>,
        ownerIndex: Int,
        endInclusive: Int,
        modelDisplayName: String = "",
        fallbackCostMicros: Long? = null,
    ): TurnAccounting? {
        if (endInclusive < 0 || endInclusive >= path.size) return null
        val from = (ownerIndex + 1).coerceAtLeast(0)
        if (from > endInclusive) return null

        val turns = LinkedHashSet<String>()
        var hasReasoning = false
        var toolTotal = 0L
        var toolCalls = 0
        for (i in from..endInclusive) {
            val e = path[i]
            if (e.turn.isNotEmpty()) turns += e.turn
            if (e.kind == Entry.Kind.THINKING && e.text.isNotBlank()) hasReasoning = true
            if (e.kind == Entry.Kind.TOOL && e.tool?.name != Compactor.NAME && e.tool?.name != Questions.NAME) {
                toolMsByEntryId[e.id]?.let {
                    toolTotal += it
                    toolCalls++
                }
            }
        }

        var modelMs = 0L
        var hasModel = false
        var retryMs = 0L
        var retries = 0
        var costSum = 0L
        var anyCost = false
        var inSum = 0L
        var outSum = 0L
        var cachedSum = 0L
        var anyIn = false
        var anyOut = false
        var anyCached = false
        var lastModelId: String? = null
        var lastProvider: String? = null

        for (t in turns) {
            val list = modelTracesByTurnId[t].orEmpty()
            for (tr in list) {
                val ms = tr.durationMs?.takeIf { it >= 0L }
                val isRetry = tr.outcome != "ok" && list.size > 1
                if (ms != null) {
                    if (isRetry) {
                        retryMs += ms
                        retries++
                    } else {
                        modelMs += ms
                        hasModel = true
                    }
                }
                tr.costMicrosUsd?.takeIf { it > 0L }?.let { costSum += it; anyCost = true }
                tr.inputTokens?.takeIf { it > 0L }?.let { inSum += it; anyIn = true }
                tr.outputTokens?.takeIf { it > 0L }?.let { outSum += it; anyOut = true }
                tr.cachedTokens?.takeIf { it > 0L }?.let { cachedSum += it; anyCached = true }
                tr.modelId?.takeIf { it.isNotBlank() }?.let { lastModelId = it }
                tr.provider?.takeIf { it.isNotBlank() }?.let { lastProvider = it }
            }
        }
        if (!hasModel && retries > 0) {
            modelMs = retryMs
            hasModel = true
            retryMs = 0L
            retries = 0
        }

        val cost = when {
            anyCost -> costSum
            fallbackCostMicros != null && fallbackCostMicros > 0L -> fallbackCostMicros
            else -> null
        }

        if (!hasModel && toolCalls == 0 && cost == null) return null

        val identity = buildIdentity(modelDisplayName, lastModelId, lastProvider)
        return TurnAccounting(
            modelMs = modelMs,
            hasModel = hasModel,
            hasReasoning = hasReasoning,
            toolMs = toolTotal,
            toolCalls = toolCalls,
            retryMs = retryMs,
            retries = retries,
            costMicrosUsd = cost,
            inputTokens = if (anyIn) inSum else null,
            outputTokens = if (anyOut) outSum else null,
            cachedTokens = if (anyCached) cachedSum else null,
            identity = identity,
        )
    }

    companion object {
        val EMPTY = TurnTimings()

        fun from(traces: List<TurnTrace>): TurnTimings {
            if (traces.isEmpty()) return EMPTY
            val tools = HashMap<String, Long>()
            val models = HashMap<String, Long>()
            val byTurn = HashMap<String, MutableList<TurnTrace>>()
            for (tr in traces) {
                val ms = tr.durationMs?.takeIf { it >= 0L }
                when (tr.kind) {
                    "tool" -> if (ms != null && tr.entryId.isNotEmpty()) tools[tr.entryId] = ms
                    "model" -> if (tr.turnId.isNotEmpty()) {
                        byTurn.getOrPut(tr.turnId) { ArrayList(1) }.add(tr)
                        if (ms != null) models[tr.turnId] = (models[tr.turnId] ?: 0L) + ms
                    }
                }
            }
            return TurnTimings(tools, models, byTurn)
        }
    }
}

private fun buildIdentity(displayName: String, modelId: String?, provider: String?): String? {
    val modelPart = displayName.ifBlank { modelId?.substringAfterLast('/') ?: "" }.trim()
    val providerPart = when (provider?.lowercase()) {
        null, "" -> ""
        "openrouter" -> "OpenRouter"
        "openai", "chatgpt", "codex" -> "ChatGPT"
        "anthropic" -> "Anthropic"
        "google", "gemini" -> "Google"
        "local", "on-device", "litert", "llamacpp" -> "on-device"
        else -> provider
    }
    return listOf(modelPart, providerPart).filter { it.isNotEmpty() }.distinct().joinToString(" · ").takeIf { it.isNotEmpty() }
}

/** Compact integer-second duration for the collapsed footer receipt (`<1s`, `4s`, `1m 04s`). */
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

/** Instrument-honest one-decimal seconds for the expanded Turn Ledger and ToolRow drawer (`0.4s`, `14.2s`, `134.2s`). */
internal fun formatLedgerSeconds(ms: Long): String =
    String.format(Locale.US, "%.1fs", ms.coerceAtLeast(0L) / 1000.0)

/** Compact cost formatting from micro-USD (`null`/`0` omitted, `<1¢`, `14¢`, `$1.23`). */
internal fun formatCost(micros: Long?): String? {
    if (micros == null || micros <= 0L) return null
    if (micros < 5_000L) return "<1¢"
    if (micros < 995_000L) return "${(micros + 5_000L) / 10_000L}¢"
    return String.format(Locale.US, "$%.2f", micros / 1_000_000.0)
}

internal fun formatTokenCount(count: Long): String =
    NumberFormat.getIntegerInstance(Locale.US).format(count)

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
        if (live && i == path.lastIndex) continue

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
                hidden += e.id
                forTurnEnd.getOrPut(endEntry.id) { ArrayList(1) }.add(attached)
            }
        }
    }

    return ThinkingFold(hidden, forTool, forTurnEnd)
}
