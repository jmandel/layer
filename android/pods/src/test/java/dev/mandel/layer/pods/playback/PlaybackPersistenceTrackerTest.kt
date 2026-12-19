package dev.mandel.layer.pods.playback

import androidx.media3.common.C
import androidx.work.NetworkType
import dev.mandel.layer.pods.download.EpisodeDownloader
import dev.mandel.layer.pods.model.Episode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPersistenceTrackerTest {

    private fun ep(posMs: Long, played: Boolean = false, id: String = "ep1") = Episode(
        id = id,
        feedId = "feed1",
        mediaUrl = "https://example.com/ep.mp3",
        title = "Episode 1",
        durationMs = 3_600_000L,
        positionMs = posMs,
        played = played,
    )

    @Test
    fun continuousPlaybackSavesLocallyEvery20sWithZeroLayerWrites() {
        val tracker = PlaybackPersistenceTracker()
        var now = 1_000_000L
        tracker.onEpisodeStarted(now)

        var localSaves = 0
        var layerPushes = 0
        // Simulate 1 full hour of 500ms playback ticks (7,200 ticks)
        for (i in 1..7_200) {
            now += 500L
            val decision = tracker.evaluate(ep(posMs = i * 500L), nowMs = now, force = false, pushToLayer = false)
            if (decision.saveLocal) localSaves++
            if (decision.pushLayer) layerPushes++
        }

        // 3,600 s / 45 s = 80 sparse local SQLite checkpoints, ZERO Layer IPC writes during playback!
        assertEquals(80, localSaves)
        assertEquals(0, layerPushes)

        // Seeking while still playing saves locally immediately with ZERO Layer push
        now += 1_000L
        val seekWhilePlaying = tracker.evaluate(ep(posMs = 1_234_000L), nowMs = now, force = true, pushToLayer = false)
        assertTrue(seekWhilePlaying.saveLocal)
        assertFalse(seekWhilePlaying.pushLayer)

        // Pausing immediately pushes the single episode to Layer!
        now += 1_000L
        val onPause = tracker.evaluate(ep(posMs = 1_235_000L), nowMs = now, force = true, pushToLayer = true)
        assertTrue(onPause.saveLocal)
        assertTrue(onPause.pushLayer)

        // Back-to-back duplicate pause callback at the exact same position is deduplicated
        now += 10L
        val duplicatePause = tracker.evaluate(ep(posMs = 1_235_000L), nowMs = now, force = true, pushToLayer = true)
        assertTrue(duplicatePause.saveLocal)
        assertFalse(duplicatePause.pushLayer)

        // Seeking while paused pushes the new stopping point to Layer
        now += 500L
        val seekWhilePaused = tracker.evaluate(ep(posMs = 1_500_000L), nowMs = now, force = true, pushToLayer = true)
        assertTrue(seekWhilePaused.saveLocal)
        assertTrue(seekWhilePaused.pushLayer)

        // Episode completion pushes played=true to Layer
        now += 500L
        val completed = tracker.evaluate(ep(posMs = 0L, played = true), nowMs = now, force = true, pushToLayer = true)
        assertTrue(completed.saveLocal)
        assertTrue(completed.pushLayer)
    }

    @Test
    fun wakeModeUsesLocalForDownloadsAndNetworkForStreams() {
        assertEquals(C.WAKE_MODE_LOCAL, PlaybackPersistenceTracker.wakeModeForSource(isLocalFile = true))
        assertEquals(C.WAKE_MODE_NETWORK, PlaybackPersistenceTracker.wakeModeForSource(isLocalFile = false))
    }

    @Test
    fun autoDownloadsRequireUnmeteredWhileManualDownloadsAllowAnyNetwork() {
        assertEquals(NetworkType.UNMETERED, EpisodeDownloader.requiredNetworkTypeForDownload(requireUnmetered = true))
        assertEquals(NetworkType.CONNECTED, EpisodeDownloader.requiredNetworkTypeForDownload(requireUnmetered = false))
    }
}
