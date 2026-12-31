package dev.mandel.layer.pods.playback

import androidx.media3.common.Player
import dev.mandel.layer.pods.PodsControllerImpl
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PlaybackStateUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSessionCoordinatorTest {

    private val feed = Feed(
        id = "f1",
        url = "https://example.com/rss",
        title = "Hard Fork",
        imageUrl = "https://example.com/art.jpg",
    )

    private val epA = Episode(
        id = "epA",
        feedId = "f1",
        mediaUrl = "https://cdn.example.com/a.mp3",
        title = "Episode A",
        showTitle = "Hard Fork",
        durationMs = 3_600_000L,
        positionMs = 45_000L,
    )

    private val epB = Episode(
        id = "epB",
        feedId = "f1",
        mediaUrl = "https://cdn.example.com/b.mp3",
        title = "Episode B",
        showTitle = "Hard Fork",
        durationMs = 1_800_000L,
        positionMs = 0L,
    )

    @Test
    fun beginPlayRequestSetsOptimisticConnectingStateSynchronously() {
        val coord = PlaybackSessionCoordinator()

        val seq = coord.beginPlayRequest(epA, feed)
        val s = coord.state.value

        assertTrue(seq > 0L)
        assertTrue(coord.isRequestActive(seq))
        assertTrue(coord.shouldToggleToPause())
        assertEquals(epA.id, s.episode?.id)
        assertEquals(feed.id, s.feed?.id)
        assertTrue(s.isPlaying)
        assertTrue(s.isBuffering)
        assertTrue(s.isLoading)
        assertEquals("Connecting…", s.statusText)
        assertEquals(45_000L, s.positionMs)
        assertEquals(3_600_000L, s.durationMs)
    }

    @Test
    fun liveStatusTextProgressesThroughStagesAndClearsWhenReadyAndPlaying() {
        val coord = PlaybackSessionCoordinator()
        val seq = coord.beginPlayRequest(epA, feed)
        assertEquals("Connecting…", coord.state.value.statusText)

        coord.onLoadStage(seq, PlaybackLoadStage.FETCHING_STREAM)
        assertEquals("Fetching stream…", coord.state.value.statusText)
        assertTrue(coord.state.value.isLoading)
        assertTrue(coord.state.value.isPlaying)

        coord.onLoadStage(seq, PlaybackLoadStage.SCANNING_ADS)
        assertEquals("Scanning for ads…", coord.state.value.statusText)
        assertTrue(coord.state.value.isLoading)

        coord.onLoadStage(seq, PlaybackLoadStage.BUFFERING)
        assertEquals("Buffering…", coord.state.value.statusText)
        assertTrue(coord.state.value.isLoading)

        // ExoPlayer reaches STATE_READY & isPlaying = true
        coord.updateFromService(
            seq = seq,
            snapshot = coord.state.value.copy(positionMs = 46_000L),
            playerPlayWhenReady = true,
            playerIsPlaying = true,
            playerPlaybackState = Player.STATE_READY,
            probingPreRoll = false,
            loadStage = PlaybackLoadStage.IDLE,
        )
        val ready = coord.state.value
        assertTrue(ready.isPlaying)
        assertFalse(ready.isBuffering)
        assertFalse(ready.isLoading)
        assertNull(ready.statusText)
        assertEquals(46_000L, ready.positionMs)
    }

    @Test
    fun instantPauseMidConnectCancelsInFlightPlayAndBlocksStaleCallbacks() {
        val coord = PlaybackSessionCoordinator()
        val playSeq = coord.beginPlayRequest(epA, feed)
        coord.onLoadStage(playSeq, PlaybackLoadStage.SCANNING_ADS)
        assertTrue(coord.shouldToggleToPause())

        // User taps Pause while still scanning for ads!
        val pauseSeq = coord.pauseImmediately()
        assertTrue(pauseSeq > playSeq)
        assertFalse(coord.isRequestActive(playSeq))
        assertFalse(coord.isDesiredPlaying())
        assertFalse(coord.shouldToggleToPause())

        val paused = coord.state.value
        assertFalse(paused.isPlaying)
        assertFalse(paused.isBuffering)
        assertFalse(paused.isLoading)
        assertNull(paused.statusText)
        assertEquals(epA.id, paused.episode?.id)

        // Stale stage callback, episode resolution, and READY/isPlaying from old playSeq are ignored
        coord.onLoadStage(playSeq, PlaybackLoadStage.BUFFERING)
        coord.onEpisodeResolved(playSeq, epA, feed, emptyList())
        coord.updateFromService(
            seq = playSeq,
            snapshot = PlaybackStateUi(episode = epA, feed = feed, isPlaying = true, positionMs = 45_500L, durationMs = 3_600_000L),
            playerPlayWhenReady = true,
            playerIsPlaying = true,
            playerPlaybackState = Player.STATE_READY,
            probingPreRoll = false,
            loadStage = PlaybackLoadStage.IDLE,
        )

        val afterStale = coord.state.value
        assertFalse(afterStale.isPlaying)
        assertFalse(afterStale.isBuffering)
        assertFalse(afterStale.isLoading)
        assertNull(afterStale.statusText)
    }

    @Test
    fun switchingEpisodeMidProbeSupersedesOlderRequest() {
        val coord = PlaybackSessionCoordinator()
        val seqA = coord.beginPlayRequest(epA, feed)
        val seqB = coord.beginPlayRequest(epB, feed)

        assertFalse(coord.isRequestActive(seqA))
        assertTrue(coord.isRequestActive(seqB))
        assertEquals(epB.id, coord.state.value.episode?.id)
        assertEquals("Connecting…", coord.state.value.statusText)

        // Late callback from Ep A cannot overwrite Ep B
        coord.updateFromService(
            seq = seqA,
            snapshot = PlaybackStateUi(episode = epA, feed = feed, isPlaying = true),
            playerPlayWhenReady = true,
            playerIsPlaying = true,
            playerPlaybackState = Player.STATE_READY,
            probingPreRoll = false,
            loadStage = PlaybackLoadStage.IDLE,
        )
        assertEquals(epB.id, coord.state.value.episode?.id)
        assertEquals("Connecting…", coord.state.value.statusText)
    }

    @Test
    fun stateEndedStopsCleanlyWithMetadataPreservedAndZeroAutoplay() {
        val coord = PlaybackSessionCoordinator()
        val seq = coord.beginPlayRequest(epA, feed)

        coord.updateFromService(
            seq = seq,
            snapshot = PlaybackStateUi(episode = epA.copy(positionMs = 0L, played = true), feed = feed, positionMs = 0L, durationMs = 3_600_000L),
            playerPlayWhenReady = false,
            playerIsPlaying = false,
            playerPlaybackState = Player.STATE_ENDED,
            probingPreRoll = false,
            loadStage = PlaybackLoadStage.IDLE,
        )
        val ended = coord.state.value
        assertFalse(ended.isPlaying)
        assertFalse(ended.isLoading)
        assertFalse(ended.isBuffering)
        assertNull(ended.statusText)
        assertFalse(coord.isDesiredPlaying())
        assertEquals(epA.id, ended.episode?.id)
        assertEquals(0L, ended.positionMs)
    }

    @Test
    fun buildEpisodeDetailStateReflectsLivePlaybackChaptersAndShowNotes() {
        val storedChapters = listOf(Chapter(title = "Intro", startMs = 0L, endMs = 60_000L))
        val liveChapters = listOf(
            Chapter(title = "Intro", startMs = 0L, endMs = 60_000L),
            Chapter(title = "Deep Dive", startMs = 60_000L, endMs = 600_000L),
        )
        val notesHtml = "<p>Full <a href=\"https://example.com\">show notes</a></p>"

        val loadingPlayback = PlaybackStateUi(
            episode = epA,
            feed = feed,
            isPlaying = true,
            isBuffering = true,
            isLoading = true,
            statusText = "Scanning for ads…",
            positionMs = 120_000L,
            durationMs = 3_500_000L,
            chapters = liveChapters,
        )

        // Matching episode receives live playing/loading/statusText/chapters/position
        val activeDetail = PodsControllerImpl.buildEpisodeDetailState(
            episode = epA,
            feed = feed,
            storedChapters = storedChapters,
            showNotesHtml = notesHtml,
            playback = loadingPlayback,
        )
        assertTrue(activeDetail.isCurrent)
        assertTrue(activeDetail.isPlaying)
        assertTrue(activeDetail.isLoading)
        assertEquals("Scanning for ads…", activeDetail.statusText)
        assertEquals(120_000L, activeDetail.positionMs)
        assertEquals(3_500_000L, activeDetail.durationMs)
        assertEquals(liveChapters, activeDetail.chapters)
        assertEquals(notesHtml, activeDetail.showNotesHtml)

        // Different episode stays inactive with its own stored position & chapters
        val otherDetail = PodsControllerImpl.buildEpisodeDetailState(
            episode = epB,
            feed = feed,
            storedChapters = storedChapters,
            showNotesHtml = notesHtml,
            playback = loadingPlayback,
        )
        assertFalse(otherDetail.isCurrent)
        assertFalse(otherDetail.isPlaying)
        assertFalse(otherDetail.isLoading)
        assertNull(otherDetail.statusText)
        assertEquals(0L, otherDetail.positionMs)
        assertEquals(1_800_000L, otherDetail.durationMs)
        assertEquals(storedChapters, otherDetail.chapters)
    }

    @Test
    fun seekingStageSetsSeekingStatusAndClearsCleanly() {
        val coord = PlaybackSessionCoordinator()
        val seq = coord.beginPlayRequest(epA, feed, alreadyReady = true)
        assertNull(coord.state.value.statusText)

        coord.onLoadStage(seq, PlaybackLoadStage.SEEKING)
        assertEquals("Seeking…", coord.state.value.statusText)
        assertTrue(coord.state.value.isBuffering)
        assertTrue(coord.state.value.isLoading)

        coord.onLoadStage(seq, PlaybackLoadStage.IDLE)
        assertNull(coord.state.value.statusText)
        assertFalse(coord.state.value.isBuffering)
        assertFalse(coord.state.value.isLoading)
    }

    @Test
    fun serviceDestroyedPublishesPausedStateAndClearSessionDismissesMiniPlayer() {
        val coord = PlaybackSessionCoordinator()
        coord.applyOptimisticSpeed(1.5f)
        coord.applyOptimisticSleepTimer(15)
        coord.beginPlayRequest(epA, feed, alreadyReady = true)
        assertTrue(coord.state.value.isPlaying)
        assertEquals(1.5f, coord.state.value.speed, 0.001f)
        assertEquals(15 * 60_000L, coord.state.value.sleepTimerRemainingMs)

        // Service destroyed -> cleanly paused, preserving episode & speed (H9/H10)
        coord.onServiceDestroyed()
        val afterDestroy = coord.state.value
        assertFalse(afterDestroy.isPlaying)
        assertFalse(afterDestroy.isLoading)
        assertFalse(afterDestroy.isBuffering)
        assertNull(afterDestroy.statusText)
        assertEquals(epA.id, afterDestroy.episode?.id)
        assertEquals(1.5f, afterDestroy.speed, 0.001f)

        // Dismiss mini-player -> clears episode while retaining preferred speed (P9)
        coord.clearSession()
        val dismissed = coord.state.value
        assertNull(dismissed.episode)
        assertNull(dismissed.feed)
        assertFalse(dismissed.isPlaying)
        assertEquals(1.5f, dismissed.speed, 0.001f)
    }

    @Test
    fun optimisticSleepTimerAcceptsMinutesAndClearsOnNullOrNonPositive() {
        val coord = PlaybackSessionCoordinator()
        coord.applyOptimisticSleepTimer(25)
        assertEquals(25 * 60_000L, coord.state.value.sleepTimerRemainingMs)

        // Non-positive values (including legacy -1) clear the timer rather than activating end-of-episode
        coord.applyOptimisticSleepTimer(-1)
        assertNull(coord.state.value.sleepTimerRemainingMs)

        coord.applyOptimisticSleepTimer(10)
        assertEquals(10 * 60_000L, coord.state.value.sleepTimerRemainingMs)

        coord.applyOptimisticSleepTimer(0)
        assertNull(coord.state.value.sleepTimerRemainingMs)

        coord.applyOptimisticSleepTimer(15)
        coord.applyOptimisticSleepTimer(null)
        assertNull(coord.state.value.sleepTimerRemainingMs)
    }

    @Test
    fun coldStartIdleAndPrepareBeforePlayWhenReadyNeverCancelOptimisticPlay() {
        val coord = PlaybackSessionCoordinator()
        val seq = coord.beginPlayRequest(epA, feed)
        assertTrue(coord.isRequestActive(seq))
        assertTrue(coord.state.value.isPlaying)
        assertTrue(coord.state.value.isLoading)
        assertEquals("Connecting…", coord.state.value.statusText)

        // Cold-start service STATE_IDLE callback before episode is set or playWhenReady=true
        coord.updateFromService(
            seq = seq,
            snapshot = PlaybackStateUi(episode = null, feed = null, isPlaying = false),
            playerPlayWhenReady = false,
            playerIsPlaying = false,
            playerPlaybackState = Player.STATE_IDLE,
            probingPreRoll = false,
            loadStage = PlaybackLoadStage.CONNECTING,
        )
        assertTrue(coord.isRequestActive(seq))
        assertTrue(coord.isDesiredPlaying())
        assertEquals(epA.id, coord.state.value.episode?.id)
        assertTrue(coord.state.value.isPlaying)
        assertTrue(coord.state.value.isLoading)
        assertEquals("Connecting…", coord.state.value.statusText)

        // Synchronous STATE_BUFFERING from prepare() while playWhenReady is still false
        coord.updateFromService(
            seq = seq,
            snapshot = PlaybackStateUi(episode = epA, feed = feed, isPlaying = false, isBuffering = true),
            playerPlayWhenReady = false,
            playerIsPlaying = false,
            playerPlaybackState = Player.STATE_BUFFERING,
            probingPreRoll = false,
            loadStage = PlaybackLoadStage.FETCHING_STREAM,
        )
        assertTrue(coord.isRequestActive(seq))
        assertTrue(coord.state.value.isPlaying)
        assertTrue(coord.state.value.isLoading)

        // Once ExoPlayer adopts playWhenReady = true and reaches READY, playback runs cleanly
        coord.updateFromService(
            seq = seq,
            snapshot = PlaybackStateUi(episode = epA, feed = feed, isPlaying = true, positionMs = 46_000L, durationMs = 3_600_000L),
            playerPlayWhenReady = true,
            playerIsPlaying = true,
            playerPlaybackState = Player.STATE_READY,
            probingPreRoll = false,
            loadStage = PlaybackLoadStage.IDLE,
        )
        assertTrue(coord.state.value.isPlaying)
        assertFalse(coord.state.value.isLoading)
        assertNull(coord.state.value.statusText)

        // After adoption, a real audio-focus loss (playWhenReady = false) pauses cleanly
        coord.updateFromService(
            seq = seq,
            snapshot = PlaybackStateUi(episode = epA, feed = feed, isPlaying = false, positionMs = 50_000L, durationMs = 3_600_000L),
            playerPlayWhenReady = false,
            playerIsPlaying = false,
            playerPlaybackState = Player.STATE_READY,
            probingPreRoll = false,
            loadStage = PlaybackLoadStage.IDLE,
        )
        assertFalse(coord.isDesiredPlaying())
        assertFalse(coord.state.value.isPlaying)
        assertFalse(coord.state.value.isLoading)
    }

    @Test
    fun playbackStateUiResolvesCurrentChapterTitleAndRecentAdSkipActive() {
        val chapters = listOf(
            Chapter(title = "  Intro  ", startMs = 10_000L, endMs = 60_000L),
            Chapter(title = "Main Interview", startMs = 60_000L, endMs = 300_000L),
            Chapter(title = "   ", startMs = 300_000L, endMs = 360_000L),
            Chapter(title = "Closing Thoughts", startMs = 400_000L, endMs = 0L),
        )

        // Before first chapter -> null
        assertNull(PlaybackStateUi(chapters = chapters, positionMs = 5_000L).currentChapterTitle)
        // Inside first chapter (trimmed)
        assertEquals("Intro", PlaybackStateUi(chapters = chapters, positionMs = 10_000L).currentChapterTitle)
        assertEquals("Intro", PlaybackStateUi(chapters = chapters, positionMs = 59_999L).currentChapterTitle)
        // Exact boundary transitions to second chapter
        assertEquals("Main Interview", PlaybackStateUi(chapters = chapters, positionMs = 60_000L).currentChapterTitle)
        // Blank chapter title -> null
        assertNull(PlaybackStateUi(chapters = chapters, positionMs = 310_000L).currentChapterTitle)
        // Gap between chapter endMs (360s) and next startMs (400s) -> null
        assertNull(PlaybackStateUi(chapters = chapters, positionMs = 380_000L).currentChapterTitle)
        // Open-ended final chapter (endMs == 0) covers all later positions
        assertEquals("Closing Thoughts", PlaybackStateUi(chapters = chapters, positionMs = 900_000L).currentChapterTitle)

        // Live optimistic seek updates currentChapterTitle immediately
        val coord = PlaybackSessionCoordinator()
        coord.beginPlayRequest(epA, feed, chapters = chapters, startPositionOverrideMs = 15_000L, alreadyReady = true)
        assertEquals("Intro", coord.state.value.currentChapterTitle)
        coord.applyOptimisticPosition(120_000L)
        assertEquals("Main Interview", coord.state.value.currentChapterTitle)

        // recentAdSkipActive mirrors canUndoAdSkip
        assertFalse(PlaybackStateUi(canUndoAdSkip = false).recentAdSkipActive)
        assertTrue(PlaybackStateUi(canUndoAdSkip = true, lastSkippedAdLabel = "Ad").recentAdSkipActive)
    }

    @Test
    fun syncPausedPlayedStateUpdatesOnlyThePausedLoadedEpisode() {
        val coord = PlaybackSessionCoordinator()
        assertFalse("Nothing loaded", coord.syncPausedPlayedState("f1.epA", true, 5_000L, 5_000L))

        coord.beginPlayRequest(epA, feed, alreadyReady = true)
        val playing = coord.state.value
        assertFalse(coord.syncPausedPlayedState("f1.epA", true, 5_000L, 5_000L))
        assertEquals(playing, coord.state.value)
        assertTrue(coord.isDesiredPlaying())

        coord.pauseImmediately()
        val paused = coord.state.value
        assertFalse("Another episode", coord.syncPausedPlayedState("f1.epB", true, 5_000L, 5_000L))
        assertEquals(paused, coord.state.value)

        assertTrue(coord.syncPausedPlayedState("f1.epA", played = true, playedAt = 5_000L, completedAt = 5_000L))
        assertEquals(
            paused.copy(episode = paused.episode!!.copy(played = true, playedAt = 5_000L, completedAt = 5_000L)),
            coord.state.value,
        )

        // Undo restores the flag; the playhead never moved.
        assertTrue(coord.syncPausedPlayedState("f1.epA", played = false, playedAt = 0L, completedAt = 0L))
        assertFalse(coord.state.value.episode!!.played)
        assertEquals(45_000L, coord.state.value.positionMs)
    }

    /** A playing [epA] with every piece of per-episode state set, so parking has something to leak. */
    private fun playingA(coord: PlaybackSessionCoordinator): Long {
        val seq = coord.beginPlayRequest(epA, feed, chapters = listOf(Chapter("Intro", 0L, 60_000L)))
        coord.applyOptimisticSleepTimer(20)
        coord.updateFromService(
            seq = seq,
            snapshot = coord.state.value.copy(positionMs = 3_599_000L, canUndoAdSkip = true),
            playerPlayWhenReady = true, playerIsPlaying = true, playerPlaybackState = Player.STATE_READY,
            probingPreRoll = false, loadStage = PlaybackLoadStage.IDLE,
        )
        return seq
    }

    @Test
    fun parkEpisodePausedLeavesNothingPlayingOrLoadingAndNothingOfThePreviousEpisode() {
        val coord = PlaybackSessionCoordinator()
        val playSeq = playingA(coord)

        val parkSeq = coord.parkEpisodePaused(epB.copy(positionMs = 120_000L), feed)

        assertTrue(parkSeq > playSeq)
        assertEquals(parkSeq, coord.currentSeq())
        assertFalse(coord.isDesiredPlaying())
        assertFalse(coord.isRequestActive(playSeq))
        assertFalse(coord.isRequestActive(parkSeq))
        assertFalse(coord.shouldToggleToPause())
        val s = coord.state.value
        assertEquals("epB", s.episode?.id)
        assertFalse(s.isPlaying || s.isLoading || s.isBuffering)
        assertNull(s.statusText)
        assertNull(s.sleepTimerRemainingMs)
        assertFalse(s.canUndoAdSkip)
        assertTrue(s.chapters.isEmpty())
        assertEquals(120_000L, s.positionMs)
        assertEquals(120_000L, s.rawPositionMs)
        assertEquals(1_800_000L, s.durationMs)
    }

    @Test
    fun parkedPlayedEpisodeWaitsAtTheTop() {
        val coord = PlaybackSessionCoordinator()
        coord.parkEpisodePaused(epA.copy(played = true, positionMs = 900_000L), feed)
        assertEquals(0L, coord.state.value.positionMs)
    }

    @Test
    fun lateCallbacksFromTheEndedEpisodeNeverReplaceTheParkedOne() {
        val coord = PlaybackSessionCoordinator()
        val oldSeq = playingA(coord)
        val stale = coord.state.value
        coord.parkEpisodePaused(epB, feed)
        val parked = coord.state.value

        for (state in listOf(Player.STATE_READY, Player.STATE_BUFFERING, Player.STATE_ENDED)) {
            coord.updateFromService(
                seq = oldSeq, snapshot = stale, playerPlayWhenReady = true, playerIsPlaying = true,
                playerPlaybackState = state, probingPreRoll = false, loadStage = PlaybackLoadStage.IDLE,
            )
        }
        coord.onLoadStage(oldSeq, PlaybackLoadStage.BUFFERING)
        coord.onEpisodeResolved(oldSeq, epA, feed, emptyList())

        assertEquals(parked, coord.state.value)
        assertFalse(coord.isDesiredPlaying())
    }

    @Test
    fun refreshParkedTakesNewerProgressButNeverAScrubbedPlayhead() {
        val chapters = listOf(Chapter("Intro", 0L, 60_000L))
        val fresh = epB.copy(positionMs = 300_000L)

        val untouched = PlaybackSessionCoordinator()
        val seq = untouched.parkEpisodePaused(epB, feed)
        assertTrue(untouched.refreshParked(seq, epB, fresh, chapters))
        assertEquals(300_000L, untouched.state.value.positionMs)
        assertEquals(chapters, untouched.state.value.chapters)

        val scrubbed = PlaybackSessionCoordinator()
        val seq2 = scrubbed.parkEpisodePaused(epB, feed)
        scrubbed.applyOptimisticPosition(700_000L)
        assertTrue(scrubbed.refreshParked(seq2, epB, fresh, chapters))
        assertEquals(700_000L, scrubbed.state.value.positionMs)
        assertEquals(chapters, scrubbed.state.value.chapters)
    }

    @Test
    fun refreshParkedIsDroppedOncePlaybackOrAnotherEpisodeMovedOn() {
        val coord = PlaybackSessionCoordinator()
        val seq = coord.parkEpisodePaused(epB, feed)
        coord.beginPlayRequest(epB, feed)
        assertFalse(coord.refreshParked(seq, epB, epB.copy(positionMs = 1L), emptyList()))
        assertTrue(coord.state.value.isPlaying)

        coord.parkEpisodePaused(epA, feed)
        val parked = coord.state.value
        assertFalse(coord.refreshParked(seq, epB, epB, emptyList()))
        assertEquals(parked, coord.state.value)
    }

    @Test fun starsApplyOnlyToCurrentEpisodeAndIgnoreLateSnapshots() {
        val coord = PlaybackSessionCoordinator()
        coord.beginPlayRequest(epA, feed)
        coord.patchStar(epA.copy(starred = true, starredAt = 100))
        coord.patchStar(epA.copy(starred = false, starredAt = 90))
        coord.patchStar(epA.copy(id = "other", starred = false, starredAt = 200))
        assertTrue(coord.state.value.episode!!.starred)
        coord.patchStar(epA.copy(starred = false, starredAt = 101))
        assertFalse(coord.state.value.episode!!.starred)
    }
}
