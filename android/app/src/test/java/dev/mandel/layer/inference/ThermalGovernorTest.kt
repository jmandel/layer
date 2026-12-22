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
        val gov = ThermalGovernor(clockMs = { now })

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
}
