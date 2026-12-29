package dev.mandel.layer.client.inference

import android.os.ParcelFileDescriptor

/** One stream of mono, signed little-endian 16-bit PCM at 16 kHz. */
data class LiveAsrRequest(
    val pcm16kFd: ParcelFileDescriptor,
    val sampleRateHz: Int = 16_000,
    val modelId: String? = null,
    val language: String = "en",
    val vadThreshold: Float = 0.5f,
    val partialIntervalMs: Long = 1_000L,
    val speculativeSilenceMs: Long = 200L,
    val commitSilenceMs: Long = 500L,
    val extendedSilenceMs: Long = 800L,
    val fastCommitSilenceMs: Long = 300L,
    val maxUtteranceMs: Long = 20_000L,
)

/** Times are relative to the start of the PCM stream. SpeechEnd ends one utterance only. */
sealed interface LiveAsrEvent {
    data class Ready(val modelId: String, val modelLabel: String) : LiveAsrEvent
    data class SpeechStart(val utteranceId: Long, val atMs: Long) : LiveAsrEvent
    data class Partial(
        val utteranceId: Long,
        val rev: Int,
        val text: String,
        val atMs: Long,
    ) : LiveAsrEvent
    data class Speculative(
        val utteranceId: Long,
        val rev: Int,
        val text: String,
        val atMs: Long,
    ) : LiveAsrEvent
    data class Final(
        val utteranceId: Long,
        val rev: Int,
        val text: String,
        val startMs: Long,
        val endMs: Long,
        val decodeMs: Long,
    ) : LiveAsrEvent
    data class SpeechEnd(val utteranceId: Long, val atMs: Long) : LiveAsrEvent
    data class Failed(val error: InferenceError) : LiveAsrEvent
    data object Cancelled : LiveAsrEvent
}
