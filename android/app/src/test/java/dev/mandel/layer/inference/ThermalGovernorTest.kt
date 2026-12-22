package dev.mandel.layer.inference.asr

import dev.mandel.layer.client.inference.TranscriptionPriority
import dev.mandel.layer.client.inference.TranscriptionThermalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalGovernorTest {

    @Test
    fun escalatesImmediatelyAndRequiresHysteresisToRecover() {
        var now = 1_000L
        val gov = ThermalGovernor(clockMs = { now }, availableProcessors = 6)

        assertEquals(TranscriptionThermalState.NORMAL, gov.currentState)
        assertEquals(4, gov.recommendedThreads(TranscriptionPriority.INTERACTIVE))

        // Immediate escalation NORMAL -> REDUCED on MODERATE
        assertEquals(TranscriptionThermalState.REDUCED, gov.onRawStatus(ThermalGovernor.RAW_MODERATE))
        assertEquals(2, gov.recommendedThreads(TranscriptionPriority.INTERACTIVE))
        assertFalse(gov.shouldPause(TranscriptionPriority.INTERACTIVE))

        // Immediate escalation REDUCED -> PAUSED on SEVERE
        now += 5_000L
        assertEquals(TranscriptionThermalState.PAUSED, gov.onRawStatus(ThermalGovernor.RAW_SEVERE))
        assertEquals(0, gov.recommendedThreads(TranscriptionPriority.INTERACTIVE))
        assertTrue(gov.shouldPause(TranscriptionPriority.INTERACTIVE))
        assertTrue(gov.shouldStopAndDefer(TranscriptionPriority.BACKGROUND))
        assertFalse(gov.shouldStopAndDefer(TranscriptionPriority.INTERACTIVE))

        // Drop to LIGHT: must stay PAUSED for full 60s hysteresis window
        now += 1_000L
        assertEquals(TranscriptionThermalState.PAUSED, gov.onRawStatus(ThermalGovernor.RAW_LIGHT))

        now += 59_999L
        assertEquals(TranscriptionThermalState.PAUSED, gov.evaluate())

        // At 60s continuous below SEVERE -> resumes into REDUCED (2 threads)
        now += 1L
        assertEquals(TranscriptionThermalState.REDUCED, gov.evaluate())
        assertEquals(2, gov.recommendedThreads(TranscriptionPriority.INTERACTIVE))

        // Must stay REDUCED until 120s continuous at LIGHT or below
        now += 59_999L
        assertEquals(TranscriptionThermalState.REDUCED, gov.evaluate())

        now += 1L
        assertEquals(TranscriptionThermalState.NORMAL, gov.evaluate())
        assertEquals(4, gov.recommendedThreads(TranscriptionPriority.INTERACTIVE))
    }

    @Test
    fun thermalSpikeResetsCooldownHysteresisTimer() {
        var now = 0L
        val gov = ThermalGovernor(clockMs = { now })

        gov.onRawStatus(ThermalGovernor.RAW_SEVERE)
        now = 1_000L
        gov.onRawStatus(ThermalGovernor.RAW_MODERATE) // starts belowSevere timer at 1_000

        now = 50_000L
        assertEquals(TranscriptionThermalState.PAUSED, gov.evaluate())

        // Spike back to SEVERE clears the cooldown timer
        gov.onRawStatus(ThermalGovernor.RAW_SEVERE)
        now = 51_000L
        gov.onRawStatus(ThermalGovernor.RAW_MODERATE)

        now = 100_000L // only 49s since spike ended
        assertEquals(TranscriptionThermalState.PAUSED, gov.evaluate())

        now = 111_000L // full 60s since spike ended
        assertEquals(TranscriptionThermalState.REDUCED, gov.evaluate())
    }

    @Test
    fun criticalEmergencyShutdownTriggerImmediateStopForAllPriorities() {
        val gov = ThermalGovernor(clockMs = { 0L })
        for (raw in listOf(ThermalGovernor.RAW_CRITICAL, ThermalGovernor.RAW_EMERGENCY, ThermalGovernor.RAW_SHUTDOWN)) {
            val g = ThermalGovernor(clockMs = { 0L })
            assertEquals(TranscriptionThermalState.CRITICAL, g.onRawStatus(raw))
            assertTrue(g.shouldStopAndDefer(TranscriptionPriority.INTERACTIVE))
            assertTrue(g.shouldStopAndDefer(TranscriptionPriority.BACKGROUND))
            assertEquals(0, g.recommendedThreads(TranscriptionPriority.INTERACTIVE))
        }
        assertEquals(TranscriptionThermalState.NORMAL, gov.currentState)
    }

    @Test
    fun interactiveScalesUpToSixThreadsOnEightPlusCoresWhileBackgroundStaysFour() {
        val cases = listOf(
            4 to 4,
            6 to 4,
            7 to 5,
            8 to 6,
            12 to 6,
        )
        for ((cores, expectedInteractive) in cases) {
            val gov = ThermalGovernor(clockMs = { 0L }, availableProcessors = cores)
            assertEquals(
                "Expected $expectedInteractive interactive threads on $cores cores",
                expectedInteractive,
                gov.recommendedThreads(TranscriptionPriority.INTERACTIVE),
            )
            assertEquals(
                "Background threads must stay at 4 on $cores cores",
                ThermalGovernor.NORMAL_THREADS,
                gov.recommendedThreads(TranscriptionPriority.BACKGROUND),
            )

            // Under MODERATE thermal load, both drop to REDUCED_THREADS (2).
            gov.onRawStatus(ThermalGovernor.RAW_MODERATE)
            assertEquals(ThermalGovernor.REDUCED_THREADS, gov.recommendedThreads(TranscriptionPriority.INTERACTIVE))
            assertEquals(ThermalGovernor.REDUCED_THREADS, gov.recommendedThreads(TranscriptionPriority.BACKGROUND))
        }
    }
}
