package dev.mandel.layer.scroll.ai

import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** A per-image selection. A cloud choice must never become the default for other images. */
data class ExplanationModel(val id: String, val label: String)

sealed interface AiDescribeState {
    val model: ExplanationModel? get() = null
    val active: Boolean get() = this is Checking || this is Streaming || this is Downloading

    data class Checking(
        val label: String = "Analyzing image…",
        override val model: ExplanationModel? = null,
    ) : AiDescribeState
    data class Downloadable(val backend: AiBackend) : AiDescribeState
    data class Downloading(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val startedAtMs: Long = System.currentTimeMillis(),
        val lastProgressAtMs: Long = startedAtMs,
        val backend: AiBackend = AiBackend.PROMPT,
    ) : AiDescribeState
    data class Streaming(
        val partialText: String,
        val backend: AiBackend,
        val routeLabel: String = backend.label,
        override val model: ExplanationModel? = null,
    ) : AiDescribeState
    data class Ready(
        val text: String,
        val backend: AiBackend,
        val routeLabel: String = backend.label,
        override val model: ExplanationModel? = null,
    ) : AiDescribeState
    data class Unavailable(val reason: String) : AiDescribeState
    data class Error(
        val message: String,
        val openLayerSettings: Boolean = false,
        override val model: ExplanationModel? = null,
    ) : AiDescribeState
}

/** Progress can arrive between deltas. Once text starts, keep it visible until the terminal event. */
internal fun layerExplanation(label: String, events: Flow<InferenceEvent>): Flow<AiDescribeState> = flow {
    var routeLabel = label
    val acc = StringBuilder()
    events.collect { ev ->
        when (ev) {
            is InferenceEvent.Queued -> emit(AiDescribeState.Checking("Waiting for $label…"))
            is InferenceEvent.Started -> {
                routeLabel = ev.route.displayName
                emit(AiDescribeState.Checking("Running $routeLabel…"))
            }
            is InferenceEvent.Progress -> if (acc.isEmpty()) {
                emit(AiDescribeState.Checking(ev.stage.ifBlank { "Running $routeLabel…" }))
            }
            is InferenceEvent.Delta -> {
                if (ev.text.isNotEmpty()) {
                    acc.append(ev.text)
                    emit(AiDescribeState.Streaming(acc.toString(), AiBackend.LAYER, routeLabel))
                }
            }
            is InferenceEvent.Completed -> {
                val finalText = acc.toString().trim()
                if (finalText.isBlank()) {
                    emit(AiDescribeState.Error("$routeLabel returned an empty explanation."))
                } else {
                    emit(AiDescribeState.Ready(finalText, AiBackend.LAYER, routeLabel))
                }
            }
            is InferenceEvent.Failed -> {
                val needsSettings = ev.error.code == InferenceErrorCode.ACCESS_REQUIRED ||
                    ev.error.code == InferenceErrorCode.MODEL_MISSING ||
                    ev.error.code == InferenceErrorCode.SIGN_IN_REQUIRED
                emit(AiDescribeState.Error(ev.error.message, openLayerSettings = needsSettings))
            }
            InferenceEvent.Cancelled -> emit(AiDescribeState.Error("Explanation stopped."))
            // Only conversations with tools have these.
            is InferenceEvent.Thinking, is InferenceEvent.ToolDelta, is InferenceEvent.ToolCall, is InferenceEvent.Carry -> Unit
        }
    }
}
