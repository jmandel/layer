package dev.mandel.layer.inference.asr

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriber
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import dev.mandel.layer.client.inference.TranscriptSegment
import dev.mandel.layer.inference.AsrArchitecture
import dev.mandel.layer.inference.DeviceSoc
import dev.mandel.layer.inference.LocalModelSpec
import dev.mandel.layer.inference.ModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

internal data class RawLiteRtSegment(
    val transcript: String,
    val fromTimestampMs: Long,
    val toTimestampMs: Long,
    val isFinal: Boolean = true,
)

internal data class RawLiteRtResult(
    val segments: List<RawLiteRtSegment>,
    val text: String,
)

internal enum class LiteRtDelegateKind(val label: String) {
    NPU("NPU"),
    CPU("CPU"),
}

internal interface LiteRtTranscriberSession {
    fun prewarm()
    fun transcribe(samples16k: FloatArray, endOfStream: Boolean): RawLiteRtResult
    fun close()
}

private class MediaPipeAudioTranscriberSession(
    private val transcriber: AudioTranscriber,
) : LiteRtTranscriberSession {
    override fun prewarm() {
        transcriber.prewarm()
    }

    override fun transcribe(samples16k: FloatArray, endOfStream: Boolean): RawLiteRtResult {
        val result = transcriber.transcribe(samples16k, endOfStream)
        val rawSegments = result.segments().orEmpty().map { seg ->
            RawLiteRtSegment(
                transcript = seg.transcript().orEmpty(),
                fromTimestampMs = seg.fromTimestampMs(),
                toTimestampMs = seg.toTimestampMs(),
                isFinal = seg.isFinal(),
            )
        }
        return RawLiteRtResult(
            segments = rawSegments,
            text = result.text.orEmpty(),
        )
    }

    override fun close() {
        runCatching { transcriber.close() }
    }
}

/**
 * Native MediaPipe `AudioTranscriber` wrapper for AOT-compiled LiteRT-LM ASR bundles
 * (`parakeet-tdt-0.6b-v3` on Google Tensor G6/G5 TPU via `Delegate.NPU`, or generic INT8 LiteRT CPU).
 *
 * Guarantees:
 * - Single hardware TPU/NPU session serialized by a coroutine [Mutex].
 * - Automatic safe NPU -> CPU fallback if `Delegate.NPU` throws during `createFromOptions`,
 *   `prewarm()`, or first inference so transcription never fails when NPU dispatch is unavailable.
 * - Clean segment timestamp shifting & clamping into `[windowStartMs, windowEndMs]` with fallback
 *   to `result.text` and defensive handling for both per-stream reset and cumulative timestamps.
 * - Explicit & idle unload (`unloadIfIdle`, `unloadNow`) to release native memory promptly.
 */
