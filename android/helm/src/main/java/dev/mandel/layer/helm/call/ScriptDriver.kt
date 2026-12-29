package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.LiveAsrEvent
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

open class ScriptDriver(
    private val source: LiveSpeechSource,
    private val synth: SpeechSynthesizer,
    protected val sink: InterruptibleAudioSink,
    wakeOnRemoteFinal: Boolean = true,
) : ConversationDriver {
    override val capabilities = DriverCapabilities(true, false, false, true)
    private val state = MutableStateFlow(DriverState.IDLE)
    override val driverState: StateFlow<DriverState> = state
    protected val serial = Dispatchers.Default.limitedParallelism(1)
    protected val scope = CoroutineScope(SupervisorJob() + serial + CoroutineExceptionHandler { _, error ->
        fail(error.message ?: "Driver failed")
    })
    private val output = MutableSharedFlow<DriverEvent?>(extraBufferCapacity = 256)
    private var asrJob: Job? = null
    private val flushed = CompletableDeferred<Unit>()
    // The manager collects serially. Passing the EOF marker means it has saved all preceding deltas.
    override val events: Flow<DriverEvent> = output.transform { event ->
        if (event == null) flushed.complete(Unit) else emit(event)
    }
    private val frames = Channel<ByteArray>(50, BufferOverflow.DROP_OLDEST)
    // A rendezvous makes the decision at ASR arrival, even if persistence lags.
    private val results = Channel<String>(if (wakeOnRemoteFinal) Channel.RENDEZVOUS else Channel.UNLIMITED)
    private val playback = Mutex()
    private var pipe: Array<ParcelFileDescriptor>? = null
    protected lateinit var brief: CallBrief
    protected val entries = mutableListOf<TranscriptEntry>()
    protected var phase = CallPhase.HUMAN
    private var streamStartedAt = 0L
    private var speaking: TranscriptEntry? = null
    private var speechJob: Job? = null

    protected fun publish(event: DriverEvent) {
        // Queue a suspended emission immediately so a following EOF marker cannot overtake it.
        if (!output.tryEmit(event)) scope.launch(start = CoroutineStart.UNDISPATCHED) { output.emit(event) }
    }

    private fun transition(next: DriverState, detail: String = "") {
        state.value = next
        publish(DriverEvent.DriverStateChanged(next, detail))
    }

    private fun fail(detail: String) {
        if (state.value == DriverState.CLOSED) return
        interrupt(InterruptReason.ERROR)
        transition(DriverState.FAILED, detail)
        publish(DriverEvent.Error(detail, true))
        results.close()
        scope.cancel()
    }

    override suspend fun start(brief: CallBrief, history: List<TranscriptEntry>) = withContext(serial) {
        check(state.value == DriverState.IDLE)
        this@ScriptDriver.brief = brief
        entries.addAll(history)
        phase = brief.initialPhase
        transition(DriverState.CONNECTING)
        val pair = ParcelFileDescriptor.createPipe()
        streamStartedAt = System.currentTimeMillis()
        pipe = pair
        scope.launch(Dispatchers.IO) {
            ParcelFileDescriptor.AutoCloseOutputStream(pair[1]).use { out ->
                for (frame in frames) out.write(frame)
            }
        }
        asrJob = scope.launch {
            source.listen(pair[0]).collect { event ->
                when (event) {
                    is LiveAsrEvent.Ready -> transition(DriverState.READY)
                    is LiveAsrEvent.Failed -> fail(event.error.toString())
                    LiveAsrEvent.Cancelled -> fail("Transcription cancelled")
                    is LiveAsrEvent.SpeechStart -> {
                        interrupt(InterruptReason.BARGE_IN)
                        publish(DriverEvent.SpeechStarted)
                    }
                    is LiveAsrEvent.Partial -> remote(event.utteranceId, event.rev, event.text, event.atMs, false)
                    is LiveAsrEvent.Final -> remote(event.utteranceId, event.rev, event.text, event.endMs, true)
                    else -> Unit
                }
                if (!finishingInput) onAsr(event)
            }
            if (output.subscriptionCount.value > 0) output.emit(null) else flushed.complete(Unit)
        }
        Unit
    }

    @Volatile private var finishingInput = false

    override suspend fun finishRemoteInput(timeoutMs: Long) {
        finishingInput = true
        frames.close()
        withTimeoutOrNull(timeoutMs) {
            asrJob?.join()
            flushed.await()
        }
    }

    override fun onRemoteAudio(pcm16kFrame: ByteArray) { frames.trySend(pcm16kFrame.copyOf()) }
    protected open fun onAsr(event: LiveAsrEvent) {}

    private fun remote(id: Long, rev: Int, text: String, time: Long, final: Boolean) {
        transcript(TranscriptEntry("remote-$id", rev, TranscriptSpeaker.REMOTE, text,
            if (final) TranscriptStatus.FINAL else TranscriptStatus.PARTIAL, streamStartedAt + time))
    }

    protected fun transcript(entry: TranscriptEntry) {
        if (entry.status != TranscriptStatus.PARTIAL) entries.add(entry)
        val delivered = entry.speaker == TranscriptSpeaker.REMOTE && entry.status == TranscriptStatus.FINAL &&
            entry.text.isNotBlank() && results.trySend(entry.text).isSuccess
        publish(DriverEvent.TranscriptDelta(entry, delivered))
    }

    protected fun entry(text: String, speaker: TranscriptSpeaker) = TranscriptEntry(
        UUID.randomUUID().toString(), 0, speaker, text, TranscriptStatus.FINAL, System.currentTimeMillis(),
    )

    suspend fun listen(timeoutMs: Long): String? = withTimeoutOrNull(timeoutMs) {
        results.receiveCatching().getOrNull()
    }

    protected open fun interrupt(reason: InterruptReason) {
        val active = speaking
        val duration = active?.let { sink.offeredMs(it.utteranceId) } ?: 0.0
        val receipt = sink.cut(reason)
        speechJob?.cancel()
        speaking = null
        if (active != null) {
            val played = if (receipt.itemId == active.utteranceId) receipt.playedMs else 0L
            val fraction = if (duration > 0) (played / duration).coerceIn(0.0, 1.0) else 0.0
            transcript(active.copy(rev = 1, status = TranscriptStatus.INTERRUPTED,
                text = active.text.take((active.text.length * fraction).toInt()),
                metaJson = """{"playedMs":$played,"spokenFraction":$fraction}"""))
        }
        if (receipt.itemId != null) publish(DriverEvent.PlaybackFinished(receipt))
    }

    suspend fun say(text: String) = withContext(serial) {
        playback.withLock {
            val generation = sink.generation
            val item = entry(text, TranscriptSpeaker.AGENT)
            speaking = item
            transcript(item.copy(status = TranscriptStatus.PARTIAL))
            val job = scope.async {
                check(synth.speakToSink(text, generation, item.utteranceId, sink)) { "TTS failed" }
                sink.awaitDrained(generation)
            }
            speechJob = job
            try {
                val receipt = job.await()
                if (!receipt.truncated && sink.generation == generation) {
                    transcript(item.copy(rev = 1))
                    publish(DriverEvent.PlaybackFinished(receipt))
                }
            } catch (e: CancellationException) {
                if (generation == sink.generation) sink.cut(InterruptReason.REPLACED)
                currentCoroutineContext().ensureActive()
            } finally {
                job.cancel()
                speechJob = null
                speaking = null
            }
        }
    }

    suspend fun sendDtmf(digits: String) = withContext(serial) {
        playback.withLock {
            val generation = sink.generation
            val chunk = AudioChunk(generation, UUID.randomUUID().toString(), pcm16k = DtmfGenerator.generate(digits), endOfTurn = true)
            transcript(entry("DTMF $digits", TranscriptSpeaker.TOOL))
            sink.offer(chunk)
            publish(DriverEvent.PlaybackFinished(sink.awaitDrained(generation)))
        }
    }

    override suspend fun note(text: String, urgency: Urgency) = withContext(serial) {
        if (urgency == Urgency.INTERRUPT) interrupt(InterruptReason.REPLACED)
        // CallManager publishes supervision once for all drivers. Keep local context for Cascade.
        entries += entry(text, TranscriptSpeaker.OWNER)
    }

    override suspend fun resolve(requestId: String, resultText: String, urgency: Urgency) = withContext(serial) {
        if (urgency == Urgency.INTERRUPT) interrupt(InterruptReason.REPLACED)
        entries += entry(resultText, TranscriptSpeaker.TOOL).copy(utteranceId = requestId)
    }

    internal suspend fun takeOver() = withContext(serial) { interrupt(InterruptReason.OWNER_TAKEOVER) }

    override suspend fun setPhase(phase: CallPhase) = withContext(serial) { this@ScriptDriver.phase = phase }

    override fun close() {
        if (state.value == DriverState.CLOSED) return
        transition(DriverState.CLOSED)
        scope.cancel()
        frames.close()
        results.close()
        pipe?.forEach { runCatching { it.close() } }
        synth.close()
        sink.close()
    }
}
