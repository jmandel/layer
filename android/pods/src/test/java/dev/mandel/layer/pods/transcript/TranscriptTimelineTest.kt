package dev.mandel.layer.pods.transcript

import dev.mandel.layer.pods.model.AdCutSegment
import dev.mandel.layer.pods.model.AudioTimeRange
import dev.mandel.layer.pods.model.TranscriptCue
import dev.mandel.layer.pods.model.TranscriptProvenance
import dev.mandel.layer.pods.model.TranscriptTimelineItem
import dev.mandel.layer.pods.playback.AdCutPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptTimelineTest {

    @Test
    fun mapsAdCutCoordinatesHidesWhollyCutCuesAndClipsIntersectingCues() {
        // Ad cut from raw 05:00 (300s) to 06:30 (390s) -> 90s removed
        val plan = AdCutPlan(
            cuts = listOf(AdCutSegment(startMs = 300_000L, endMs = 390_000L, label = "Midroll")),
            rawDurationMs = 1_200_000L,
            programmeDurationMs = 1_110_000L,
        )
        val cues = listOf(
            TranscriptCue(sortMs = 60_000L, startMs = 60_000L, endMs = 65_000L, text = "Before ad."),
            TranscriptCue(sortMs = 310_000L, startMs = 310_000L, endMs = 340_000L, text = "Buy our mattress!"),
            TranscriptCue(sortMs = 385_000L, startMs = 385_000L, endMs = 395_000L, text = "Back to the show."),
            TranscriptCue(sortMs = 720_000L, startMs = 720_000L, endMs = 725_000L, text = "At twelve minutes raw."),
        )

        val result = TranscriptTimeline.build(
            cues = cues,
            timed = true,
            adCutPlan = plan,
            rawDurationMs = 1_200_000L,
        )
        assertTrue(result.timingReliable)
        val allCues = result.paragraphs.flatMap { it.cues }
        assertEquals(3, allCues.size)
        // Wholly-cut ad cue hidden
        assertFalse(allCues.any { it.text.contains("mattress") })
        // Before cut: raw 60s -> programme 60s
        assertEquals(60_000L, allCues[0].displayStartMs)
        // Intersecting cue clipped to surviving [390s, 395s] -> programme 300s (05:00)
        assertEquals(390_000L, allCues[1].rawStartMs)
        assertEquals(300_000L, allCues[1].displayStartMs)
        // Raw 12:00 (720s) -> programme 10:30 (630s)
        assertEquals(630_000L, allCues[2].displayStartMs)
        assertEquals(630_000L, TranscriptTimeline.seekProgrammeMsForRaw(720_000L, plan))
        // Tapping inside removed ad maps to next playable boundary (programme 300s)
        assertEquals(300_000L, TranscriptTimeline.seekProgrammeMsForRaw(330_000L, plan))
    }

    @Test
    fun groupsParagraphsBySpeakerPauseSentenceAndHardLimitsAndSupportsBinarySearch() {
        val cues = listOf(
            TranscriptCue(sortMs = 0L, startMs = 0L, endMs = 2_000L, speaker = "Alice", text = "Hello everyone."),
            // Short pause (200ms), same speaker -> same paragraph
            TranscriptCue(sortMs = 2_200L, startMs = 2_200L, endMs = 5_000L, speaker = "Alice", text = "Today we study kernels."),
            // Speaker change -> new paragraph
            TranscriptCue(sortMs = 5_100L, startMs = 5_100L, endMs = 8_000L, speaker = "Bob", text = "Great topic."),
            // >= 900ms pause -> new paragraph
            TranscriptCue(sortMs = 9_200L, startMs = 9_200L, endMs = 12_000L, speaker = "Bob", text = "After a long pause we continue."),
        )

        val result = TranscriptTimeline.build(cues = cues, timed = true)
        assertEquals(3, result.paragraphs.size)
        assertEquals("Hello everyone. Today we study kernels.", result.paragraphs[0].text)
        assertEquals("Alice", result.paragraphs[0].speaker)
        assertEquals(0, result.paragraphs[0].cues[0].startCharInParagraph)
        assertEquals("Hello everyone.".length, result.paragraphs[0].cues[0].endCharInParagraph)

        assertEquals("Great topic.", result.paragraphs[1].text)
        assertEquals("Bob", result.paragraphs[1].speaker)
        assertEquals("After a long pause we continue.", result.paragraphs[2].text)

        // Binary search active cue lookup
        assertEquals(0 to 0, TranscriptTimeline.findActiveCue(result.paragraphs, 1_500L))
        assertEquals(0 to 1, TranscriptTimeline.findActiveCue(result.paragraphs, 3_000L))
        assertEquals(1 to 0, TranscriptTimeline.findActiveCue(result.paragraphs, 6_000L))
        assertEquals(2 to 0, TranscriptTimeline.findActiveCue(result.paragraphs, 10_000L))
        assertNull(TranscriptTimeline.findActiveCue(result.paragraphs, 40_000L))
    }

    @Test
    fun insertsGapMarkersForNonContiguousPartialCoverageAndSearchesAllCommittedText() {
        val cues = listOf(
            TranscriptCue(sortMs = 30_000L, startMs = 30_000L, endMs = 35_000L, text = "Memory pressure matters."),
            TranscriptCue(sortMs = 120_000L, startMs = 120_000L, endMs = 126_000L, text = "Shared memory budgets."),
        )
        val coverage = listOf(
            AudioTimeRange(30_000L, 60_000L),
            AudioTimeRange(120_000L, 150_000L),
        )
        val result = TranscriptTimeline.build(
            cues = cues,
            coverage = coverage,
            timed = true,
            rawDurationMs = 200_000L,
        )

        // Expect: Leading Gap [0..30s], Paragraph 0, Middle Gap [60s..120s], Paragraph 1, Trailing Gap [150s..200s]
        assertEquals(5, result.items.size)
        assertTrue(result.items[0] is TranscriptTimelineItem.Gap)
        assertTrue(result.items[1] is TranscriptTimelineItem.Paragraph)
        assertTrue(result.items[2] is TranscriptTimelineItem.Gap)
        assertTrue(result.items[3] is TranscriptTimelineItem.Paragraph)
        assertTrue(result.items[4] is TranscriptTimelineItem.Gap)

        val midGap = (result.items[2] as TranscriptTimelineItem.Gap).gap
        assertEquals(60_000L, midGap.rawStartMs)
        assertEquals(120_000L, midGap.rawEndMs)

        val matches = TranscriptTimeline.searchParagraphs(result.paragraphs, "  MEMORY ")
        assertEquals(2, matches.size)
        assertEquals(0, matches[0].paragraphIndex)
        assertEquals(1, matches[1].paragraphIndex)
    }

    @Test
    fun flagsUnreliablePublisherTimingWithoutStretchingAndFormatsQuoteCleanly() {
        val cues = listOf(
            TranscriptCue(sortMs = 10_000L, startMs = 10_000L, endMs = 15_000L, text = "Hello."),
            TranscriptCue(sortMs = 900_000L, startMs = 900_000L, endMs = 910_000L, text = "Way past enclosure."),
        )
        val res = TranscriptTimeline.build(
            cues = cues,
            timed = true,
            rawDurationMs = 600_000L,
            provenance = TranscriptProvenance.PUBLISHER,
        )
        assertFalse(res.timingReliable)
        // Text preserved verbatim without distorting timestamps
        assertEquals(2, res.paragraphs.size)
        assertEquals(900_000L, res.paragraphs[1].rawStartMs)

        val formatted = TranscriptTimeline.formatQuoteForClipboard(
            body = "The first thing you need to know is where the memory goes.",
            showTitle = "Example Show",
            episodeTitle = "Inside the Scheduler",
            displayMs = 741_000L,
            canonicalEpisodeUrl = "https://private.example.org/ep.mp3?token=secret",
        )
        assertNotNull(formatted)
        assertTrue(formatted.contains("12:21"))
        assertTrue(formatted.contains("Example Show"))
        assertFalse("Signed query URL must never be appended", formatted.contains("token=secret"))
    }

    @Test
    fun normalizesUnsortedOverlappingInvertedAdCutsAndKeepsCueOrderMonotonicForBinarySearch() {
        // Unsorted, overlapping, and inverted ad cuts -> effective merged cut is [100s, 220s] (120s removed)
        val messyPlan = AdCutPlan(
            cuts = listOf(
                AdCutSegment(startMs = 150_000L, endMs = 220_000L, label = "Second"),
                AdCutSegment(startMs = 100_000L, endMs = 170_000L, label = "First"),
                AdCutSegment(startMs = 500_000L, endMs = 400_000L, label = "Inverted"),
            ),
            rawDurationMs = 600_000L,
        )
        assertEquals(120_000L, messyPlan.totalCutMs)
        assertEquals(180_000L, messyPlan.rawToProgrammeMs(300_000L))
        assertEquals(300_000L, messyPlan.programmeToRawMs(180_000L))
        // Zero-length point cue sitting right at c.endMs (220s) is playable, NOT wholly cut!
        assertFalse(messyPlan.isWhollyCut(220_000L, 220_000L))
        assertTrue(messyPlan.isWhollyCut(150_000L, 150_000L))

        // Cue 1 spans across [99s..250s] so clipping selects its longer post-cut tail [220s..250s],
        // while Cue 2 starts at 99.5s..100s (survives as [99.5s..100s]).
        // Re-sorting mapped cues keeps paragraphs strictly monotonic by rawStart for findActiveCue()!
        val cues = listOf(
            TranscriptCue(sortMs = 99_000L, ordinal = 0, startMs = 99_000L, endMs = 250_000L, text = "Long spanning cue."),
            TranscriptCue(sortMs = 99_500L, ordinal = 1, startMs = 99_500L, endMs = 100_000L, text = "Short pre-cut cue."),
            TranscriptCue(sortMs = 220_000L, ordinal = 2, startMs = 220_000L, endMs = 220_000L, text = "Point cue at boundary."),
        )
        val built = TranscriptTimeline.build(cues = cues, timed = true, adCutPlan = messyPlan, rawDurationMs = 600_000L)
        val starts = built.paragraphs.mapNotNull { it.rawStartMs }
        assertEquals(starts.sorted(), starts)
        assertNotNull(TranscriptTimeline.findActiveCue(built.paragraphs, 99_600L))
        assertNotNull(TranscriptTimeline.findActiveCue(built.paragraphs, 225_000L))
    }
}
