package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.ToolUse
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Target sink for [ModelTurn.run]. Production [Worker] streams into [Store];
 * [TrialSession] accumulates into a private in-memory [Chat] without persistence.
 */
internal interface TurnSink {
    fun currentChat(): Chat?
    fun addEntry(entry: Entry)
    fun updateEntry(entryId: String, transform: (Entry) -> Entry)
    fun updateTool(entryId: String, transform: (ToolRun) -> ToolRun)
    fun rollbackTurn(turnId: String, beforeLeaf: String?)
    fun recordUsage(costMicrosUsd: Long, inputTokens: Long, outputTokens: Long)
    fun phase(status: String, at: Long, attempt: Int)
    suspend fun awaitReady()
    fun recordTrace(
        attempt: Int,
        startedAt: Long,
        durationMs: Long,
        outcome: String,
        provider: String?,
        modelId: String?,
        finishReason: String?,
        usage: Usage?,
        offerId: String? = null,
        upstream: String? = null,
        servedTier: String? = null,
    )
    fun commitTurn(turnId: String, carry: String?): List<Entry>
}

/** A new outage gets its own connection window. Reconnecting never restarts the retry clock. */
internal class RetryWindow(private val offlineLimitMs: Long, private val failingLimitMs: Long) {
    private var firstFailure: Long? = null
    private var offlineSince: Long? = null

    fun connected() {
        offlineSince = null
    }

    fun remaining(at: Long, offline: Boolean, budget: ProgramBudget?): Long {
        val elapsed = at - (firstFailure ?: at.also { firstFailure = it })
        val window = if (offline) {
            val since = offlineSince ?: at.also { offlineSince = it }
            minOf(offlineLimitMs - (at - since), offlineLimitMs + failingLimitMs - elapsed)
        } else {
            connected()
            failingLimitMs - elapsed
        }
        return minOf(window, budget?.let { it.left() - 5_000L } ?: Long.MAX_VALUE).coerceAtLeast(0)
    }
}

internal data class ModelTurnResult(
    val calls: List<Entry>,
    val usage: Usage?,
    val modelName: String,
)

/**
 * Shared model-turn collection, streaming assembly, completion validation, and transient-error retry loop
 * used identically by production [Worker.answer] and [TrialSession].
 */
internal object ModelTurn {
    private val callWake = Regex("""^Call \S+ (remote|ask_helm)\b""")

    private fun Chat.canFinishSilently(): Boolean {
        val lastSay = path.indexOfLast { it.kind == Entry.Kind.SAY }
        val lastTool = path.indexOfLast { it.kind == Entry.Kind.TOOL }
        var found = false
        for (i in path.indices.reversed()) {
            if (i <= lastSay && found) break
            val prompt = path[i]
            if (prompt.kind != Entry.Kind.OWNER && prompt.kind != Entry.Kind.MESSAGE) continue
            if (prompt.kind != Entry.Kind.MESSAGE || prompt.channel != "call") return false
            val wake = callWake.find(prompt.text) ?: return false
            if (wake.groupValues[1] == "ask_helm" && lastTool <= i) return false
            // With no new prompts after SAY, only the most recent prompt applies.
            if (i < lastSay) return true
            found = true
        }
        return found
    }

