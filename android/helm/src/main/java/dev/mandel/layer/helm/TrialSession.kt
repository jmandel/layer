package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

internal interface TrialDriver {
    fun clock(): Long
    fun online(): Boolean
    fun ask(session: TrialSession): Flow<InferenceEvent>
    suspend fun runTriage(session: TrialSession, effective: EffectiveScript, effects: ScriptEffects): Outcome
    suspend fun runTool(session: TrialSession, call: Entry): Pair<String, String?> // output to optional shown
    suspend fun cleanup(session: TrialSession)
}

/**
 * Forward-only, step-controlled disposable attempt of a saved routine.
 * - [step] advances to the next proposed triage/tool call (or completion) without executing it.
 * - [run] executes the pending proposal for real (external tools real, Helm state private in [TrialState]).
 * - [reply] substitutes a synthetic observation or error without executing the proposal.
 * - [inspect] reports transcript, simulated trigger/notifications, and scratch/workspace diffs.
 * - [close] disposes all trial resources; start a new trial to try again.
 */
internal class TrialSession(
    val id: String,
    val parentChatId: String,
    val state: TrialState,
    initialExecution: Execution,
    initialChat: Chat,
    private val promptOverride: String?,
    private val driver: TrialDriver,
    val liveExternal: Boolean = true,
) {
    private val opLock = Mutex()
    @Volatile var activeJob: Job? = null
    @Volatile var closed: Boolean = false
        private set
    @Volatile var lastActiveAt: Long = System.currentTimeMillis()
    @Volatile var execution: Execution = initialExecution.copy(activePhase = state.plan.activePhase)
    @Volatile var chat: Chat = initialChat
    @Volatile var inTriageScript: Boolean = false

    /** Temporary picture files created during live trial steps, cleaned up on [close]. */
    val pictureFiles = java.util.concurrent.ConcurrentHashMap<String, File>()

    private var triageDone = false
    private var pendingTriage: EffectiveScript? = null
    private val pendingCalls = ArrayDeque<Entry>()
    private var agentPrompt: String? = promptOverride ?: state.plan.spec.prompt
    private var agentPromptAppended = false
    private var turns = 0
    private var remainingSteps: Int? = state.plan.spec.maxSteps
    private var terminalOutcome: Outcome? = null
    private val transcript = ArrayList<JSONObject>()

    private fun touch() { lastActiveAt = System.currentTimeMillis() }

    private fun recordTranscript(entry: JSONObject) {
        if (transcript.size >= MAX_TRANSCRIPT) transcript.removeAt(0)
        transcript += entry
    }

    private fun ensureOpen() {
        check(!closed) { "Trial session is closed" }
    }

    suspend fun step(): JSONObject = withOperation {
        ensureOpen()
        terminalOutcome?.let { return@withOperation doneJson(it) }
        pendingTriage?.let { return@withOperation triageProposalJson(it) }
        pendingCalls.firstOrNull()?.let { return@withOperation callProposalJson(it) }

        if (!triageDone) {
            state.trigger.seed(execution.input)
            state.trigger.transition(TriggerAction.Triage, "System", null, enforcePayload = false)
            val eff = state.effectiveScript()
            if (eff != null) {
                pendingTriage = eff
                return@withOperation triageProposalJson(eff)
            }
            triageDone = true
            state.trigger.transition(TriggerAction.Escalate, "System", null, enforcePayload = false)
            execution = execution.copy(input = triggerContext(execution.input))
            agentPrompt = promptOverride ?: state.plan.spec.prompt
        }

        val prompt = agentPrompt ?: run {
            val out = Outcome(ResultKind.Failed, "Routine has no agent prompt")
            state.trigger.finishAgentWithoutDisposition(out.text)
            terminalOutcome = out
            return@withOperation doneJson(out)
        }
        if (!agentPromptAppended) {
            chat = chat.with(
                Entry(
                    parent = chat.leaf,
                    kind = Entry.Kind.OWNER,
                    text = prompt,
                    routineRunId = execution.claimId,
                    model = state.plan.spec.name,
                ),
            )
            agentPromptAppended = true
        }
        remainingSteps?.let { rem ->
            if (rem <= 0) {
                val out = Outcome(ResultKind.Failed, "Reached the scheduled step limit")
                state.trigger.finishAgentWithoutDisposition(out.text)
                terminalOutcome = out
                return@withOperation doneJson(out)
            }
            remainingSteps = rem - 1
        }

        turns++
        val turnId = newId()
        val sink = object : TurnSink {
            override fun currentChat(): Chat = chat
            override fun addEntry(entry: Entry) { chat = chat.with(entry) }
            override fun updateEntry(entryId: String, transform: (Entry) -> Entry) { chat = chat.update(entryId, transform) }
            override fun updateTool(entryId: String, transform: (ToolRun) -> ToolRun) {
                chat = chat.update(entryId) { e -> e.copy(tool = e.tool?.let(transform)) }
            }
            override fun rollbackTurn(turnId: String, beforeLeaf: String?) {
                chat = chat.copy(entries = chat.entries.filter { it.turn != turnId }, leaf = beforeLeaf)
            }
            override fun recordUsage(costMicrosUsd: Long, inputTokens: Long, outputTokens: Long) {
                chat = chat.copy(
                    spent = chat.spent + costMicrosUsd,
                    tokensIn = chat.tokensIn + inputTokens,
                    tokensOut = chat.tokensOut + outputTokens,
                )
            }
            override fun phase(status: String, at: Long) {}
            override suspend fun awaitReady() {}
            override fun recordTrace(
                attempt: Int, startedAt: Long, durationMs: Long, outcome: String,
                provider: String?, modelId: String?, finishReason: String?, usage: Usage?,
                offerId: String?, upstream: String?, servedTier: String?,
            ) {}
            override fun commitTurn(turnId: String, carry: String?): List<Entry> {
                val made = chat.path.filter { it.turn == turnId }
                carry?.let { j -> made.firstOrNull()?.let { first -> chat = chat.update(first.id) { it.copy(carry = j) } } }
                return chat.path.filter { it.turn == turnId && it.kind == Entry.Kind.TOOL }
            }
        }

        val turnResult = ModelTurn.run(
            turnId = turnId,
            chosen = state.plan.spec.model,
            sink = sink,
            clock = driver::clock,
            online = driver::online,
            ask = { driver.ask(this) },
            offlineLimitMs = 30_000L,
            failingLimitMs = 90_000L,
            allowRetry = true,
        )

        val turnSay = chat.path.filter { it.turn == turnId && it.kind == Entry.Kind.SAY }.joinToString("\n") { it.text }.trim()
        if (turnSay.isNotEmpty()) {
            recordTranscript(JSONObject().put("kind", "say").put("turn", turns).put("text", turnSay.take(2_000)))
        }
        if (turnResult.calls.isEmpty()) {
            state.trigger.finishAgentWithoutDisposition()
            val out = Outcome(ResultKind.Success, turnSay)
            terminalOutcome = out
            return@withOperation doneJson(out)
        }
        turnResult.calls.forEach { pendingCalls.addLast(it) }
        callProposalJson(pendingCalls.first(), say = turnSay.ifEmpty { null }, usage = turnResult.usage)
    }

    suspend fun run(): JSONObject = withOperation {
        ensureOpen()
        pendingTriage?.let { eff ->
            pendingTriage = null
            triageDone = true
            val effects = ScriptEffects(legacy = !eff.triage, phases = state.plan.spec.phases.keys)
            execution = execution.copy(effectiveScript = eff)
            inTriageScript = true
            val result = try {
                driver.runTriage(this, eff, effects)
            } finally {
                inTriageScript = false
            }
            return@withOperation applyTriageResult(eff, result, effects, source = "live")
        }
        val call = pendingCalls.removeFirstOrNull() ?: error("No pending proposal to run. Call step() first.")
        chat = chat.update(call.id) { e -> e.copy(tool = e.tool?.copy(state = ToolRun.State.RUNNING)) }
        val (output, shown) = try {
            driver.runTool(this, call)
        } catch (ce: CancellationException) {
            chat = chat.update(call.id) { e -> e.copy(tool = e.tool?.copy(state = ToolRun.State.STOPPED, output = "Stopped")) }
            throw ce
        } catch (e: Exception) {
            "error: ${e.message ?: e}" to null
        }
        val isError = output.startsWith("error:")
        val nextState = if (isError) ToolRun.State.FAILED else ToolRun.State.DONE
        chat = chat.update(call.id) { e -> e.copy(tool = e.tool?.copy(state = nextState, output = output, shown = shown)) }
        recordTranscript(
            JSONObject()
                .put("kind", "tool")
                .put("turn", turns)
                .put("source", "live")
                .put("about", Tools.title(call.tool!!))
                .put("code", Tools.body(call.tool).take(1_500))
                .put("output", (shown ?: output).take(2_000)),
        )
        return@withOperation finishCallResult(output, shown, isError, source = "live")
    }

    suspend fun reply(args: JSONObject): JSONObject = withOperation {
        ensureOpen()
        pendingTriage?.let { eff ->
            val effects = ScriptEffects(legacy = !eff.triage, phases = state.plan.spec.phases.keys)
            val err = if (args.has("error") && !args.isNull("error")) args.optString("error").ifBlank { null } else null
            val outcome = if (err != null) {
                Outcome(ResultKind.Failed, err)
            } else {
                val decision = args.optString("decision").ifBlank { null }
                    ?: error("For a triage proposal, pass {decision:'Resolved'|'Agent', data:...} or {error:'...'}")
                val rawData = when {
                    args.has("dataJson") -> args.text("dataJson")
                    !args.has("data") -> "{}"
                    args.get("data") is String -> JSONObject.quote(args.getString("data"))
                    else -> args.get("data").toString()
                }
                val options = ResolutionOptions.parse(args, decision == "Resolved")
                effects.returned(decision, triggerPayload(rawData), options.done, options.phase)
                Outcome(ResultKind.Success, "")
            }
            pendingTriage = null
            triageDone = true
            return@withOperation applyTriageResult(eff, outcome, effects, source = "synthetic")
        }
        val call = pendingCalls.removeFirstOrNull() ?: error("No pending proposal to reply to. Call step() first.")
        val err = if (args.has("error") && !args.isNull("error")) args.optString("error").ifBlank { null } else null
        val output = if (err != null) "error: $err" else args.optString("output")
        val nextState = if (err != null) ToolRun.State.FAILED else ToolRun.State.DONE
        chat = chat.update(call.id) { e -> e.copy(tool = e.tool?.copy(state = nextState, output = output, shown = null)) }
        recordTranscript(
            JSONObject()
                .put("kind", "tool")
                .put("turn", turns)
                .put("source", "synthetic")
                .put("about", Tools.title(call.tool!!))
                .put("code", Tools.body(call.tool).take(1_500))
                .put("output", output.take(2_000)),
        )
        return@withOperation finishCallResult(output, null, err != null, source = "synthetic")
    }

    suspend fun inspect(): JSONObject = withOperation {
        ensureOpen()
        val status = when {
            closed -> "closed"
            terminalOutcome != null -> "done"
            pendingTriage != null || pendingCalls.isNotEmpty() -> "pending"
            else -> "ready"
        }
        val out = JSONObject()
            .put("id", id)
            .put("status", status)
            .put("jobId", state.plan.id)
            .put("revision", state.plan.revision)
            .put("turns", turns)
            .put("remainingSteps", remainingSteps ?: JSONObject.NULL)
            .put("trigger", state.trigger.toJson())
            .put("wouldFinish", state.trigger.wouldFinish)
            .put("notifications", state.notificationsJson())
            .put("scratchChanges", state.scratchChangesJson())
            .put("workspaceChanges", state.workspaceChangesJson())
            .put("transcript", JSONArray(transcript))
        state.wouldDisableTriageNote?.let { out.put("wouldDisableTriage", it) }
        pendingTriage?.let { out.put("pending", triageProposalJson(it)) }
            ?: pendingCalls.firstOrNull()?.let { out.put("pending", callProposalJson(it)) }
        out
    }

    suspend fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            activeJob?.cancel()
        }
        withContext(NonCancellable) {
            opLock.withLock {
                runCatching { driver.cleanup(this@TrialSession) }
                pictureFiles.values.forEach { runCatching { it.delete() } }
                pictureFiles.clear()
                state.close()
            }
        }
    }

    private suspend fun applyTriageResult(
        eff: EffectiveScript,
        result: Outcome,
        effects: ScriptEffects,
        source: String,
    ): JSONObject {
        val budget = currentCoroutineContext()[ProgramBudget]
        val canFallback = currentCoroutineContext().isActive && (budget == null || budget.left() > 5_000L)
        var fallbackNote: String? = null
        val next = try {
            resolveAfterScript(execution, eff, result, effects, canFallback) { _, file, err ->
                fallbackNote = "Disabled after error in $file: ${err.take(220)}"
                state.disableTriage(fallbackNote!!, "System")
            }
        } catch (e: Exception) {
            val out = Outcome(ResultKind.Failed, e.message ?: "Triage failed")
            state.trigger.finishAgentWithoutDisposition(out.text)
            terminalOutcome = out
            return JSONObject()
                .put("kind", "triageResult")
                .put("source", source)
                .put("error", out.text)
                .put("done", true)
                .put("trigger", state.trigger.toJson())
        }
        val out = JSONObject()
            .put("kind", "triageResult")
            .put("source", source)
            .put("script", eff.workspaceEntry ?: "js")
            .put("decision", effects.decision ?: JSONObject.NULL)
            .put("printed", result.text.take(4_000))
            .put("notice", effects.notice ?: JSONObject.NULL)
        effects.data?.let { raw ->
            out.put("data", runCatching { JSONTokener(raw).nextValue() }.getOrDefault(raw))
        }
        if (fallbackNote != null) out.put("wouldDisableTriage", fallbackNote)
        when (next) {
            is TriageNext.Finish -> {
                if (next.outcome.kind == ResultKind.Success) {
                    state.trigger.transition(
                        TriggerAction.ScriptResolve,
                        "Script",
                        next.transitionData,
                        enforcePayload = eff.triage,
                        done = effects.done, requestedPhase = effects.requestedPhase,
                    )
                } else {
                    state.trigger.finishAgentWithoutDisposition(next.outcome.text)
                    out.put("error", next.outcome.text)
                }
                terminalOutcome = next.outcome
                out.put("done", true).put("wouldFinish", state.trigger.wouldFinish).put("trigger", state.trigger.toJson())
            }
            is TriageNext.Escalate -> {
                state.trigger.transition(TriggerAction.Escalate, "Script", next.transitionData, enforcePayload = eff.triage)
                execution = next.execution
                agentPrompt = promptOverride ?: next.prompt
                out.put("done", false).put("next", "model").put("trigger", state.trigger.toJson())
            }
        }
        recordTranscript(
            JSONObject()
                .put("kind", "triage")
                .put("source", source)
                .put("decision", effects.decision ?: JSONObject.NULL)
                .put("printed", result.text.take(1_000)),
        )
        return out
    }

    private fun finishCallResult(output: String, shown: String?, isError: Boolean, source: String): JSONObject {
        val triggerClosed = state.trigger.state.closed || state.trigger.state == TriggerState.NeedsOwner
        if (triggerClosed) {
            pendingCalls.clear()
            terminalOutcome = Outcome(ResultKind.Success, "")
        }
        val res = JSONObject()
            .put("source", source)
            .put("output", (shown ?: output).take(6_000))
            .put("trigger", state.trigger.toJson())
            .put("done", terminalOutcome != null)
        if (isError) res.put("error", output.removePrefix("error:").trim())
        if (shown != null && shown != output) res.put("printed", output.take(4_000))
        return res
    }

    private fun triageProposalJson(eff: EffectiveScript): JSONObject {
        val obj = JSONObject()
            .put("kind", "triage")
            .put("file", eff.workspaceEntry ?: "js")
            .put("code", eff.code)
        eff.workspaceEntry?.let { entry ->
            state.file(entry)?.body?.let { obj.put("source", it.take(8_000)) }
        }
        return obj
    }

    private fun callProposalJson(call: Entry, say: String? = null, usage: Usage? = null): JSONObject {
        val t = call.tool!!
        val obj = JSONObject()
            .put("kind", "call")
            .put("turn", turns)
            .put("name", t.name)
            .put("about", Tools.title(t))
            .put("code", Tools.body(t))
            .put("queuedRemaining", (pendingCalls.size - 1).coerceAtLeast(0))
        val argsObj = runCatching { JSONObject(t.args) }.getOrNull()
        if (argsObj?.has("seconds") == true) obj.put("seconds", argsObj.optInt("seconds"))
        if (!say.isNullOrBlank()) obj.put("say", say.take(2_000))
        usage?.let { u ->
            obj.put("usage", JSONObject().put("inputTokens", u.inputTokens).put("outputTokens", u.outputTokens))
        }
        return obj
    }

    private fun doneJson(outcome: Outcome): JSONObject = JSONObject()
        .put("kind", "done")
        .put("turns", turns)
        .put("text", outcome.text.take(4_000))
        .put("outcome", outcome.kind.name)
        .put("trigger", state.trigger.toJson())
        .put("wouldFinish", state.trigger.wouldFinish)
        .put("notifications", state.notificationsJson())
        .put("scratchChanges", state.scratchChangesJson())
        .put("workspaceChanges", state.workspaceChangesJson())

    private suspend fun withOperation(block: suspend () -> JSONObject): JSONObject = opLock.withLock {
        touch()
        val job = currentCoroutineContext()[Job]
        activeJob = job
        try {
            val output = block()
            // Repeated inspections must show the same due time after resolution.
            val disposition = state.trigger.events.lastOrNull()
            if (disposition == null) state.preview(output) else state.preview(output, at = disposition.at)
        } finally {
            if (activeJob === job) activeJob = null
            touch()
        }
    }

    companion object {
        private const val MAX_TRANSCRIPT = 40

        /** Builds an in-memory [Chat] snapshot matching production context while excluding any active author turn. */
        fun snapshotChat(
            trialId: String,
            plan: Plan,
            parentChat: Chat?,
            parentActiveTurnId: String?,
            sharedRoutineChat: Chat?,
            historyMode: String,
        ): Chat {
            val base = when {
                historyMode == "fresh" -> null
                plan.spec.threadMode == ConversationMode.THIS_CHAT -> parentChat
                plan.spec.threadMode == ConversationMode.SHARED ->
                    sharedRoutineChat?.takeIf { it.originRoutineId == plan.id && it.promotedAt == null }
                else -> null
            }
            if (base == null) {
                return Chat(
                    id = trialId,
                    title = plan.spec.name,
                    model = plan.spec.model,
                    off = plan.spec.off,
                    originRoutineId = if (plan.spec.threadMode == ConversationMode.THIS_CHAT) null else plan.id,
                )
            }
            val path = base.path
            val cutIndex = if (plan.spec.threadMode == ConversationMode.THIS_CHAT) {
                val activeIdx = when {
                    !parentActiveTurnId.isNullOrBlank() -> path.indexOfFirst { it.turn == parentActiveTurnId }
                    else -> path.indexOfLast { it.kind == Entry.Kind.TOOL && it.tool?.state in setOf(ToolRun.State.FORMING, ToolRun.State.RUNNING) }
                        .takeIf { it >= 0 }
                        ?.let { idx ->
                            val turn = path[idx].turn
                            if (turn.isNotEmpty()) path.indexOfFirst { it.turn == turn } else idx
                        } ?: -1
                }
                if (activeIdx >= 0) activeIdx else path.size
            } else {
                path.size
            }
            val kept = path.take(cutIndex)
            return Chat(
                id = trialId,
                title = base.title,
                entries = kept,
                leaf = kept.lastOrNull()?.id,
                model = plan.spec.model,
                off = plan.spec.off,
                originRoutineId = if (plan.spec.threadMode == ConversationMode.THIS_CHAT) null else plan.id,
            )
        }
    }
}
