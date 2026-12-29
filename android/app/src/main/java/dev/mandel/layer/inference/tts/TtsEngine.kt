package dev.mandel.layer.inference.tts

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.LiveTtsEvent
import dev.mandel.layer.client.inference.LiveTtsWire.WireRequest
import dev.mandel.layer.inference.LocalInferenceScheduler
import dev.mandel.layer.inference.LocalModelSlot
import dev.mandel.layer.inference.LocalWorkPriority
import dev.mandel.layer.inference.ModelCatalog
import dev.mandel.layer.inference.asr.PcmResampler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

internal interface TtsSynthesizerSession : Closeable {
    val sampleRate: Int
    fun generate(text: String, request: WireRequest, callback: (FloatArray) -> Int)
}

private class SupertonicSession(private val dir: File) : TtsSynthesizerSession {
    private fun path(name: String) = File(dir, name).absolutePath
    private val model = OfflineTtsSupertonicModelConfig(
        durationPredictor = path("duration_predictor.int8.onnx"),
        textEncoder = path("text_encoder.int8.onnx"),
        vectorEstimator = path("vector_estimator.int8.onnx"),
        vocoder = path("vocoder.int8.onnx"),
        ttsJson = path("tts.json"),
        unicodeIndexer = path("unicode_indexer.bin"),
        voiceStyle = path("voice.bin"),
    )
    private val tts = OfflineTts(null, OfflineTtsConfig(
        model = OfflineTtsModelConfig(supertonic = model, numThreads = 4),
    ))
    override val sampleRate get() = tts.sampleRate()

    override fun generate(text: String, request: WireRequest, callback: (FloatArray) -> Int) {
        val config = GenerationConfig(
            sid = request.speakerId,
            speed = request.speed,
            numSteps = request.numSteps,
            extra = mapOf("lang" to request.language),
        )
        tts.generateWithConfigAndCallback(text, config, callback)
    }

    override fun close() = tts.release()
}

internal interface PcmOutput : Closeable {
    fun pollWritable(timeoutMs: Int): Boolean
    fun write(bytes: ByteArray, offset: Int, count: Int): Int
}

private class PipeOutput(private val descriptor: ParcelFileDescriptor) : PcmOutput {
    private val fd = descriptor.fileDescriptor
    private val pollSet = arrayOf(StructPollfd().apply {
        fd = descriptor.fileDescriptor
        events = OsConstants.POLLOUT.toShort()
    })
    private var configured = false

    override fun pollWritable(timeoutMs: Int): Boolean {
        if (!configured) {
            // Readiness can change between poll and write, particularly for sockets.
            val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
            Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
            configured = true
        }
        if (Os.poll(pollSet, timeoutMs) == 0) return false
        val events = pollSet.single().revents.toInt()
        if (events and (OsConstants.POLLHUP or OsConstants.POLLERR or OsConstants.POLLNVAL) != 0) {
            throw CancellationException("PCM reader closed")
        }
        return events and OsConstants.POLLOUT != 0
    }

    override fun write(bytes: ByteArray, offset: Int, count: Int) = Os.write(fd, bytes, offset, count)
    override fun close() = descriptor.close()
}

private const val WRITE_STALL_TIMEOUT_MS = 30_000L

