package dev.mandel.layer.helm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal sealed interface ScratchScope {
    data class Routine(val id: String) : ScratchScope

    data class Watch(val chain: String) : ScratchScope

    data object Conversation : ScratchScope
}

internal data class EffectiveScript(
    val code: String,
    val triage: Boolean,
    val workspaceEntry: String? = null,
)

internal class RunEffects {
    @Volatile var disposition: Disposition? = null
    @Volatile var notice: String? = null
        private set

    fun notify(title: String, body: String) {
        notice = title.take(120) + "\n" + body.take(2000)
    }
}

internal const val WAIT_TIMEOUT = "wait-timeout"

internal data class Execution(
    val spec: JobSpec,
    val claimId: String = newId(),
    val jobId: String = newId(),
    val revision: Int = 1,
    val source: String = spec.chatId.orEmpty(),
    val slot: String = "",
    val input: String? = null,
    val targetChatId: String? = spec.chatId,
    val fence: Long = 0,
    val deadline: Long = Long.MAX_VALUE,
    val background: Boolean = false,
    val lease: TriggerLease? = null,
    val reply: Ask? = null,
    val effectiveScript: EffectiveScript? = null,
    val dryRun: Boolean = false,
    val scratchScope: ScratchScope =
        when (spec.kind) {
            JobKind.ROUTINE -> ScratchScope.Routine(jobId)
            JobKind.WATCH -> ScratchScope.Watch(spec.chain!!)
            else -> ScratchScope.Conversation
        },
    val effects: RunEffects = RunEffects(),
    val activePhase: String? = spec.initialPhase,
    val armGeneration: Long = 0,
    val triggerInput: String? = input,
) {
    val off
        get() = spec.off

    val routineTurn
        get() = spec.kind == JobKind.ROUTINE

    val targetsOrigin
        get() = spec.threadMode == ConversationMode.THIS_CHAT

    fun timeoutMs(): Long =
        when {
            !background -> FOREGROUND_TIMEOUT_MS
            spec.time is Schedule.Interval -> INTERVAL_TIMEOUT_MS
            else -> BACKGROUND_TIMEOUT_MS
        }
}

internal const val INTERVAL_TIMEOUT_MS = 8 * 60_000L
internal const val BACKGROUND_TIMEOUT_MS = 4 * 60_000L
internal const val FOREGROUND_TIMEOUT_MS = 60 * 60_000L

internal class SchedulerPreemptedException(val stopReason: Int) :
    CancellationException("Interrupted by Android (reason $stopReason)")

internal enum class Authority {
    Interactive,
    Resumption,
    Routine,
    Guest,
    Probe
}

internal fun checkScheduling(action: String, scheduled: JobSpec?, guest: Boolean, probe: Boolean = false) {
    val authority =
        when {
            probe -> Authority.Probe
            guest -> Authority.Guest
            scheduled == null -> Authority.Interactive
            scheduled.waitHop > 0 -> Authority.Resumption
            else -> Authority.Routine
        }
    check(authority == Authority.Interactive || authority == Authority.Resumption) {
        "Only an interactive chat or its check-in may schedule"
    }
    when (action) {
        "list",
        "get",
        "cancelWait" -> return
        "wait",
        "watch",
        "waitForNotification" ->
            if (scheduled != null) {
                check(scheduled.waitHop < MAX_WAIT_HOPS)
                check(action == "wait" || action == scheduled.waitAction)
            }
        "add",
        "pause",
        "resume",
        "remove",
        "runNow",
        "workspace" -> check(authority == Authority.Interactive)
        else -> error("Unknown schedule action")
    }
}

internal val JobSpec.waitAction
    get() =
        when (kind) {
            JobKind.TIMER -> "wait"
            JobKind.WATCH -> "watch"
            JobKind.NOTIFICATION_WAIT -> "waitForNotification"
            else -> error("Not a wait")
        }

internal class ScriptEffects(
    private val legacy: Boolean = true,
    private val runEffects: RunEffects = RunEffects(),
    private val phases: Set<String> = emptySet(),
) {
    var decision: String? = null
        private set

    var done: Boolean = false
        private set

    var requestedPhase: String? = null
        private set

    fun returned(kind: String, json: String, done: Boolean = false, requestedPhase: String? = null) {
        ResolutionOptions(done, requestedPhase).validate(kind == "Resolved", phases)
        require(!legacy && decision == null && kind in setOf("Resolved", "Agent"))
        require(!done || kind == "Resolved") { "done is only valid on Resolved" }
        require(json.toByteArray().size <= 16384)
        this.requestedPhase = requestedPhase
        decision = kind
        data = json
        this.done = done
    }

    var data: String? = null
        private set

    val notice: String? get() = runEffects.notice

    var followUp: String? = null
        private set

    fun call(what: String, a: JSONObject): String {
        when (what) {
            "notify" -> runEffects.notify(a.getString("title"), a.getString("body"))
            "ask" -> {
                check(legacy) { "Return Agent(data) with approved instructions" }
                check(followUp == null) { "Only one follow-up per run" }
                val prompt = a.getString("prompt")
                require(prompt.isNotBlank()) { "Missing prompt" }
                followUp = prompt
                if (a.has("data")) data = JSONObject().put("script", a.get("data")).toString().also { require(it.length <= 100000) }
            }
            else -> error("Unknown script operation")
        }
        return ""
    }
}

internal sealed interface TriageNext {
    data class Finish(val outcome: Outcome, val transitionData: String?) : TriageNext
    data class Escalate(val execution: Execution, val prompt: String, val transitionData: String?, val prefixOutput: String?) : TriageNext
}

