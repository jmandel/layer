package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.TranscriptSegment
import dev.mandel.layer.inference.asr.LiteRtAudioTranscriber
import dev.mandel.layer.inference.asr.LiteRtDelegateKind
import dev.mandel.layer.inference.asr.LiteRtTranscriberSession
import dev.mandel.layer.inference.asr.ParakeetRecognizer
import dev.mandel.layer.inference.asr.RawLiteRtResult
import dev.mandel.layer.inference.asr.RawLiteRtSegment
import dev.mandel.layer.inference.asr.TranscriptionEngine
import dev.mandel.layer.inference.asr.WindowPlanner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LiteRtAsrTpuTest {

    // ---- DeviceSoc Tensor G6 / G5 / OTHER Detection ----

    @Test
    fun detectTensorSocClassifiesG6G5AndOtherCleanly() {
        // Explicit Google Tensor G6 / G5 models (with or without Google manufacturer).
        assertEquals(
            TensorSoc.TENSOR_G6,
            DeviceSoc.detectTensorSoc(socModel = "Tensor G6", hardware = "", board = "", socManufacturer = "Google"),
        )
        assertEquals(
            TensorSoc.TENSOR_G6,
            DeviceSoc.detectTensorSoc(socModel = "Google Tensor G6", hardware = "", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.TENSOR_G6,
            DeviceSoc.detectTensorSoc(socModel = "tensor_g6", hardware = "", board = "", socManufacturer = ""),
        )
        // Bare G6 / G5 allowed ONLY when socManufacturer explicitly contains "google".
        assertEquals(
            TensorSoc.TENSOR_G6,
            DeviceSoc.detectTensorSoc(socModel = "G6", hardware = "", board = "", socManufacturer = "Google"),
        )
        assertTrue(TensorSoc.TENSOR_G6.isTensorTpu)

        assertEquals(
            TensorSoc.TENSOR_G5,
            DeviceSoc.detectTensorSoc(socModel = "Tensor G5", hardware = "", board = "", socManufacturer = "Google"),
        )
        assertEquals(
            TensorSoc.TENSOR_G5,
            DeviceSoc.detectTensorSoc(socModel = "Google Tensor G5", hardware = "", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.TENSOR_G5,
            DeviceSoc.detectTensorSoc(socModel = "tensor-g5", hardware = "", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.TENSOR_G5,
            DeviceSoc.detectTensorSoc(socModel = "g5", hardware = "", board = "", socManufacturer = "Google"),
        )
        assertTrue(TensorSoc.TENSOR_G5.isTensorTpu)

        // Fallback to hardware / board when socModel is empty (e.g. API 30).
        assertEquals(
            TensorSoc.TENSOR_G6,
            DeviceSoc.detectTensorSoc(socModel = "", hardware = "google_tensor_g6", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.TENSOR_G5,
            DeviceSoc.detectTensorSoc(socModel = "", hardware = "", board = "tensor-g5", socManufacturer = ""),
        )

        // Non-Google chips containing G5 / G6 MUST NEVER false-positive as Tensor TPU!
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "Snapdragon G5", hardware = "", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "Helio G5", hardware = "", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "Exynos G6", hardware = "", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "G6", hardware = "", board = "", socManufacturer = "Qualcomm"),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "G6", hardware = "", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "g5", hardware = "", board = "", socManufacturer = ""),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "Tensor G6", hardware = "", board = "", socManufacturer = "Qualcomm"),
        )

        // Older Tensor generations and unrelated SoCs classify as OTHER.
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "Tensor G4", hardware = "", board = "", socManufacturer = "Google"),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "Google Tensor G3", hardware = "", board = "", socManufacturer = "Google"),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "SM8750", hardware = "qcom", board = "sun", socManufacturer = "QTI"),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "SM-G610F", hardware = "", board = "", socManufacturer = "Samsung"),
        )
        assertEquals(
            TensorSoc.OTHER,
            DeviceSoc.detectTensorSoc(socModel = "", hardware = "ranchu", board = "goldfish", socManufacturer = ""),
        )
        assertFalse(TensorSoc.OTHER.isTensorTpu)
    }

    // ---- ModelCatalog Tensor G6 / G5 / OTHER Selection & Exact SHA-256s ----

    @Test
    fun catalogSelectsVerifiedParakeetV3ArtifactAndOrderPerSoc() {
        val g6Catalog = ModelCatalog.asrModelsFor(TensorSoc.TENSOR_G6)
        assertEquals(
            listOf(
                ModelCatalog.PARAKEET_V3_TPU_ID,
                ModelCatalog.PARAKEET_CTC_110M_ID,
                ModelCatalog.SENSE_VOICE_SMALL_ID,
                ModelCatalog.PARAKEET_TDT_V2_ID,
            ),
            g6Catalog.map { it.id },
        )
        val g6 = g6Catalog.first()
        assertEquals("Parakeet v3 (Tensor TPU)", g6.label)
        assertEquals("On device · Tensor G6 TPU · 25 languages · 762 MB", g6.subtitle)
        assertEquals("r1-g6", g6.revision)
        assertEquals(
            "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful_Google_Tensor_G6.litertlm",
            g6.downloadUrl,
        )
        assertEquals(761_676_464L, g6.expectedBytes)
        assertEquals("eb2b1287c98b817c8dbe836a4148fea08b727887489edb753a693ba0e83d205f", g6.sha256)
        assertEquals(AsrArchitecture.LITERT_AUDIO_TRANSCRIBER, g6.architecture)
        assertEquals(1, g6.parallelWorkersCap)
        assertEquals(25, g6.languages.size)
        assertEquals(setOf(InputModality.AUDIO), g6.inputs)
        assertEquals(listOf(ModelCatalog.ASSET_LITERT_MODEL), g6.installedAssets.map { it.fileName })
        assertFalse(g6.installedAssets.any { it.fileName == ModelCatalog.ASSET_SILERO_VAD })
        assertEquals(WindowPlanner.DEFAULT_WINDOW_MS, TranscriptionEngine.windowSizeFor(g6))

        val g5Catalog = ModelCatalog.asrModelsFor(TensorSoc.TENSOR_G5)
        assertEquals(ModelCatalog.PARAKEET_V3_TPU_ID, g5Catalog.first().id)
        val g5 = g5Catalog.first()
        assertEquals("Parakeet v3 (Tensor TPU)", g5.label)
        assertEquals("On device · Tensor G5 TPU · 25 languages · 723 MB", g5.subtitle)
        assertEquals("r1-g5", g5.revision)
        assertEquals(
            "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful_Google_Tensor_G5.litertlm",
            g5.downloadUrl,
        )
        assertEquals(722_972_848L, g5.expectedBytes)
        assertEquals("67af330fd9b012d45f0a5f8af853a66be54310f2381f9a7a6eef21488540e2be", g5.sha256)

        val otherCatalog = ModelCatalog.asrModelsFor(TensorSoc.OTHER)
        assertEquals(
            listOf(
                ModelCatalog.PARAKEET_CTC_110M_ID,
                ModelCatalog.PARAKEET_V3_TPU_ID,
                ModelCatalog.SENSE_VOICE_SMALL_ID,
                ModelCatalog.PARAKEET_TDT_V2_ID,
            ),
            otherCatalog.map { it.id },
        )
        val cpu = otherCatalog[1]
        assertEquals("Parakeet v3 (LiteRT)", cpu.label)
        assertEquals("On device · LiteRT CPU · 25 languages · 615 MB", cpu.subtitle)
        assertEquals("r1-cpu", cpu.revision)
        assertEquals(
            "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful.litertlm",
            cpu.downloadUrl,
        )
        assertEquals(614_588_752L, cpu.expectedBytes)
        assertEquals("66c5a74cf6c2c1d2b990901f6cece5bb53e3214dbceafa0989900a6f0eeb3504", cpu.sha256)

        // On Tensor G6 with nothing installed, resolvePreferredAsr picks Parakeet v3 TPU first.
        assertEquals(
            ModelCatalog.PARAKEET_V3_TPU_ID,
            ModelCatalog.resolvePreferredAsr(preferredId = null, isInstalled = { false }, catalog = g6Catalog).id,
        )
        // Normalization accepts PARAKEET_V3_TPU_ID.
        assertEquals(
            ModelCatalog.PARAKEET_V3_TPU_ID,
            InferenceStore.normalizePreferredAsrModelId("  ${ModelCatalog.PARAKEET_V3_TPU_ID}  "),
        )
    }

    // ---- LiteRtAudioTranscriber Segment Mapping ----

    @Test
    fun mapSegmentsShiftsClampsFiltersBlanksAndFallsBackToText() {
        val raw = RawLiteRtResult(
            segments = listOf(
                RawLiteRtSegment("   ", fromTimestampMs = 0L, toTimestampMs = 500L),
                RawLiteRtSegment("  Hello   world. ", fromTimestampMs = 1_200L, toTimestampMs = 4_800L),
                RawLiteRtSegment("Trailing   speech.", fromTimestampMs = 28_000L, toTimestampMs = 35_000L),
            ),
            text = "Hello world. Trailing speech.",
        )

        val mapped = LiteRtAudioTranscriber.mapSegments(
            rawResult = raw,
            windowStartMs = 60_000L,
            windowEndMs = 90_000L,
        )
        assertEquals(
            listOf(
                TranscriptSegment(startMs = 61_200L, endMs = 64_800L, text = "Hello world."),
                TranscriptSegment(startMs = 88_000L, endMs = 90_000L, text = "Trailing speech."),
            ),
            mapped,
        )

        // Empty segments list falls back cleanly to rawResult.text.
        val fallback = LiteRtAudioTranscriber.mapSegments(
            rawResult = RawLiteRtResult(segments = emptyList(), text = "  Fallback   line. "),
            windowStartMs = 10_000L,
            windowEndMs = 25_000L,
        )
        assertEquals(
            listOf(TranscriptSegment(startMs = 10_000L, endMs = 25_000L, text = "Fallback line.")),
            fallback,
        )

        // Single segment with 0..0 timestamps spans the window cleanly.
        val zeroTs = LiteRtAudioTranscriber.mapSegments(
            rawResult = RawLiteRtResult(
                segments = listOf(RawLiteRtSegment("Untimed utterance.", 0L, 0L)),
                text = "Untimed utterance.",
            ),
            windowStartMs = 5_000L,
            windowEndMs = 15_000L,
        )
        assertEquals(
            listOf(TranscriptSegment(startMs = 5_000L, endMs = 15_000L, text = "Untimed utterance.")),
            zeroTs,
        )

        // Leading silence + trailing overshoot after an earlier preview window MUST NOT trigger
        // any backwards shift (MediaPipe endOfStream=true always resets cumulative_samples = 0).
        val leadingSilenceOvershoot = LiteRtAudioTranscriber.mapSegments(
            rawResult = RawLiteRtResult(
                segments = listOf(
                    RawLiteRtSegment("Delayed speech start.", 6_000L, 14_000L),
                    RawLiteRtSegment("Slightly overshooting end.", 25_000L, 30_900L),
                ),
                text = "Delayed speech start. Slightly overshooting end.",
            ),
            windowStartMs = 0L,
            windowEndMs = 30_000L,
        )
        assertEquals(
            listOf(
                TranscriptSegment(startMs = 6_000L, endMs = 14_000L, text = "Delayed speech start."),
                TranscriptSegment(startMs = 25_000L, endMs = 30_000L, text = "Slightly overshooting end."),
            ),
            leadingSilenceOvershoot,
        )
    }

    // ---- LiteRtAudioTranscriber NPU -> CPU Fallback & Lifecycle ----

    @Test
    fun npuCreateOrPrewarmFailureFallsBackSafelyToCpuAndReusesWarmSession() = runBlocking {
        val attempts = ArrayList<LiteRtDelegateKind>()
        val closedCount = AtomicInteger(0)
        val clock = AtomicLong(1_000L)

        val transcriber = LiteRtAudioTranscriber(
            sessionFactory = { _, delegate ->
                attempts += delegate
                if (delegate == LiteRtDelegateKind.NPU) {
                    object : LiteRtTranscriberSession {
                        override fun prewarm() {
                            throw IllegalStateException("Simulated NPU dispatch init failure")
                        }

                        override fun transcribe(samples16k: FloatArray, endOfStream: Boolean): RawLiteRtResult {
                            error("Should not transcribe on failed NPU session")
                        }

                        override fun close() {
                            closedCount.incrementAndGet()
                        }
                    }
                } else {
                    object : LiteRtTranscriberSession {
                        override fun prewarm() = Unit

                        override fun transcribe(samples16k: FloatArray, endOfStream: Boolean): RawLiteRtResult {
                            assertTrue(endOfStream)
                            return RawLiteRtResult(
                                segments = listOf(RawLiteRtSegment("CPU fallback ok", 500L, 2_500L)),
                                text = "CPU fallback ok",
                            )
                        }

                        override fun close() {
                            closedCount.incrementAndGet()
                        }
                    }
                }
            },
            defaultPreferNpu = { true },
            clockMs = { clock.get() },
        )

        val first = transcriber.transcribeWindow(
            modelId = ModelCatalog.PARAKEET_V3_TPU_ID,
            samples16k = FloatArray(16_000),
            windowStartMs = 0L,
            windowEndMs = 30_000L,
        )
        assertEquals(listOf(TranscriptSegment(500L, 2_500L, "CPU fallback ok")), first)
        assertEquals("CPU", transcriber.activeDelegateLabel)
        assertTrue(transcriber.isLoaded)
        assertEquals(listOf(LiteRtDelegateKind.NPU, LiteRtDelegateKind.CPU), attempts)
        assertEquals("Failed NPU session must be closed", 1, closedCount.get())

        // Second window reuses warm CPU session without re-failing NPU.
        clock.set(5_000L)
        val second = transcriber.transcribeWindow(
            modelId = ModelCatalog.PARAKEET_V3_TPU_ID,
            samples16k = FloatArray(16_000),
            windowStartMs = 30_000L,
            windowEndMs = 60_000L,
        )
        assertEquals(listOf(TranscriptSegment(30_500L, 32_500L, "CPU fallback ok")), second)
        assertEquals(2, attempts.size)

        // Idle unload respects idle threshold.
        clock.set(50_000L)
        assertFalse(transcriber.unloadIfIdle(idleMs = 90_000L))
        assertTrue(transcriber.isLoaded)

        clock.set(100_000L)
        assertTrue(transcriber.unloadIfIdle(idleMs = 90_000L))
        assertFalse(transcriber.isLoaded)
        assertNull(transcriber.activeDelegateLabel)
        assertEquals(2, closedCount.get())
    }

    @Test
    fun npuTranscribeRuntimeFailureFallsBackToCpuOnSameWindow() = runBlocking {
        val attempts = ArrayList<LiteRtDelegateKind>()
        val transcriber = LiteRtAudioTranscriber(
            sessionFactory = { _, delegate ->
                attempts += delegate
                object : LiteRtTranscriberSession {
                    override fun prewarm() = Unit

                    override fun transcribe(samples16k: FloatArray, endOfStream: Boolean): RawLiteRtResult {
                        if (delegate == LiteRtDelegateKind.NPU) {
                            throw RuntimeException("Simulated NPU runtime execution error")
                        }
                        return RawLiteRtResult(
                            segments = listOf(RawLiteRtSegment("Recovered on CPU", 1_000L, 3_000L)),
                            text = "Recovered on CPU",
                        )
                    }

                    override fun close() = Unit
                }
            },
            defaultPreferNpu = { true },
        )

        val segs = transcriber.transcribeWindow(
            modelId = ModelCatalog.PARAKEET_V3_TPU_ID,
            samples16k = FloatArray(16_000),
            windowStartMs = 10_000L,
            windowEndMs = 40_000L,
        )
        assertEquals(listOf(TranscriptSegment(11_000L, 13_000L, "Recovered on CPU")), segs)
        assertEquals("CPU", transcriber.activeDelegateLabel)
        assertEquals(listOf(LiteRtDelegateKind.NPU, LiteRtDelegateKind.CPU), attempts)

        transcriber.unloadNow()
        assertFalse(transcriber.isLoaded)
    }

    @Test
    fun npuInitAndCpuFallbackDoubleFailurePreservesOriginalNpuError() = runBlocking {
        val npuErr = IllegalStateException("NPU compiler plugin failed to open EdgeTPU device")
        val cpuErr = RuntimeException("unresolved custom op: DISPATCH_OP")
        val transcriber = LiteRtAudioTranscriber(
            sessionFactory = { _, delegate ->
                if (delegate == LiteRtDelegateKind.NPU) {
                    throw npuErr
                } else {
                    throw cpuErr
                }
            },
            defaultPreferNpu = { true },
        )

        var caught: Throwable? = null
        try {
            transcriber.transcribeWindow(
                modelId = ModelCatalog.PARAKEET_V3_TPU_ID,
                samples16k = FloatArray(16_000),
                windowStartMs = 0L,
                windowEndMs = 30_000L,
            )
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue("Expected failure when both NPU and CPU fail", caught != null)
        assertEquals("Original NPU failure must be preserved as primary cause", npuErr, caught!!.cause)
        assertTrue(
            "CPU fallback error must be preserved as suppressed",
            caught.suppressed.contains(cpuErr),
        )
        assertTrue(caught.message.orEmpty().contains("EdgeTPU device"))
        assertTrue(caught.message.orEmpty().contains("DISPATCH_OP"))
        assertFalse(transcriber.isLoaded)
    }

    @Test
    fun npuTranscribeAndCpuFallbackDoubleFailurePreservesOriginalNpuError() = runBlocking {
        val npuErr = RuntimeException("EdgeTPU invocation timed out")
        val cpuErr = IllegalStateException("unresolved custom op: DISPATCH_OP")
        val transcriber = LiteRtAudioTranscriber(
            sessionFactory = { _, delegate ->
                if (delegate == LiteRtDelegateKind.NPU) {
                    object : LiteRtTranscriberSession {
                        override fun prewarm() = Unit
                        override fun transcribe(samples16k: FloatArray, endOfStream: Boolean): RawLiteRtResult {
                            throw npuErr
                        }
                        override fun close() = Unit
                    }
                } else {
                    throw cpuErr
                }
            },
            defaultPreferNpu = { true },
        )

        var caught: Throwable? = null
        try {
            transcriber.transcribeWindow(
                modelId = ModelCatalog.PARAKEET_V3_TPU_ID,
                samples16k = FloatArray(16_000),
                windowStartMs = 0L,
                windowEndMs = 30_000L,
            )
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue("Expected failure when both NPU transcribe and CPU fallback fail", caught != null)
        assertEquals("Original NPU transcribe error must be preserved as primary cause", npuErr, caught!!.cause)
        assertTrue(
            "CPU fallback error must be preserved as suppressed",
            caught.suppressed.contains(cpuErr),
        )
        assertTrue(caught.message.orEmpty().contains("EdgeTPU invocation timed out"))
        assertTrue(caught.message.orEmpty().contains("DISPATCH_OP"))
        assertFalse(transcriber.isLoaded)
    }

    @Test
    fun sherpaConfigBuilderRejectsLiteRtArchitecture() {
        val tmpDir = Files.createTempDirectory("layer_litert_cfg_").toFile()
        try {
            File(tmpDir, ModelCatalog.ASSET_TOKENS).writeText("t")
            var threw = false
            try {
                ParakeetRecognizer.buildRecognizerConfig(
                    spec = ModelCatalog.parakeetV3SpecFor(TensorSoc.TENSOR_G6),
                    modelDir = tmpDir,
                    numThreads = 2,
                )
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Sherpa config builder must reject LITERT_AUDIO_TRANSCRIBER specs", threw)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
