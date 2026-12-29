package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

class LayerTtsSynthesizer internal constructor(
    private val synthesize: (LiveTtsRequest) -> Flow<LiveTtsEvent>,
    private val fallback: Lazy<SpeechSynthesizer>,
    private val voiceRate: Float = 1f,
    private val speakerId: Int = 3,
    private val numSteps: Int = 6,
    private val firstAudioTimeoutMs: Long = 1_500L,
    private val createPipe: () -> Array<ParcelFileDescriptor> = { ParcelFileDescriptor.createPipe() },
) : SpeechSynthesizer {
    constructor(
        inference: LayerInference, fallback: Lazy<SpeechSynthesizer>, voiceRate: Float = 1f,
        speakerId: Int = 3, numSteps: Int = 6,
    ) : this({ inference.synthesizeSpeech(it) }, fallback, voiceRate, speakerId, numSteps)

    private val effectiveSpeed = (1.25f * voiceRate).coerceIn(0.5f, 2f)
    @Volatile private var useFallbackOnly = false
    private var failures = 0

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

    private suspend fun request(text: String, warm: Boolean, offer: (ByteArray) -> Unit) = coroutineScope {
        val pipe = createPipe()
        val first = CompletableDeferred<Unit>()
        try {
            val terminal = async(Dispatchers.IO) {
                try {
                    synthesize(LiveTtsRequest(pipe[1], text, speakerId = speakerId, speed = effectiveSpeed,
                        numSteps = numSteps, warmUp = warm)).first { it !is LiveTtsEvent.Ready }
                } finally {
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
                        check(bytes % 2 == 0L && bytes / 2 == event.samples && (warm || bytes > 0))
                    }
                    is LiveTtsEvent.Failed -> {
                        if (event.error.code in permanent) useFallbackOnly = true
                        error(event.error.message)
                    }
                    LiveTtsEvent.Cancelled -> error("Layer synthesis cancelled")
                    is LiveTtsEvent.Ready -> error("Expected terminal synthesis event")
                }
            }
            if (!warm) {
                val started = withTimeoutOrNull(firstAudioTimeoutMs) {
                    select {
                        first.onAwait { true }
                        done.onAwait { true }
                    }
                }
                check(started == true) { "Timed out waiting for speech" }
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
        if (useFallbackOnly) fallback.value.warmUp()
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
                        if (sink.offer(AudioChunk(generation, itemId, pcm16k = bytes)) != generation)
                            throw CancellationException("Playback cut")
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
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (generation != sink.generation) return false
                if (++failures >= 2) useFallbackOnly = true
                if (offered) return false
            }
        }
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
