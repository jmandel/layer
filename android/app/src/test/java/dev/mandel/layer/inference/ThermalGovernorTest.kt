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
    fun singleSessionStaysAtFourBigCoreThreadsAcrossCoreCounts() {
        val cases = listOf(4, 6, 7, 8, 12)
        for (cores in cases) {
            val gov = ThermalGovernor(clockMs = { 0L }, availableProcessors = cores)
            assertEquals(
                "Interactive single-session threads must stay at 4 big/mid cores on $cores cores",
                ThermalGovernor.NORMAL_THREADS,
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

    @Test
    fun workerTopologySelectsThreeByTwoAndTwoByTwoForFastInteractiveModelsOnSixPlusCoresOnly() {
        // 7-core Tensor G6 (Pixel 11 Pro Fold): maxWorkers=3 -> 3x2, maxWorkers=2 -> 2x2, maxWorkers=1 -> 1x4.
        val sevenCore = ThermalGovernor(clockMs = { 0L }, availableProcessors = 7)
        assertEquals(
            WorkerTopology(workers = 3, threadsPerWorker = 2),
            sevenCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 3),
        )
        assertEquals(
            WorkerTopology(workers = 2, threadsPerWorker = 2),
            sevenCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 2),
        )
        assertEquals(
            WorkerTopology(workers = 1, threadsPerWorker = 4),
            sevenCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 1),
        )
        // Background priority stays 1 x 4 even for 3-worker models.
        assertEquals(
            WorkerTopology(workers = 1, threadsPerWorker = 4),
            sevenCore.recommendedWorkerTopology(TranscriptionPriority.BACKGROUND, maxWorkers = 3),
        )

        val eightCore = ThermalGovernor(clockMs = { 0L }, availableProcessors = 8)
        assertEquals(
            WorkerTopology(workers = 3, threadsPerWorker = 2),
            eightCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 3),
        )
        assertEquals(
            WorkerTopology(workers = 2, threadsPerWorker = 2),
            eightCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 2),
        )
        assertEquals(
            WorkerTopology(workers = 1, threadsPerWorker = 4),
            eightCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 1),
        )
        assertEquals(
            WorkerTopology(workers = 1, threadsPerWorker = 4),
            eightCore.recommendedWorkerTopology(TranscriptionPriority.BACKGROUND, maxWorkers = 2),
        )

        // Fewer than 6 cores stays 1 x 4 even when maxWorkers = 3.
        val fourCore = ThermalGovernor(clockMs = { 0L }, availableProcessors = 4)
        assertEquals(
            WorkerTopology(workers = 1, threadsPerWorker = 4),
            fourCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 3),
        )
        assertEquals(
            WorkerTopology(workers = 1, threadsPerWorker = 4),
            fourCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 2),
        )

        // Exactly 6 cores enables 3 x 2 and 2 x 2.
        val sixCore = ThermalGovernor(clockMs = { 0L }, availableProcessors = 6)
        assertEquals(
            WorkerTopology(workers = 3, threadsPerWorker = 2),
            sixCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 3),
        )
        assertEquals(
            WorkerTopology(workers = 2, threadsPerWorker = 2),
            sixCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 2),
        )

        // Thermal MODERATE drops immediately to 1 x 2; SEVERE/CRITICAL drop to 0 x 0.
        sevenCore.onRawStatus(ThermalGovernor.RAW_MODERATE)
        assertEquals(
            WorkerTopology(workers = 1, threadsPerWorker = 2),
            sevenCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 3),
        )
        sevenCore.onRawStatus(ThermalGovernor.RAW_SEVERE)
        assertEquals(
            WorkerTopology(workers = 0, threadsPerWorker = 0),
            sevenCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 3),
        )
        sevenCore.onRawStatus(ThermalGovernor.RAW_CRITICAL)
        assertEquals(
            WorkerTopology(workers = 0, threadsPerWorker = 0),
            sevenCore.recommendedWorkerTopology(TranscriptionPriority.INTERACTIVE, maxWorkers = 3),
        )
    }
}
