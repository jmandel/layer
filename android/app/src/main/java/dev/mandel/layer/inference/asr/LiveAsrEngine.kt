package dev.mandel.layer.inference.asr

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.LiveAsrEvent
import dev.mandel.layer.client.inference.LiveAsrWire
import dev.mandel.layer.inference.LocalInferenceScheduler
import dev.mandel.layer.inference.LocalModelSlot
import dev.mandel.layer.inference.LocalWorkPriority
import dev.mandel.layer.inference.ModelCatalog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

private const val FRAME_SAMPLES = 512
private const val SAMPLES_PER_MS = 16
private const val THREADS = 4
private const val PRE_ROLL = 8
private const val ONSET = 2

internal interface LiveVadDetector {
    fun isSpeech(frame512: FloatArray): Boolean
    fun reset()
    fun close()
}

internal interface LiveAsrDecoder {
    suspend fun warmUp(modelId: String, numThreads: Int, language: String)
    suspend fun decode(modelId: String, samples16k: FloatArray, numThreads: Int, language: String): RecognitionOutput
}

internal class SherpaLiveVadDetector(vadPath: String, threshold: Float) : LiveVadDetector {
    private val vad = Vad(
        assetManager = null,
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadPath,
                threshold = threshold,
                minSpeechDuration = 0.06f,
                minSilenceDuration = 0.10f,
                windowSize = FRAME_SAMPLES,
                maxSpeechDuration = 30f,
            ),
            sampleRate = 16_000,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        ),
    )

    override fun isSpeech(frame512: FloatArray): Boolean {
        vad.acceptWaveform(frame512)
        val speech = vad.isSpeechDetected()
        while (!vad.empty()) vad.pop()
        return speech
    }

    override fun reset() = vad.reset()
    override fun close() = vad.release()
}

