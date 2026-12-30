package dev.mandel.layer.client.inference

import android.os.ParcelFileDescriptor

enum class LiveTtsVoice(val wire: String) {
    BUILT_IN("built_in"), SAVED_CLONE("saved_clone"), REFERENCE("reference")
}

/** Write end of a mono, signed little-endian 16-bit PCM pipe at 16 kHz. */
data class LiveTtsRequest(
    val pcm16kFd: ParcelFileDescriptor,
    val text: String,
    val modelId: String? = null,
    val speakerId: Int = 3,
    val speed: Float = 1.25f,
    val numSteps: Int = 6,
    val language: String = "en",
    val warmUp: Boolean = false,
    val voice: LiveTtsVoice = LiveTtsVoice.BUILT_IN,
    val savedVoiceId: String? = null,
    val referencePcm16kFd: ParcelFileDescriptor? = null,
)

sealed interface LiveTtsEvent {
    data class Ready(val modelId: String, val modelLabel: String, val sampleRateHz: Int = 16_000) : LiveTtsEvent
    data class Completed(val samples: Long, val synthMs: Long) : LiveTtsEvent
    data class Failed(val error: InferenceError) : LiveTtsEvent
    data object Cancelled : LiveTtsEvent
}
