package dev.mandel.layer.pods.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [Episode.isNearEnd]: the last-30 s dead zone a pause/stop turns into "played". */
class EpisodeNearEndTest {
    private val min = 60_000L
    private val ep = Episode(id = "e1", feedId = "f1", mediaUrl = "m", title = "Ep", durationMs = 40 * min)

    @Test fun notStartedIsNotNearEnd() {
        assertFalse(ep.copy(positionMs = 0L).isNearEnd)
    }

    @Test fun midEpisodeIsInProgressNotNearEnd() {
        val mid = ep.copy(positionMs = 20 * min)
        assertFalse(mid.isNearEnd)
        assertTrue(mid.isInProgress)
    }

    @Test fun lastThirtySecondsIsNearEnd() {
        val dur = 40 * min
        assertTrue(ep.copy(positionMs = dur - 30_000L).isNearEnd)
        assertTrue(ep.copy(positionMs = dur - 5_000L).isNearEnd)
        assertTrue(ep.copy(positionMs = dur).isNearEnd)
        // One millisecond before the window is still in progress, never both.
        val before = ep.copy(positionMs = dur - 30_001L)
        assertFalse(before.isNearEnd)
        assertTrue(before.isInProgress)
        // Never both at once inside the window either.
        assertFalse(ep.copy(positionMs = dur - 10_000L).isInProgress)
    }

    @Test fun alreadyPlayedIsNotNearEnd() {
        assertFalse(ep.copy(positionMs = 40 * min - 5_000L, played = true).isNearEnd)
    }

    @Test fun shortEpisodesNeverQualify() {
        // Under 30 s the whole episode would be "the end": a pause anywhere must not finish it.
        val short = ep.copy(durationMs = 25_000L)
        assertFalse(short.copy(positionMs = 15_000L).isNearEnd)
        assertFalse(short.copy(positionMs = 24_000L).isNearEnd)
        // Exactly 30 s is still too short (strictly longer required).
        assertFalse(ep.copy(durationMs = 30_000L, positionMs = 20_000L).isNearEnd)
    }

    @Test fun firstTenSecondsNeverQualify() {
        // A 35 s clip paused at 8 s is inside the last 30 s, but nothing was really heard yet.
        assertFalse(ep.copy(durationMs = 35_000L, positionMs = 8_000L).isNearEnd)
        assertTrue(ep.copy(durationMs = 35_000L, positionMs = 12_000L).isNearEnd)
    }

    @Test fun unknownDurationNeverQualifies() {
        assertFalse(ep.copy(durationMs = 0L, positionMs = 20 * min).isNearEnd)
    }

    @Test fun programmeDurationWinsOverRawDuration() {
        // Ads cut: 40 min raw, 36 min programme. 35:45 is inside the programme's tail.
        val cut = ep.copy(programmeDurationMs = 36 * min, positionMs = 36 * min - 15_000L)
        assertTrue(cut.isNearEnd)
    }
}
