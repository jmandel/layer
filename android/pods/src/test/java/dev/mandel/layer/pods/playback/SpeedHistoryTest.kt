package dev.mandel.layer.pods.playback

import org.junit.Assert.*
import org.junit.Test

class SpeedHistoryTest {
    private val day = 86_400_000L
    private val history = SpeedHistory(0)

    @Test fun defaultsAndRequiredChoicesAreSortedAndUnique() {
        assertEquals(listOf(.8f, 1f, 1.1f, 1.2f, 1.3f, 1.5f, 1.75f, 2f),
            history.topSpeeds(1f, null, nowMs = 0))
        assertEquals(listOf(.75f, 1f, 1.25f), history.topSpeeds(.75f, 1.25f, 3, 0))
        assertEquals(listOf(1f, 1.25f), history.topSpeeds(1.251f, 1.25f, 2, 0))
    }

    @Test fun halfLivesRollbackAndPersistence() {
        history.record(1.25f, 600.0, 0)
        val entry = history.snapshot().single { it.hundredths == 125 }
        assertEquals(300.0, entry.weight(14 * day), .00001)
        assertEquals(300.0, entry.rank(2 * day) - entry.weight(2 * day), .00001)
        val restored = SpeedHistory(14 * day, history.snapshot())
        restored.record(1.25f, 10.0, 14 * day)
        restored.record(1.25f, 5.0, 13 * day)
        assertEquals(315.0, restored.snapshot().single { it.hundredths == 125 }.decayedSeconds, .00001)
    }

    @Test fun experimentsFadeAndEarnedChoicesRemain() {
        history.record(1.33f, 0.0, day)
        assertTrue(1.33f in history.topSpeeds(1f, null, nowMs = day))
        history.record(1.44f, 610.0, day)
        val later = history.topSpeeds(1f, null, nowMs = 25 * day)
        assertTrue(1.44f in later)
        assertFalse(1.33f in later)
        assertEquals(8, later.size)
        assertFalse(history.snapshot().any { it.hundredths == 133 })
    }

    @Test fun listeningUsesElapsedTimeAtPreviousSpeedAndSkipsPausedIntervals() {
        var now = 500L
        val credits = mutableListOf<Pair<Float, Double>>()
        val clock = ListeningClock({ now }) { speed, seconds -> credits += speed to seconds }
        clock.boundary(true, 2f)
        now += 500
        clock.boundary(true, 1f)
        now += 2000
        clock.boundary(false, 1f)
        now += 20000
        clock.boundary(true, 1.25f)
        now += 1000
        clock.boundary(false, 1f)
        clock.boundary(false, 1f)
        assertEquals(listOf(2f to .5, 1f to 2.0, 1.25f to 1.0), credits)
    }

    @Test fun rapidStepperBoundariesDoNotCrowdOutListeningHistory() {
        history.record(1.33f, 30.0, 0)
        var now = 0L
        val clock = ListeningClock({ now }) { speed, seconds -> history.record(speed, seconds, now) }
        for (key in 205..285 step 5) {
            clock.boundary(true, key / 100f)
            now += 100
        }
        now += 2000
        clock.boundary(false, 2.85f)
        val chips = history.topSpeeds(1f, null, nowMs = now)
        assertTrue(1.33f in chips && 2.85f in chips)
        assertFalse(chips.any { it > 2f && it < 2.85f })
    }

    @Test fun togglePrefersShowThenGlobalThenDefaultThenFallback() {
        assertEquals(1f, toggleTarget(1.4f, 150, 175, 2f))
        assertEquals(1.5f, toggleTarget(1f, 150, 175, 2f))
        assertEquals(1.75f, toggleTarget(1f, 100, 175, 2f))
        assertEquals(2f, toggleTarget(1f, null, 100, 2f))
        assertEquals(1.2f, toggleTarget(1f, null, null, 1f))
    }
}
