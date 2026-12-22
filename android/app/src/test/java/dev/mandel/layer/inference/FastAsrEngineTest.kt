package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.TranscriptionPriority
import dev.mandel.layer.client.inference.TranscriptionThermalState
import dev.mandel.layer.inference.asr.ActiveTranscriptionHandle
import dev.mandel.layer.inference.asr.AsrWorkerSession
import dev.mandel.layer.inference.asr.ParakeetRecognizer
import dev.mandel.layer.inference.asr.RecognitionOutput
import dev.mandel.layer.inference.asr.SpeechChunk
import dev.mandel.layer.inference.asr.ThermalGovernor
import dev.mandel.layer.inference.asr.TimedToken
import dev.mandel.layer.inference.asr.TranscriptionEngine
import dev.mandel.layer.inference.asr.WindowPlanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FastAsrEngineTest {

    // ---- ModelCatalog & Preferred ASR Selection ----

    @Test
    fun asrCatalogOrdersFastDefaultFirstWithExactHashesAndCapabilities() {
        assertEquals(
            listOf(
                ModelCatalog.PARAKEET_CTC_110M_ID,
                ModelCatalog.PARAKEET_TDT_V2_ID,
                ModelCatalog.SENSE_VOICE_SMALL_ID,
            ),
            ModelCatalog.ASR_MODELS.map { it.id },
        )

        val p110 = ModelCatalog.asrById(ModelCatalog.PARAKEET_CTC_110M_ID)!!
        assertEquals("Parakeet 110M", p110.label)
        assertEquals(AsrArchitecture.NEMO_CTC, p110.architecture)
        assertEquals(3, p110.parallelWorkersCap)
        assertEquals(setOf("en"), p110.languages)
        assertEquals(104_337_827L + 643_854L, p110.expectedBytes)
        assertEquals("17f945007b52ccd8b7200ffc7c5652e9e8e961dfdf479cefcabd06cf5703630b", p110.assets[0].sha256)
        assertTrue(p110.assets[0].isTarBz2Archive)
        assertEquals(
            listOf(ModelCatalog.ASSET_MODEL, ModelCatalog.ASSET_TOKENS, ModelCatalog.ASSET_SILERO_VAD),
            p110.installedAssets.map { it.fileName },
        )
        assertEquals(131_652_171L, p110.installedAssets[0].sizeBytes)
        assertEquals("9177a9146cf32ee0cc8152276ef95116f312018d316be37ccf57f7efea81fc1a", p110.installedAssets[0].sha256)
        assertEquals(9_953L, p110.installedAssets[1].sizeBytes)
        assertEquals("450e56bd2f036fe5b6aa821865838cc5aa9d8b0106134ce9a9ba0664abe6cd10", p110.installedAssets[1].sha256)
        assertEquals(WindowPlanner.FAST_CTC_WINDOW_MS, TranscriptionEngine.windowSizeFor(p110))

        val p06 = ModelCatalog.asrById(ModelCatalog.PARAKEET_TDT_V2_ID)!!
        assertEquals("Parakeet TDT 0.6B v2", p06.label)
        assertEquals(AsrArchitecture.NEMO_TRANSDUCER, p06.architecture)
        assertEquals(1, p06.parallelWorkersCap)
        assertEquals(WindowPlanner.DEFAULT_WINDOW_MS, TranscriptionEngine.windowSizeFor(p06))

        val sv = ModelCatalog.asrById(ModelCatalog.SENSE_VOICE_SMALL_ID)!!
        assertEquals("SenseVoice Small", sv.label)
        assertEquals(AsrArchitecture.SENSE_VOICE, sv.architecture)
        assertEquals(2, sv.parallelWorkersCap)
        assertEquals(setOf("en", "zh", "ja", "ko", "yue"), sv.languages)
        assertEquals(237_115_547L + 315_894L + 643_854L, sv.expectedBytes)
        assertEquals("12ca1a2ae7ecf3e0019ef2822307ee0b5cadc9196569e379b4c4026f8205276d", sv.assets[0].sha256)
        assertEquals("f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc", sv.assets[1].sha256)
        assertEquals(WindowPlanner.FAST_CTC_WINDOW_MS, TranscriptionEngine.windowSizeFor(sv))
    }

    @Test
    fun preferredAsrModelResolutionAndCapabilityOrderingFollowPolicy() {
        // 1. Nothing installed, no preference -> defaults to fastest model (Parakeet 110M).
        val noneInstalled: (String) -> Boolean = { false }
        assertEquals(
            ModelCatalog.PARAKEET_CTC_110M_ID,
            ModelCatalog.resolvePreferredAsr(null, noneInstalled).id,
        )

        // 2. Nothing installed, valid explicit preference -> honors valid preference.
        assertEquals(
            ModelCatalog.SENSE_VOICE_SMALL_ID,
            ModelCatalog.resolvePreferredAsr(ModelCatalog.SENSE_VOICE_SMALL_ID, noneInstalled).id,
        )

        // 3. Existing phone with only Parakeet 0.6B installed -> keeps working seamlessly!
        val only06Installed: (String) -> Boolean = { it == ModelCatalog.PARAKEET_TDT_V2_ID }
        assertEquals(
            ModelCatalog.PARAKEET_TDT_V2_ID,
            ModelCatalog.resolvePreferredAsr(null, only06Installed).id,
        )
        // Even if preference points to an uninstalled model, falls back to the installed 0.6B.
        assertEquals(
            ModelCatalog.PARAKEET_TDT_V2_ID,
            ModelCatalog.resolvePreferredAsr(ModelCatalog.PARAKEET_CTC_110M_ID, only06Installed).id,
        )

        // 4. Both 110M and 0.6B installed: explicit preference selects 0.6B and places it first in capabilities!
        val bothInstalled: (String) -> Boolean = {
            it == ModelCatalog.PARAKEET_CTC_110M_ID || it == ModelCatalog.PARAKEET_TDT_V2_ID
        }
        assertEquals(
            ModelCatalog.PARAKEET_TDT_V2_ID,
            ModelCatalog.resolvePreferredAsr(ModelCatalog.PARAKEET_TDT_V2_ID, bothInstalled).id,
        )
        assertEquals(
            listOf(
                ModelCatalog.PARAKEET_TDT_V2_ID,
                ModelCatalog.PARAKEET_CTC_110M_ID,
                ModelCatalog.SENSE_VOICE_SMALL_ID,
            ),
            ModelCatalog.orderedAsrModels(ModelCatalog.PARAKEET_TDT_V2_ID, bothInstalled).map { it.id },
        )

        // 5. Both 0.6B and SenseVoice installed, no preference -> catalog order picks 0.6B (#2) over SenseVoice (#3).
        val svAnd06: (String) -> Boolean = {
            it == ModelCatalog.SENSE_VOICE_SMALL_ID || it == ModelCatalog.PARAKEET_TDT_V2_ID
        }
        assertEquals(
            ModelCatalog.PARAKEET_TDT_V2_ID,
            ModelCatalog.resolvePreferredAsr(null, svAnd06).id,
        )

        // 6. InferenceStore normalization accepts only valid ASR model IDs.
        assertEquals(
            ModelCatalog.PARAKEET_CTC_110M_ID,
            InferenceStore.normalizePreferredAsrModelId("  ${ModelCatalog.PARAKEET_CTC_110M_ID}  "),
        )
        assertNull(InferenceStore.normalizePreferredAsrModelId(""))
        assertNull(InferenceStore.normalizePreferredAsrModelId(ModelCatalog.GEMMA_4_E2B_ID))
        assertNull(InferenceStore.normalizePreferredAsrModelId("parakeet-tdt-0.6b-v3-tpu"))
        assertNull(InferenceStore.normalizePreferredAsrModelId("nonexistent-asr"))
    }

    // ---- ModelDownloader .tar.bz2 Extraction + Security Tests ----

    @Test
    fun tarBz2ExtractionExtractsOnlyPinnedMembersAndVerifiesSha256() = runBlocking {
        val workDir = Files.createTempDirectory("layer_tarbz2_ok_").toFile()
        try {
            val modelBytes = "fake-parakeet-110m-onnx-weights-payload".toByteArray(Charsets.UTF_8)
            val tokensBytes = "<blk> 0\n▁hello 1\n▁world 2\n".toByteArray(Charsets.UTF_8)
            val readmeBytes = "unpinned-readme-should-be-ignored".toByteArray(Charsets.UTF_8)

            val archive = File(workDir, "model.tar.bz2")
            writeTarBz2(
                archive,
                listOf(
                    TarSpec("./sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8/", null, isDir = true),
                    TarSpec("./sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8/README.md", readmeBytes),
                    TarSpec("./sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8/model.int8.onnx", modelBytes),
                    TarSpec("./sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8/tokens.txt", tokensBytes),
                ),
            )

            val outDir = File(workDir, "staging")
            val members = listOf(
                ArchiveMember(
                    fileName = ModelCatalog.ASSET_MODEL,
                    archivePath = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8/model.int8.onnx",
                    sizeBytes = modelBytes.size.toLong(),
                    sha256 = sha256Hex(modelBytes),
                ),
                ArchiveMember(
                    fileName = ModelCatalog.ASSET_TOKENS,
                    archivePath = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8/tokens.txt",
                    sizeBytes = tokensBytes.size.toLong(),
                    sha256 = sha256Hex(tokensBytes),
                ),
            )

            var progressTotal = 0L
            ModelDownloader.extractPinnedTarBz2(archive, outDir, members) { progressTotal += it }

            assertEquals((modelBytes.size + tokensBytes.size).toLong(), progressTotal)
            assertTrue(File(outDir, ModelCatalog.ASSET_MODEL).exists())
            assertTrue(File(outDir, ModelCatalog.ASSET_TOKENS).exists())
            assertFalse("Unpinned files must NOT be extracted", File(outDir, "README.md").exists())
            assertEquals(String(modelBytes), File(outDir, ModelCatalog.ASSET_MODEL).readText())
            assertEquals(String(tokensBytes), File(outDir, ModelCatalog.ASSET_TOKENS).readText())
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun tarBz2ExtractionRejectsPathTraversalSymlinksAndBadChecksums() = runBlocking {
        val workDir = Files.createTempDirectory("layer_tarbz2_sec_").toFile()
        try {
            val goodBytes = "good".toByteArray(Charsets.UTF_8)
            val goodMember = listOf(
                ArchiveMember(
                    fileName = ModelCatalog.ASSET_TOKENS,
                    archivePath = "pkg/tokens.txt",
                    sizeBytes = goodBytes.size.toLong(),
                    sha256 = sha256Hex(goodBytes),
                ),
            )

            // 1. Relative traversal `../evil.txt` must fail with SecurityException.
            val traversalArchive = File(workDir, "traversal.tar.bz2")
            writeTarBz2(
                traversalArchive,
                listOf(
                    TarSpec("../evil.txt", "pwn".toByteArray()),
                    TarSpec("pkg/tokens.txt", goodBytes),
                ),
            )
            assertThrows<SecurityException> {
                ModelDownloader.extractPinnedTarBz2(traversalArchive, File(workDir, "out1"), goodMember)
            }

            // 2. Absolute path `/etc/passwd` must fail with SecurityException.
            val absArchive = File(workDir, "abs.tar.bz2")
            writeTarBz2(
                absArchive,
                listOf(
                    TarSpec("/etc/passwd", "root:x".toByteArray()),
                    TarSpec("pkg/tokens.txt", goodBytes),
                ),
            )
            assertThrows<SecurityException> {
                ModelDownloader.extractPinnedTarBz2(absArchive, File(workDir, "out2"), goodMember)
            }

            // 3. Symlink masquerading as pinned member must fail with SecurityException.
            val symlinkArchive = File(workDir, "symlink.tar.bz2")
            writeTarBz2(
                symlinkArchive,
                listOf(
                    TarSpec("pkg/tokens.txt", null, linkTarget = "/etc/hosts"),
                ),
            )
            assertThrows<SecurityException> {
                ModelDownloader.extractPinnedTarBz2(symlinkArchive, File(workDir, "out3"), goodMember)
            }

            // 4. SHA-256 mismatch must fail with IllegalStateException and leave no extracted file.
            val badShaArchive = File(workDir, "badsha.tar.bz2")
            writeTarBz2(
                badShaArchive,
                listOf(TarSpec("pkg/tokens.txt", "tampered".toByteArray())),
            )
            val badOut = File(workDir, "out4")
            assertThrows<IllegalStateException> {
                ModelDownloader.extractPinnedTarBz2(
                    badShaArchive,
                    badOut,
                    listOf(
                        ArchiveMember(
                            fileName = ModelCatalog.ASSET_TOKENS,
                            archivePath = "pkg/tokens.txt",
                            sizeBytes = "tampered".length.toLong(),
                            sha256 = "0".repeat(64),
                        ),
                    ),
                )
            }
            assertFalse(File(badOut, ModelCatalog.ASSET_TOKENS).exists())

            // 5. Missing required member must fail with IllegalStateException.
            val missingArchive = File(workDir, "missing.tar.bz2")
            writeTarBz2(missingArchive, listOf(TarSpec("pkg/other.txt", "x".toByteArray())))
            assertThrows<IllegalStateException> {
                ModelDownloader.extractPinnedTarBz2(missingArchive, File(workDir, "out5"), goodMember)
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    // ---- ParakeetRecognizer Multi-Architecture, Tag Stripping & Parallel Batch ----

    @Test
    fun buildRecognizerConfigCoversNemoCtcSenseVoiceAndNemoTransducer() {
        val tmpDir = Files.createTempDirectory("layer_asr_cfg_").toFile()
        try {
            File(tmpDir, ModelCatalog.ASSET_MODEL).writeText("m")
            File(tmpDir, ModelCatalog.ASSET_ENCODER).writeText("e")
            File(tmpDir, ModelCatalog.ASSET_DECODER).writeText("d")
            File(tmpDir, ModelCatalog.ASSET_JOINER).writeText("j")
            File(tmpDir, ModelCatalog.ASSET_TOKENS).writeText("t")

            val ctcCfg = ParakeetRecognizer.buildRecognizerConfig(
                spec = ModelCatalog.asrById(ModelCatalog.PARAKEET_CTC_110M_ID)!!,
                modelDir = tmpDir,
                numThreads = 2,
            )
            assertEquals("nemo_ctc", ctcCfg.modelConfig.modelType)
            assertEquals(File(tmpDir, ModelCatalog.ASSET_MODEL).absolutePath, ctcCfg.modelConfig.nemo.model)
            assertEquals(2, ctcCfg.modelConfig.numThreads)

            val svCfg = ParakeetRecognizer.buildRecognizerConfig(
                spec = ModelCatalog.asrById(ModelCatalog.SENSE_VOICE_SMALL_ID)!!,
                modelDir = tmpDir,
                numThreads = 2,
                sessionLanguage = ParakeetRecognizer.normalizeSenseVoiceLanguage("en-US"),
            )
            assertEquals("", svCfg.modelConfig.modelType)
            assertEquals(File(tmpDir, ModelCatalog.ASSET_MODEL).absolutePath, svCfg.modelConfig.senseVoice.model)
            assertEquals("en", svCfg.modelConfig.senseVoice.language)
            assertTrue(svCfg.modelConfig.senseVoice.useInverseTextNormalization)

            val tdtCfg = ParakeetRecognizer.buildRecognizerConfig(
                spec = ModelCatalog.asrById(ModelCatalog.PARAKEET_TDT_V2_ID)!!,
                modelDir = tmpDir,
                numThreads = 4,
            )
            assertEquals("nemo_transducer", tdtCfg.modelConfig.modelType)
            assertEquals(File(tmpDir, ModelCatalog.ASSET_ENCODER).absolutePath, tdtCfg.modelConfig.transducer.encoder)
            assertEquals(4, tdtCfg.modelConfig.numThreads)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun senseVoiceTagStrippingRemovesMetadataTagsFromTextAndTokens() {
        val rawText = "<|en|><|NEUTRAL|><|Speech|><|withitn|>Hello world, this is SenseVoice."
        val rawTokens = listOf(
            TimedToken("<|en|>", 0.0f),
            TimedToken("<|NEUTRAL|>", 0.0f),
            TimedToken("<|Speech|>", 0.0f),
            TimedToken("<|withitn|>", 0.0f),
            TimedToken("▁Hello", 0.10f),
            TimedToken("▁world,", 0.40f),
            TimedToken("▁this", 0.70f),
            TimedToken("▁is", 0.90f),
            TimedToken("▁SenseVoice.", 1.10f),
        )

        val cleaned = ParakeetRecognizer.sanitizeOutput(rawText, rawTokens, AsrArchitecture.SENSE_VOICE)
        assertEquals("Hello world, this is SenseVoice.", cleaned.text)
        assertEquals(5, cleaned.tokens.size)
        assertEquals("▁Hello", cleaned.tokens.first().text)
        assertEquals("▁SenseVoice.", cleaned.tokens.last().text)

        // Non-SenseVoice models pass through untouched.
        val untouched = ParakeetRecognizer.sanitizeOutput("<|keep|>", listOf(TimedToken("<|keep|>", 0f)), AsrArchitecture.NEMO_CTC)
        assertEquals("<|keep|>", untouched.text)
        assertEquals(1, untouched.tokens.size)
    }

    @Test
    fun parallelBatchRunsThreeWorkersConcurrentlyPreservesOrderAndManagesMemorySafely() = runBlocking {
        val activeSessions = AtomicInteger(0)
        val createdCount = AtomicInteger(0)
        val releasedBeforeRecreate = AtomicInteger(0)
        val overlapOnReload = AtomicInteger(0)

        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val threeRunningLatch = CountDownLatch(3)

        val recognizer = ParakeetRecognizer(
            workerFactory = { spec, threads, _ ->
                // Track live count so we verify release-before-create on model/thread switch.
                val live = activeSessions.incrementAndGet()
                val workerId = createdCount.incrementAndGet()
                if (live > spec.parallelWorkersCap) {
                    overlapOnReload.incrementAndGet()
                }
                object : AsrWorkerSession {
                    override fun decode(samples16k: FloatArray): RecognitionOutput {
                        val cur = inFlight.incrementAndGet()
                        maxConcurrent.accumulateAndGet(cur, ::maxOf)
                        threeRunningLatch.countDown()
                        // Slow down chunk 0 so workers 1 & 2 finish chunks 1..5 first, proving order preservation!
                        val chunkTag = samples16k[0].toInt()
                        if (chunkTag == 0) {
                            threeRunningLatch.await(1, TimeUnit.SECONDS)
                            Thread.sleep(60L)
                        } else {
                            Thread.sleep(5L)
                        }
                        inFlight.decrementAndGet()
                        return RecognitionOutput(
                            text = "chunk-$chunkTag-w$workerId-t$threads",
                            tokens = listOf(TimedToken("▁chunk$chunkTag", 0.1f, 0.2f)),
                        )
                    }

                    override fun release() {
                        if (activeSessions.decrementAndGet() == 0) {
                            releasedBeforeRecreate.incrementAndGet()
                        }
                    }
                }
            },
            computeDispatcher = Dispatchers.Default,
        )

        val chunks = List(6) { i -> floatArrayOf(i.toFloat()) }
        val results = recognizer.recognizeBatch(
            modelId = ModelCatalog.PARAKEET_CTC_110M_ID,
            chunks = chunks,
            workers = 3,
            threadsPerWorker = 2,
            language = "en",
        )

        assertEquals(6, results.size)
        assertEquals(3, recognizer.loadedWorkerCount)
        assertEquals(3, activeSessions.get())
        assertEquals(3, maxConcurrent.get())
        assertEquals(0, overlapOnReload.get())
        // Strict input order preserved despite chunk 0 finishing last!
        assertEquals(
            listOf("▁chunk0", "▁chunk1", "▁chunk2", "▁chunk3", "▁chunk4", "▁chunk5"),
            results.map { it.tokens.first().text },
        )

        // Thermal REDUCED (3x2 -> 1x2): immediately drops workers #2 and #3 WITHOUT reloading worker #1!
        val createdBeforeShrink = createdCount.get()
        recognizer.recognizeBatch(
            modelId = ModelCatalog.PARAKEET_CTC_110M_ID,
            chunks = listOf(floatArrayOf(9f)),
            workers = 1,
            threadsPerWorker = 2,
            language = "en",
        )
        assertEquals(1, recognizer.loadedWorkerCount)
        assertEquals(1, activeSessions.get())
        assertEquals("Shrinking 3x2 -> 1x2 must reuse worker #1 without reloading", createdBeforeShrink, createdCount.get())

        // Re-expand to 3x2 and verify explicit shrinkPool(1) drops workers #2 and #3 cleanly.
        recognizer.ensurePoolLoaded(
            modelId = ModelCatalog.PARAKEET_CTC_110M_ID,
            workers = 3,
            threadsPerWorker = 2,
            language = "en",
        )
        assertEquals(3, recognizer.loadedWorkerCount)
        assertEquals(3, activeSessions.get())
        recognizer.shrinkPool(1)
        assertEquals(1, recognizer.loadedWorkerCount)
        assertEquals(1, activeSessions.get())

        // Switching to Parakeet 0.6B (parallelWorkersCap = 1): must unload old session FIRST and cap workers to 1!
        recognizer.recognizeBatch(
            modelId = ModelCatalog.PARAKEET_TDT_V2_ID,
            chunks = listOf(floatArrayOf(1f), floatArrayOf(2f)),
            workers = 3, // should be clamped to 1!
            threadsPerWorker = 4,
            language = "en",
        )
        assertEquals(1, recognizer.loadedWorkerCount)
        assertEquals(1, activeSessions.get())
        assertTrue("Previous session must have been released before recreating", releasedBeforeRecreate.get() >= 1)
        assertEquals(0, overlapOnReload.get())

        recognizer.unloadNow()
        assertFalse(recognizer.isLoaded)
        assertEquals(0, activeSessions.get())
    }

    @Test
    fun singleChunkWindowPreservesWarmThreeByTwoTopologyWithoutSessionThrashing() = runBlocking {
        val createdThreads = ArrayList<Int>()
        val recognizer = ParakeetRecognizer(
            workerFactory = { _, threads, _ ->
                createdThreads += threads
                object : AsrWorkerSession {
                    override fun decode(samples16k: FloatArray): RecognitionOutput =
                        RecognitionOutput(
                            text = "ok",
                            tokens = listOf(TimedToken("▁ok", 0.1f, 0.2f)),
                        )

                    override fun release() = Unit
                }
            },
            computeDispatcher = Dispatchers.Default,
        )

        val ctcSpec = ModelCatalog.asrById(ModelCatalog.PARAKEET_CTC_110M_ID)!!
        val thermal = ThermalGovernor(availableProcessors = 7)

        // Warm up 3x2 parallel worker pool (3 sessions x 2 threads).
        recognizer.recognizeBatch(
            modelId = ctcSpec.id,
            chunks = listOf(floatArrayOf(1f), floatArrayOf(2f), floatArrayOf(3f)),
            workers = 3,
            threadsPerWorker = 2,
            language = "en",
        )
        assertEquals(listOf(2, 2, 2), createdThreads)
        assertEquals(3, recognizer.loadedWorkerCount)

        // A 1-chunk window in NORMAL thermal state MUST keep threadsPerWorker=2 and reuse the warm pool!
        val singleChunk = listOf(
            SpeechChunk(
                samples = floatArrayOf(4f),
                startMs = 60_000L,
                endMs = 75_000L,
            ),
        )
        val outcome = TranscriptionEngine.recognizeChunksSequentially(
            speechChunks = singleChunk,
            modelSpec = ctcSpec,
            priority = TranscriptionPriority.INTERACTIVE,
            language = "en",
            thermalGovernor = thermal,
            recognizer = recognizer,
            handle = ActiveTranscriptionHandle(),
            isPreempted = { false },
            lastThermal = TranscriptionThermalState.NORMAL,
            onThermalChanged = {},
            onCriticalUnload = {},
        )

        assertTrue(outcome is TranscriptionEngine.ChunkLoopOutcome.Completed)
        assertEquals(
            "Single-chunk window must reuse warm 3x2 sessions without tearing down to load 1x4",
            listOf(2, 2, 2),
            createdThreads,
        )
        assertEquals(3, recognizer.loadedWorkerCount)

        // Subsequent 3-chunk window also reuses the exact same 3 warm sessions.
        recognizer.recognizeBatch(
            modelId = ctcSpec.id,
            chunks = listOf(floatArrayOf(5f), floatArrayOf(6f), floatArrayOf(7f)),
            workers = 3,
            threadsPerWorker = 2,
            language = "en",
        )
        assertEquals(listOf(2, 2, 2), createdThreads)
        recognizer.unloadNow()
    }

    @Test
    fun thermalPausedInsideChunkLoopBreaksInteractiveAndDefersBackgroundWithoutLoadingOneThreadSession() = runBlocking {
        val ctcSpec = ModelCatalog.asrById(ModelCatalog.PARAKEET_CTC_110M_ID)!!

        // 1. INTERACTIVE: escalates to PAUSED after chunk 0 -> breaks to cooldown without decoding chunk 1 or loading 1-thread session.
        val interactiveCreatedThreads = ArrayList<Int>()
        val interactiveDecoded = AtomicInteger(0)
        val interactiveThermal = ThermalGovernor(availableProcessors = 7)
        val interactiveRecognizer = ParakeetRecognizer(
            workerFactory = { _, threads, _ ->
                interactiveCreatedThreads += threads
                object : AsrWorkerSession {
                    override fun decode(samples16k: FloatArray): RecognitionOutput {
                        if (interactiveDecoded.incrementAndGet() == 1) {
                            interactiveThermal.onRawStatus(ThermalGovernor.RAW_SEVERE)
                        }
                        return RecognitionOutput("hello", listOf(TimedToken("▁hello", 0.1f, 0.2f)))
                    }

                    override fun release() = Unit
                }
            },
            computeDispatcher = Dispatchers.Default,
        )
        // Warm 3x2 pool before entering sequential chunk loop.
        interactiveRecognizer.ensurePoolLoaded(ctcSpec.id, workers = 3, threadsPerWorker = 2, language = "en")
        assertEquals(listOf(2, 2, 2), interactiveCreatedThreads)

        val observedInteractiveThermals = ArrayList<TranscriptionThermalState>()
        val chunks = listOf(
            SpeechChunk(samples = floatArrayOf(1f), startMs = 0L, endMs = 10_000L),
            SpeechChunk(samples = floatArrayOf(2f), startMs = 10_000L, endMs = 20_000L),
        )
        val interactiveOutcome = TranscriptionEngine.recognizeChunksSequentially(
            speechChunks = chunks,
            modelSpec = ctcSpec,
            priority = TranscriptionPriority.INTERACTIVE,
            language = "en",
            thermalGovernor = interactiveThermal,
            recognizer = interactiveRecognizer,
            handle = ActiveTranscriptionHandle(),
            isPreempted = { false },
            lastThermal = TranscriptionThermalState.NORMAL,
            onThermalChanged = { observedInteractiveThermals += it },
            onCriticalUnload = {},
        )

        assertEquals(TranscriptionEngine.ChunkLoopOutcome.PausedForCooldown, interactiveOutcome)
        assertEquals("Chunk 1 must not be decoded once thermal enters PAUSED", 1, interactiveDecoded.get())
        assertEquals(listOf(TranscriptionThermalState.PAUSED), observedInteractiveThermals)
        assertEquals(1, interactiveRecognizer.loadedWorkerCount)
        assertFalse("Must never load a 1-thread session while PAUSED", 1 in interactiveCreatedThreads)
        assertEquals(listOf(2, 2, 2), interactiveCreatedThreads)
        interactiveRecognizer.unloadNow()

        // 2. BACKGROUND: enters PAUSED -> emits resumable BUSY failure immediately without loading a 1-thread session.
        val bgCreatedThreads = ArrayList<Int>()
        val bgDecoded = AtomicInteger(0)
        val bgThermal = ThermalGovernor(availableProcessors = 8)
        bgThermal.onRawStatus(ThermalGovernor.RAW_SEVERE)
        val bgRecognizer = ParakeetRecognizer(
            workerFactory = { _, threads, _ ->
                bgCreatedThreads += threads
                object : AsrWorkerSession {
                    override fun decode(samples16k: FloatArray): RecognitionOutput {
                        bgDecoded.incrementAndGet()
                        return RecognitionOutput("never", emptyList())
                    }

                    override fun release() = Unit
                }
            },
            computeDispatcher = Dispatchers.Default,
        )

        val bgOutcome = TranscriptionEngine.recognizeChunksSequentially(
            speechChunks = chunks,
            modelSpec = ctcSpec,
            priority = TranscriptionPriority.BACKGROUND,
            language = "en",
            thermalGovernor = bgThermal,
            recognizer = bgRecognizer,
            handle = ActiveTranscriptionHandle(),
            isPreempted = { false },
            lastThermal = TranscriptionThermalState.NORMAL,
            onThermalChanged = {},
            onCriticalUnload = {},
        )

        assertTrue(bgOutcome is TranscriptionEngine.ChunkLoopOutcome.Failed)
        assertEquals(InferenceErrorCode.BUSY, (bgOutcome as TranscriptionEngine.ChunkLoopOutcome.Failed).code)
        assertEquals(0, bgDecoded.get())
        assertTrue("Background defer while PAUSED must not create any ONNX session", bgCreatedThreads.isEmpty())
    }

    // ---- Test Helpers ----

    private data class TarSpec(
        val name: String,
        val bytes: ByteArray?,
        val isDir: Boolean = false,
        val linkTarget: String? = null,
    )

    private fun writeTarBz2(outFile: File, entries: List<TarSpec>) {
        FileOutputStream(outFile).use { fos ->
            BufferedOutputStream(fos).use { bos ->
                BZip2CompressorOutputStream(bos).use { bzos ->
                    TarArchiveOutputStream(bzos).use { tos ->
                        tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                        for (spec in entries) {
                            val entry = when {
                                spec.linkTarget != null -> TarArchiveEntry(spec.name, TarArchiveEntry.LF_SYMLINK, true).apply {
                                    linkName = spec.linkTarget
                                }
                                spec.isDir -> TarArchiveEntry(spec.name, true)
                                else -> TarArchiveEntry(spec.name, true).apply {
                                    size = (spec.bytes?.size ?: 0).toLong()
                                }
                            }
                            tos.putArchiveEntry(entry)
                            if (spec.bytes != null && !spec.isDir && spec.linkTarget == null) {
                                tos.write(spec.bytes)
                            }
                            tos.closeArchiveEntry()
                        }
                        tos.finish()
                    }
                }
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            if (T::class.isInstance(t)) return
            throw AssertionError("Expected ${T::class.simpleName} but got ${t::class.simpleName}: ${t.message}", t)
        }
        throw AssertionError("Expected ${T::class.simpleName} to be thrown, but nothing was thrown.")
    }
}
