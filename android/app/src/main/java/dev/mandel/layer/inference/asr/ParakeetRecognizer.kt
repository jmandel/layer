package dev.mandel.layer.inference.asr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import dev.mandel.layer.inference.ModelCatalog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

data class RecognitionOutput(
    val text: String,
    val tokens: List<TimedToken>,
)

/**
 * Sherpa-ONNX `OfflineRecognizer` wrapper for NVIDIA Parakeet TDT 0.6B v2 int8 (`nemo_transducer`).
 *
 * Guarantees at most one active ONNX session at a time: switching thread counts on thermal
 * transitions always releases the existing recognizer before constructing the replacement.
 */
class ParakeetRecognizer(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Mutex()

    @Volatile
    private var recognizer: OfflineRecognizer? = null
    @Volatile
    private var loadedModelId: String? = null
    @Volatile
    private var loadedThreads: Int = 0
    @Volatile
    var lastUsedAtMs: Long = 0L
        private set

    val isLoaded: Boolean
        get() = recognizer != null

    suspend fun recognize(
        modelId: String,
        samples16k: FloatArray,
        numThreads: Int,
    ): RecognitionOutput = lock.withLock {
        if (samples16k.isEmpty()) {
            return@withLock RecognitionOutput(text = "", tokens = emptyList())
        }
        val rec = ensureLoadedLocked(modelId, numThreads.coerceIn(1, 6))
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples16k, PcmResampler.TARGET_SAMPLE_RATE)
            rec.decode(stream)
            val result = rec.getResult(stream)
            lastUsedAtMs = System.currentTimeMillis()

            val rawTokens = result.tokens
            val rawTimestamps = result.timestamps
            val rawDurations = result.durations
            val timed = ArrayList<TimedToken>(rawTokens.size)
            for (i in rawTokens.indices) {
                val ts = rawTimestamps.getOrNull(i) ?: 0f
                val dur = rawDurations.getOrNull(i) ?: 0f
                timed += TimedToken(text = rawTokens[i], startSec = ts, durationSec = dur)
            }
            RecognitionOutput(text = result.text, tokens = timed)
        } finally {
            runCatching { stream.release() }
        }
    }

    suspend fun ensureLoaded(modelId: String, numThreads: Int) {
        lock.withLock {
            ensureLoadedLocked(modelId, numThreads.coerceIn(1, 6))
        }
    }

    suspend fun unloadIfIdle(idleMs: Long = 90_000L): Boolean {
        if (recognizer == null) return false
        val now = System.currentTimeMillis()
        if (now - lastUsedAtMs < idleMs) return false
        return lock.withLock {
            if (recognizer != null && System.currentTimeMillis() - lastUsedAtMs >= idleMs) {
                unloadLocked()
                true
            } else {
                false
            }
        }
    }

    suspend fun unloadNow() {
        lock.withLock {
            unloadLocked()
        }
    }

    private fun ensureLoadedLocked(modelId: String, numThreads: Int): OfflineRecognizer {
        val current = recognizer
        if (current != null && loadedModelId == modelId && loadedThreads == numThreads) {
            return current
        }
        // Release any previous session FIRST so two ONNX sessions never overlap in memory.
        unloadLocked()

        val dir = ModelCatalog.installedDir(appContext, modelId)
        val encoder = File(dir, ModelCatalog.ASSET_ENCODER)
        val decoder = File(dir, ModelCatalog.ASSET_DECODER)
        val joiner = File(dir, ModelCatalog.ASSET_JOINER)
        val tokens = File(dir, ModelCatalog.ASSET_TOKENS)

        require(encoder.exists() && decoder.exists() && joiner.exists() && tokens.exists()) {
            "ASR model files are incomplete for $modelId."
        }

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = PcmResampler.TARGET_SAMPLE_RATE,
                featureDim = 80,
            ),
            modelConfig = OfflineModelConfig(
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
            ),
            decodingMethod = "greedy_search",
        )

        val created = try {
            OfflineRecognizer(assetManager = null, config = config)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to initialize Sherpa OfflineRecognizer for $modelId", t)
            throw t
        }
        recognizer = created
        loadedModelId = modelId
        loadedThreads = numThreads
        lastUsedAtMs = System.currentTimeMillis()
        return created
    }

    private fun unloadLocked() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedModelId = null
        loadedThreads = 0
    }

    companion object {
        private const val TAG = "LayerParakeetAsr"
    }
}
