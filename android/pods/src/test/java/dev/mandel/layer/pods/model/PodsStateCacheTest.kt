package dev.mandel.layer.pods.model

import dev.mandel.layer.pods.PodsControllerImpl
import dev.mandel.layer.pods.download.EpisodeDownloadPatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PodsStateCacheTest {

    private val feed = Feed(
        id = "f1",
        url = "https://example.com/rss",
        title = "Hard Fork",
        imageUrl = "https://example.com/cover.jpg",
    )

    private val ep1 = Episode(
        id = "ep1",
        feedId = "f1",
        mediaUrl = "https://cdn.example.com/1.mp3",
        title = "Episode One",
        showTitle = "Hard Fork",
        summary = "Plain summary available immediately on Frame 0.",
        publishedAt = 2_000L,
        durationMs = 3_600_000L,
        positionMs = 123_456L,
        played = false,
        playedAt = 1_500L,
        completedAt = 0L,
    )

    private val ep2 = Episode(
        id = "ep2",
        feedId = "f1",
        mediaUrl = "https://cdn.example.com/2.mp3",
        title = "Episode Two",
        showTitle = "Hard Fork",
        summary = "Second episode summary.",
        publishedAt = 1_000L,
        durationMs = 1_800_000L,
    )

    @Test
    fun peekShowSynthesizesKnownFeedBeforeDbLoadAndNeverReturnsNull() {
        val cache = PodsStateCache()
        val peeked = cache.peekShow(
            feedId = "f1",
            homeFeeds = listOf(feed),
            archivedFeeds = emptyList(),
            feedFetch = FeedFetchState(isRefreshing = true),
            refreshProgress = RefreshProgress(),
        )
        assertNotNull(peeked)
        assertEquals("Hard Fork", peeked!!.feed.title)
        assertTrue(peeked.isRefreshing)
        assertTrue(peeked.episodes.isEmpty())
        assertFalse(peeked.episodesLoaded)

        // Unknown feed returns null cleanly
        assertNull(
            cache.peekShow(
                feedId = "unknown",
                homeFeeds = listOf(feed),
                archivedFeeds = emptyList(),
                feedFetch = null,
                refreshProgress = RefreshProgress(),
            ),
        )
    }

    @Test
    fun markRefreshingAndPrewarmRespectHydrationInvariants() {
        val cache = PodsStateCache()
        val fetchedFeed = feed.copy(lastRefreshAt = 5_000L)
        val flow = cache.getOrCreateShowFlow("f1") {
            cache.peekShow("f1", listOf(fetchedFeed), emptyList(), null, RefreshProgress())
        }
        // Unhydrated shell starts with episodesLoaded = false
        assertFalse(flow.value!!.episodesLoaded)
        assertFalse(flow.value!!.isRefreshing)

        // Synchronous markRefreshing flips unhydrated flow immediately
        cache.markRefreshing("f1")
        assertTrue(flow.value!!.isRefreshing)

        // Startup pre-warm inserts into cache and updates unhydrated flow
        val inserted = cache.putShowIfAbsent(
            ShowDetailState(
                feed = fetchedFeed,
                prefs = FeedPrefs("f1"),
                episodes = listOf(ep1),
                episodesLoaded = true,
            ),
        )
        assertTrue(inserted)
        assertTrue(cache.hasLoadedShow("f1"))
        assertTrue(flow.value!!.episodesLoaded)
        assertEquals(1, flow.value!!.episodes.size)

        // Full DB load updates to 2 episodes; subsequent pre-warm MUST NOT overwrite it
        cache.putShow(
            ShowDetailState(
                feed = fetchedFeed,
                prefs = FeedPrefs("f1"),
                episodes = listOf(ep1, ep2),
                episodesLoaded = true,
            ),
        )
        assertFalse(
            cache.putShowIfAbsent(
                ShowDetailState(
                    feed = fetchedFeed,
                    prefs = FeedPrefs("f1"),
                    episodes = listOf(ep1),
                    episodesLoaded = true,
                ),
            ),
        )
        assertEquals(2, flow.value!!.episodes.size)
    }

    @Test
    fun staleWhileRevalidateKeepsEpisodesPaintedDuringRefresh() {
        val cache = PodsStateCache()
        val initial = ShowDetailState(
            feed = feed,
            prefs = FeedPrefs("f1"),
            episodes = listOf(ep1, ep2),
            isRefreshing = false,
        )
        cache.putShow(initial)
        val flow = cache.getOrCreateShowFlow("f1") { null }

        // Flip refreshing on via patchRefreshStates: episodes MUST remain intact
        cache.patchRefreshStates(
            feedStates = mapOf("f1" to FeedFetchState(isRefreshing = true)),
            refreshProgress = RefreshProgress(active = true, completed = 1, total = 10, currentTitle = "Hard Fork"),
        )
        assertTrue(flow.value!!.isRefreshing)
        assertEquals(2, flow.value!!.episodes.size)

        // Even if a transient DB read reports empty while refreshing, previous episodes stay painted
        cache.putShow(
            ShowDetailState(
                feed = feed,
                prefs = FeedPrefs("f1"),
                episodes = emptyList(),
                isRefreshing = true,
            ),
        )
        assertEquals(2, flow.value!!.episodes.size)
        assertTrue(flow.value!!.isRefreshing)

        val peeked = cache.peekShow(
            feedId = "f1",
            homeFeeds = listOf(feed),
            archivedFeeds = emptyList(),
            feedFetch = FeedFetchState(isRefreshing = true),
            refreshProgress = RefreshProgress(),
        )
        assertEquals(2, peeked!!.episodes.size)
        assertTrue(peeked.isRefreshing)
    }

    @Test
    fun peekEpisodeNeverReturnsNullAndRetainsSummaryOnFrame0() {
        val cache = PodsStateCache()
        cache.putShow(ShowDetailState(feed = feed, prefs = FeedPrefs("f1"), episodes = listOf(ep1)))

        val detail = cache.peekEpisode(
            feedId = "f1",
            episodeId = "ep1",
            predictions = emptyList(),
            playback = PlaybackStateUi(),
            builder = PodsControllerImpl::buildEpisodeDetailState,
        )
        assertNotNull(detail)
        assertEquals("Episode One", detail!!.episode.title)
        assertEquals("Plain summary available immediately on Frame 0.", detail.episode.summary)
        assertEquals("Hard Fork", detail.feed.title)
        assertEquals("", detail.showNotesHtml)

        // Also resolves from predictions even if show was never opened!
        val cache2 = PodsStateCache()
        val predDetail = cache2.peekEpisode(
            feedId = "f1",
            episodeId = "ep2",
            predictions = listOf(PredictedEpisode(ep2, feed, score = 0.9f, reason = "New")),
            playback = PlaybackStateUi(),
            builder = PodsControllerImpl::buildEpisodeDetailState,
        )
        assertNotNull(predDetail)
        assertEquals("Episode Two", predDetail!!.episode.title)
        assertEquals("Second episode summary.", predDetail.episode.summary)
    }

    @Test
    fun patchDownloadUpdatesShowFlowAndEpisodeCacheInMemoryWithoutDb() {
        val cache = PodsStateCache()
        cache.putShow(ShowDetailState(feed = feed, prefs = FeedPrefs("f1"), episodes = listOf(ep1, ep2)))
        val flow = cache.getOrCreateShowFlow("f1") { null }

        cache.patchDownload(
            EpisodeDownloadPatch(
                feedId = "f1",
                episodeId = "ep1",
                state = DownloadState.DOWNLOADING,
                progress = 0.42f,
                origin = DownloadOrigin.MANUAL,
            ),
        )
        val patchedEp = flow.value!!.episodes.first { it.id == "ep1" }
        assertEquals(DownloadState.DOWNLOADING, patchedEp.downloadState)
        assertEquals(0.42f, patchedEp.downloadProgress, 0.001f)
        assertEquals(DownloadOrigin.MANUAL, patchedEp.downloadOrigin)
        assertEquals(0.42f, cache.getEpisode("f1", "ep1")!!.downloadProgress, 0.001f)

        // Instant cancel resets to NONE with null localPath
        cache.patchDownload(
            EpisodeDownloadPatch(
                feedId = "f1",
                episodeId = "ep1",
                state = DownloadState.NONE,
                progress = 0f,
                localPath = null,
                origin = DownloadOrigin.NONE,
            ),
        )
        val cancelledEp = flow.value!!.episodes.first { it.id == "ep1" }
        assertEquals(DownloadState.NONE, cancelledEp.downloadState)
        assertEquals(0f, cancelledEp.downloadProgress, 0.001f)
        assertNull(cancelledEp.localPath)
        assertEquals(DownloadOrigin.NONE, cancelledEp.downloadOrigin)
    }

    @Test
    fun patchPlayedAndRestorePlayedLosslesslyPreservesPositionAndTimestamps() {
        val cache = PodsStateCache()
        cache.putShow(ShowDetailState(feed = feed, prefs = FeedPrefs("f1"), episodes = listOf(ep1)))
        val flow = cache.getOrCreateShowFlow("f1") { null }

        val snap = PlayedUndoSnapshot(
            feedId = ep1.feedId,
            episodeId = ep1.id,
            played = ep1.played,
            positionMs = ep1.positionMs,
            playedAt = ep1.playedAt,
            completedAt = ep1.completedAt,
        )

        cache.patchPlayed(listOf("f1" to "ep1"), played = true, now = 9_999L)
        val marked = flow.value!!.episodes.first()
        assertTrue(marked.played)
        assertEquals(9_999L, marked.playedAt)
        assertEquals(9_999L, marked.completedAt)

        // Restore exact snapshot -> original positionMs, played, playedAt, completedAt all restored!
        cache.restorePlayed(listOf(snap))
        val restored = flow.value!!.episodes.first()
        assertFalse(restored.played)
        assertEquals(123_456L, restored.positionMs)
        assertEquals(1_500L, restored.playedAt)
        assertEquals(0L, restored.completedAt)
    }

    @Test
    fun peekShowNeverLeaksPartialEpisodeFragmentsWhenShowUnhydrated() {
        val cache = PodsStateCache()
        val ninetyNine = feed.copy(id = "99pi", title = "99% Invisible", lastRefreshAt = 5_000L, episodeCount = 852)
        val pred1 = ep1.copy(id = "ep-pred-1", feedId = "99pi", title = "Predicted Ep 1")
        val pred2 = ep2.copy(id = "ep-pred-2", feedId = "99pi", title = "Predicted Ep 2")
        // Phase 2 startup predictions put ONLY 2 episodes of 99% Invisible into RAM
        cache.putFeeds(listOf(ninetyNine))
        cache.putEpisodes(listOf(pred1, pred2))

        // Frame-0 peekShow MUST NOT fabricate a 1-2 episode fragment that flashes before SQLite hydration!
        val flow = cache.getOrCreateShowFlow("99pi") {
            cache.peekShow("99pi", listOf(ninetyNine), emptyList(), null, RefreshProgress())
        }
        assertTrue("Unhydrated peekShow must return emptyList instead of partial 1-2 ep fragment", flow.value!!.episodes.isEmpty())
        assertFalse("Unhydrated peekShow must have episodesLoaded=false", flow.value!!.episodesLoaded)

        // Meanwhile, peekEpisode STILL resolves those cached episodes synchronously on Frame 0!
        val epDetail = cache.peekEpisode(
            feedId = "99pi",
            episodeId = "ep-pred-1",
            predictions = emptyList(),
            playback = PlaybackStateUi(),
            builder = PodsControllerImpl::buildEpisodeDetailState,
        )
        assertNotNull(epDetail)
        assertEquals("Predicted Ep 1", epDetail!!.episode.title)

        // Full SQLite hydration puts all 50 episodes (simulating 852) with episodesLoaded = true
        val fullList = (1..50).map { i ->
            ep1.copy(id = "ep-$i", feedId = "99pi", title = "Episode $i", publishedAt = i * 1_000L)
        }
        cache.putShow(
            ShowDetailState(
                feed = ninetyNine,
                prefs = FeedPrefs("99pi"),
                episodes = fullList,
                episodesLoaded = true,
            ),
        )
        assertTrue(cache.hasLoadedShow("99pi"))
        assertTrue(flow.value!!.episodesLoaded)
        assertEquals(50, flow.value!!.episodes.size)

        // Subsequent peekShow & getOrCreateShowFlow both return the full hydrated 50-episode list
        val peekedAfter = cache.peekShow("99pi", listOf(ninetyNine), emptyList(), null, RefreshProgress())
        assertTrue(peekedAfter!!.episodesLoaded)
        assertEquals(50, peekedAfter.episodes.size)
    }

    @Test
    fun selectPrewarmFeedIdsPrioritizesPlayingPredictedRecentThenSortedHome() {
        val fPlay = feed.copy(id = "play", title = "Playing", lastListenAt = 100L)
        val fPred1 = feed.copy(id = "pred1", title = "Predicted 1", lastListenAt = 200L)
        val fPred2 = feed.copy(id = "pred2", title = "Predicted 2", lastListenAt = 0L)
        val fRecent1 = feed.copy(id = "recent1", title = "Recent 1", lastListenAt = 900L)
        val fRecent2 = feed.copy(id = "recent2", title = "Recent 2", lastListenAt = 500L)
        val fHome1 = feed.copy(id = "home1", title = "Home 1", lastListenAt = 0L)
        val fHome2 = feed.copy(id = "home2", title = "Home 2", lastListenAt = 0L)
        val active = listOf(fPlay, fPred1, fPred2, fRecent1, fRecent2, fHome1, fHome2)
        val sortedHome = listOf(fHome1, fHome2, fPred1, fPlay)
        val predictions = listOf(
            PredictedEpisode(ep1.copy(feedId = "pred1"), fPred1, score = 0.95f, reason = "New"),
            PredictedEpisode(ep2.copy(feedId = "pred1"), fPred1, score = 0.90f, reason = "Dup feed"),
            PredictedEpisode(ep1.copy(feedId = "pred2"), fPred2, score = 0.80f, reason = "New"),
            PredictedEpisode(ep1.copy(feedId = "archived"), feed.copy(id = "archived"), score = 0.99f, reason = "Archived"),
        )

        val picked = PodsControllerImpl.selectPrewarmFeedIds(
            playingFeedId = "play",
            predictions = predictions,
            activeFeeds = active,
            sortedHomeFeeds = sortedHome,
            limit = 6,
        )
        assertEquals(listOf("play", "pred1", "pred2", "recent1", "recent2", "home1"), picked)
    }

    @Test
    fun pausingAutoRefreshClearsShowErrorSynchronously() {
        val cache = PodsStateCache()
        val broken = feed.copy(id = "kuow", title = "Morning Edition", lastError = "CLEARTEXT not permitted", consecutiveMisses = 5)
        cache.putShow(
            ShowDetailState(
                feed = broken,
                prefs = FeedPrefs("kuow", autoRefresh = true),
                episodes = emptyList(),
                lastFetchError = "CLEARTEXT not permitted",
                episodesLoaded = true,
            ),
        )
        val flow = cache.getOrCreateShowFlow("kuow") {
            cache.peekShow("kuow", listOf(broken), emptyList(), null, RefreshProgress())
        }
        assertEquals("CLEARTEXT not permitted", flow.value!!.lastFetchError)

        cache.putFeedPrefs(FeedPrefs("kuow", autoRefresh = false))
        assertEquals(false, flow.value!!.prefs.autoRefresh)
        assertFalse(flow.value!!.effectivePrefs.autoRefresh)
        assertNull(flow.value!!.lastFetchError)
        assertNull(flow.value!!.feed.lastError)
        assertEquals(0, flow.value!!.feed.consecutiveMisses)
    }

    @Test
    fun updatingGlobalShowDefaultsPropagatesToCachedShowsAndClearsInheritedErrors() {
        val cache = PodsStateCache()
        val broken = feed.copy(id = "f1", title = "Show 1", lastError = "Timeout", consecutiveMisses = 2)
        val pinnedOn = feed.copy(id = "f2", title = "Show 2", lastError = "Timeout", consecutiveMisses = 2)
        cache.putShow(ShowDetailState(feed = broken, prefs = FeedPrefs("f1"), episodes = emptyList(), lastFetchError = "Timeout"))
        cache.putShow(ShowDetailState(feed = pinnedOn, prefs = FeedPrefs("f2", autoRefresh = true), episodes = emptyList(), lastFetchError = "Timeout"))
        val flow1 = cache.getOrCreateShowFlow("f1") { cache.peekShow("f1", listOf(broken), emptyList(), null, RefreshProgress()) }
        val flow2 = cache.getOrCreateShowFlow("f2") { cache.peekShow("f2", listOf(pinnedOn), emptyList(), null, RefreshProgress()) }

        // Turn off global autoRefresh: inheriting show (f1) turns off & clears error; custom show (f2) keeps autoRefresh = true!
        cache.putShowDefaults(ShowDefaults(autoRefresh = false))
        assertFalse(flow1.value!!.effectivePrefs.autoRefresh)
        assertNull(flow1.value!!.lastFetchError)
        assertTrue(flow2.value!!.effectivePrefs.autoRefresh)
        assertEquals("Timeout", flow2.value!!.lastFetchError)
    }

    @Test
    fun compactPredictionPutNeverClobbersNonEmptySummaryAndTracksShowNotesHydration() {
        val cache = PodsStateCache()
        cache.putShow(ShowDetailState(feed = feed, prefs = FeedPrefs("f1"), episodes = listOf(ep1)))

        // Compact prediction episode arrives with empty summary — MUST NOT wipe cached summary!
        cache.putEpisodes(listOf(ep1.copy(summary = "")))
        assertEquals(
            "Plain summary available immediately on Frame 0.",
            cache.getEpisode("f1", "ep1")!!.summary,
        )

        // Frame-0 peekEpisode before DB hydration reports showNotesLoaded = false & live isFeedRefreshing
        val beforeHydrate = cache.peekEpisode(
            feedId = "f1",
            episodeId = "ep1",
            predictions = emptyList(),
            playback = PlaybackStateUi(),
            feedFetch = FeedFetchState(isRefreshing = true),
            builder = PodsControllerImpl::buildEpisodeDetailState,
        )
        assertNotNull(beforeHydrate)
        assertFalse("Before DB hydration, showNotesLoaded must be false", beforeHydrate!!.showNotesLoaded)
        assertTrue("Active feed refresh must surface on Frame-0 peek", beforeHydrate.isFeedRefreshing)

        // After DB hydration (even with genuinely empty showNotesHtml), showNotesLoaded becomes true
        cache.putEpisodeDetails(ep1, feed, emptyList(), showNotesHtml = "")
        val afterEmptyHydrate = cache.peekEpisode(
            feedId = "f1",
            episodeId = "ep1",
            predictions = emptyList(),
            playback = PlaybackStateUi(),
            builder = PodsControllerImpl::buildEpisodeDetailState,
        )
        assertTrue(afterEmptyHydrate!!.showNotesLoaded)
        assertFalse(afterEmptyHydrate.isFeedRefreshing)
        assertEquals("", afterEmptyHydrate.showNotesHtml)

        // Also resolves from recentEpisodes when show was never opened
        val cache2 = PodsStateCache()
        val recentDetail = cache2.peekEpisode(
            feedId = "f1",
            episodeId = "ep2",
            predictions = emptyList(),
            playback = PlaybackStateUi(),
            recentEpisodes = listOf(RecentEpisode(ep2, feed)),
            builder = PodsControllerImpl::buildEpisodeDetailState,
        )
        assertNotNull(recentDetail)
        assertEquals("Episode Two", recentDetail!!.episode.title)
        assertFalse(recentDetail.showNotesLoaded)
    }

    @Test
    fun patchPlayedResetsPositionOnlyWhenAsked() {
        fun patched(patch: PodsStateCache.() -> Unit): Episode {
            val cache = PodsStateCache()
            cache.putEpisodes(listOf(ep1))
            cache.patch()
            return cache.getEpisode("f1", "ep1")!!
        }
        val target = listOf("f1" to "ep1")

        // Finished: position is zeroed at once, as the DB write will.
        val finished = patched { patchPlayed(target, played = true, now = 9_999L, resetPosition = true) }
        assertTrue(finished.played)
        assertEquals(0L, finished.positionMs)
        assertEquals(9_999L, finished.completedAt)

        // Marked by hand: position survives for Undo.
        val marked = patched { patchPlayed(target, played = true, now = 9_999L) }
        assertTrue(marked.played)
        assertEquals(123_456L, marked.positionMs)

        val unplayed = patched { patchPlayed(target, played = false, now = 9_999L) }
        assertFalse(unplayed.played)
        assertEquals(0L, unplayed.positionMs)
    }

    @Test fun starPatchPreservesOtherEpisodeFieldsAndUnstarTime() {
        val cache = PodsStateCache()
        cache.putEpisode(ep1)
        cache.patchStar(ep1.feedId, ep1.id, true, 12)
        assertEquals(ep1.copy(starred = true, starredAt = 12), cache.getEpisode(ep1.feedId, ep1.id))
        cache.patchStar(ep1.feedId, ep1.id, false, 15)
        cache.putEpisode(ep1.copy(starred = true, starredAt = 12))
        assertEquals(ep1.copy(starredAt = 15), cache.getEpisode(ep1.feedId, ep1.id))
    }
}
