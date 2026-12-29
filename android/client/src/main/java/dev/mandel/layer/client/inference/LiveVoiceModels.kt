package dev.mandel.layer.client.inference

import android.os.ParcelFileDescriptor

data class LiveVoiceRequest(
    val providerKind: String,
    val model: String = "",
    val voice: String = "",
    val instructions: String = "",
    val optionsJson: String = "{}",
    val channelFd: ParcelFileDescriptor,
)

sealed interface LiveVoiceEvent {
    data class Ready(val sessionId: String, val model: String, val voice: String) : LiveVoiceEvent
    data class TranscriptDelta(
        val utteranceId: String,
        val rev: Int,
        val speaker: String,
        val text: String,
        val status: String,
        val atMs: Long,
    ) : LiveVoiceEvent
    data class DelegationRequested(
        val requestId: String,
        val kind: String,
        val summary: String,
        val argsJson: String,
    ) : LiveVoiceEvent
    data class ToolCancelled(val requestIds: List<String>) : LiveVoiceEvent
    data class ResumptionToken(val token: String) : LiveVoiceEvent {
        override fun toString() = "ResumptionToken(redacted)"
    }
    data class Reconnecting(val reason: String) : LiveVoiceEvent
    data class Failed(val error: InferenceError) : LiveVoiceEvent
    data class Closed(val reason: String) : LiveVoiceEvent
}
