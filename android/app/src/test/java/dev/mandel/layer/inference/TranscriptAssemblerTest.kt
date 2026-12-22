package dev.mandel.layer.inference.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TranscriptAssemblerTest {

    @Test
    fun sentencePieceTokensAssembleIntoCleanTimedSentences() {
        val tokens = listOf(
            TimedToken("▁Hello", 0.10f, 0.30f),
            TimedToken("▁world,", 0.45f, 0.30f),
            TimedToken("▁this", 0.80f, 0.20f),
            TimedToken("▁is", 1.05f, 0.15f),
            TimedToken("▁Para", 1.25f, 0.25f),
            TimedToken("keet", 1.50f, 0.25f),
            TimedToken("▁on", 1.80f, 0.15f),
            TimedToken("▁device.", 2.00f, 0.40f),
            // Pause > 800ms before next sentence
            TimedToken("▁It", 3.40f, 0.15f),
            TimedToken("▁works", 3.60f, 0.30f),
            TimedToken("▁offline!", 3.95f, 0.45f),
        )

        val segs = TranscriptAssembler.assemble(
            tokens = tokens,
            fallbackText = "",
            chunkStartMs = 10_000L,
            chunkEndMs = 16_000L,
        )

        assertEquals(2, segs.size)
        assertEquals("Hello world, this is Parakeet on device.", segs[0].text)
        assertEquals(10_100L, segs[0].startMs)
        assertEquals(12_400L, segs[0].endMs)

        assertEquals("It works offline!", segs[1].text)
        assertEquals(13_400L, segs[1].startMs)
        assertEquals(14_400L, segs[1].endMs)
    }

    @Test
    fun overlapReconciliationDeduplicatesForcedSplitBoundaryByLexicalMatch() {
        val prev = listOf(
            TimedWord("We", 29_000L, 29_200L),
            TimedWord("built", 29_250L, 29_550L),
            TimedWord("a", 29_600L, 29_700L),
            TimedWord("fast", 30_600L, 30_950L),
            TimedWord("local", 31_000L, 31_400L),
            TimedWord("engine", 31_450L, 31_900L),
        )
        val next = listOf(
            TimedWord("fast", 30_620L, 30_960L),
            TimedWord("local", 31_020L, 31_410L),
            TimedWord("engine", 31_460L, 31_910L),
            TimedWord("for", 32_000L, 32_200L),
            TimedWord("podcasts.", 32_250L, 32_800L),
        )

        val (trimmedPrev, trimmedNext) = TranscriptAssembler.reconcileOverlap(
            previous = prev,
            next = next,
            overlapStartMs = 30_500L,
            overlapEndMs = 32_000L,
        )

        val combined = (trimmedPrev + trimmedNext).joinToString(" ") { it.text }
        assertEquals("We built a fast local engine for podcasts.", combined)
    }

    @Test
    fun overlapReconciliationFallsBackToMidpointWhenTextDiffers() {
        val prev = listOf(
            TimedWord("alpha", 30_000L, 30_400L),
            TimedWord("beta", 30_700L, 31_000L), // mid 30_850 < 31_250 -> kept in prev
            TimedWord("garbled", 31_400L, 31_900L), // mid 31_650 >= 31_250 -> dropped from prev
        )
        val next = listOf(
            TimedWord("clipped", 30_550L, 30_900L), // mid 30_725 < 31_250 -> dropped from next
            TimedWord("gamma", 31_300L, 31_800L), // mid 31_550 >= 31_250 -> kept in next
            TimedWord("delta", 32_000L, 32_500L),
        )

        val (trimmedPrev, trimmedNext) = TranscriptAssembler.reconcileOverlap(
            previous = prev,
            next = next,
            overlapStartMs = 30_500L,
            overlapEndMs = 32_000L,
        )

        val combined = (trimmedPrev + trimmedNext).joinToString(" ") { it.text }
        assertEquals("alpha beta gamma delta", combined)
    }

    @Test
    fun fallbackTextUsedWhenTokenTimestampsAbsent() {
        val segs = TranscriptAssembler.assemble(
            tokens = emptyList(),
            fallbackText = "  Fallback   recognized text. ",
            chunkStartMs = 5_000L,
            chunkEndMs = 8_500L,
        )
        assertEquals(1, segs.size)
        assertEquals("Fallback recognized text.", segs[0].text)
        assertEquals(5_000L, segs[0].startMs)
        assertEquals(8_500L, segs[0].endMs)
    }

    @Test
    fun sileroChunkBuilderMergesShortSpansAndSplitsLongMonologueWithOverlap() {
        // 45 seconds of quiet audio (peak 0.01 -> should be normalized gently)
        val sr = SileroSegmenter.SAMPLE_RATE
        val pcm = FloatArray(45 * sr) { 0.01f }

        // Continuous 40s monologue span -> must force-split at 32s with 1.5s overlap
        val chunks = SileroSegmenter.buildSpeechChunks(
            samples16k = pcm,
            rawSpans = listOf(RawSpeechSpan(1 * sr, 41 * sr)),
            windowStartMs = 100_000L,
        )
        assertEquals(2, chunks.size)
        assertEquals(null, chunks[0].overlapStartMs)
        assertTrue(chunks[1].overlapStartMs != null && chunks[1].overlapEndMs != null)
        assertEquals(1_500L, chunks[1].overlapEndMs!! - chunks[1].overlapStartMs!!)

        // Quiet audio peak (0.01f) should be boosted by capped 20x gain (~0.20f) without clipping
        val peak = chunks[0].samples.maxOf { abs(it) }
        assertTrue("Expected boosted quiet peak (~0.20), got $peak", peak in 0.19f..0.26f)
    }

    @Test
    fun wordsToSegmentsClampsStartStrictlyBeforeRangeEndForHalfOpenChunkOwnership() {
        val segs = TranscriptAssembler.wordsToSegments(
            words = listOf(TimedWord("boundary", 30_000L, 30_200L)),
            rangeStartMs = 0L,
            rangeEndMs = 30_000L,
        )
        assertEquals(1, segs.size)
        assertTrue("Cue startMs must stay strictly < rangeEndMs", segs[0].startMs < 30_000L)
        assertEquals(29_999L, segs[0].startMs)
        assertEquals(30_000L, segs[0].endMs)
    }

    @Test
    fun nemoCtcTokensWithZeroDurationsEstimateWordBoundariesCleanly() {
        val tokens = listOf(
            TimedToken("▁Fast", 0.20f, 0f),
            TimedToken("▁CTC", 0.55f, 0f),
            TimedToken("▁trans", 0.90f, 0f),
            TimedToken("cription.", 1.15f, 0f),
        )
        val segs = TranscriptAssembler.assemble(
            tokens = tokens,
            fallbackText = "",
            chunkStartMs = 20_000L,
            chunkEndMs = 23_000L,
        )
        assertEquals(1, segs.size)
        assertEquals("Fast CTC transcription.", segs[0].text)
        assertEquals(20_200L, segs[0].startMs)
        assertEquals(21_270L, segs[0].endMs)
    }

    @Test
    fun senseVoiceMultilingualCjkTokensJoinWithoutStraySpacesAndSplitOnCjkSentencePunctuation() {
        val tokens = listOf(
            TimedToken("▁你", 0.10f, 0.15f),
            TimedToken("▁好", 0.25f, 0.15f),
            TimedToken("▁世", 0.40f, 0.15f),
            TimedToken("▁界", 0.55f, 0.15f),
            TimedToken("。", 0.70f, 0.05f),
            TimedToken("▁今", 1.80f, 0.15f),
            TimedToken("▁天", 1.95f, 0.15f),
            TimedToken("▁很", 2.10f, 0.15f),
            TimedToken("▁快", 2.25f, 0.15f),
            TimedToken("！", 2.40f, 0.05f),
        )
        val segs = TranscriptAssembler.assemble(
            tokens = tokens,
            fallbackText = "",
            chunkStartMs = 0L,
            chunkEndMs = 5_000L,
        )
        assertEquals(2, segs.size)
        assertEquals("你好世界。", segs[0].text)
        assertEquals("今天很快！", segs[1].text)
    }
}
