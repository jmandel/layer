package dev.mandel.layer.leaf.margin

import dev.mandel.layer.client.inference.*
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.leaf.core.Prompt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow

fun Capabilities.ready() = models.filter { it.availability == Availability.READY && InputModality.TEXT in it.inputs &&
    (it.provider.local || it.accountId.isNotBlank() && it.accountId != "local") }

fun Capabilities.preferred(): ModelInfo? {
    val ready = ready()
    val local = ready.firstOrNull { it.provider.local }
    if (localGranted && local != null) return local
    val profile = profiles.find { it.id == defaults[Tier.SMART_CLOUD] }
    return ready.firstOrNull { !it.provider.local && it.accountId == profile?.accountId && it.id == profile.modelId }
        ?: ready.firstOrNull { !it.provider.local } ?: local
}

// A cloud suggestion is only a picker shortcut. Restore it only after an explicit choice.
fun Capabilities.initialModel(model: String?, account: String?): ModelInfo? {
    val local = preferred()?.takeIf { it.provider.local }
    if (localGranted && local != null) return local
    return ready().firstOrNull { it.id == model && it.accountId == account } ?: local
}

fun Capabilities.granted(model: ModelInfo) = model in ready() && if (model.provider.local) localGranted else cloudGranted

enum class Answer { Complete, Truncated, TooLarge, Empty, Cancelled, Unavailable }

suspend fun generate(prompt: Prompt, model: ModelInfo, capabilities: Capabilities?, approved: Boolean,
                     active: () -> Boolean, progress: (String) -> Unit, stream: (String) -> Unit,
                     submit: (InferenceRequest) -> Flow<InferenceEvent>): Answer {
    if (capabilities?.granted(model) != true || !model.provider.local && !approved || !active())
        return Answer.Unavailable
    val request = InferenceRequest(Target.Model(model.accountId, model.id), listOf(Part.Text(prompt.body)),
        if (model.provider.local) Privacy.LOCAL_ONLY else Privacy.ALLOW_CLOUD, prompt.output)
    val text = StringBuilder()
    var result: Answer? = null
    currentCoroutineContext().ensureActive()
    submit(request).collect { event ->
        currentCoroutineContext().ensureActive()
        if (result != null) return@collect
        check(active())
        when (event) {
            is InferenceEvent.Queued -> progress(when {
                event.ahead == 0 -> "Waiting for the model to start…"
                model.provider.local -> "Waiting for another on-device AI request to finish…"
                else -> "Waiting for another cloud request to finish…"
            })
            is InferenceEvent.Started -> {
                check(event.route.local == model.provider.local && event.route.modelId == model.id)
                progress("Starting ${model.label}…")
            }
            is InferenceEvent.Progress -> if (event.stage.isNotBlank()) progress(event.stage)
            is InferenceEvent.Delta -> {
                check(event.text.length <= 64_000 - text.length)
                if (event.text.isNotEmpty()) {
                    progress("Writing answer…")
                    stream(text.append(event.text).toString())
                }
            }
            is InferenceEvent.Completed -> result = when (event.finishReason) {
                FinishReason.STOP -> if (text.isBlank()) Answer.Empty else Answer.Complete
                FinishReason.LENGTH -> if (text.isBlank()) Answer.Empty else Answer.Truncated
                FinishReason.CANCELLED -> Answer.Cancelled
                else -> Answer.Unavailable
            }
            is InferenceEvent.Cancelled -> result = Answer.Cancelled
            is InferenceEvent.Failed -> result = if (event.error.code == InferenceErrorCode.CONTEXT_TOO_LARGE)
                Answer.TooLarge else Answer.Unavailable
            else -> Unit
        }
    }
    return if (active()) result ?: Answer.Unavailable else Answer.Cancelled
}
