package dev.mandel.layer.inference.asr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import dev.mandel.layer.inference.AsrArchitecture
import dev.mandel.layer.inference.LocalModelSpec
import dev.mandel.layer.inference.ModelCatalog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class RecognitionOutput(
    val text: String,
    val tokens: List<TimedToken>,
)

internal interface AsrWorkerSession {
    fun decode(samples16k: FloatArray): RecognitionOutput
    fun release()
}

private class SherpaWorkerSession(
    private val recognizer: OfflineRecognizer,
    private val architecture: AsrArchitecture,
) : AsrWorkerSession {
    override fun decode(samples16k: FloatArray): RecognitionOutput {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples16k, PcmResampler.TARGET_SAMPLE_RATE)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)

            val rawTokens = result.tokens
            val rawTimestamps = result.timestamps
            val rawDurations = result.durations
            val timed = ArrayList<TimedToken>(rawTokens.size)
            for (i in rawTokens.indices) {
                val ts = rawTimestamps.getOrNull(i) ?: 0f
                val dur = rawDurations.getOrNull(i) ?: 0f
                timed += TimedToken(text = rawTokens[i], startSec = ts, durationSec = dur)
            }
            return ParakeetRecognizer.sanitizeOutput(
                rawText = result.text,
                rawTokens = timed,
                architecture = architecture,
            )
        } finally {
            runCatching { stream.release() }
        }
    }

    override fun release() {
        runCatching { recognizer.release() }
    }
}

/**
 * Multi-architecture Sherpa-ONNX `OfflineRecognizer` pool supporting:
 * - NVIDIA Parakeet TDT-CTC 110M (`NEMO_CTC`, up to 3 parallel workers)
 * - NVIDIA Parakeet TDT 0.6B v2 (`NEMO_TRANSDUCER`, capped at 1 worker)
 * - FunAudioLLM SenseVoice Small (`SENSE_VOICE`, up to 2 parallel workers, multilingual + ITN)
 *
 * Memory & concurrency invariants:
 * - Switching models, thread counts, or SenseVoice language ALWAYS releases all existing sessions
 *   BEFORE constructing replacements so memory never spikes.
 * - Shrinking from 3 or 2 workers -> 1 worker (e.g., `NORMAL` 3×2 -> `REDUCED` 1×2) releases excess
 *   workers (#2/#3) immediately while keeping worker #1 warm without reloading.
 * - [recognizeBatch] pins each coroutine to its own dedicated `OfflineRecognizer` worker instance,
 *   preserving exact original chunk order with zero JNI thread contention.
 */
