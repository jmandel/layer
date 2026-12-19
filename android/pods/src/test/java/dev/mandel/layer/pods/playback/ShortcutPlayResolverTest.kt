package dev.mandel.layer.pods.playback

import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.ui.Fmt
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ShortcutPlayResolverTest {

    private val nowMs = 1_700_000_000_000L

    private fun sampleFeed(
        id: String = "f1",
        title: String = "Up First",
        archived: Boolean = false,
        lastRefreshAt: Long = nowMs - 15 * 60_000L, // 15 min stale by default
    ) = Feed(
        id = id,
        url = "https://example.com/$id.xml",
        title = title,
        imageUrl = "https://example.com/$id.jpg",
        archived = archived,
        lastRefreshAt = lastRefreshAt,
    )

    private fun sampleEpisode(id: String, feedId: String = "f1", played: Boolean = false) = Episode(
        id = id,
        feedId = feedId,
        mediaUrl = "https://cdn.example.com/$id.mp3",
        title = "Episode $id",
        showTitle = "Up First",
        played = played,
    )

    private fun samplePrefs(feedId: String = "f1", autoRefresh: Boolean = true): EffectiveFeedPrefs =
        FeedPrefs(feedId = feedId, autoRefresh = autoRefresh).resolve(ShowDefaults())

    private class FakeBackend(
        var feed: Feed?,
        var prefs: EffectiveFeedPrefs = FeedPrefs(feedId = "f1", autoRefresh = true).resolve(ShowDefaults()),
        var online: Boolean = true,
        var localEpisode: Episode? = null,
        var onRefresh: suspend (String) -> Unit = {},
    ) : ShortcutPlayResolver.Backend {
        var refreshCalls = 0
            private set

        override fun getFeed(feedId: String): Feed? = feed?.takeIf { it.id == feedId }
        override fun getEffectiveFeedPrefs(feedId: String): EffectiveFeedPrefs = prefs
        override fun isNetworkAvailable(): Boolean = online
        override suspend fun refreshFeedConditional(feedId: String) {
            refreshCalls++
            onRefresh(feedId)
        }
        override fun resolveLocalEpisode(target: PlayTarget): Episode? = localEpisode
    }

    @Test
    fun defaultsMatchSpecWindowAndDeadline() {
        assertEquals(10 * 60_000L, ShortcutPlayResolver.FRESHNESS_WINDOW_MS)
        assertEquals(3_000L, ShortcutPlayResolver.REFRESH_TIMEOUT_MS)
    }

    @Test
    fun staleFeedRefreshesAndReturnsNewlyFetchedEpisode() = runBlocking {
        val oldEp = sampleEpisode("ep-old")
        val newEp = sampleEpisode("ep-new")
        val feed = sampleFeed(lastRefreshAt = nowMs - 11 * 60_000L)
        val checkingFeeds = mutableListOf<Feed>()
        lateinit var backend: FakeBackend
        backend = FakeBackend(
            feed = feed,
            prefs = samplePrefs(autoRefresh = true),
            online = true,
            localEpisode = oldEp,
            onRefresh = {
                backend.localEpisode = newEp
            },
        )

        val resolved = ShortcutPlayResolver.resolve(
            target = PlayTarget.Latest(feed.id),
            backend = backend,
            isRequestActive = { true },
            onCheckingFeed = { checkingFeeds += it },
            clockMs = { nowMs },
        )

        assertEquals(1, backend.refreshCalls)
        assertEquals(listOf(feed), checkingFeeds)
        assertEquals(newEp, resolved)
    }

    @Test
    fun staleFeedOnNextUnplayedRefreshesAndReturnsNewEpisode() = runBlocking {
        val oldEp = sampleEpisode("ep-1")
        val newEp = sampleEpisode("ep-2")
        val feed = sampleFeed(lastRefreshAt = nowMs - 20 * 60_000L)
        lateinit var backend: FakeBackend
        backend = FakeBackend(
            feed = feed,
            localEpisode = oldEp,
            onRefresh = { backend.localEpisode = newEp },
        )

        val resolved = ShortcutPlayResolver.resolve(
            target = PlayTarget.NextUnplayed(feed.id),
            backend = backend,
            isRequestActive = { true },
            clockMs = { nowMs },
        )

        assertEquals(1, backend.refreshCalls)
        assertEquals(newEp, resolved)
    }

    @Test
    fun freshFeedSkipsNetworkAndResolvesImmediately() = runBlocking {
        val localEp = sampleEpisode("ep-local")
        val feed = sampleFeed(lastRefreshAt = nowMs - 5 * 60_000L) // 5 min < 10 min
        val checkingFeeds = mutableListOf<Feed>()
        val backend = FakeBackend(
            feed = feed,
            prefs = samplePrefs(autoRefresh = true),
            online = true,
            localEpisode = localEp,
        )

        val resolved = ShortcutPlayResolver.resolve(
            target = PlayTarget.Latest(feed.id),
            backend = backend,
            isRequestActive = { true },
            onCheckingFeed = { checkingFeeds += it },
            clockMs = { nowMs },
        )

        assertEquals(0, backend.refreshCalls)
        assertTrue(checkingFeeds.isEmpty())
        assertEquals(localEp, resolved)
    }

    @Test
    fun pausedOrArchivedFeedSkipsNetworkAndResolvesImmediately() = runBlocking {
        val localEp = sampleEpisode("ep-reading-rainbow")
        val pausedFeed = sampleFeed(title = "Reading Rainbow", archived = false, lastRefreshAt = 0L)
        val pausedBackend = FakeBackend(
            feed = pausedFeed,
            prefs = samplePrefs(autoRefresh = false),
            online = true,
            localEpisode = localEp,
        )
        val pausedResolved = ShortcutPlayResolver.resolve(
            target = PlayTarget.Latest(pausedFeed.id),
            backend = pausedBackend,
            isRequestActive = { true },
            clockMs = { nowMs },
        )
        assertEquals(0, pausedBackend.refreshCalls)
        assertEquals(localEp, pausedResolved)

        val archivedFeed = sampleFeed(title = "Archived Show", archived = true, lastRefreshAt = 0L)
        val archivedBackend = FakeBackend(
            feed = archivedFeed,
            prefs = samplePrefs(autoRefresh = true),
            online = true,
            localEpisode = localEp,
        )
        val archivedResolved = ShortcutPlayResolver.resolve(
            target = PlayTarget.Latest(archivedFeed.id),
            backend = archivedBackend,
            isRequestActive = { true },
            clockMs = { nowMs },
        )
        assertEquals(0, archivedBackend.refreshCalls)
        assertEquals(localEp, archivedResolved)
    }

    @Test
    fun offlineSlowOrErroringFeedFallsBackCleanlyToLocalEpisode() = runBlocking {
        val localEp = sampleEpisode("ep-local")
        val staleFeed = sampleFeed(lastRefreshAt = nowMs - 30 * 60_000L)

        // 1. Offline
        val offlineBackend = FakeBackend(feed = staleFeed, online = false, localEpisode = localEp)
        assertEquals(
            localEp,
            ShortcutPlayResolver.resolve(
                target = PlayTarget.Latest(staleFeed.id),
                backend = offlineBackend,
                isRequestActive = { true },
                clockMs = { nowMs },
            ),
        )
        assertEquals(0, offlineBackend.refreshCalls)

        // 2. Slow feed exceeding deadline
        val slowBackend = FakeBackend(
            feed = staleFeed,
            online = true,
            localEpisode = localEp,
            onRefresh = { delay(5_000L) },
        )
        val t0 = System.currentTimeMillis()
        val slowResolved = ShortcutPlayResolver.resolve(
            target = PlayTarget.Latest(staleFeed.id),
            backend = slowBackend,
            isRequestActive = { true },
            clockMs = { nowMs },
            refreshTimeoutMs = 120L,
        )
        val elapsedMs = System.currentTimeMillis() - t0
        assertEquals(1, slowBackend.refreshCalls)
        assertEquals(localEp, slowResolved)
        assertTrue("Expected timeout fallback well under 1.5s, got ${elapsedMs}ms", elapsedMs < 1_500L)

        // 3. Network error
        val errorBackend = FakeBackend(
            feed = staleFeed,
            online = true,
            localEpisode = localEp,
            onRefresh = { throw IOException("Connection reset") },
        )
        val errResolved = ShortcutPlayResolver.resolve(
            target = PlayTarget.Latest(staleFeed.id),
            backend = errorBackend,
            isRequestActive = { true },
            clockMs = { nowMs },
        )
        assertEquals(1, errorBackend.refreshCalls)
        assertEquals(localEp, errResolved)
    }

    @Test
    fun userPauseOrSupersededSeqDuringCheckCancelsCleanly() = runBlocking {
        val coord = PlaybackSessionCoordinator()
        val feedA = sampleFeed(id = "f1", title = "Up First")
        val feedB = sampleFeed(id = "f2", title = "Hard Fork")
        val epA = sampleEpisode("ep-a", feedId = "f1")
        val epB = sampleEpisode("ep-b", feedId = "f2")

        // Case A: User taps Pause mid-refresh
        val seq1 = coord.beginPlayRequest(
            episode = null,
            feed = feedA,
            initialStage = PlaybackLoadStage.CHECKING_FEED,
        )
        assertEquals("Checking for new episode…", coord.state.value.statusText)
        assertEquals("Checking for new episode…", Fmt.deckSubtitle(coord.state.value))

        val pauseBackend = FakeBackend(
            feed = feedA,
            localEpisode = epA,
            onRefresh = {
                coord.pauseImmediately()
            },
        )
        val afterPause = ShortcutPlayResolver.resolve(
            target = PlayTarget.Latest(feedA.id),
            backend = pauseBackend,
            isRequestActive = { coord.isRequestActive(seq1) },
            onCheckingFeed = { coord.onCheckingFeed(seq1, it) },
            clockMs = { nowMs },
        )
        assertNull(afterPause)
        assertFalse(coord.isRequestActive(seq1))
        assertFalse(coord.state.value.isPlaying)
        assertFalse(coord.state.value.isLoading)
        assertNull(coord.state.value.statusText)

        // Case B: User taps a different episode mid-refresh (superseded seq)
        val seq2 = coord.beginPlayRequest(
            episode = null,
            feed = feedA,
            initialStage = PlaybackLoadStage.CHECKING_FEED,
        )
        val switchBackend = FakeBackend(
            feed = feedA,
            localEpisode = epA,
            onRefresh = {
                coord.beginPlayRequest(episode = epB, feed = feedB)
            },
        )
        val afterSwitch = ShortcutPlayResolver.resolve(
            target = PlayTarget.Latest(feedA.id),
            backend = switchBackend,
            isRequestActive = { coord.isRequestActive(seq2) },
            onCheckingFeed = { coord.onCheckingFeed(seq2, it) },
            clockMs = { nowMs },
        )
        assertNull(afterSwitch)
        assertEquals(epB.id, coord.state.value.episode?.id)
        assertEquals(feedB.id, coord.state.value.feed?.id)
    }

    @Test
    fun nonShortcutTargetsSkipNetworkCheck() = runBlocking {
        val localEp = sampleEpisode("ep-1")
        val staleFeed = sampleFeed(lastRefreshAt = 0L)
        val backend = FakeBackend(feed = staleFeed, localEpisode = localEp)

        for (target in listOf(
            PlayTarget.SpecificEpisode(staleFeed.id, localEp.id),
            PlayTarget.Resume,
            PlayTarget.Suggested,
            PlayTarget.Search("news"),
        )) {
            val resolved = ShortcutPlayResolver.resolve(
                target = target,
                backend = backend,
                isRequestActive = { true },
                clockMs = { nowMs },
            )
            assertEquals(localEp, resolved)
        }
        assertEquals(0, backend.refreshCalls)
    }

    @Test
    fun checkingFeedStageUpdatesDeckFeedAndClearsPreviousShowEpisode() {
        val coord = PlaybackSessionCoordinator()
        val feedA = sampleFeed(id = "f1", title = "Show A")
        val feedB = sampleFeed(id = "f2", title = "Show B")
        val epA = sampleEpisode("ep-a", feedId = "f1")

        // Currently playing Show A
        coord.beginPlayRequest(epA, feedA, alreadyReady = true)
        assertEquals(epA.id, coord.state.value.episode?.id)

        // Tapping Show B shortcut publishes Show B + "Checking for new episode…" immediately
        val seqB = coord.beginPlayRequest(
            episode = null,
            feed = feedB,
            initialStage = PlaybackLoadStage.CHECKING_FEED,
        )
        val state = coord.state.value
        assertNull(state.episode)
        assertEquals(feedB.id, state.feed?.id)
        assertTrue(state.isPlaying)
        assertTrue(state.isLoading)
        assertEquals("Checking for new episode…", state.statusText)
        assertEquals("Checking for new episode…", Fmt.deckSubtitle(state))

        // Pause clears loading and statusText
        coord.pauseImmediately()
        assertFalse(coord.isRequestActive(seqB))
        assertNull(coord.state.value.statusText)
    }
}
