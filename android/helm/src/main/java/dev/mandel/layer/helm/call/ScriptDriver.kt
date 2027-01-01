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

data class SayResult(val ok: Boolean, val interrupted: Boolean, val spokenText: String, val reason: String? = null)

open class ScriptDriver(
    private val source: LiveSpeechSource,
    protected val synth: SpeechSynthesizer,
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
    // When remote wakes are off, keep a bounded buffer so passive listen-only sessions never grow unboundedly.
    private val results = if (wakeOnRemoteFinal) Channel<Pair<Long, String>>(Channel.RENDEZVOUS)
        else Channel(64, BufferOverflow.DROP_OLDEST)
    private val playback = Mutex()
    private var pipe: Array<ParcelFileDescriptor>? = null
    protected lateinit var brief: CallBrief
    protected val entries = mutableListOf<TranscriptEntry>()
    protected var phase = CallPhase.HUMAN
    @Volatile private var streamStartedAt = 0L
    protected var remoteSpeaking = false
    private var dtmfActive = false
    private var promptDuringDtmf: LiveAsrEvent.Final? = null
    @Volatile private var remoteFinalSeq = 0L
    private var lastInterruptedSpoken: String? = null
    private var interruptedAwaitingFinal = false
    fun currentRemoteSeq() = remoteFinalSeq

    private class SpokenItem(val entry: TranscriptEntry, val startMs: Double) {
        var endMs: Double? = null
        var spokenText = ""
    }
    private val queued = mutableListOf<SpokenItem>()
    private var speechGeneration = 0L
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
        streamStartedAt = 0L
        pipe = pair
        scope.launch(Dispatchers.IO) {
            ParcelFileDescriptor.AutoCloseOutputStream(pair[1]).use { out ->
                for (frame in frames) out.write(frame)
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { synth.warmUp() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Best effort. Real synthesis reports errors. */ }
        }
        asrJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.listen(pair[0]).collect { event ->
                when (event) {
                    is LiveAsrEvent.Ready -> transition(DriverState.READY)
                    is LiveAsrEvent.Failed -> fail(event.error.toString())
                    LiveAsrEvent.Cancelled -> fail("Transcription cancelled")
                    is LiveAsrEvent.SpeechStart -> {
                        remoteSpeaking = true
                        if (!dtmfActive) {
                            interrupt(InterruptReason.BARGE_IN)
                            publish(DriverEvent.SpeechStarted(sink.generation))
                        }
                    }
                    is LiveAsrEvent.Partial -> remote(event.utteranceId, event.rev, event.text, event.atMs, false)
                    is LiveAsrEvent.SpeechEnd -> remoteSpeaking = false
                    is LiveAsrEvent.Final -> {
                        remoteSpeaking = false
                        if (event.text.isNotBlank()) remoteFinalSeq++
                        remote(event.utteranceId, event.rev, event.text, event.endMs, true)
                    }
                    else -> Unit
                }
                // A Cascade final can replace the current reply. Let queued tones finish first.
                if (dtmfActive && event is LiveAsrEvent.Final && event.text.isNotBlank())
                    promptDuringDtmf = event
                else if (!finishingInput) onAsr(event)
            }
            if (output.subscriptionCount.value > 0) output.emit(null) else flushed.complete(Unit)
        }
        Unit
    }

    protected var stopping = false
    override suspend fun stopReplies() = withContext(serial) {
        stopping = true
        finishingInput = true
        while (queued.lastOrNull()?.let { it.endMs == null } == true) delay(10)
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

    override fun onRemoteAudio(pcm16kFrame: ByteArray) {
        if (streamStartedAt == 0L) streamStartedAt = System.currentTimeMillis()
        frames.trySend(pcm16kFrame.copyOf())
    }
    protected open fun onAsr(event: LiveAsrEvent) {}

    private fun remote(id: Long, rev: Int, text: String, time: Long, final: Boolean) {
        val start = streamStartedAt.takeUnless { it == 0L } ?: System.currentTimeMillis()
        transcript(TranscriptEntry("remote-$id", rev, TranscriptSpeaker.REMOTE, text,
            if (final) TranscriptStatus.FINAL else TranscriptStatus.PARTIAL, start + time))
    }

    protected fun transcript(entry: TranscriptEntry) {
        if (entry.status != TranscriptStatus.PARTIAL) entries.add(entry)
        val delivered = entry.speaker == TranscriptSpeaker.REMOTE && entry.status == TranscriptStatus.FINAL &&
            entry.text.isNotBlank() && results.trySend(remoteFinalSeq to entry.text).isSuccess
        val cut = if (entry.speaker == TranscriptSpeaker.REMOTE && entry.status == TranscriptStatus.FINAL &&
            interruptedAwaitingFinal) {
            interruptedAwaitingFinal = false
            lastInterruptedSpoken.also { lastInterruptedSpoken = null }
        } else null
        publish(DriverEvent.TranscriptDelta(entry, delivered, cut))
    }

    protected fun entry(text: String, speaker: TranscriptSpeaker) = TranscriptEntry(
        UUID.randomUUID().toString(), 0, speaker, text, TranscriptStatus.FINAL, System.currentTimeMillis(),
    )

    suspend fun listen(timeoutMs: Long): String? = listenWithSequence(timeoutMs)?.second

    internal suspend fun listenWithSequence(timeoutMs: Long) = withTimeoutOrNull(timeoutMs) {
        results.receiveCatching().getOrNull()
    }

    // One sink item gives adjacent clauses a shared playback clock.
    private fun enqueueSpeech(text: String): SpokenItem {
        if (queued.isEmpty()) speechGeneration = sink.generation
        val item = SpokenItem(entry(text, TranscriptSpeaker.AGENT), queued.lastOrNull()?.endMs ?: 0.0)
        queued.add(item)
        transcript(item.entry.copy(status = TranscriptStatus.PARTIAL))
        return item
    }

    protected suspend fun queueClause(text: String, pcm: Channel<ByteArray>?, firstPcm: (() -> Unit)?) =
        synthesize(enqueueSpeech(text), pcm, firstPcm)

    private suspend fun synthesize(item: SpokenItem, pcm: Channel<ByteArray>? = null, firstPcm: (() -> Unit)? = null) {
        val id = queued.first().entry.utteranceId
        val generation = speechGeneration
        var streamed = false
        if (pcm != null) {
            for (bytes in pcm) {
                currentCoroutineContext().ensureActive()
                sink.offerPcm(generation, id, bytes)
                streamed = true
            }
        }
        // A private attempt that yielded no audio may use normal fallback only after commit.
        val ok = if (streamed) {
            sink.offer(AudioChunk(generation, id, pcm16k = byteArrayOf(), endOfTurn = true)) == generation
        } else {
            sink.onFirstPcm = firstPcm
            try { synth.speakToSink(item.entry.text, generation, id, sink) }
            finally { if (sink.onFirstPcm === firstPcm) sink.onFirstPcm = null }
        }
        currentCoroutineContext().ensureActive()
        check(ok && generation == sink.generation) { "TTS failed" }
        item.endMs = sink.offeredMs(id)
    }

    protected suspend fun drainSpeech(): Boolean {
        if (queued.isEmpty()) return true
        val receipt = sink.awaitDrained(speechGeneration)
        if (receipt.truncated || speechGeneration != sink.generation) {
            finishSpeech(receipt, true)
            return false
        }
        finishSpeech(receipt, false)
        return true
    }

    private fun finishSpeech(receipt: PlaybackReceipt, cut: Boolean, offered: Double = 0.0) {
        val played = if (receipt.itemId == queued.firstOrNull()?.entry?.utteranceId) receipt.playedMs else 0L
        for (item in queued) {
            val end = item.endMs ?: offered
            val duration = (end - item.startMs).coerceAtLeast(0.0)
            val heard = (played - item.startMs).coerceIn(0.0, duration)
            val complete = !cut || (duration > 0 && item.endMs != null && heard >= kotlin.math.floor(duration))
            val fraction = if (duration > 0) heard / duration else 0.0
            val text = item.entry.text
            item.spokenText = if (complete) text else text.take((text.length * fraction).toInt())
            transcript(if (complete) item.entry.copy(rev = 1) else item.entry.copy(
                rev = 1, status = TranscriptStatus.INTERRUPTED, text = item.spokenText,
                metaJson = """{"playedMs":${heard.toLong()},"spokenFraction":$fraction}"""))
            if (!complete && receipt.reason == InterruptReason.BARGE_IN && !interruptedAwaitingFinal) {
                lastInterruptedSpoken = item.spokenText
                interruptedAwaitingFinal = true
            }
        }
        queued.clear()
        if (receipt.itemId != null) publish(DriverEvent.PlaybackFinished(receipt))
    }

    protected open fun interrupt(reason: InterruptReason) {
        val duration = queued.firstOrNull()?.let { sink.offeredMs(it.entry.utteranceId) } ?: 0.0
        val receipt = sink.cut(reason)
        speechJob?.cancel()
        finishSpeech(receipt, true, duration)
    }

    suspend fun say(text: String, expectedRemoteSeq: Long? = null): SayResult = withContext(serial) {
        playback.withLock {
            if (stopping) return@withLock SayResult(false, false, "", "duration_limit")
            if (remoteSpeaking || (expectedRemoteSeq != null && remoteFinalSeq > expectedRemoteSeq)) {
                if (remoteSpeaking && !interruptedAwaitingFinal) {
                    lastInterruptedSpoken = ""
                    interruptedAwaitingFinal = true
                }
                return@withLock SayResult(false, true, "", "stale_or_remote_speaking")
            }
            val item = enqueueSpeech(text)
            val generation = speechGeneration
            val job = scope.async {
                synthesize(item)
                drainSpeech()
            }
            speechJob = job
            try {
                if (job.await()) SayResult(true, false, text)
                else SayResult(true, true, item.spokenText)
            } catch (e: Exception) {
                val interrupted = generation != sink.generation
                if (item in queued) interrupt(if (interrupted) InterruptReason.REPLACED else InterruptReason.ERROR)
                currentCoroutineContext().ensureActive()
                if (interrupted) SayResult(true, true, item.spokenText)
                else SayResult(false, false, "", "tts_failed")
            } finally {
                job.cancel()
                speechJob = null
            }
        }
    }

    suspend fun sendDtmf(digits: String) { sendDtmfWithReceipt(digits) }

    internal suspend fun sendDtmfWithReceipt(digits: String) = withContext(serial) {
        playback.withLock {
            check(!stopping)
            val generation = sink.generation
            val chunk = AudioChunk(generation, UUID.randomUUID().toString(), pcm16k = DtmfGenerator.generate(digits), endOfTurn = true)
            transcript(entry("DTMF $digits", TranscriptSpeaker.TOOL))
            promptDuringDtmf = null
            dtmfActive = true
            val receipt = try {
                sink.offer(chunk)
                sink.awaitDrained(generation).also { publish(DriverEvent.PlaybackFinished(it)) }
            } finally {
                dtmfActive = false
            }
            val prompt = promptDuringDtmf
            promptDuringDtmf = null
            if (prompt != null && !finishingInput && generation == sink.generation) onAsr(prompt)
            receipt
        }
    }

    /** Plays [TestSignal]. Its echo or a voicemail greeting must not cut it short, but the owner still can. */
    internal suspend fun testTone(): SayResult = withContext(serial) {
        playback.withLock {
            check(!stopping)
            val generation = sink.generation
            transcript(entry("Audio test: 440 Hz, 1 kHz, sweep, then \"${TestSignal.SENTENCE}\"", TranscriptSpeaker.TOOL))
            promptDuringDtmf = null
            dtmfActive = true
            try {
                sink.offer(AudioChunk(generation, UUID.randomUUID().toString(), pcm16k = TestSignal.pcm, endOfTurn = true))
                val spoken = synth.speakToSink(TestSignal.SENTENCE, generation, UUID.randomUUID().toString(), sink)
                val receipt = sink.awaitDrained(generation)
                publish(DriverEvent.PlaybackFinished(receipt))
                when {
                    receipt.truncated -> SayResult(true, true, "")
                    !spoken -> SayResult(false, false, "", "tts_failed")
                    else -> SayResult(true, false, TestSignal.SENTENCE)
                }
            } finally {
                dtmfActive = false
                promptDuringDtmf = null
            }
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

    internal suspend fun cutForHangup(): List<TranscriptEntry> = withContext(serial) {
        if (queued.isEmpty()) return@withContext emptyList()
        val before = entries.size
        interrupt(InterruptReason.HANGUP)
        entries.drop(before)
    }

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