    suspend fun run(
        turnId: String,
        chosen: ModelChoice,
        sink: TurnSink,
        clock: () -> Long,
        online: () -> Boolean,
        ask: () -> Flow<InferenceEvent>,
        offlineLimitMs: Long,
        failingLimitMs: Long,
        allowRetry: Boolean = true,
        disposition: Disposition? = null,
    ): ModelTurnResult {
        if (disposition == null) return collectTurn(turnId, chosen, sink, clock, online, ask,
            offlineLimitMs, failingLimitMs, allowRetry, false)

        val before = sink.currentChat() ?: throw CancellationException("deleted")
        val remaining = currentCoroutineContext()[ProgramBudget]?.left() ?: 31_000L
        val result = try {
            withTimeoutOrNull(minOf(30_000L, remaining - 500L)) {
                collectTurn(turnId, chosen, sink, clock, online, ask, offlineLimitMs, failingLimitMs, false, true)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        if (result != null) return result
        currentCoroutineContext().ensureActive()
        sink.rollbackTurn(turnId, before.leaf)
        sink.addEntry(Entry(parent = before.leaf, kind = Entry.Kind.SAY, text = disposition.fallback(),
            turn = turnId, model = chosen.label))
        return ModelTurnResult(sink.commitTurn(turnId, null), null, chosen.label)
    }

    private suspend fun collectTurn(
        turnId: String, chosen: ModelChoice, sink: TurnSink, clock: () -> Long,
        online: () -> Boolean, ask: () -> Flow<InferenceEvent>, offlineLimitMs: Long,
        failingLimitMs: Long, allowRetry: Boolean, textOnly: Boolean,
    ): ModelTurnResult {
        var tries = 0
        var attempt = 0
        val started = clock()
        val retries = RetryWindow(offlineLimitMs, failingLimitMs)
        var provider = "the model"
        val budget = currentCoroutineContext()[ProgramBudget]
        fun phase(text: String) = sink.phase(text, clock(), attempt)
        while (true) {
            attempt++
            val before = sink.currentChat() ?: throw CancellationException("deleted")
            val open = LinkedHashMap<String, String>() // call id -> entry id
            val finalized = HashSet<String>()
            var talking: String? = null
            var talkingAs: Entry.Kind? = null
            var carry: String? = null
            var name = chosen.label
            var routeProvider: String? = null
            var routeModelId: String? = chosen.modelId
            val routeOfferId: String? = chosen.modelId
            var routeUpstream: String? = null
            var routeServedTier: String? = null
            var failure: InferenceEvent.Failed? = null
            var completed: InferenceEvent.Completed? = null
            var remoteCancelled = false
            val attemptWallStart = System.currentTimeMillis()
            val attemptMonoStart = clock()
            var recordedTrace = false

            fun recordModelTrace(outcome: String) {
                if (recordedTrace) return
                recordedTrace = true
                val usage = completed?.usage ?: failure?.usage
                val recordedOfferId = routeOfferId?.takeIf {
                    it.isNotBlank() && (it != routeModelId || it.startsWith("preset:"))
                }
                sink.recordTrace(
                    attempt = attempt,
                    startedAt = attemptWallStart,
                    durationMs = (clock() - attemptMonoStart).coerceAtLeast(0L),
                    outcome = outcome,
                    provider = routeProvider,
                    modelId = routeModelId,
                    finishReason = completed?.finishReason?.wire,
                    usage = usage,
                    offerId = recordedOfferId,
                    upstream = routeUpstream,
                    servedTier = routeServedTier,
                )
            }

            fun say(kind: Entry.Kind, text: String) {
                val at = talking
                if (at != null && talkingAs == kind) {
                    sink.updateEntry(at) { it.copy(text = it.text + text) }
                } else if (text.isNotBlank()) {
                    val e = Entry(parent = sink.currentChat()?.leaf, kind = kind, text = text.trimStart(), turn = turnId, model = name)
                    sink.addEntry(e)
                    talking = e.id
                    talkingAs = kind
                    phase(if (kind == Entry.Kind.SAY) "Answering" else "Thinking")
                }
            }

            fun call(u: ToolUse, more: Boolean) {
                check(!textOnly) { "Unexpected tool in final reply" }
                talking = null
                talkingAs = null
                val at = open[u.id]
                if (at == null) {
                    val e = Entry(
                        parent = sink.currentChat()?.leaf,
                        kind = Entry.Kind.TOOL,
                        turn = turnId,
                        model = name,
                        tool = ToolRun(u.id, u.name, u.arguments),
                    )
                    open[u.id] = e.id
                    sink.addEntry(e)
                    if (more) phase("Preparing a step")
                } else {
                    sink.updateTool(at) {
                        it.copy(
                            name = u.name.ifEmpty { it.name },
                            args = if (more) it.args + u.arguments else u.arguments,
                        )
                    }
                }
            }

            fun waiting(ahead: Int = 0) {
                if (talking != null || open.isNotEmpty()) return
                val label = if (attempt == 1) "Waiting for the model" else "Retrying $provider · Attempt $attempt"
                phase(if (ahead > 0) "$label · $ahead ahead" else label)
            }
            waiting()
            sink.awaitReady()
            try {
                ask().collect { ev ->
                    sink.awaitReady()
                    currentCoroutineContext().ensureActive()
                    if (ev !is InferenceEvent.Failed && ev !is InferenceEvent.Queued) retries.connected()
                    when (ev) {
                        is InferenceEvent.Started -> {
                            name = ev.route.displayName.substringBefore(" · ").substringAfter(": ")
                            provider = ev.route.provider.label
                            waiting()
                            routeProvider = ev.route.provider.wire
                            routeModelId = ev.route.modelId
                            ev.route.upstream?.takeIf { it.isNotBlank() }?.let { routeUpstream = it }
                        }
                        is InferenceEvent.Queued -> waiting(ev.ahead)
                        is InferenceEvent.Delta -> say(Entry.Kind.SAY, ev.text)
                        is InferenceEvent.Thinking -> if (!textOnly) say(Entry.Kind.THINKING, ev.text)
                        is InferenceEvent.ToolDelta -> call(ToolUse(ev.id, ev.name, ev.arguments), more = true)
                        is InferenceEvent.ToolCall -> {
                            finalized += ev.call.id
                            call(ev.call, more = false)
                        }
                        is InferenceEvent.Carry -> carry = ev.json
                        is InferenceEvent.Failed -> {
                            ev.serving?.upstream?.takeIf { it.isNotBlank() }?.let { routeUpstream = it }
                            ev.serving?.serviceTier?.takeIf { it.isNotBlank() }?.let { routeServedTier = it }
                            failure = ev
                        }
                        is InferenceEvent.Completed -> {
                            ev.serving?.upstream?.takeIf { it.isNotBlank() }?.let { routeUpstream = it }
                            ev.serving?.serviceTier?.takeIf { it.isNotBlank() }?.let { routeServedTier = it }
                            completed = ev
                            sink.recordUsage(
                                ev.usage.costMicrosUsd ?: 0,
                                ev.usage.inputTokens ?: 0,
                                ev.usage.outputTokens ?: 0,
                            )
                        }
                        is InferenceEvent.Progress -> {}
                        is InferenceEvent.Cancelled -> remoteCancelled = true
                    }
                }
            } catch (ce: CancellationException) {
                recordModelTrace("cancelled")
                throw ce
            } catch (e: Throwable) {
                recordModelTrace("error")
                throw e
            }

            currentCoroutineContext().ensureActive()

            val done = completed
            val incompleteTool = open.isNotEmpty() && open.keys.any { it !in finalized }
            if (failure == null && !remoteCancelled && done != null && open.isNotEmpty() && done.finishReason == FinishReason.LENGTH) {
                recordModelTrace("length")
                throw IllegalStateException("$name hit its output limit before finishing a step.")
            }
            val f = failure ?: when {
                remoteCancelled -> InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "Inference was interrupted."))
                done == null -> InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "The model connection ended early."))
                incompleteTool -> InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "A step was cut off before it finished."))
                done.finishReason == FinishReason.ERROR || done.finishReason == FinishReason.CANCELLED ->
                    InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "Inference ended before completion."))
                else -> null
            }
            if (f == null) {
                val made = sink.currentChat()?.path.orEmpty().filter { it.turn == turnId }
                if (made.isEmpty() && !(done?.finishReason == FinishReason.STOP && before.canFinishSilently())) {
                    recordModelTrace("empty")
                    throw IllegalStateException("$name sent an empty answer.")
                }
                recordModelTrace("ok")
                val calls = sink.commitTurn(turnId, carry)
                return ModelTurnResult(calls = calls, usage = done?.usage, modelName = name)
            }
            recordModelTrace(if (remoteCancelled) "cancelled" else f.error.code.wire)
            val at = clock()
            if (!allowRetry || !Worker.isRetryable(f.error)) throw IllegalStateException(f.error.message)
            val offline = f.error.code == InferenceErrorCode.NETWORK && !online()
            val short = when (f.error.code) {
                InferenceErrorCode.RATE_LIMITED -> "Rate limited by $provider"
                InferenceErrorCode.BUSY -> "Model busy"
                InferenceErrorCode.INTERRUPTED -> "Response interrupted"
                else -> "Couldn't reach $provider"
            }
            fun exhausted(): Nothing {
                val seconds = (clock() - started).coerceAtLeast(0) / 1000
                val duration = if (seconds >= 60) "${seconds / 60}m ${seconds % 60}s" else "${seconds}s"
                val attempts = if (attempt == 1) "once" else "$attempt times"
                error("$short. Tried $attempts over $duration.")
            }
            val left = retries.remaining(at, offline, budget)
            if (left <= 0) exhausted()
            sink.rollbackTurn(turnId, before.leaf)
            if (offline) {
                phase("Waiting for a connection · Attempt $attempt")
                val connected = withTimeoutOrNull(minOf(30_000L, left)) {
                    while (!online()) delay(1_000)
                    true
                }
                if (connected == null && left <= 30_000L) exhausted()
                if (connected == true) retries.connected()
                tries = 0
            } else {
                val delayMs = minOf(30_000L, 1_000L shl minOf(++tries, 5))
                if (delayMs >= left) exhausted()
                phase("$short · Retrying in ${delayMs / 1000}s")
                delay(delayMs)
            }
        }
    }
}
