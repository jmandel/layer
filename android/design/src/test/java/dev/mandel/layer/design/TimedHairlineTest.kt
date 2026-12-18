package dev.mandel.layer.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimedHairlineTest {
    @Test fun drainsLinearlyAfterTheRefill() {
        assertEquals(0.5f, timedFraction(15_000, 30_000), 0.001f)
        assertEquals(0.25f, timedFraction(60_000 + 45_000, 60_000), 0.001f)
    }

    @Test fun refillsFromEmptyWithoutAJump() {
        assertEquals(0f, timedFraction(30_000, 30_000), 0.001f)
        assertTrue(timedFraction(30_200, 30_000) > timedFraction(30_100, 30_000))
        assertEquals(timedFraction(30_449, 30_000), timedFraction(30_450, 30_000), 0.001f)
    }

    @Test fun warnsOnlyNearExpiry() {
        assertEquals(0f, timedWarning(24_900, 30_000, 5), 0.001f)
        assertEquals(0f, timedWarning(25_000, 30_000, 5), 0.001f)
        assertEquals(1f, timedWarning(26_000, 30_000, 5), 0.001f)
        assertEquals(0f, timedWarning(30_000, 30_000, 5), 0.001f) // a new period starts calm
        assertEquals(0f, timedWarning(29_000, 30_000, 0), 0.001f)
    }
}
