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
    suspend fun finishRemoteInput(timeoutMs: Long = 2_000L) {}
    suspend fun note(text: String, urgency: Urgency)
    suspend fun resolve(requestId: String, resultText: String, urgency: Urgency)
    suspend fun setPhase(phase: CallPhase)
    override fun close()
}

fun interface LiveSpeechSource {
    fun listen(pcm16kFd: ParcelFileDescriptor): Flow<LiveAsrEvent>
}

class LayerLiveSpeechSource(private val inference: LayerInference) : LiveSpeechSource {
    override fun listen(pcm16kFd: ParcelFileDescriptor) =
        inference.liveTranscribe(
            LiveAsrRequest(
                pcm16kFd = pcm16kFd,
                speculativeSilenceMs = 250L,
                fastCommitSilenceMs = 550L,
                commitSilenceMs = 700L,
                extendedSilenceMs = 950L,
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
