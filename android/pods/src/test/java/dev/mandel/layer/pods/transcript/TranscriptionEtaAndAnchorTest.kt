package dev.mandel.layer.pods.transcript

import dev.mandel.layer.client.inference.TranscriptionThermalState
import dev.mandel.layer.pods.PodsControllerImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptionEtaAndAnchorTest {

    // ---- Anchor selection tests ----

    @Test
    fun pausedOrNearStartOrNonCurrentEpisodesTranscribeFromZero() {
        // Live Fold bug report: episode paused at 0:14 must start from 0:00 (no 0:00–0:14 gap!)
        assertEquals(
            0L,
            PodsControllerImpl.selectTranscriptionAnchorMs(
                isCurrent = true,
                isPlaying = false,
                rawPositionMs = 14_000L,
            ),
        )
        // Paused mid-episode at 12:00 still starts cleanly from 0:00
        assertEquals(
            0L,
            PodsControllerImpl.selectTranscriptionAnchorMs(
                isCurrent = true,
                isPlaying = false,
                rawPositionMs = 720_000L,
            ),
        )
        // Actively playing within first 45s (< 45_000ms) starts from 0:00
        assertEquals(
            0L,
            PodsControllerImpl.selectTranscriptionAnchorMs(
                isCurrent = true,
                isPlaying = true,
                rawPositionMs = 44_999L,
            ),
        )
        // Another episode playing does not anchor this episode
        assertEquals(
            0L,
            PodsControllerImpl.selectTranscriptionAnchorMs(
                isCurrent = false,
                isPlaying = true,
                rawPositionMs = 300_000L,
            ),
        )
    }

    @Test
    fun activelyPlayingMidEpisodeAnchorsAtCurrentRawPlayhead() {
        assertEquals(
            45_000L,
            PodsControllerImpl.selectTranscriptionAnchorMs(
                isCurrent = true,
                isPlaying = true,
                rawPositionMs = 45_000L,
            ),
        )
        assertEquals(
            612_000L,
            PodsControllerImpl.selectTranscriptionAnchorMs(
                isCurrent = true,
                isPlaying = true,
                rawPositionMs = 612_000L,
            ),
        )
    }

    // ---- ETA estimator tests ----

    @Test
    fun etaIsNullBeforeFirstFinalizedChunkThenMeasuredAndAdaptsViaEma() {
        val est = TranscriptionEtaEstimator()
        val totalDur = 300_000L // 5 min episode

        // Before Started and immediately after Started: never fake an ETA!
        assertNull(est.snapshot(totalCoveredMs = 0L, totalDurationMs = totalDur).estimatedRemainingMs)
        est.onStarted(nowWallMs = 1_000L)
        val beforeChunk1 = est.snapshot(totalCoveredMs = 0L, totalDurationMs = totalDur)
        assertNull(beforeChunk1.estimatedRemainingMs)
        assertNull(beforeChunk1.realtimeFactor)

        // Chunk 1: 30s audio in 6s wall -> 5.0x realtime; 270s remaining -> 54s ETA
        val s1 = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 30_000L,
            totalDurationMs = totalDur,
            nowWallMs = 7_000L,
        )
        assertEquals(54_000L, s1.estimatedRemainingMs)
        assertEquals(5.0f, s1.realtimeFactor!!, 0.001f)

        // Chunk 2: 30s audio in 3s wall -> 10.0x instant; EMA = 0.35*10 + 0.65*5 = 6.75x
        // 240s remaining / 6.75 = 35_555ms
        val s2 = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 60_000L,
            totalDurationMs = totalDur,
            nowWallMs = 10_000L,
        )
        assertEquals(6.75f, s2.realtimeFactor!!, 0.001f)
        assertEquals((240_000.0 / 6.75).toLong(), s2.estimatedRemainingMs)

        // Chunk 3: 30s audio in 3s wall -> 10.0x instant; EMA = 0.35*10 + 0.65*6.75 = 7.8875x
        val s3 = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 90_000L,
            totalDurationMs = totalDur,
            nowWallMs = 13_000L,
        )
        val expectedSpeed3 = 0.35 * 10.0 + 0.65 * 6.75
        assertEquals(expectedSpeed3.toFloat(), s3.realtimeFactor!!, 0.001f)
        assertEquals((210_000.0 / expectedSpeed3).toLong(), s3.estimatedRemainingMs)
    }

    @Test
    fun thermalTransitionResetsBaselineAndClearsStaleEtaAcrossPause() {
        val est = TranscriptionEtaEstimator()
        val totalDur = 300_000L

        est.onStarted(nowWallMs = 1_000L)
        val initial = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 30_000L,
            totalDurationMs = totalDur,
            nowWallMs = 4_000L, // 10x realtime
        )
        assertEquals(27_000L, initial.estimatedRemainingMs)

        // Same thermal state (NORMAL -> NORMAL) must NOT reset EMA.
        assertEquals(false, est.onThermalChanged(TranscriptionThermalState.NORMAL, nowWallMs = 4_100L))
        assertNotNull(est.snapshot(30_000L, totalDur).estimatedRemainingMs)

        // Escalate NORMAL -> REDUCED: clears stale 10x EMA and resets wall baseline.
        assertEquals(true, est.onThermalChanged(TranscriptionThermalState.REDUCED, nowWallMs = 5_000L))
        assertNull(est.snapshot(30_000L, totalDur).estimatedRemainingMs)
        assertNull(est.snapshot(30_000L, totalDur).realtimeFactor)

        // Next chunk under REDUCED: 30s audio in 10s wall (5_000 -> 15_000) -> 3.0x realtime.
        // Remaining 240s / 3.0 = 80s.
        val reduced = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 60_000L,
            totalDurationMs = totalDur,
            nowWallMs = 15_000L,
        )
        assertEquals(3.0f, reduced.realtimeFactor!!, 0.001f)
        assertEquals(80_000L, reduced.estimatedRemainingMs)

        // Thermal PAUSED for 60s must clear ETA and exclude pause time from resumed baseline.
        assertEquals(true, est.onThermalChanged(TranscriptionThermalState.PAUSED, nowWallMs = 15_500L))
        assertNull(est.snapshot(60_000L, totalDur).estimatedRemainingMs)

        // Resume into REDUCED at 75_500ms; next chunk completes at 85_500ms (10s wall -> 3.0x).
        assertEquals(true, est.onThermalChanged(TranscriptionThermalState.REDUCED, nowWallMs = 75_500L))
        val resumed = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 90_000L,
            totalDurationMs = totalDur,
            nowWallMs = 85_500L,
        )
        assertEquals(3.0f, resumed.realtimeFactor!!, 0.001f)
        assertEquals(70_000L, resumed.estimatedRemainingMs)
    }

    @Test
    fun zeroRemainingUnknownDurationAndSpeedClampingAreSafe() {
        val est = TranscriptionEtaEstimator()
        est.onStarted(nowWallMs = 0L)

        // Unknown duration: realtimeFactor is measured, ETA stays null.
        val unknown = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 30_000L,
            totalDurationMs = null,
            nowWallMs = 3_000L,
        )
        assertNull(unknown.estimatedRemainingMs)
        assertEquals(10.0f, unknown.realtimeFactor!!, 0.001f)

        // Zero remaining audio yields 0ms ETA (never negative).
        val zeroRem = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 60_000L,
            totalDurationMs = 60_000L,
            nowWallMs = 6_000L,
        )
        assertEquals(0L, zeroRem.estimatedRemainingMs)

        // Extremely slow chunk clamps speed >= 0.05 (never divides by zero or overflows).
        val slowEst = TranscriptionEtaEstimator()
        slowEst.onStarted(nowWallMs = 0L)
        val slow = slowEst.onFinalizedChunk(
            chunkAudioMs = 1_000L,
            totalCoveredMs = 1_000L,
            totalDurationMs = 11_000L,
            nowWallMs = 1_000_000L, // 0.001x raw -> clamped to 0.05x
        )
        assertTrue(slow.realtimeFactor!! >= TranscriptionEtaEstimator.MIN_SPEED.toFloat())
        assertEquals((10_000.0 / TranscriptionEtaEstimator.MIN_SPEED).toLong(), slow.estimatedRemainingMs)

        // reset() clears ETA cleanly.
        slowEst.reset()
        assertNull(slowEst.snapshot(1_000L, 11_000L).estimatedRemainingMs)
    }

    @Test
    fun briefProcessSuspendDoesNotPoisonEstablishedEma() {
        val est = TranscriptionEtaEstimator()
        val totalDur = 600_000L // 10 min episode

        est.onStarted(nowWallMs = 1_000L)
        // Chunk 1: 30s audio in 6s wall -> 5.0x realtime
        val s1 = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 30_000L,
            totalDurationMs = totalDur,
            nowWallMs = 7_000L,
        )
        assertEquals(5.0f, s1.realtimeFactor!!, 0.001f)

        // Phone sleeps / freezes for 2 minutes before chunk 2 finishes (wallDelta = 126_000ms > 60s).
        // Must NOT drag EMA down toward 0.24x or 0.05x!
        val afterSleep = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 60_000L,
            totalDurationMs = totalDur,
            nowWallMs = 133_000L,
        )
        assertEquals(5.0f, afterSleep.realtimeFactor!!, 0.001f)
        assertEquals((540_000.0 / 5.0).toLong(), afterSleep.estimatedRemainingMs)

        // Next chunk after wake runs normally (30s in 6s -> 5.0x) and keeps EMA healthy.
        val postWake = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 90_000L,
            totalDurationMs = totalDur,
            nowWallMs = 139_000L,
        )
        assertEquals(5.0f, postWake.realtimeFactor!!, 0.001f)
        assertEquals((510_000.0 / 5.0).toLong(), postWake.estimatedRemainingMs)

        // Two consecutive genuinely slow chunks (> 60s each) DO adapt the EMA so real stalls aren't masked forever.
        est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 120_000L,
            totalDurationMs = totalDur,
            nowWallMs = 239_000L, // 100s wall (1st anomaly skipped)
        )
        val persistentSlow = est.onFinalizedChunk(
            chunkAudioMs = 30_000L,
            totalCoveredMs = 150_000L,
            totalDurationMs = totalDur,
            nowWallMs = 339_000L, // 100s wall (2nd consecutive -> accepted)
        )
        assertTrue(
            "Sustained slowdown across two consecutive chunks should lower EMA",
            persistentSlow.realtimeFactor!! < 5.0f,
        )
    }
}
