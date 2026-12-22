package dev.mandel.layer.inference.asr

import dev.mandel.layer.client.inference.AudioRange
import dev.mandel.layer.client.inference.TranscriptionPriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowPlannerTest {

    @Test
    fun interactiveScheduleRadiatesOutwardFromPlayheadWithPreviewFirst() {
        val planner = WindowPlanner(
            totalDurationMs = 600_000L, // 10 min
            initialAnchorMs = 120_000L, // 2:00
            priority = TranscriptionPriority.INTERACTIVE,
        )

        // P0: provisional preview [A-1s, A+5s] does not mark coverage
        val p0 = planner.nextWindow()!!
        assertTrue(p0.isPreview)
        assertEquals(AudioRange(119_000L, 125_000L), p0.range)
        assertEquals(0L, planner.completedMs)

        // P1: [A, A+30s]
        val p1 = planner.nextWindow()!!
        assertFalse(p1.isPreview)
        assertEquals(AudioRange(120_000L, 150_000L), p1.range)
        planner.markCovered(p1.range)

        // P2: [A+30s, A+60s]
        val p2 = planner.nextWindow()!!
        assertEquals(AudioRange(150_000L, 180_000L), p2.range)
        planner.markCovered(p2.range)

        // P3: [A-30s, A]
        val p3 = planner.nextWindow()!!
        assertEquals(AudioRange(90_000L, 120_000L), p3.range)
        planner.markCovered(p3.range)

        // P4: [A+60s, A+90s]
        val p4 = planner.nextWindow()!!
        assertEquals(AudioRange(180_000L, 210_000L), p4.range)
        planner.markCovered(p4.range)

        // Steady state: 2 forward windows then 1 earliest-uncovered window from 0
        val s1 = planner.nextWindow()!!
        assertEquals(AudioRange(210_000L, 240_000L), s1.range)
        planner.markCovered(s1.range)

        val s2 = planner.nextWindow()!!
        assertEquals(AudioRange(240_000L, 270_000L), s2.range)
        planner.markCovered(s2.range)

        val s3 = planner.nextWindow()!!
        assertEquals(AudioRange(0L, 30_000L), s3.range)
        planner.markCovered(s3.range)

        assertEquals(7 * 30_000L, planner.completedMs)
    }

    @Test
    fun skipsExistingRangesAndCompletesFullEpisodeExactlyOnce() {
        val total = 150_000L
        val planner = WindowPlanner(
            totalDurationMs = total,
            initialAnchorMs = 60_000L,
            existingRanges = listOf(
                AudioRange(55_000L, 95_000L), // Already covers playhead preview and P1!
                AudioRange(0L, 30_000L),
            ),
            priority = TranscriptionPriority.INTERACTIVE,
        )

        assertEquals(70_000L, planner.completedMs)

        val scheduled = ArrayList<PlannedWindow>()
        while (true) {
            val w = planner.nextWindow() ?: break
            scheduled += w
            if (!w.isPreview) {
                planner.markCovered(w.range)
            }
        }

        // Preview should have been skipped because [59s, 65s] was already covered.
        assertTrue(scheduled.none { it.isPreview })
        assertTrue(planner.isComplete())
        assertEquals(total, planner.completedMs)
        assertEquals(listOf(AudioRange(0L, total)), planner.coveredRanges())
    }

    @Test
    fun reprioritizeMovesFocusWhilePreservingFinalizedCoverage() {
        val planner = WindowPlanner(
            totalDurationMs = 600_000L,
            initialAnchorMs = 60_000L,
            priority = TranscriptionPriority.INTERACTIVE,
        )
        val initialEpoch = planner.currentEpoch
        assertEquals(AudioRange(59_000L, 65_000L), planner.nextWindow()!!.range)
        val w1 = planner.nextWindow()!!
        assertEquals(AudioRange(60_000L, 90_000L), w1.range)
        planner.markCovered(w1.range)

        // User seeks to 5:00 (300s)
        val newEpoch = planner.reprioritize(300_000L)
        assertTrue(newEpoch > initialEpoch)
        assertEquals(30_000L, planner.completedMs)

        // Fresh preview at new anchor, then [300s, 330s]
        val newPreview = planner.nextWindow()!!
        assertTrue(newPreview.isPreview)
        assertEquals(AudioRange(299_000L, 305_000L), newPreview.range)
        assertEquals(newEpoch, newPreview.epoch)

        val newP1 = planner.nextWindow()!!
        assertFalse(newP1.isPreview)
        assertEquals(AudioRange(300_000L, 330_000L), newP1.range)
        planner.markCovered(newP1.range)

        assertEquals(60_000L, planner.completedMs)
        assertEquals(
            listOf(AudioRange(60_000L, 90_000L), AudioRange(300_000L, 330_000L)),
            planner.coveredRanges(),
        )
    }

    @Test
    fun backgroundModeSkipsPreviewAndWalksSequentially() {
        val planner = WindowPlanner(
            totalDurationMs = 95_000L,
            initialAnchorMs = 50_000L,
            existingRanges = listOf(AudioRange(30_000L, 60_000L)),
            priority = TranscriptionPriority.BACKGROUND,
        )

        val ranges = ArrayList<AudioRange>()
        while (true) {
            val w = planner.nextWindow() ?: break
            assertFalse(w.isPreview)
            ranges += w.range
            planner.markCovered(w.range)
        }

        assertEquals(
            listOf(AudioRange(0L, 30_000L), AudioRange(60_000L, 90_000L), AudioRange(90_000L, 95_000L)),
            ranges,
        )
        assertTrue(planner.isComplete())
    }

    @Test
    fun unknownDurationAdvancesSequentiallyUntilDurationDiscovered() {
        val planner = WindowPlanner(
            totalDurationMs = null,
            initialAnchorMs = 0L,
            priority = TranscriptionPriority.INTERACTIVE,
        )
        val w1 = planner.nextWindow()!!
        assertEquals(AudioRange(0L, 30_000L), w1.range)
        planner.markCovered(w1.range)

        val w2 = planner.nextWindow()!!
        assertEquals(AudioRange(30_000L, 60_000L), w2.range)
        // EOF discovered at 42_500 ms
        planner.setKnownDuration(42_500L)
        planner.markCovered(AudioRange(30_000L, 42_500L))

        assertTrue(planner.isComplete())
        assertEquals(42_500L, planner.completedMs)
        assertNull(planner.nextWindow())
    }

    @Test
    fun interactiveAtZeroAnchorSkipsPreviewAndStartsWithFinalizedWindow() {
        val planner = WindowPlanner(
            totalDurationMs = 180_000L,
            initialAnchorMs = 0L,
            priority = TranscriptionPriority.INTERACTIVE,
        )

        val first = planner.nextWindow()!!
        assertFalse("anchorMs == 0L must skip P0 preview", first.isPreview)
        assertEquals(AudioRange(0L, 30_000L), first.range)
        planner.markCovered(first.range)

        val second = planner.nextWindow()!!
        assertFalse(second.isPreview)
        assertEquals(AudioRange(30_000L, 60_000L), second.range)
        planner.markCovered(second.range)

        // Reprioritizing back to 0L also skips P0 preview.
        planner.reprioritize(0L)
        val afterReprioritize = planner.nextWindow()!!
        assertFalse(afterReprioritize.isPreview)
        assertEquals(AudioRange(60_000L, 90_000L), afterReprioritize.range)
    }

    @Test
    fun peekNextWindowMatchesNextWindowWithoutMutatingState() {
        val interactive = WindowPlanner(
            totalDurationMs = 240_000L,
            initialAnchorMs = 120_000L,
            priority = TranscriptionPriority.INTERACTIVE,
        )
        while (true) {
            val w = interactive.nextWindow() ?: break
            val assuming = if (w.isPreview) null else w.range
            val peeked = interactive.peekNextWindow(assumingCovered = assuming)
            if (!w.isPreview) {
                interactive.markCovered(w.range)
            }
            val actualNext = interactive.peekNextWindow()
            assertEquals("peekNextWindow(assumingCovered) must match post-commit next window", peeked, actualNext)
        }
        assertTrue(interactive.isComplete())

        val background = WindowPlanner(
            totalDurationMs = 95_000L,
            initialAnchorMs = 0L,
            priority = TranscriptionPriority.BACKGROUND,
        )
        while (true) {
            val w = background.nextWindow() ?: break
            val peeked = background.peekNextWindow(assumingCovered = w.range)
            background.markCovered(w.range)
            assertEquals(peeked, background.peekNextWindow())
        }
        assertTrue(background.isComplete())
    }
}
