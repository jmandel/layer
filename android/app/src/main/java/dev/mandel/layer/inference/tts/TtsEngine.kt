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
import dev.mandel.layer.client.inference.LiveTtsVoice
import dev.mandel.layer.client.inference.VoiceReference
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

internal interface TtsSynthesizerSession : Closeable {
    val sampleRate: Int
    fun generate(text: String, request: WireRequest, embedding: FloatArray?, callback: (FloatArray) -> Int)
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

    override fun generate(text: String, request: WireRequest, embedding: FloatArray?, callback: (FloatArray) -> Int) {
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

private val ZONOS_ABBREVS = setOf("dr", "mr", "mrs", "ms", "st", "jr", "sr", "inc", "prof", "am", "pm")

private fun spokenUnitWeight(s: String, index: Int): Int {
    val c = s[index]
    return when {
        c.isDigit() -> 6
        c in "$%@#&/+=-*" -> 4
        c.isUpperCase() && (
            (index > 0 && s[index - 1].isUpperCase()) ||
                (index + 1 < s.length && s[index + 1].isUpperCase())
            ) -> 3
        else -> 1
    }
}

internal fun estimateSpokenUnits(text: String): Int {
    var total = 0
    for (i in text.indices) total += spokenUnitWeight(text, i)
    return total
}

/**
 * Splits long text into <= [maxChars] estimated spoken-unit sentence-aligned chunks so
 * ZONOS3-Mini's per-call 600-frame (~40 s) budget never truncates long or digit-heavy callSay
 * utterances (phone numbers, member IDs, dates, acronyms).
 */
internal fun splitZonosSegments(text: String, maxChars: Int = 300): List<String> {
    val clean = text.trim()
    if (clean.isEmpty()) return emptyList()
    if (estimateSpokenUnits(clean) <= maxChars) return listOf(clean)
    val out = mutableListOf<String>()
    var start = 0
    while (start < clean.length) {
        while (start < clean.length && clean[start].isWhitespace()) start++
        if (start >= clean.length) break
        var units = 0
        var limit = start
        while (limit < clean.length) {
            val w = spokenUnitWeight(clean, limit)
            if (limit > start && units + w > maxChars) break
            units += w
            limit++
        }
        if (limit >= clean.length) {
            out += clean.substring(start).trim()
            break
        }
        var split = -1
        // 1. Prefer sentence boundary (.!?) avoiding common abbreviations like "Dr." / "a.m.".
        for (i in limit downTo start + 1) {
            val c = clean[i - 1]
            if (c in ".!?" && (i == clean.length || clean[i].isWhitespace())) {
                if (c == '.') {
                    var ws = i - 2
                    while (ws >= start && clean[ws].isLetter()) ws--
                    val word = clean.substring(ws + 1, i - 1).lowercase()
                    if (word.length == 1 || word in ZONOS_ABBREVS) continue
                }
                split = i
                break
            }
        }
        // 2. Fall back to clause punctuation (,;:), then whitespace, then hard limit.
        if (split < 0) {
            for (i in limit downTo start + 1) {
                if (clean[i - 1] in ",;:" && (i == clean.length || clean[i].isWhitespace())) {
                    split = i
                    break
                }
            }
        }
        if (split < 0) {
            for (i in limit downTo start + 1) {
                if (clean[i].isWhitespace()) {
                    split = i
                    break
                }
            }
        }
        if (split <= start) {
            split = if (limit < clean.length && clean[limit].isLowSurrogate()) (limit - 1).coerceAtLeast(start + 1) else limit
        }
        val part = clean.substring(start, split).trim()
        if (part.isNotEmpty()) out += part
        start = split
    }
    return out
}

private class Zonos3Session(
    private val dir: File,
) : TtsSynthesizerSession {
    private val handle: Long = Zonos3Native.createEngine(
        backbonePath = File(dir, ModelCatalog.ZONOS3_BACKBONE_FILE).absolutePath,
        zacPath = File(dir, ModelCatalog.ZONOS3_ZAC_Q8_FILE).absolutePath,
        lmThreads = 4,
        zacThreads = 2,
    ).also { check(it != 0L) { "Failed to load ZONOS3-Mini engine from ${dir.absolutePath}" } }

    // Stable per-session seed prevents voice timbre drift between clauses for built-in speech.
    private val sessionSeed: Int = java.util.concurrent.ThreadLocalRandom.current().nextInt(1, Int.MAX_VALUE)

    override val sampleRate: Int = Zonos3Native.sampleRate(handle)

    // Session-scoped leveler carries settled loudness across turns/sentences without re-adapting.
    private val leveler = SpeechLeveler(sampleRate)

    override fun generate(text: String, request: WireRequest, embedding: FloatArray?, callback: (FloatArray) -> Int) {
        val segments = if (request.warmUp) listOf(text) else splitZonosSegments(text)
        val activeLeveler = if (request.warmUp) null else leveler
        for (segment in segments) {
            // In telephony (non-warmup), withhold unconfirmed silence until speech crosses threshold
            // so all-silent synthesis glitches never satisfy Helm's first-audio check or skip fallback.
            val trimmer = if (request.warmUp) null else LeadingSilenceTrimmer(sampleRate, emitAfterCap = false)
            var stoppedByCaller = false
            // LayerTtsSynthesizer sends 1.25f for 1.0x voiceRate (Supertonic's neutral speed);
            // normalize around 1.25f so 1.0x uses ZONOS3's natural pacing while custom rates scale cleanly.
            val speedScale = if (request.warmUp) 1.0f else (request.speed / 1.25f).coerceIn(0.6f, 1.6f)
            val rc = Zonos3Native.synthesizeStream(
                handle = handle,
                text = segment,
                language = request.language,
                speakerEmbedding = embedding,
                silencePrefill = 1,
                maxFrames = if (request.warmUp) 24 else 600,
                seed = sessionSeed,
                speedScale = speedScale,
                callback = Zonos3AudioCallback { chunk ->
                    val trimmed = if (trimmer == null) chunk else trimmer.process(chunk)
                    val emitted = if (activeLeveler == null || trimmed.isEmpty()) trimmed else activeLeveler.process(trimmed)
                    // Always invoke callback (even with empty trimmed chunk) so coroutine cancellation
                    // runs promptly during leading-silence trimming for instant barge-in.
                    val cont = callback(emitted)
                    if (cont == 0) stoppedByCaller = true
                    cont
                },
            )
            if (stoppedByCaller) return
            check(rc == 0) {
                when (rc) {
                    -4 -> "ZONOS3-Mini hit frame limit without finishing segment"
                    else -> "ZONOS3-Mini synthesis failed (rc=$rc)"
                }
            }
            if (trimmer != null) {
                val rawTail = trimmer.flush(emitQuietFallback = false)
                val tail = if (activeLeveler == null || rawTail.isEmpty()) rawTail else activeLeveler.process(rawTail)
                if (tail.isNotEmpty() && callback(tail) == 0) return
                check(trimmer.hasSpeech) { "ZONOS3-Mini produced no audible speech for segment" }
            }
        }
    }

    override fun close() = Zonos3Native.destroyEngine(handle)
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

/** dup shares an open file description, so even a seek followed by read can race another request. */
internal suspend fun readReference(descriptor: ParcelFileDescriptor): ByteArray {
    val fd = descriptor.fileDescriptor
    val stat = Os.fstat(fd)
    require(OsConstants.S_ISREG(stat.st_mode) && stat.st_size % 2 == 0L &&
        stat.st_size in VoiceReference.MIN_BYTES.toLong()..VoiceReference.MAX_BYTES.toLong())
    val bytes = ByteArray(stat.st_size.toInt())
    var offset = 0
    while (offset < bytes.size) {
        currentCoroutineContext().ensureActive()
        val n = try {
            Os.pread(fd, bytes, offset, bytes.size - offset, offset.toLong())
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR) continue
            throw e
        }
        require(n > 0) { "Truncated voice reference." }
        offset += n
    }
    return bytes
}

internal class TtsEngine(
    private val scheduler: LocalInferenceScheduler,
    private val installed: (String) -> Boolean,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val preferredTtsModelIdProvider: () -> String? = { null },
    private val canAdmitModel: (String) -> Boolean = { true },
    private val available: (String) -> Boolean = { true },
    private val saved: () -> Pair<String, FloatArray>? = { null },
    private val extract: (ByteArray) -> FloatArray? = { null },
    private val load: (String) -> TtsSynthesizerSession,
) {
    constructor(
        context: Context,
        scheduler: LocalInferenceScheduler,
        preferredTtsModelIdProvider: () -> String?,
        canAdmitModel: (String) -> Boolean = { true },
    ) : this(
        scheduler,
        { ModelCatalog.isInstalled(context, it) },
        preferredTtsModelIdProvider = preferredTtsModelIdProvider,
        canAdmitModel = canAdmitModel,
        available = { id -> id != ModelCatalog.ZONOS3_MINI_TTS_ID || Zonos3Native.isAvailable() },
        saved = { VoiceCloneStore.snapshot(context) },
        extract = { bytes ->
            val shorts = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val pcm = FloatArray(shorts.remaining()) { shorts.get() / 32768f }
            val encoder = ModelCatalog.installedAssetFile(context, ModelCatalog.ZONOS3_MINI_TTS_ID,
                ModelCatalog.ZONOS3_SPK_ENCODER_FILE)
            Zonos3Native.extractSpeakerEmbedding(encoder.absolutePath, VoiceCloneStore.normalizeAndPrepare(pcm, 16000), 16000)
        },
        load = { id ->
            val dir = ModelCatalog.installedDir(context, id)
            when (id) {
                ModelCatalog.ZONOS3_MINI_TTS_ID -> Zonos3Session(dir)
                else -> SupertonicSession(dir)
            }
        },
    )

    private val mutex = Mutex()
    private val speechGeneration = AtomicLong()
    private var session: TtsSynthesizerSession? = null
    private var loadedModelId: String? = null
    private var lastUsedAtMs = 0L

    private var cachedReference: Pair<String, FloatArray>? = null

    private fun unloadLocked() {
        cachedReference = null
        session?.close()
        session = null
        loadedModelId = null
    }

    suspend fun unloadNow() = mutex.withLock { unloadLocked() }

    suspend fun unloadIfIdle(maxIdleMs: Long): Boolean = mutex.withLock {
        if (session != null && nowMs() - lastUsedAtMs >= maxIdleMs) unloadLocked()
        session == null
    }

    suspend fun synthesize(
        req: WireRequest,
        fd: ParcelFileDescriptor,
        checkAccess: () -> Boolean = { true },
        emit: (LiveTtsEvent) -> Unit,
    ) = synthesize(req, PipeOutput(fd), checkAccess, emit)

    suspend fun synthesize(
        req: WireRequest,
        output: PcmOutput,
        checkAccess: () -> Boolean = { true },
        emit: (LiveTtsEvent) -> Unit,
    ) {
        // Invalidate even queued warm-ups before waiting for the scheduler or mutex.
        val generation = if (req.warmUp) speechGeneration.get() else speechGeneration.incrementAndGet()
        val requestedId = req.modelId
        val spec = if (requestedId == null) {
            ModelCatalog.resolvePreferredTts(preferredTtsModelIdProvider()) { id -> installed(id) && available(id) }
        } else {
            ModelCatalog.ttsById(requestedId)
        }
        val context = currentCoroutineContext()
        context.ensureActive()
        if (spec == null || !installed(spec.id)) {
            emit(LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.MODEL_MISSING, "Download Supertonic TTS in AI & Models.")))
            return
        }
        if (!available(spec.id)) {
            emit(LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.VERSION_UNSUPPORTED, "${spec.label} is not supported on this device processor.")))
            return
        }
        if (req.language !in spec.languages) {
            emit(LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Unsupported synthesis language.")))
            return
        }

        if (req.voice != LiveTtsVoice.BUILT_IN && !spec.supportsCloning) {
            emit(LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Model cannot clone voices.")))
            return
        }
        val reference = if (req.voice != LiveTtsVoice.REFERENCE) null else try {
            readReference(requireNotNull(req.referencePcm16kFd))
        } catch (e: Exception) {
            context.ensureActive()
            emit(LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Invalid voice recording.")))
            return
        }
        val completed = try {
            scheduler.withSlot(LocalModelSlot.TTS, LocalWorkPriority.INTERACTIVE) {
                mutex.withLock {
                    context.ensureActive()
                    if (!checkAccess()) {
                        return@withLock LiveTtsEvent.Failed(
                            InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Allow on-device AI access in Layer → AI & Models."),
                        )
                    }
                    if (loadedModelId != spec.id) {
                        unloadLocked()
                        if (!canAdmitModel(spec.id)) {
                            throw LocalInferenceScheduler.InsufficientMemoryException(
                                "Not enough free memory to load ${spec.label}.",
                            )
                        }
                        session = load(spec.id)
                        loadedModelId = spec.id
                    }
                    try {
                        context.ensureActive()
                        val embedding = when (req.voice) {
                            LiveTtsVoice.BUILT_IN -> null
                            LiveTtsVoice.SAVED_CLONE -> {
                                val profile = saved()
                                if (profile == null || (req.savedVoiceId != null && req.savedVoiceId != profile.first)) {
                                    return@withLock LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT,
                                        "Saved voice missing or changed. Select it again."))
                                }
                                profile.second
                            }
                            LiveTtsVoice.REFERENCE -> {
                                val bytes = checkNotNull(reference)
                                val key = bytes.voiceDigest()
                                cachedReference?.takeIf { it.first == key }?.second ?: run {
                                    val values = extract(bytes)
                                    context.ensureActive()
                                    check(values != null && values.size == VoiceCloneStore.EMBEDDING_DIM && values.all { it.isFinite() })
                                    cachedReference = key to values
                                    values
                                }
                            }
                        }
                        context.ensureActive()
                        emit(LiveTtsEvent.Ready(spec.id, spec.label))
                        val start = nowMs()
                        val samples = generate(checkNotNull(session), req, output, context, embedding, generation)
                        LiveTtsEvent.Completed(samples, nowMs() - start)
                    } finally {
                        lastUsedAtMs = nowMs()
                    }
                }
            }
        } catch (e: LocalInferenceScheduler.InsufficientMemoryException) {
            scheduler.unloadIfIdle(LocalModelSlot.TTS) { mutex.withLock { session == null } }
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
        embedding: FloatArray?,
        generation: Long,
    ): Long {
        // A preempted warm-up completes normally with zero samples, preserving the loaded session.
        fun preempted() = req.warmUp && generation != speechGeneration.get()
        if (preempted()) return 0
        val resampler = PcmResampler(synth.sampleRate, 1)
        var samples = 0L
        var failure: Throwable? = null
        context.ensureActive()
        synth.generate(if (req.warmUp) "Hello." else req.text, req, embedding) callback@{ chunk ->
            // Never unwind through JNI. Stop generation and propagate on the Kotlin side.
            if (failure != null || preempted()) return@callback 0
            try {
                context.ensureActive()
                if (!req.warmUp && chunk.isNotEmpty()) samples += writePcm(resampler.processMono(chunk), output, context)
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