class ParakeetRecognizer internal constructor(
    private val workerFactory: (spec: LocalModelSpec, threadsPerWorker: Int, sessionLanguage: String) -> AsrWorkerSession,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        workerFactory = defaultWorkerFactory(context.applicationContext),
    )

    private val lock = Mutex()
    private val liveLeases = AtomicInteger()
    private val pool = ArrayList<AsrWorkerSession>(MAX_WORKERS)

    @Volatile
    private var loadedModelId: String? = null
    @Volatile
    private var loadedThreads: Int = 0
    @Volatile
    private var loadedLanguage: String = ""
    @Volatile
    var lastUsedAtMs: Long = 0L
        private set

    val isLoaded: Boolean
        get() = loadedModelId != null

    val loadedWorkerCount: Int
        get() = pool.size

    suspend fun recognize(
        modelId: String,
        samples16k: FloatArray,
        numThreads: Int,
        language: String = "en",
    ): RecognitionOutput = lock.withLock {
        if (samples16k.isEmpty()) {
            return@withLock RecognitionOutput(text = "", tokens = emptyList())
        }
        val spec = requireAsrSpec(modelId)
        val clampedThreads = numThreads.coerceIn(1, MAX_THREADS_PER_WORKER)
        val sessionLang = sessionLanguageFor(spec, language)
        // If a warm pool with matching (model, threads, language) already has >= 1 worker, reuse
        // worker 0 without tearing down worker 1 (e.g. during a quick seek preview).
        val targetWorkers = if (
            pool.isNotEmpty() &&
            loadedModelId == spec.id &&
            loadedThreads == clampedThreads &&
            loadedLanguage == sessionLang
        ) {
            pool.size
        } else {
            1
        }
        val activePool = ensurePoolLoadedLocked(spec, targetWorkers, clampedThreads, sessionLang)
        val out = activePool[0].decode(samples16k)
        lastUsedAtMs = clockMs()
        out
    }

    /**
     * Recognizes [chunks] concurrently across up to [workers] dedicated recognizer instances,
     * preserving exact input order. Dynamically work-steals chunks across workers so short chunks
     * never stall behind a long utterance.
     */
    suspend fun recognizeBatch(
        modelId: String,
        chunks: List<FloatArray>,
        workers: Int,
        threadsPerWorker: Int,
        language: String = "en",
        shouldContinue: () -> Boolean = { true },
    ): List<RecognitionOutput> = lock.withLock {
        if (chunks.isEmpty()) return@withLock emptyList()

        val spec = requireAsrSpec(modelId)
        val clampedWorkers = workers.coerceIn(1, spec.parallelWorkersCap.coerceIn(1, MAX_WORKERS))
        val clampedThreads = threadsPerWorker.coerceIn(1, MAX_THREADS_PER_WORKER)
        val sessionLang = sessionLanguageFor(spec, language)

        val activePool = ensurePoolLoadedLocked(spec, clampedWorkers, clampedThreads, sessionLang)
        val runnerCount = minOf(activePool.size, chunks.size)

        if (runnerCount <= 1) {
            val worker = activePool[0]
            val out = ArrayList<RecognitionOutput>(chunks.size)
            for (samples in chunks) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!shouldContinue()) break
                out += if (samples.isEmpty()) {
                    RecognitionOutput(text = "", tokens = emptyList())
                } else {
                    worker.decode(samples)
                }
            }
            lastUsedAtMs = clockMs()
            return@withLock out
        }

        val results = arrayOfNulls<RecognitionOutput>(chunks.size)
        val nextIndex = AtomicInteger(0)

        coroutineScope {
            val tasks = List(runnerCount) { workerIdx ->
                val worker = activePool[workerIdx]
                async(computeDispatcher) {
                    while (true) {
                        ensureActive()
                        if (!shouldContinue()) break
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= chunks.size) break
                        val samples = chunks[idx]
                        results[idx] = if (samples.isEmpty()) {
                            RecognitionOutput(text = "", tokens = emptyList())
                        } else {
                            worker.decode(samples)
                        }
                    }
                }
            }
            tasks.awaitAll()
        }

        lastUsedAtMs = clockMs()
        val ordered = ArrayList<RecognitionOutput>(chunks.size)
        for (i in results.indices) {
            ordered += results[i] ?: RecognitionOutput(text = "", tokens = emptyList())
        }
        ordered
    }

    suspend fun ensureLoaded(modelId: String, numThreads: Int, language: String = "en") {
        ensurePoolLoaded(modelId = modelId, workers = 1, threadsPerWorker = numThreads, language = language)
    }

    suspend fun ensurePoolLoaded(
        modelId: String,
        workers: Int,
        threadsPerWorker: Int,
        language: String = "en",
    ) {
        lock.withLock {
            val spec = requireAsrSpec(modelId)
            val clampedWorkers = workers.coerceIn(1, spec.parallelWorkersCap.coerceIn(1, MAX_WORKERS))
            val clampedThreads = threadsPerWorker.coerceIn(1, MAX_THREADS_PER_WORKER)
            val sessionLang = sessionLanguageFor(spec, language)
            ensurePoolLoadedLocked(spec, clampedWorkers, clampedThreads, sessionLang)
        }
    }

    /** Immediately releases any excess workers above [maxWorkers] (e.g., on `REDUCED` or `PAUSED`). */
    suspend fun shrinkPool(maxWorkers: Int) {
        lock.withLock {
            val keep = maxWorkers.coerceAtLeast(0)
            if (keep == 0) {
                unloadLocked()
                return@withLock
            }
            while (pool.size > keep) {
                val removed = pool.removeAt(pool.lastIndex)
                runCatching { removed.release() }
            }
        }
    }

    fun acquireLease(): AutoCloseable {
        // Serialize acquisition with the final idle check and native teardown.
        synchronized(liveLeases) { liveLeases.incrementAndGet() }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) releaseLease()
        }
    }

    private fun releaseLease() {
        liveLeases.decrementAndGet()
    }

    suspend fun unloadIfIdle(idleMs: Long = 90_000L): Boolean {
        if (liveLeases.get() != 0 || loadedModelId == null) return false
        if (clockMs() - lastUsedAtMs < idleMs) return false
        return lock.withLock {
            synchronized(liveLeases) {
                if (liveLeases.get() == 0 && loadedModelId != null && clockMs() - lastUsedAtMs >= idleMs) {
                    unloadLocked()
                    true
                } else {
                    false
                }
            }
        }
    }

    suspend fun unloadNow() {
        lock.withLock {
            unloadLocked()
        }
    }

    private fun ensurePoolLoadedLocked(
        spec: LocalModelSpec,
        targetWorkers: Int,
        threadsPerWorker: Int,
        sessionLanguage: String,
    ): List<AsrWorkerSession> {
        val configChanged = loadedModelId != spec.id ||
            loadedThreads != threadsPerWorker ||
            loadedLanguage != sessionLanguage

        if (configChanged) {
            // Release all existing sessions FIRST so memory never spikes when switching configs.
            unloadLocked()
        } else if (pool.size > targetWorkers) {
            // Shrink immediately (e.g., 2x2 -> 1x2 on REDUCED thermal) without reloading worker #0.
            while (pool.size > targetWorkers) {
                val removed = pool.removeAt(pool.lastIndex)
                runCatching { removed.release() }
            }
        }

        if (pool.size < targetWorkers) {
            try {
                while (pool.size < targetWorkers) {
                    pool += workerFactory(spec, threadsPerWorker, sessionLanguage)
                }
            } catch (t: Throwable) {
                unloadLocked()
                throw t
            }
        }

        loadedModelId = spec.id
        loadedThreads = threadsPerWorker
        loadedLanguage = sessionLanguage
        lastUsedAtMs = clockMs()
        return pool.toList()
    }

    private fun unloadLocked() {
        for (worker in pool) {
            runCatching { worker.release() }
        }
        pool.clear()
        loadedModelId = null
        loadedThreads = 0
        loadedLanguage = ""
    }

    private fun requireAsrSpec(modelId: String): LocalModelSpec =
        ModelCatalog.asrById(modelId)
            ?: throw IllegalArgumentException("Unknown ASR model '$modelId'.")

    companion object {
        private const val TAG = "LayerParakeetAsr"
        private const val MAX_WORKERS = 3
        private const val MAX_THREADS_PER_WORKER = ThermalGovernor.NORMAL_THREADS
        private val SENSE_VOICE_LANGUAGES = setOf("auto", "zh", "en", "ja", "ko", "yue")
        private val SENSE_VOICE_TAG_REGEX = Regex("<\\|[^|>]+\\|>")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        internal fun normalizeSenseVoiceLanguage(raw: String?): String {
            val base = raw?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_').orEmpty()
            return if (base in SENSE_VOICE_LANGUAGES) base else ""
        }

        internal fun sessionLanguageFor(spec: LocalModelSpec, language: String?): String =
            if (spec.architecture == AsrArchitecture.SENSE_VOICE) {
                normalizeSenseVoiceLanguage(language)
            } else {
                ""
            }

        /**
         * Strips any residual SenseVoice metadata tags (`<|en|>`, `<|NEUTRAL|>`, `<|Speech|>`,
         * `<|withitn|>`, etc.) from plain text.
         */
        fun stripSenseVoiceTags(text: String): String {
            if (!text.contains("<|")) return text.trim()
            return SENSE_VOICE_TAG_REGEX.replace(text, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }

        internal fun sanitizeOutput(
            rawText: String,
            rawTokens: List<TimedToken>,
            architecture: AsrArchitecture,
        ): RecognitionOutput {
            if (architecture != AsrArchitecture.SENSE_VOICE) {
                return RecognitionOutput(text = rawText, tokens = rawTokens)
            }
            val cleanText = stripSenseVoiceTags(rawText)
            val cleanTokens = ArrayList<TimedToken>(rawTokens.size)
            for (tok in rawTokens) {
                val stripped = if (tok.text.contains("<|")) {
                    SENSE_VOICE_TAG_REGEX.replace(tok.text, "")
                } else {
                    tok.text
                }
                if (stripped.isNotEmpty()) {
                    cleanTokens += if (stripped == tok.text) tok else tok.copy(text = stripped)
                }
            }
            return RecognitionOutput(text = cleanText, tokens = cleanTokens)
        }

        /**
         * Builds the Sherpa-ONNX [OfflineRecognizerConfig] for [spec] in [modelDir].
         * Separated from JNI instantiation for clean verification across all 3 architectures.
         */
        internal fun buildRecognizerConfig(
            spec: LocalModelSpec,
            modelDir: File,
            numThreads: Int,
            sessionLanguage: String = "",
        ): OfflineRecognizerConfig {
            val tokens = File(modelDir, ModelCatalog.ASSET_TOKENS)
            val modelConfig = when (spec.architecture) {
                AsrArchitecture.NEMO_TRANSDUCER -> {
                    val encoder = File(modelDir, ModelCatalog.ASSET_ENCODER)
                    val decoder = File(modelDir, ModelCatalog.ASSET_DECODER)
                    val joiner = File(modelDir, ModelCatalog.ASSET_JOINER)
                    require(encoder.exists() && decoder.exists() && joiner.exists() && tokens.exists()) {
                        "ASR model files are incomplete for ${spec.id}."
                    }
                    OfflineModelConfig(
                        transducer = OfflineTransducerModelConfig(
                            encoder = encoder.absolutePath,
                            decoder = decoder.absolutePath,
                            joiner = joiner.absolutePath,
                        ),
                        tokens = tokens.absolutePath,
                        modelType = "nemo_transducer",
                        numThreads = numThreads,
                        provider = "cpu",
                        debug = false,
                    )
                }
                AsrArchitecture.NEMO_CTC -> {
                    val model = File(modelDir, ModelCatalog.ASSET_MODEL)
                    require(model.exists() && tokens.exists()) {
                        "ASR model files are incomplete for ${spec.id}."
                    }
                    OfflineModelConfig(
                        nemo = OfflineNemoEncDecCtcModelConfig(
                            model = model.absolutePath,
                        ),
                        tokens = tokens.absolutePath,
                        modelType = "nemo_ctc",
                        numThreads = numThreads,
                        provider = "cpu",
                        debug = false,
                    )
                }
                AsrArchitecture.SENSE_VOICE -> {
                    val model = File(modelDir, ModelCatalog.ASSET_MODEL)
                    require(model.exists() && tokens.exists()) {
                        "ASR model files are incomplete for ${spec.id}."
                    }
                    OfflineModelConfig(
                        senseVoice = OfflineSenseVoiceModelConfig(
                            model = model.absolutePath,
                            language = sessionLanguage,
                            useInverseTextNormalization = true,
                        ),
                        tokens = tokens.absolutePath,
                        modelType = "",
                        numThreads = numThreads,
                        provider = "cpu",
                        debug = false,
                    )
                }
                AsrArchitecture.NONE -> {
                    throw IllegalArgumentException("Model '${spec.id}' is not an ASR model.")
                }
            }

            return OfflineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = PcmResampler.TARGET_SAMPLE_RATE,
                    featureDim = 80,
                ),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search",
            )
        }

        private fun defaultWorkerFactory(
            appContext: Context,
        ): (LocalModelSpec, Int, String) -> AsrWorkerSession = { spec, threadsPerWorker, sessionLanguage ->
            val dir = ModelCatalog.installedDir(appContext, spec.id)
            val config = buildRecognizerConfig(
                spec = spec,
                modelDir = dir,
                numThreads = threadsPerWorker,
                sessionLanguage = sessionLanguage,
            )
            val created = try {
                OfflineRecognizer(assetManager = null, config = config)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to initialize Sherpa OfflineRecognizer for ${spec.id}", t)
                throw t
            }
            SherpaWorkerSession(created, spec.architecture)
        }
    }
}
