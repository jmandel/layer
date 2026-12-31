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

    @Test
    fun unloadedResumptionCardNeverPassesLoadedPlayerGuard() {
        val hydrated = ep(posMs = 420_000L, id = "ep1")
        // Metadata-only onPlaybackResumption(isForPlayback = false): exoPlayer has 0 items / null mediaId -> MUST NOT persist 0!
        assertFalse(PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(hydrated, playerMediaId = null, playerMediaItemCount = 0))
        assertFalse(PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(hydrated, playerMediaId = "feed1.ep1", playerMediaItemCount = 0))
        // Mismatched item in player -> MUST NOT persist!
        assertFalse(PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(hydrated, playerMediaId = "feed1.other", playerMediaItemCount = 1))
        // Loaded matching mediaId -> allowed to persist!
        assertTrue(PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(hydrated, playerMediaId = "feed1.ep1", playerMediaItemCount = 1))
        assertTrue(PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(hydrated, playerMediaId = "ep1", playerMediaItemCount = 1))
        assertFalse(PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(null, playerMediaId = "feed1.ep1", playerMediaItemCount = 1))
    }

    @Test
    fun replayingFinishedEpisodeClearsPlayedOncePastFiveSecondsOutsideTail() {
        val finished = ep(posMs = 0L, played = true)
        // Below 5 s threshold -> keep played=true (guards accidental tap)
        assertFalse(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(finished, positionMs = 0L, durationMs = 3_600_000L))
        assertFalse(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(finished, positionMs = 4_999L, durationMs = 3_600_000L))
        // Past 5 s threshold -> clear played=false so replay position is saved and resumed!
        assertTrue(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(finished, positionMs = 5_000L, durationMs = 3_600_000L))
        assertTrue(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(finished, positionMs = 600_000L, durationMs = 3_600_000L))
        // Parked in tail (last 30 s, near end) -> MUST NOT un-play!
        assertFalse(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(finished, positionMs = 3_580_000L, durationMs = 3_600_000L))
        // Already unplayed -> no-op
        assertFalse(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(ep(posMs = 60_000L, played = false), positionMs = 60_000L, durationMs = 3_600_000L))
    }

    @Test
    fun recordSyncedStateSuppressesDuplicateLayerPushOnTeardown() {
        val tracker = PlaybackPersistenceTracker()
        val synced = ep(posMs = 780_000L, played = false)
        tracker.recordSyncedState(synced)
        val onDestroy = tracker.evaluate(synced, nowMs = 2_000_000L, force = true, pushToLayer = true)
        assertTrue(onDestroy.saveLocal)
        assertFalse("Remote synced state must not echo back to Layer", onDestroy.pushLayer)
    }

    @Test
    fun shortEpisodeAtItsEndNeverClearsPlayed() {
        // Too short for isNearEnd (<= 30 s), so only the at-the-end guard protects it.
        val short = ep(posMs = 0L, played = true).copy(durationMs = 20_000L)
        assertFalse(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(short, positionMs = 20_000L, durationMs = 20_000L))
        assertFalse(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(short, positionMs = 20_050L, durationMs = 20_000L))
        // Genuinely replaying it still clears played.
        assertTrue(PlaybackPersistenceTracker.shouldClearPlayedOnReplay(short, positionMs = 6_000L, durationMs = 20_000L))
    }

    @Test
    fun userPlayedStateIsHeldUntilPlaybackMovesOn() {
        val tracker = PlaybackPersistenceTracker()
        assertFalse(tracker.isPlayedStateHeld("feed1.ep1"))

        tracker.holdPlayedState("feed1.ep1")
        assertTrue(tracker.isPlayedStateHeld("feed1.ep1"))
        assertFalse(tracker.isPlayedStateHeld("feed1.ep2"))
        tracker.releasePlayedState()
        assertFalse(tracker.isPlayedStateHeld("feed1.ep1"))

        tracker.holdPlayedState("feed1.ep1")
        tracker.onEpisodeStarted(nowMs = 1_000L)
        assertFalse(tracker.isPlayedStateHeld("feed1.ep1"))
    }
}
