package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.LiveAsrEvent
import dev.mandel.layer.client.inference.LiveAsrRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface ConversationDriver : AutoCloseable {
    val capabilities: DriverCapabilities
    val driverState: StateFlow<DriverState>
    val events: Flow<DriverEvent>
    suspend fun start(brief: CallBrief, history: List<TranscriptEntry> = emptyList())
    fun onRemoteAudio(pcm16kFrame: ByteArray)
    suspend fun stopReplies() {}
    suspend fun finishRemoteInput(timeoutMs: Long = 2_000L) {}
    suspend fun note(text: String, urgency: Urgency)
    suspend fun resolve(requestId: String, resultText: String, urgency: Urgency)
    suspend fun setPhase(phase: CallPhase)
    override fun close()
}

fun interface LiveSpeechSource {
    fun listen(pcm16kFd: ParcelFileDescriptor): Flow<LiveAsrEvent>
}

data class LiveAsrProfile(
    val speculativeSilenceMs: Long, val fastCommitSilenceMs: Long,
    val commitSilenceMs: Long, val extendedSilenceMs: Long,
) {
    companion object {
        val FAST_VOICE = LiveAsrProfile(64L, 250L, 400L, 800L)
        val DIRECT = LiveAsrProfile(200L, 400L, 600L, 950L)
        val PEER = LiveAsrProfile(250L, 550L, 700L, 950L)
    }
}

class LayerLiveSpeechSource(
    private val inference: LayerInference, private val profile: LiveAsrProfile = LiveAsrProfile.FAST_VOICE,
) : LiveSpeechSource {
    override fun listen(pcm16kFd: ParcelFileDescriptor) =
        inference.liveTranscribe(
            LiveAsrRequest(
                pcm16kFd = pcm16kFd,
                speculativeSilenceMs = profile.speculativeSilenceMs,
                fastCommitSilenceMs = profile.fastCommitSilenceMs,
                commitSilenceMs = profile.commitSilenceMs,
                extendedSilenceMs = profile.extendedSilenceMs,
            ),
        )
}

data class CallLlmRequest(
    val brief: CallBrief, val history: List<TranscriptEntry>, val phase: CallPhase,
    val text: String, val speculative: Boolean,
)

/** The client emits text deltas, including bracket directives, in order. */
fun interface CallLlmClient {
    fun stream(request: CallLlmRequest): Flow<String>
}
