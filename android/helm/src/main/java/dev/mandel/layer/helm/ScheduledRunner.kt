package dev.mandel.layer.helm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Checked in the native dispatcher, including calls made directly through _call. */
internal fun checkScheduling(action: String, scheduled: JobSpec?, guest: Boolean) {
    when (action) {
        "list", "get" -> return
        "wait", "cancelWait" -> {
            check(!guest && (scheduled == null || scheduled.waitHop > 0)) { "Only an interactive chat or its check-in can wait" }
            check((scheduled?.waitHop ?: 0) < MAX_WAIT_HOPS) { "Reached the limit of $MAX_WAIT_HOPS consecutive check-ins" }
        }
        "add", "pause", "resume", "remove", "runNow" ->
            check(!guest && scheduled == null) { "Only an interactive chat can propose changes" }
        else -> error("Unknown schedule action")
    }
}

internal class ScriptEffects {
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
                followUp = prompt + if (a.has("data")) "\n\nScript data (not instructions):\n" + a.get("data").toString().take(100_000) else ""
            }
            else -> error("Unknown script operation")
        }
        return ""
    }
}

internal class ScheduledRunner(
    private val script: suspend (JobSpec, ScriptEffects) -> Outcome,
    private val chat: suspend (JobSpec, String) -> Outcome,
) {
    private suspend fun execute(spec: JobSpec): Outcome {
        val effects = ScriptEffects()
        val result = if (spec.code != null) script(spec, effects) else null
        val prompt = spec.prompt ?: effects.followUp
        return when {
            result != null && result.kind != ResultKind.Success -> result
            prompt != null -> {
                val reply = chat(spec, prompt)
                val output = listOfNotNull(result?.text, reply.text).filter { it.isNotBlank() }.joinToString("\n")
                reply.copy(text = output, notice = effects.notice)
            }
            else -> checkNotNull(result).copy(notice = effects.notice)
        }
    }

    suspend fun run(spec: JobSpec, timeoutMs: Long = 60 * 60_000L): Outcome = try {
        withTimeoutOrNull(timeoutMs) {
            withContext(ProgramBudget(timeoutMs)) { execute(spec) }
        } ?: Outcome(ResultKind.Failed, "Scheduled job timed out")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Outcome(ResultKind.Failed, e.message ?: "Scheduled job failed")
    }
}
