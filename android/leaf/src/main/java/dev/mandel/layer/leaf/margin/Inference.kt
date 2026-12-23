package dev.mandel.layer.leaf.margin

import dev.mandel.layer.client.inference.*
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.leaf.core.Prompt
import dev.mandel.layer.leaf.core.cited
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

sealed interface Answer {
    data class Cited(val text: String) : Answer
    data object Shorten : Answer
    data object Rejected : Answer
    data object Unavailable : Answer
}

suspend fun generate(prompt: Prompt, model: ModelInfo, capabilities: Capabilities?, approved: Boolean,
                     active: () -> Boolean, progress: (String) -> Unit,
                     submit: (InferenceRequest) -> Flow<InferenceEvent>): Answer {
    if (capabilities?.granted(model) != true || !model.provider.local && !approved || !active())
        return Answer.Unavailable
    val request = InferenceRequest(Target.Model(model.accountId, model.id), listOf(Part.Text(prompt.body)),
        if (model.provider.local) Privacy.LOCAL_ONLY else Privacy.ALLOW_CLOUD, prompt.output)
    val text = StringBuilder()
    var result: Answer = Answer.Unavailable
    currentCoroutineContext().ensureActive()
    submit(request).collect { event ->
        currentCoroutineContext().ensureActive()
        check(active())
        when (event) {
            is InferenceEvent.Queued -> progress("Queued · ${event.ahead} ahead")
            is InferenceEvent.Started -> {
                check(event.route.local == model.provider.local && event.route.modelId == model.id)
                progress("Reading excerpts…")
            }
            is InferenceEvent.Progress -> progress("Working…")
            is InferenceEvent.Delta -> { check(text.length < 64000); text.append(event.text) }
            is InferenceEvent.Completed -> result = if (event.finishReason == FinishReason.STOP && prompt.cited(text.toString()))
                Answer.Cited(text.toString()) else Answer.Rejected
            is InferenceEvent.Failed -> result = if (event.error.code == InferenceErrorCode.CONTEXT_TOO_LARGE)
                Answer.Shorten else Answer.Unavailable
            else -> Unit
        }
    }
    return if (active()) result else Answer.Unavailable
}