internal fun resolveAfterScript(
    activeRun: Execution,
    effective: EffectiveScript?,
    result: Outcome?,
    effects: ScriptEffects,
    canFallback: Boolean,
    onWorkspaceTriageError: (Execution, String, String) -> Unit,
): TriageNext {
    val spec = activeRun.spec
    val isTriage = effective?.triage == true
    val workspaceEntry = effective?.workspaceEntry
    if (workspaceEntry != null) {
        val failedReason = when {
            result != null && result.kind != ResultKind.Success -> result.text.ifBlank { "Automatic check failed" }
            effects.decision == null -> "Return Resolved(data) or Agent(data)"
            effects.decision == "Agent" && spec.prompt == null -> "Agent needs an approved prompt"
            else -> null
        }
        if (failedReason != null) {
            onWorkspaceTriageError(activeRun, workspaceEntry, failedReason)
            if (!canFallback || spec.prompt == null) {
                return TriageNext.Finish(result ?: Outcome(ResultKind.Failed, failedReason), null)
            }
            val diag = JSONObject()
                .put("triageError", failedReason.take(1000))
                .put("triageFile", workspaceEntry)
                .toString()
            val input = triggerContext(activeRun.input, diag)
            return TriageNext.Escalate(activeRun.copy(input = input), spec.prompt, diag, null)
        }
    }
    if (result != null && result.kind != ResultKind.Success) {
        return TriageNext.Finish(result, null)
    }
    if (isTriage) checkNotNull(effects.decision) { "Return Resolved(data) or Agent(data)" }
    val prompt = spec.prompt ?: effects.followUp
    if (effects.decision == "Resolved" || prompt == null) {
        check(effects.decision != "Agent") { "Agent needs an approved prompt" }
        return TriageNext.Finish(checkNotNull(result).copy(notice = effects.notice), effects.data)
    }
    val input = if (effects.followUp != null) effects.data ?: activeRun.input else triggerContext(activeRun.input, effects.data)
    return TriageNext.Escalate(activeRun.copy(input = input), prompt, effects.data, result?.text)
}

internal class ScheduledRunner(
    private val script: suspend (Execution, ScriptEffects) -> Outcome,
    private val chat: suspend (Execution, String) -> Outcome,
    private val onWorkspaceTriageError: (Execution, String, String) -> Unit,
    private val transition: (Execution, TriggerAction, String?, Boolean, String?) -> Unit,
) {
    constructor(
        script: suspend (Execution, ScriptEffects) -> Outcome,
        chat: suspend (Execution, String) -> Outcome,
        onWorkspaceTriageError: (Execution, String, String) -> Unit,
        transition: (Execution, TriggerAction, String?, Boolean) -> Unit,
    ) : this(script, chat, onWorkspaceTriageError, { run, action, json, done, phase ->
        check(phase == null)
        transition(run, action, json, done)
    })

    constructor(
        script: suspend (Execution, ScriptEffects) -> Outcome,
        chat: suspend (Execution, String) -> Outcome,
        transition: (Execution, TriggerAction, String?) -> Unit,
    ) : this(script, chat, { _, _, _ -> }, { run, action, json, _ -> transition(run, action, json) })

    constructor(
        script: suspend (Execution, ScriptEffects) -> Outcome,
        chat: suspend (Execution, String) -> Outcome
    ) : this(script, chat, { _, _, _ -> }, { run, _, _, _ -> check(run.lease == null) })

    private suspend fun execute(run: Execution): Outcome {
        val spec = run.spec
        if (spec.waitHop > 0) {
            val prompt = checkNotNull(spec.prompt)
            return chat(run, if (run.slot == WAIT_TIMEOUT)
                "Wait timed out. The condition was not confirmed by the deadline. Original request\n$prompt"
            else prompt)
        }
        run.reply?.let {
            val reply = chat(run, it.text)
            return reply.copy(notice = run.effects.notice ?: reply.notice)
        }
        val effective = run.effectiveScript ?: spec.code?.let { EffectiveScript(it, spec.triage) }
        val isTriage = effective?.triage == true
        val activeRun = if (effective != null && run.effectiveScript != effective) run.copy(effectiveScript = effective) else run
        transition(activeRun, TriggerAction.Triage, null, false, null)
        val effects = ScriptEffects(legacy = !isTriage, runEffects = activeRun.effects, phases = spec.phases.keys)
        val result = if (effective != null) script(activeRun, effects) else null
        val budget = currentCoroutineContext()[ProgramBudget]
        val canFallback = currentCoroutineContext().isActive && (budget == null || budget.left() > 5_000L)
        return when (val next = resolveAfterScript(activeRun, effective, result, effects, canFallback, onWorkspaceTriageError)) {
            is TriageNext.Finish -> {
                if (next.outcome.kind == ResultKind.Success) {
                    transition(activeRun, TriggerAction.ScriptResolve, next.transitionData, effects.done, effects.requestedPhase)
                }
                next.outcome
            }
            is TriageNext.Escalate -> {
                transition(activeRun, TriggerAction.Escalate, next.transitionData, false, null)
                val reply = chat(next.execution, next.prompt)
                val output = listOfNotNull(next.prefixOutput, reply.text).filter { it.isNotBlank() }.joinToString("\n")
                reply.copy(text = output, notice = next.execution.effects.notice ?: reply.notice)
            }
        }
    }

    suspend fun run(spec: JobSpec, timeoutMs: Long = 60 * 60_000L) = run(Execution(spec), timeoutMs)

    suspend fun run(task: Execution, timeoutMs: Long): Outcome =
        try {
            withTimeoutOrNull(timeoutMs) { withContext(ProgramBudget(timeoutMs)) { execute(task) } }
                ?: Outcome(ResultKind.Failed, "Scheduled job timed out", notice = task.effects.notice)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome(ResultKind.Failed, e.message ?: "Scheduled job failed", notice = task.effects.notice)
        }
}