internal class TtsEngine(
    private val scheduler: LocalInferenceScheduler,
    private val installed: (String) -> Boolean,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val preferredTtsModelIdProvider: () -> String? = { null },
    private val load: (String) -> TtsSynthesizerSession,
) {
    constructor(context: Context, scheduler: LocalInferenceScheduler, preferredTtsModelIdProvider: () -> String?) : this(
        scheduler,
        { ModelCatalog.isInstalled(context, it) },
        preferredTtsModelIdProvider = preferredTtsModelIdProvider,
        load = { SupertonicSession(ModelCatalog.installedDir(context, it)) },
    )

    private val mutex = Mutex()
    private var session: TtsSynthesizerSession? = null
    private var loadedModelId: String? = null
    private var lastUsedAtMs = 0L

    private fun unloadLocked() {
        session?.close()
        session = null
        loadedModelId = null
    }

    suspend fun unloadNow() = mutex.withLock { unloadLocked() }

    suspend fun unloadIfIdle(maxIdleMs: Long): Boolean = mutex.withLock {
        if (session != null && nowMs() - lastUsedAtMs >= maxIdleMs) unloadLocked()
        session == null
    }

    suspend fun synthesize(req: WireRequest, fd: ParcelFileDescriptor, emit: (LiveTtsEvent) -> Unit) =
        synthesize(req, PipeOutput(fd), emit)

    suspend fun synthesize(req: WireRequest, output: PcmOutput, emit: (LiveTtsEvent) -> Unit) {
        val requestedId = req.modelId
        val spec = if (requestedId == null) ModelCatalog.resolvePreferredTts(preferredTtsModelIdProvider(), installed)
            else ModelCatalog.ttsById(requestedId)
        val context = currentCoroutineContext()
        context.ensureActive()
        if (spec == null || !installed(spec.id)) {
            emit(LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.MODEL_MISSING, "Download Supertonic TTS in AI & Models.")))
            return
        }
        if (req.language !in spec.languages) {
            emit(LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Unsupported synthesis language.")))
            return
        }

        val completed = try {
            scheduler.withSlot(LocalModelSlot.TTS, LocalWorkPriority.INTERACTIVE) {
                mutex.withLock {
                    context.ensureActive()
                    if (loadedModelId != spec.id) {
                        unloadLocked()
                        session = load(spec.id)
                        loadedModelId = spec.id
                    }
                    try {
                        context.ensureActive()
                        emit(LiveTtsEvent.Ready(spec.id, spec.label))
                        val start = nowMs()
                        val samples = generate(checkNotNull(session), req, output, context)
                        LiveTtsEvent.Completed(samples, nowMs() - start)
                    } finally {
                        lastUsedAtMs = nowMs()
                    }
                }
            }
        } catch (e: LocalInferenceScheduler.InsufficientMemoryException) {
            emit(LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.BUSY, e.message.orEmpty())))
            return
        }
        context.ensureActive()
        // Signal EOF before completion. The service also closes the PFD on every job exit.
        output.close()
        emit(completed)
    }

    private fun generate(
        synth: TtsSynthesizerSession,
        req: WireRequest,
        output: PcmOutput,
        context: CoroutineContext,
    ): Long {
        val resampler = PcmResampler(synth.sampleRate, 1)
        var samples = 0L
        var failure: Throwable? = null
        context.ensureActive()
        synth.generate(if (req.warmUp) "Hello." else req.text, req) callback@{ chunk ->
            // Never unwind through JNI. Stop generation and propagate on the Kotlin side.
            if (failure != null) return@callback 0
            try {
                context.ensureActive()
                if (!req.warmUp) samples += writePcm(resampler.processMono(chunk), output, context)
                1
            } catch (t: Throwable) {
                failure = t
                0
            }
        }
        failure?.let { throw it }
        context.ensureActive()
        return samples + writePcm(resampler.flush(), output, context)
    }

    private fun writePcm(data: FloatArray, output: PcmOutput, context: CoroutineContext): Int {
        if (data.isEmpty()) return 0
        val bytes = ByteArray(data.size * 2)
        for (i in data.indices) {
            val value = (data[i] * 32768f).roundToInt().coerceIn(-32768, 32767)
            bytes[2 * i] = value.toByte()
            bytes[2 * i + 1] = (value shr 8).toByte()
        }
        var offset = 0
        var progressAt = nowMs()
        while (offset < bytes.size) {
            context.ensureActive()
            // Bound even an abandoned stream whose client process remains alive.
            if (nowMs() - progressAt >= WRITE_STALL_TIMEOUT_MS) throw CancellationException("PCM reader stalled")
            try {
                if (!output.pollWritable(100)) continue
                context.ensureActive()
                val written = output.write(bytes, offset, minOf(4096, bytes.size - offset))
                if (written <= 0) throw CancellationException("PCM reader closed")
                offset += written
                progressAt = nowMs()
            } catch (e: ErrnoException) {
                when (e.errno) {
                    OsConstants.EINTR, OsConstants.EAGAIN -> continue
                    OsConstants.EPIPE, OsConstants.ECONNRESET, OsConstants.EBADF ->
                        throw CancellationException("PCM reader closed")
                    else -> throw e
                }
            }
        }
        return data.size
    }
}
