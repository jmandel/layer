package dev.mandel.layer.helm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal sealed interface ScratchScope {
    data class Routine(val id: String) : ScratchScope

    data class Watch(val chain: String) : ScratchScope

    data object Conversation : ScratchScope
}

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
    val scratchScope: ScratchScope =
        when (spec.kind) {
            JobKind.ROUTINE -> ScratchScope.Routine(jobId)
            JobKind.WATCH -> ScratchScope.Watch(spec.chain!!)
            else -> ScratchScope.Conversation
        },
) {
    val off
        get() = spec.off

    val shared
        get() = spec.threadMode == ConversationMode.SHARED
}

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
                check(action == scheduled.waitAction)
            }
        "add",
        "pause",
        "resume",
        "remove",
        "runNow" -> check(authority == Authority.Interactive)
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

internal class ScriptEffects {
    var data: String? = null
        private set

    var notice: String? = null
        private set

    var followUp: String? = null
        private set

    fun call(what: String, a: JSONObject): String {
        when (what) {
            "notify" -> notice = a.getString("title").take(120) + "\n" + a.getString("body").take(2000)
            "ask" -> {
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

internal class ScheduledRunner(
    private val script: suspend (Execution, ScriptEffects) -> Outcome,
    private val chat: suspend (Execution, String) -> Outcome,
) {
    private suspend fun execute(run: Execution): Outcome {
        val spec = run.spec
        val effects = ScriptEffects()
        val result = if (spec.code != null) script(run, effects) else null
        val prompt = spec.prompt ?: effects.followUp
        return when {
            result != null && result.kind != ResultKind.Success -> result
            prompt != null -> {
                val reply = chat(run.copy(input = effects.data ?: run.input), prompt)
                val output = listOfNotNull(result?.text, reply.text).filter { it.isNotBlank() }.joinToString("\n")
                reply.copy(text = output, notice = effects.notice)
            }
            else -> checkNotNull(result).copy(notice = effects.notice)
        }
    }

    suspend fun run(spec: JobSpec, timeoutMs: Long = 60 * 60_000L) = run(Execution(spec), timeoutMs)

    suspend fun run(task: Execution, timeoutMs: Long): Outcome =
        try {
            withTimeoutOrNull(timeoutMs) { withContext(ProgramBudget(timeoutMs)) { execute(task) } }
                ?: Outcome(ResultKind.Failed, "Scheduled job timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome(ResultKind.Failed, e.message ?: "Scheduled job failed")
        }
}
