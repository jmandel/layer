package dev.mandel.layer.client.feedback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShakeDetectorTest {
    private val g = ShakeDetector.GRAVITY_EARTH

    @Test
    fun singlePeakBumpIsIgnored() {
        val d = ShakeDetector()
        assertFalse(d.onSample(0f, 0f, g, 0L))
        // Firm single bump (3.0 g) lasting two adjacent samples in the same direction.
        assertFalse(d.onSample(3.0f * g, 0f, 0f, 100L))
        assertFalse(d.onSample(2.8f * g, 0f, 0f, 140L))
        // Back to rest.
        assertFalse(d.onSample(0f, 0f, g, 200L))
        assertFalse(d.onSample(0f, 0f, g, 400L))
    }

    @Test
    fun briskReversalsAt50HzTriggerOnlyOnThirdPeak() {
        val detector = ShakeDetector()
        for (i in 0..20) {
            val x = if (i / 4 % 2 == 0) 3f else -3f
            val triggered = detector.onSample(x * g, 0f, 0f, i * 20L)
            if (i == 8) assertTrue(triggered) else assertFalse(triggered)
        }
    }

    @Test
    fun separatedPeaksAtWindowBoundaryTriggerButWalkingImpulsesExpire() {
        for (stride in listOf(20, 21, 25)) {
            val detector = ShakeDetector()
            for (i in 0..100) {
                val z = if (i % stride == 0) 2.8f else 1f
                val triggered = detector.onSample(0f, 0f, z * g, i * 20L)
                if (stride == 20 && i == 40) assertTrue(triggered) else assertFalse(triggered)
            }
        }
    }

    @Test
    fun twoPeakFirmShakeWithinWindowTriggers() {
        val d = ShakeDetector(thresholdG = 2.5f, requiredPeaks = 2, windowMs = 650L, cooldownMs = 3_000L)
        assertFalse(d.onSample(0f, 0f, g, 0L))
        assertFalse(d.onSample(2.8f * g, 0f, 0f, 100L))
        assertFalse(d.onSample(0f, 0f, g, 200L))
        assertTrue(d.onSample(2.8f * g, 0f, 0f, 350L))
    }

    @Test
    fun twoPeakDirectionReversalWithoutRestSampleTriggers() {
        val d = ShakeDetector(thresholdG = 2.5f, requiredPeaks = 2, windowMs = 650L, cooldownMs = 3_000L)
        assertFalse(d.onSample(3.0f * g, 0f, 0f, 100L))
        // Opposite direction reversal 180 ms later.
        assertTrue(d.onSample(-3.0f * g, 0f, 0f, 280L))
    }

    @Test
    fun cooldownPreventsDoubleTriggerUntilElapsed() {
        val d = ShakeDetector(thresholdG = 2.5f, requiredPeaks = 2, windowMs = 650L, cooldownMs = 3_000L)
        assertFalse(d.onSample(3.0f * g, 0f, 0f, 100L))
        assertTrue(d.onSample(-3.0f * g, 0f, 0f, 250L))

        // Continued vigorous shaking inside the 3000 ms cooldown must not re-trigger.
        assertFalse(d.onSample(3.2f * g, 0f, 0f, 450L))
        assertFalse(d.onSample(-3.2f * g, 0f, 0f, 650L))
        assertFalse(d.onSample(0f, 0f, g, 1_000L))
        assertFalse(d.onSample(3.2f * g, 0f, 0f, 2_000L))
        assertFalse(d.onSample(-3.2f * g, 0f, 0f, 3_200L)) // 2950 ms after trigger

        // Once cooldown has elapsed (>= 3250 ms), a fresh 2-peak shake triggers again.
        assertFalse(d.onSample(0f, 0f, g, 3_300L))
        assertFalse(d.onSample(3.0f * g, 0f, 0f, 3_400L))
        assertTrue(d.onSample(-3.0f * g, 0f, 0f, 3_600L))
    }

    @Test
    fun slowDriftAndWalkingAreIgnored() {
        val d = ShakeDetector(thresholdG = 2.5f, requiredPeaks = 2, windowMs = 650L, cooldownMs = 3_000L)

        // Normal walking / gentle tilt oscillations well below 2.5 g.
        for (step in 0 until 20) {
            val t = step * 100L
            val mag = if (step % 2 == 0) 1.6f else 0.8f
            assertFalse(d.onSample(0f, mag * g, 0f, t))
        }

        // Sustained monotonic drift staying above 2.5 g in one direction never counts as a 2nd peak.
        assertFalse(d.onSample(2.6f * g, 0f, 0f, 3_000L))
        assertFalse(d.onSample(2.7f * g, 0f, 0f, 3_200L))
        assertFalse(d.onSample(2.8f * g, 0f, 0f, 3_400L))
        assertFalse(d.onSample(0f, 0f, g, 3_600L))

        // Two isolated bumps spaced wider than windowMs (800 ms > 650 ms) do not trigger.
        assertFalse(d.onSample(3.0f * g, 0f, 0f, 5_000L))
        assertFalse(d.onSample(0f, 0f, g, 5_200L))
        assertFalse(d.onSample(3.0f * g, 0f, 0f, 5_800L))
    }
}
