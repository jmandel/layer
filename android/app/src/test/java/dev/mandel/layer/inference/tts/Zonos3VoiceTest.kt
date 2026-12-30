package dev.mandel.layer.inference.tts

import dev.mandel.layer.inference.ModelCatalog
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class Zonos3VoiceTest {
    @Test
    fun npyFloat1DRoundTrips192DimEmbeddingAt896Bytes() {
        val values = FloatArray(VoiceCloneStore.EMBEDDING_DIM) { i -> (i - 96) * 0.0125f }
        val encoded = NpyFloat1D.encode(values)
        assertEquals(896, encoded.size)
        val decoded = NpyFloat1D.decode(encoded, expectedLength = VoiceCloneStore.EMBEDDING_DIM)
        assertNotNull(decoded)
        assertArrayEquals(values, decoded!!, 1e-6f)
    }

    @Test
    fun npyFloat1DRejectsCorruptWrongLengthAndNonFinite() {
        assertNull(NpyFloat1D.decode(byteArrayOf(1, 2, 3), expectedLength = 192))
        val wrongLen = NpyFloat1D.encode(FloatArray(64) { 1f })
        assertNull(NpyFloat1D.decode(wrongLen, expectedLength = 192))
        val withNaN = FloatArray(192) { 0.5f }.also { it[10] = Float.NaN }
        assertNull(NpyFloat1D.decode(NpyFloat1D.encode(withNaN), expectedLength = 192))
    }

    @Test
    fun npyFloat1DFileWriteAndRead() {
        val dir = createTempDirectory("npy-test").toFile()
        try {
            val f = File(dir, "voice.npy")
            val values = FloatArray(192) { it * 0.1f }
            NpyFloat1D.write(f, values)
            val loaded = NpyFloat1D.read(f, expectedLength = 192)
            assertNotNull(loaded)
            assertArrayEquals(values, loaded!!, 1e-6f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun normalizeAndResampleHandleQuietAndLongClips() {
        val quiet = FloatArray(16_000 * 35) { i -> if (i % 2 == 0) 0.05f else -0.05f }
        val prep = VoiceCloneStore.normalizeAndPrepare(quiet, 16_000)
        assertEquals(16_000 * 30, prep.size)
        val peak = prep.maxOf { kotlin.math.abs(it) }
        assertTrue("Expected boosted peak, got $peak", peak > 0.35f && peak <= 1.0f)

        val r = dev.mandel.layer.inference.asr.PcmResampler(48_000, 1)
        val resampled = r.processMono(FloatArray(48_000) { 0.5f }) + r.flush()
        assertTrue("Expected ~16000 samples from 48k->16k resampler, got ${resampled.size}", resampled.size in 15_900..16_100)
    }

    @Test
    fun modelCatalogRegistersZonos3WithPostQuantizeQ8Target() {
        val spec = ModelCatalog.ttsById(ModelCatalog.ZONOS3_MINI_TTS_ID)
        assertNotNull(spec)
        assertTrue(spec!!.isMultiFile)
        val installedNames = spec.installedAssets.map { it.fileName }
        assertEquals(
            listOf(
                ModelCatalog.ZONOS3_BACKBONE_FILE,
                ModelCatalog.ZONOS3_ZAC_Q8_FILE,
                ModelCatalog.ZONOS3_SPK_ENCODER_FILE,
            ),
            installedNames,
        )
        // Download size reflects upstream F16/F32 GGUFs (~1.16 GB); kept size reflects quantized Q8_0 ZAC (~900 MB).
        val keptBytes = spec.installedAssets.sumOf { it.sizeBytes }
        assertTrue("Expected keptBytes < expectedBytes", keptBytes < spec.expectedBytes)

        val resolved = ModelCatalog.resolvePreferredTts(ModelCatalog.ZONOS3_MINI_TTS_ID) {
            it == ModelCatalog.ZONOS3_MINI_TTS_ID
        }
        assertEquals(ModelCatalog.ZONOS3_MINI_TTS_ID, resolved.id)
    }

    @Test
    fun leadingSilenceTrimmerDropsDeadSilenceKeepsPreRollAndCapsMaxTrim() {
        val sr = 44_100
        val trimmer = LeadingSilenceTrimmer(sampleRate = sr, threshold = 0.008f, preRollMs = 25, fadeInMs = 4, maxTrimMs = 900)
        // 350 ms of dead silence split across two chunks, then speech onset at 350 ms.
        val silence1 = FloatArray((sr * 200) / 1000) // 200 ms
        assertEquals(0, trimmer.process(silence1).size)

        val silenceAndSpeech = FloatArray((sr * 250) / 1000) { i ->
            if (i < (sr * 150) / 1000) 0.0001f else 0.25f
        }
        val firstEmitted = trimmer.process(silenceAndSpeech)
        val expectedPreRoll = (sr * 25) / 1000
        val expectedSpeech = (sr * 100) / 1000
        assertEquals(expectedPreRoll + expectedSpeech, firstEmitted.size)
        assertTrue("Expected ~325ms trimmed, got ${trimmer.trimmedMs}ms", trimmer.trimmedMs in 320L..330L)
        // Subsequent chunks pass through untouched.
        val next = FloatArray(1000) { 0.1f }
        assertTrue(trimmer.process(next) === next)

        // Cap test: 1200 ms of pure silence triggers at 900 ms cap instead of swallowing everything.
        val capped = LeadingSilenceTrimmer(sampleRate = 10_000, threshold = 0.01f, preRollMs = 20, fadeInMs = 0, maxTrimMs = 900)
        val out = capped.process(FloatArray(12_000) { 0.0001f })
        assertTrue("Expected output after 900ms cap", out.size > 2_500)
        assertTrue("Expected <= 900ms trimmed, got ${capped.trimmedMs}ms", capped.trimmedMs <= 900L)

        // Short all-silent utterance: default flush returns empty so telephony catches synthesis glitches.
        val silent = LeadingSilenceTrimmer(sampleRate = 10_000, threshold = 0.01f, preRollMs = 20, fadeInMs = 0, maxTrimMs = 900)
        assertEquals(0, silent.process(FloatArray(3_000) { 0.0001f }).size)
        assertEquals(0, silent.flush().size)
        assertEquals(300L, silent.trimmedMs)

        // Explicit quiet fallback emits buffered pre-roll when requested.
        val silentFallback = LeadingSilenceTrimmer(sampleRate = 10_000, threshold = 0.01f, preRollMs = 20, fadeInMs = 0, maxTrimMs = 900)
        assertEquals(0, silentFallback.process(FloatArray(3_000) { 0.0001f }).size)
        assertEquals(200, silentFallback.flush(emitQuietFallback = true).size)
    }

    @Test
    fun splitZonosSegmentsRespectsSentenceBoundariesAndAbbreviations() {
        assertEquals(emptyList<String>(), splitZonosSegments("   "))
        assertEquals(listOf("Short line."), splitZonosSegments("  Short line.  "))

        val longText = "Hi, I'm calling to reschedule my cleaning with Dr. Patel for Thursday morning. " +
            "My date of birth is April 12th, 1982, and my callback number is 617-555-0194. " +
            "If Thursday doesn't work, please check Friday afternoon after 2 p.m. and let me know."
        val parts = splitZonosSegments(longText, maxChars = 110)
        assertTrue("Expected multiple segments, got $parts", parts.size >= 3)
        for (p in parts) {
            assertTrue("Segment exceeded maxChars: ${p.length} ($p)", p.length <= 110)
        }
        assertTrue("Should not split right after Dr.: ${parts[0]}", parts[0].contains("Dr. Patel"))
        assertEquals(longText, parts.joinToString(" "))
    }

    @Test
    fun leadingSilenceTrimmerHandlesTelephonySilenceAndLateSpeech() {
        // Telephony mode (emitAfterCap = false): >900 ms of pure silence emits zero samples and keeps hasSpeech = false.
        val silentTel = LeadingSilenceTrimmer(
            sampleRate = 10_000, threshold = 0.01f, preRollMs = 20, fadeInMs = 0, maxTrimMs = 900, emitAfterCap = false,
        )
        assertEquals(0, silentTel.process(FloatArray(12_000) { 0.0001f }).size)
        assertEquals(0, silentTel.flush().size)
        assertTrue(!silentTel.hasSpeech)

        // Telephony mode: genuine late speech arriving at 1.2 s still emits pre-roll + speech and sets hasSpeech = true.
        val lateTel = LeadingSilenceTrimmer(
            sampleRate = 10_000, threshold = 0.01f, preRollMs = 20, fadeInMs = 0, maxTrimMs = 900, emitAfterCap = false,
        )
        assertEquals(0, lateTel.process(FloatArray(12_000) { 0.0001f }).size)
        val emitted = lateTel.process(FloatArray(1_000) { 0.25f })
        assertEquals(1_200, emitted.size)
        assertTrue(lateTel.hasSpeech)

        // Preview mode (emitAfterCap = true): after 900 ms cap passthrough, subsequent speech still flips hasSpeech = true.
        val previewLate = LeadingSilenceTrimmer(
            sampleRate = 10_000, threshold = 0.01f, preRollMs = 20, fadeInMs = 0, maxTrimMs = 900, emitAfterCap = true,
        )
        assertTrue(previewLate.process(FloatArray(12_000) { 0.0001f }).isNotEmpty())
        assertTrue(!previewLate.hasSpeech)
        previewLate.process(FloatArray(500) { 0.25f })
        assertTrue(previewLate.hasSpeech)

        // Single-chunk cap test: >900 ms silence followed by speech inside the SAME chunk must set hasSpeech = true.
        val singleChunk = LeadingSilenceTrimmer(
            sampleRate = 10_000, threshold = 0.01f, preRollMs = 20, fadeInMs = 0, maxTrimMs = 900, emitAfterCap = true,
        )
        val combined = FloatArray(12_000) { idx -> if (idx < 10_500) 0.0001f else 0.25f }
        assertTrue(singleChunk.process(combined).isNotEmpty())
        assertTrue("Expected speech later in the same cap-triggered chunk to be detected", singleChunk.hasSpeech)
    }

    @Test
    fun splitZonosSegmentsRespectsSpokenBudgetForDigitsAndAcronyms() {
        val digitHeavy = "Member ID 8842109452, phone 617-555-0194, backup 617-555-0188, DOB 04/12/1982, " +
            "group code ABCDEF-994120, confirmation 7739104482, reference 5519203847."
        val parts = splitZonosSegments(digitHeavy, maxChars = 300)
        assertTrue("Digit-heavy text should split into multiple segments, got $parts", parts.size >= 2)
        for (p in parts) {
            assertTrue("Segment exceeded spoken budget (${estimateSpokenUnits(p)}): $p", estimateSpokenUnits(p) <= 300)
        }
        assertEquals(digitHeavy, parts.joinToString(" "))
    }

    @Test
    fun boundedNpyReaderAcceptsNormalEmbeddingAndRejectsOversizedFile() {
        val small = NpyFloat1D.encode(FloatArray(VoiceCloneStore.EMBEDDING_DIM) { 0.25f })
        val read = VoiceCloneStore.readBoundedBytes(small.inputStream())
        assertArrayEquals(small, read)

        val oversized = ByteArray(20 * 1024) { 1 }
        var threw = false
        try {
            VoiceCloneStore.readBoundedBytes(oversized.inputStream())
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected oversized .npy stream to be rejected", threw)
    }

    @Test
    fun decodePcmToMonoFloatHandlesPcm16FloatAnd8BitAndRejectsUnsupported() {
        // Stereo PCM_FLOAT (4 bytes/sample): (0.5f, -0.25f) -> mono 0.125f
        val floatBuf = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putFloat(0.5f).putFloat(-0.25f).array()
        val decodedFloat = VoiceCloneStore.decodePcmToMonoFloat(floatBuf, channels = 2, pcmEncoding = android.media.AudioFormat.ENCODING_PCM_FLOAT)
        assertEquals(1, decodedFloat.size)
        assertEquals(0.125f, decodedFloat[0], 1e-5f)

        // Mono PCM_8BIT (unsigned): 192 -> (192-128)/128 = 0.5f
        val decoded8 = VoiceCloneStore.decodePcmToMonoFloat(byteArrayOf(192.toByte()), channels = 1, pcmEncoding = android.media.AudioFormat.ENCODING_PCM_8BIT)
        assertEquals(1, decoded8.size)
        assertEquals(0.5f, decoded8[0], 1e-5f)

        // Unsupported encoding throws IllegalArgumentException.
        var rejected = false
        try {
            VoiceCloneStore.decodePcmToMonoFloat(byteArrayOf(0, 0, 0, 0), channels = 1, pcmEncoding = 999)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun speechLevelerConvergesQuietAndLoudVoicesWithoutPumpingSilence() {
        val sr = 44_100
        fun sine(seconds: Double, amp: Float): FloatArray = FloatArray((sr * seconds).toInt()) { i ->
            (amp * kotlin.math.sin(2.0 * kotlin.math.PI * 300.0 * i / sr)).toFloat()
        }
        fun tailRmsDb(samples: FloatArray): Double {
            val start = samples.size / 2
            var sumSq = 0.0
            for (i in start until samples.size) {
                val v = samples[i].toDouble()
                sumSq += v * v
            }
            val rms = kotlin.math.sqrt(sumSq / (samples.size - start))
            return 20.0 * kotlin.math.log10(rms.coerceAtLeast(1e-9))
        }

        // Quiet voice (~ -24 dBFS RMS) lifts into target speech loudness (-13.5 +/- 2 dBFS).
        val quietOut = SpeechLeveler(sr).process(sine(1.5, 0.09f))
        val quietDb = tailRmsDb(quietOut)
        assertTrue("Quiet voice should lift near -13.5 dBFS, got $quietDb dBFS", quietDb in -15.5..-11.5)

        // Hot voice (~ -7 dBFS RMS) attenuates smoothly near target without clipping.
        val loudOut = SpeechLeveler(sr).process(sine(1.5, 0.65f))
        val loudDb = tailRmsDb(loudOut)
        assertTrue("Loud voice should settle near -13.5 dBFS, got $loudDb dBFS", loudDb in -15.5..-11.5)
        val maxPeak = loudOut.maxOf { kotlin.math.abs(it) }
        assertTrue("Soft limiter must cap peaks below 0.96, got $maxPeak", maxPeak < 0.96f)

        // Silence/low noise floor (-50 dBFS) is gated and never pumped.
        val noise = sine(0.6, 0.003f)
        val noiseOut = SpeechLeveler(sr).process(noise)
        val noisePeak = noiseOut.maxOf { kotlin.math.abs(it) }
        assertTrue("Silence below speech gate must not be boosted, got peak $noisePeak", noisePeak <= 0.005f)

        // Quiet 25 ms pre-roll onset followed by normal speech must not overshoot into hard limiting.
        val onset = sine(0.025, 0.028f) + sine(0.5, 0.24f)
        val onsetOut = SpeechLeveler(sr).process(onset)
        val earlyPeak = onsetOut.take((sr * 0.12).toInt()).maxOf { kotlin.math.abs(it) }
        assertTrue("Quiet onset must not overshoot normal speech, got earlyPeak=$earlyPeak", earlyPeak < 0.45f)
    }
}