class LiteRtAudioTranscriber internal constructor(
    private val sessionFactory: (spec: LocalModelSpec, delegate: LiteRtDelegateKind) -> LiteRtTranscriberSession,
    private val defaultPreferNpu: () -> Boolean = { DeviceSoc.detectTensorSoc().isTensorTpu },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        sessionFactory = defaultSessionFactory(context.applicationContext),
    )

    private val lock = Mutex()
    private var session: LiteRtTranscriberSession? = null

    @Volatile
    private var loadedModelId: String? = null

    @Volatile
    private var activeDelegate: LiteRtDelegateKind? = null

    @Volatile
    var lastUsedAtMs: Long = 0L
        private set

    val isLoaded: Boolean
        get() = loadedModelId != null

    val activeDelegateLabel: String?
        get() = activeDelegate?.label

    suspend fun transcribeWindow(
        modelId: String,
        samples16k: FloatArray,
        windowStartMs: Long,
        windowEndMs: Long,
        preferNpu: Boolean = defaultPreferNpu(),
    ): List<TranscriptSegment> = lock.withLock {
        if (samples16k.isEmpty()) return@withLock emptyList()

        val spec = requireLiteRtAsrSpec(modelId)
        var activeSession = ensureLoadedLocked(spec, preferNpu)

        val rawResult = try {
            activeSession.transcribe(samples16k, true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (npuErr: Throwable) {
            if (activeDelegate == LiteRtDelegateKind.NPU) {
                Log.w(TAG, "LiteRT AudioTranscriber NPU transcribe failed for ${spec.id}; falling back to CPU", npuErr)
                unloadLocked()
                try {
                    activeSession = loadDelegateLocked(spec, LiteRtDelegateKind.CPU)
                    activeSession.transcribe(samples16k, true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (cpuErr: Throwable) {
                    throw combineNpuAndCpuFailures(spec.id, "transcribe", npuErr, cpuErr)
                }
            } else {
                throw npuErr
            }
        }

        lastUsedAtMs = clockMs()

        mapSegments(
            rawResult = rawResult,
            windowStartMs = windowStartMs,
            windowEndMs = windowEndMs,
        )
    }

    suspend fun ensureLoaded(
        modelId: String,
        preferNpu: Boolean = defaultPreferNpu(),
    ) {
        lock.withLock {
            val spec = requireLiteRtAsrSpec(modelId)
            ensureLoadedLocked(spec, preferNpu)
        }
    }

    suspend fun unloadIfIdle(idleMs: Long = 90_000L): Boolean {
        if (loadedModelId == null) return false
        val now = clockMs()
        if (now - lastUsedAtMs < idleMs) return false
        return lock.withLock {
            if (loadedModelId != null && clockMs() - lastUsedAtMs >= idleMs) {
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

    private fun ensureLoadedLocked(
        spec: LocalModelSpec,
        preferNpu: Boolean,
    ): LiteRtTranscriberSession {
        val current = session
        if (current != null && loadedModelId == spec.id) {
            // Keep reusing a warm session for the same model (including after an NPU -> CPU fallback
            // so we don't re-fail NPU on every window).
            if (preferNpu || activeDelegate == LiteRtDelegateKind.CPU) {
                lastUsedAtMs = clockMs()
                return current
            }
        }

        // Release any previous session before allocating the replacement.
        unloadLocked()

        var npuInitError: Throwable? = null
        if (preferNpu) {
            try {
                return loadDelegateLocked(spec, LiteRtDelegateKind.NPU)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                npuInitError = t
                Log.w(TAG, "LiteRT AudioTranscriber NPU init/prewarm failed for ${spec.id}; falling back to CPU", t)
                unloadLocked()
            }
        }
        return try {
            loadDelegateLocked(spec, LiteRtDelegateKind.CPU)
        } catch (ce: CancellationException) {
            throw ce
        } catch (cpuErr: Throwable) {
            if (npuInitError != null) {
                throw combineNpuAndCpuFailures(spec.id, "init/prewarm", npuInitError, cpuErr)
            }
            throw cpuErr
        }
    }

    private fun loadDelegateLocked(
        spec: LocalModelSpec,
        delegate: LiteRtDelegateKind,
    ): LiteRtTranscriberSession {
        var created: LiteRtTranscriberSession? = null
        try {
            created = sessionFactory(spec, delegate)
            created.prewarm()
            session = created
            loadedModelId = spec.id
            activeDelegate = delegate
            lastUsedAtMs = clockMs()
            Log.i(TAG, "Loaded LiteRT AudioTranscriber model=${spec.id} delegate=${delegate.label}")
            return created
        } catch (t: Throwable) {
            runCatching { created?.close() }
            unloadLocked()
            throw t
        }
    }

    private fun unloadLocked() {
        runCatching { session?.close() }
        session = null
        loadedModelId = null
        activeDelegate = null
    }

    private fun requireLiteRtAsrSpec(modelId: String): LocalModelSpec {
        val spec = ModelCatalog.asrById(modelId)
            ?: throw IllegalArgumentException("Unknown ASR model '$modelId'.")
        require(spec.architecture == AsrArchitecture.LITERT_AUDIO_TRANSCRIBER) {
            "Model '${spec.id}' is not a LiteRT AudioTranscriber model."
        }
        return spec
    }

    companion object {
        private const val TAG = "LayerLiteRtAsr"
        private const val CPU_FALLBACK_THREADS = 4
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        private fun combineNpuAndCpuFailures(
            modelId: String,
            stage: String,
            npuError: Throwable,
            cpuError: Throwable,
        ): IllegalStateException {
            val npuDetail = npuError.message?.takeIf { it.isNotBlank() } ?: npuError.javaClass.simpleName
            val cpuDetail = cpuError.message?.takeIf { it.isNotBlank() } ?: cpuError.javaClass.simpleName
            return IllegalStateException(
                "LiteRT AudioTranscriber $stage failed for $modelId on NPU ($npuDetail) and CPU fallback ($cpuDetail)",
                npuError,
            ).apply {
                addSuppressed(cpuError)
            }
        }

        /**
         * Pure mapping from MediaPipe [RawLiteRtResult] segments into absolute-timestamped
         * [TranscriptSegment]s clamped to `[windowStartMs, windowEndMs]`.
         *
         * MediaPipe's `AudioTranscriber.transcribe(samples, endOfStream = true)` always flushes
         * and resets its internal stream (`cumulative_samples = 0`) per call, so returned segment
         * timestamps are window-relative offsets starting at 0.
         *
         * Handles:
         * - Filtering blank segments and collapsing repeated whitespace.
         * - Shifting per-window `fromTimestampMs`/`toTimestampMs` by [windowStartMs] and clamping
         *   to `[windowStartMs, windowEndMs]`.
         * - Fallback to `rawResult.text` when `segments` is empty or contains only blank items.
         */
        internal fun mapSegments(
            rawResult: RawLiteRtResult,
            windowStartMs: Long,
            windowEndMs: Long,
        ): List<TranscriptSegment> {
            val safeEnd = windowEndMs.coerceAtLeast(windowStartMs)

            val nonBlank = rawResult.segments.mapNotNull { seg ->
                val cleaned = seg.transcript.trim().replace(MULTI_SPACE_REGEX, " ")
                if (cleaned.isEmpty()) null else seg.copy(transcript = cleaned)
            }

            if (nonBlank.isNotEmpty()) {
                return nonBlank.map { seg ->
                    val relStart = seg.fromTimestampMs.coerceAtLeast(0L)
                    val relEnd = seg.toTimestampMs.coerceAtLeast(0L)
                    if (nonBlank.size == 1 && relStart == 0L && relEnd == 0L) {
                        TranscriptSegment(
                            startMs = windowStartMs,
                            endMs = safeEnd,
                            text = seg.transcript,
                        )
                    } else {
                        val start = (windowStartMs + relStart).coerceIn(windowStartMs, safeEnd)
                        val end = (windowStartMs + relEnd).coerceIn(start, safeEnd)
                        TranscriptSegment(
                            startMs = start,
                            endMs = end,
                            text = seg.transcript,
                        )
                    }
                }
            }

            val fallbackText = rawResult.text.trim().replace(MULTI_SPACE_REGEX, " ")
            if (fallbackText.isEmpty()) return emptyList()
            return listOf(
                TranscriptSegment(
                    startMs = windowStartMs,
                    endMs = safeEnd,
                    text = fallbackText,
                ),
            )
        }

        private fun defaultSessionFactory(
            appContext: Context,
        ): (LocalModelSpec, LiteRtDelegateKind) -> LiteRtTranscriberSession = { spec, delegate ->
            val modelFile = ModelCatalog.installedAssetFile(appContext, spec.id, ModelCatalog.ASSET_LITERT_MODEL)
            require(modelFile.exists()) { "LiteRT ASR model file is missing for ${spec.id}." }

            val cacheDir = File(ModelCatalog.cacheRoot(appContext), "asr_litert/${spec.id}/${spec.revision}").apply {
                mkdirs()
            }
            val nativeLibDir = appContext.applicationInfo.nativeLibraryDir.orEmpty()

            val baseOptions = when (delegate) {
                LiteRtDelegateKind.NPU -> {
                    val npuOptions = BaseOptions.DelegateOptions.NpuOptions.builder()
                        .setDispatchLibraryDirectory(nativeLibDir)
                        .setCompilerPluginLibraryDirectory(nativeLibDir)
                        .build()
                    BaseOptions.builder()
                        .setModelAssetPath(modelFile.absolutePath)
                        .setDelegate(Delegate.NPU)
                        .setDelegateOptions(npuOptions)
                        .build()
                }
                LiteRtDelegateKind.CPU -> {
                    val cpuOptions = BaseOptions.DelegateOptions.CpuOptions.builder()
                        .setNumThreads(CPU_FALLBACK_THREADS)
                        .setUseXnnpack(true)
                        .build()
                    BaseOptions.builder()
                        .setModelAssetPath(modelFile.absolutePath)
                        .setDelegate(Delegate.CPU)
                        .setDelegateOptions(cpuOptions)
                        .build()
                }
            }

            val options = AudioTranscriber.AudioTranscriberOptions.builder()
                .setBaseOptions(baseOptions)
                .setSampleRateHz(PcmResampler.TARGET_SAMPLE_RATE)
                .setEnableInterimResults(false)
                .setCacheDir(cacheDir.absolutePath)
                .build()

            val transcriber = AudioTranscriber.createFromOptions(appContext, options)
            MediaPipeAudioTranscriberSession(transcriber)
        }
    }
}
