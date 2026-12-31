package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import android.util.Log
import dev.mandel.layer.client.inference.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.selects.select

/** Private PCM only. No playback, fallback or changes to failure policy. */
internal interface SpeculativeSpeech {
    suspend fun synthesizePrivate(text: String, emit: suspend (ByteArray) -> Unit)
}

class LayerTtsSynthesizer internal constructor(
    private val synthesize: (LiveTtsRequest) -> Flow<LiveTtsEvent>,
    private val fallback: Lazy<SpeechSynthesizer>,
    private val voiceRate: Float = 1f,
    private val speakerId: Int = 3,
    private val numSteps: Int = 6,
    private val firstAudioTimeoutMs: Long = 1_500L,
    private val readyTimeoutMs: Long = if (firstAudioTimeoutMs < 500L) firstAudioTimeoutMs else 4_000L,
    private val speech: ApprovedSpeech = ApprovedSpeech(null),
    private val ttsProtocolVersion: Int = InferenceWire.TTS_PROTOCOL_VERSION,
    private val duplicateReference: (() -> ParcelFileDescriptor)? = null,
    private val allowFallback: Boolean = true,
    private val onFallback: () -> Unit = {},
    private val createPipe: () -> Array<ParcelFileDescriptor> = { ParcelFileDescriptor.createPipe() },
) : SpeechSynthesizer, SpeculativeSpeech {
    constructor(
        inference: LayerInference, fallback: Lazy<SpeechSynthesizer>, voiceRate: Float = 1f,
        speech: ApprovedSpeech, ttsProtocolVersion: Int,
        duplicateReference: (() -> ParcelFileDescriptor)? = null,
        allowFallback: Boolean = true, onFallback: () -> Unit = {},
    ) : this({ inference.synthesizeSpeech(it) }, fallback, voiceRate, speech = speech,
        ttsProtocolVersion = ttsProtocolVersion, duplicateReference = duplicateReference,
        allowFallback = allowFallback, onFallback = onFallback)

    private val effectiveSpeed = (1.25f * voiceRate).coerceIn(0.5f, 2f)
    @Volatile private var useFallbackOnly = false
    @Volatile var usedFallback = false
        private set
    private var failures = 0

    /** Preview streams to the owner's player without ever consulting Android TTS. */
    internal suspend fun preview(text: String, play: suspend (ByteArray) -> Unit) {
        check(!allowFallback)
        request(text, false, offer = play)
    }

    override suspend fun synthesizePrivate(text: String, emit: suspend (ByteArray) -> Unit) {
        if (useFallbackOnly) return
        for (part in segments(text)) request(part, false, speculative = true, offer = emit)
    }

    private fun segments(text: String) = sequence {
        var start = 0
        while (text.length - start > LiveTtsWire.MAX_TEXT_CHARS) {
            val limit = start + LiveTtsWire.MAX_TEXT_CHARS
            val end = (limit downTo start + 1).firstOrNull { text[it].isWhitespace() }
                ?: if (text[limit].isLowSurrogate()) limit - 1 else limit
            val part = text.substring(start, end)
            if (part.isNotBlank()) yield(part)
            start = end
            while (start < text.length && text[start].isWhitespace()) start++
        }
        if (start < text.length) yield(text.substring(start))
    }

    private suspend fun request(text: String, warm: Boolean, speculative: Boolean = false, offer: suspend (ByteArray) -> Unit) = coroutineScope {
        check(ttsProtocolVersion >= InferenceWire.TTS_PROTOCOL_VERSION) { "Update Layer for explicit voice selection." }
        val pipe = createPipe()
        val ready = CompletableDeferred<Unit>()
        val first = CompletableDeferred<Unit>()
        try {
            val terminal = async(Dispatchers.IO) {
                try {
                    val reference = if (speech.voice == LiveTtsVoice.REFERENCE) checkNotNull(duplicateReference).invoke() else null
                    reference.use {
                        synthesize(LiveTtsRequest(pipe[1], text, modelId = speech.modelId, speakerId = speakerId,
                            speed = effectiveSpeed, numSteps = numSteps, warmUp = warm, voice = speech.voice,
                            savedVoiceId = speech.savedVoiceId, referencePcm16kFd = reference))
                            .onEach { if (it is LiveTtsEvent.Ready) ready.complete(Unit) }
                            .first { it !is LiveTtsEvent.Ready }
                    }
                } finally {
                    ready.complete(Unit)
                    pipe[1].close()
                }
            }
            val reader = async(Dispatchers.IO) {
                ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { input ->
                    val buffer = ByteArray(8192)
                    var carry = 0
                    var total = 0L
                    while (true) {
                        ensureActive()
                        val n = input.read(buffer, carry, buffer.size - carry)
                        if (n < 0) break
                        ensureActive()
                        total += n
                        val aligned = (carry + n) and -2
                        if (aligned > 0) {
                            offer(buffer.copyOf(aligned))
                            first.complete(Unit)
                        }
                        carry = (carry + n) % 2
                        if (carry != 0) buffer[0] = buffer[aligned]
                    }
                    total
                }
            }
            val done = async {
                when (val event = terminal.await()) {
                    is LiveTtsEvent.Completed -> {
                        val bytes = reader.await()
                        check(bytes % 2 == 0L && bytes / 2 == event.samples && (warm || bytes > 0)) {
                            "Incomplete Layer TTS stream (bytes=$bytes expectedSamples=${event.samples} warm=$warm)"
                        }
                    }
                    is LiveTtsEvent.Failed -> {
                        Log.w("HelmCall", "Layer TTS failed code=${event.error.code} msg=${event.error.message}")
                        if (!speculative && event.error.code in permanent) useFallbackOnly = true
                        error(event.error.message)
                    }
                    LiveTtsEvent.Cancelled -> error("Layer synthesis cancelled")
                    is LiveTtsEvent.Ready -> error("Expected terminal synthesis event")
                }
            }
            if (!warm) {
                // Separate model load/admission wait (readyTimeoutMs) from post-Ready first-audio deadline.
                val gotReadyOrAudio = withTimeoutOrNull(readyTimeoutMs) {
                    select {
                        ready.onAwait { true }
                        first.onAwait { true }
                        done.onAwait { true }
                    }
                }
                check(gotReadyOrAudio == true) { "Timed out waiting for Layer TTS model ready" }
                if (!first.isCompleted && !done.isCompleted) {
                    val started = withTimeoutOrNull(firstAudioTimeoutMs) {
                        select {
                            first.onAwait { true }
                            done.onAwait { true }
                        }
                    }
                    check(started == true) { "Timed out waiting for speech" }
                }
            }
            done.await()
        } finally {
            pipe.forEach { runCatching { it.close() } }
        }
    }

    override suspend fun warmUp() {
        if (!useFallbackOnly) {
            try {
                request("", true) {}
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Transient warm-up failures should not disable the first real request.
            }
        }
        currentCoroutineContext().ensureActive()
        if (allowFallback && useFallbackOnly) fallback.value.warmUp()
    }

    override suspend fun speakToSink(
        text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (generation != sink.generation || text.isBlank()) return false
        var offered = false
        if (!useFallbackOnly) {
            try {
                for (part in segments(text)) {
                    if (generation != sink.generation) return false
                    request(part, false) { bytes ->
                        sink.offerPcm(generation, itemId, bytes)
                        offered = true
                    }
                }
                currentCoroutineContext().ensureActive()
                failures = 0
                return sink.offer(AudioChunk(generation, itemId, pcm16k = ByteArray(0), endOfTurn = true)) == generation
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (generation != sink.generation) return false
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (generation != sink.generation) return false
                Log.w("HelmCall", "Layer TTS attempt failed (failures=${failures + 1}, offered=$offered): ${e.message}")
                if (++failures >= 2) {
                    useFallbackOnly = true
                    Log.w("HelmCall", "Latching Android TTS fallback after $failures Layer TTS failures")
                }
                if (offered) return false
            }
        }
        if (!allowFallback) return false
        usedFallback = true
        onFallback()
        return fallback.value.speakToSink(text, generation, itemId, sink)
    }

    override fun close() {
        if (fallback.isInitialized()) fallback.value.close()
    }

    private companion object {
        val permanent = setOf(InferenceErrorCode.MODEL_MISSING, InferenceErrorCode.ACCESS_REQUIRED,
            InferenceErrorCode.VERSION_UNSUPPORTED, InferenceErrorCode.LAYER_UNAVAILABLE)
    }
}