internal class LiveAsrEngine(
    private val context: Context,
    private val scheduler: LocalInferenceScheduler,
    private val recognizer: ParakeetRecognizer,
) {
    private val decoder = object : LiveAsrDecoder {
        override suspend fun warmUp(modelId: String, numThreads: Int, language: String) =
            recognizer.ensureLoaded(modelId, numThreads, language)

        override suspend fun decode(modelId: String, samples16k: FloatArray, numThreads: Int, language: String) =
            recognizer.recognize(modelId, samples16k, numThreads, language)
    }

    /** Called on the service IO dispatcher. The service normally owns the FD until job completion. */
    suspend fun transcribe(
        req: LiveAsrWire.WireRequest,
        fd: ParcelFileDescriptor,
        closeFdOnFinish: Boolean = false,
        emit: (LiveAsrEvent) -> Unit,
    ) {
        var lease: LocalInferenceScheduler.Lease? = null
        var pin: AutoCloseable? = null
        var vad: LiveVadDetector? = null
        try {
            val spec = ModelCatalog.asrById(req.modelId ?: ModelCatalog.PARAKEET_CTC_110M_ID)
            if (spec == null || !ModelCatalog.isInstalled(context, spec.id)) {
                emit(LiveAsrEvent.Failed(InferenceError(InferenceErrorCode.MODEL_MISSING, "Live ASR model unavailable.")))
                return
            }
            if (req.language.lowercase().substringBefore('-').substringBefore('_') !in spec.languages) {
                emit(LiveAsrEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Unsupported ASR language.")))
                return
            }
            lease = scheduler.acquire(LocalModelSlot.ASR, LocalWorkPriority.INTERACTIVE, liveSession = true)
            pin = recognizer.acquireLease()
            val path = File(ModelCatalog.installedDir(context, spec.id), ModelCatalog.ASSET_SILERO_VAD)
            vad = SherpaLiveVadDetector(path.absolutePath, req.vadThreshold)
            val input = fd.fileDescriptor
            val poll = arrayOf(StructPollfd().apply {
                this.fd = input
                events = OsConstants.POLLIN.toShort()
            })
            LiveAsrSession(req, vad, decoder, emit).run(spec.id, spec.label) { bytes, offset, count ->
                // A blocking pipe read alone cannot observe cancellation during a long pause.
                while (Os.poll(poll, 100) == 0) currentCoroutineContext().ensureActive()
                currentCoroutineContext().ensureActive()
                Os.read(input, bytes, offset, count)
            }
        } catch (e: LocalInferenceScheduler.InsufficientMemoryException) {
            emit(LiveAsrEvent.Failed(InferenceError(InferenceErrorCode.BUSY, e.message ?: "Insufficient memory.")))
        } finally {
            withContext(NonCancellable) {
                runCatching { pin?.close() }
                runCatching { lease?.release() }
                runCatching { vad?.close() }
                if (closeFdOnFinish) runCatching { fd.close() }
            }
        }
    }
}

/** Sequential, sample-clocked utterance state. Only the detector sees zero padding at EOF. */
internal class LiveAsrSession(
    private val req: LiveAsrWire.WireRequest,
    private val vad: LiveVadDetector,
    private val decoder: LiveAsrDecoder,
    private val emit: (LiveAsrEvent) -> Unit,
) {
    private data class Hypothesis(val speechSampleCount: Int, val text: String, val decodeMs: Long)

    private val history = ArrayDeque<FloatArray>(PRE_ROLL + ONSET)
    private var audio = FloatArray(16_000)
    private var size = 0
    private var speechSampleCount = 0
    private var consecutiveSpeech = 0
    private var position = 0L
    private var speechEnd = 0L
    private var startMs = 0L
    private var lastPartialMs = 0L
    private var id = 0L
    private var rev = 0
    private var speculative: Hypothesis? = null
    private lateinit var modelId: String

    suspend fun run(
        modelId: String,
        modelLabel: String,
        read: suspend (ByteArray, Int, Int) -> Int,
    ) {
        this.modelId = modelId
        decoder.warmUp(modelId, THREADS, req.language)
        currentCoroutineContext().ensureActive()
        emit(LiveAsrEvent.Ready(modelId, modelLabel))
        val bytes = ByteArray(FRAME_SAMPLES * 2)
        while (true) {
            var used = 0
            while (used < bytes.size) {
                currentCoroutineContext().ensureActive()
                val n = read(bytes, used, bytes.size - used)
                if (n <= 0) break
                used += n
            }
            val count = used / 2
            if (count > 0) {
                val frame = FloatArray(FRAME_SAMPLES)
                for (i in 0 until count) {
                    val sample = (bytes[2 * i].toInt() and 255) or (bytes[2 * i + 1].toInt() shl 8)
                    frame[i] = sample / 32768f
                }
                accept(frame, count)
            }
            if (used < bytes.size) break
        }
        if (size > 0) commit()
    }

    private fun append(frame: FloatArray, count: Int) {
        if (size + count > audio.size) audio = audio.copyOf(audio.size * 2)
        frame.copyInto(audio, size, 0, count)
        size += count
    }

    private suspend fun accept(frame: FloatArray, count: Int) {
        val speech = vad.isSpeech(frame)
        position += count
        val now = position / SAMPLES_PER_MS
        if (size == 0) {
            if (history.size == PRE_ROLL + ONSET) history.removeFirst()
            history.addLast(frame)
            consecutiveSpeech = if (speech) consecutiveSpeech + 1 else 0
            if (consecutiveSpeech < ONSET) return
            while (history.size > 1) append(history.removeFirst(), FRAME_SAMPLES)
            append(history.removeFirst(), count)
            startMs = (position - size) / SAMPLES_PER_MS
            val onsetMs = (position - count - FRAME_SAMPLES) / SAMPLES_PER_MS
            lastPartialMs = onsetMs
            id++
            emit(LiveAsrEvent.SpeechStart(id, onsetMs))
        } else {
            append(frame, count)
        }

        if (speech) {
            speculative?.let {
                // Invalidate the prediction on this frame without another decoder pass.
                emit(LiveAsrEvent.Partial(id, ++rev, it.text, now))
                lastPartialMs = now
            }
            speculative = null
            speechEnd = position
            speechSampleCount = size
        }
        val silenceMs = (position - speechEnd) / SAMPLES_PER_MS
        if (now - startMs >= req.maxUtteranceMs) {
            commit()
        } else if (speech) {
            if (now - lastPartialMs >= req.partialIntervalMs) {
                val partial = decode()
                lastPartialMs = now
                emit(LiveAsrEvent.Partial(id, ++rev, partial.text, now))
            }
        } else {
            if (speculative == null && silenceMs >= req.speculativeSilenceMs) {
                val result = decode()
                speculative = result
                emit(LiveAsrEvent.Speculative(id, ++rev, result.text, now))
            }
            if (silenceMs >= commitDelay(speculative?.text.orEmpty())) commit()
        }
    }

    private fun commitDelay(text: String): Long {
        val lower = text.trim().lowercase()
        val tail = lower.trimEnd('.', ',', ':', ';')
        return when {
            tail.endsWith('-') || tail.lastOrNull()?.isDigit() == true ||
                tail.substringAfterLast(' ') in INCOMPLETE -> req.extendedSilenceMs
            (lower.isNotEmpty() && lower.last() in TERMINAL) || tail in COMPLETE -> req.fastCommitSilenceMs
            else -> req.commitSilenceMs
        }
    }

    private suspend fun decode(): Hypothesis {
        currentCoroutineContext().ensureActive()
        val samples = SileroSegmenter.normalizeQuietAudio(audio.copyOf(speechSampleCount))
        val start = System.nanoTime()
        val output = decoder.decode(modelId, samples, THREADS, req.language)
        currentCoroutineContext().ensureActive()
        return Hypothesis(speechSampleCount, output.text.trim(), (System.nanoTime() - start) / 1_000_000L)
    }

    private suspend fun commit() {
        val result = speculative?.takeIf { it.speechSampleCount == speechSampleCount } ?: decode()
        emit(LiveAsrEvent.Final(id, ++rev, result.text, startMs, speechEnd / SAMPLES_PER_MS, result.decodeMs))
        emit(LiveAsrEvent.SpeechEnd(id, position / SAMPLES_PER_MS))
        size = 0
        consecutiveSpeech = 0
        rev = 0
        speculative = null
    }

    private companion object {
        val TERMINAL = setOf('.', '?', '!')
        val COMPLETE = setOf("yes", "no", "okay", "ok", "sure", "thanks", "correct", "right", "goodbye", "bye")
        val INCOMPLETE = setOf(
            "and", "or", "but", "so", "because", "the", "a", "an", "my", "your", "to", "for", "at",
            "on", "in", "um", "uh", "like",
            "zero", "oh", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        )
    }
}
