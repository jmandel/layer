package dev.mandel.layer.pods.refresh

import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FeedRefreshCoordinatorTest {

    private class FakeBackend(
        initialFeeds: List<Feed>,
        private val onFetch: (Feed) -> SingleFeedRefreshResult,
    ) : FeedRefreshBackend {
        val feeds = ConcurrentHashMap<String, Feed>().apply {
            for (f in initialFeeds) put(f.id, f)
        }
        val playable = ConcurrentHashMap<String, Boolean>()
        val fetchCounts = ConcurrentHashMap<String, AtomicInteger>()
        val wakeCount = AtomicInteger(0)
        val sweepCount = AtomicInteger(0)

        override fun getAllActiveFeeds(): List<Feed> = feeds.values.filter { !it.archived }.sortedBy { it.id }
        override fun getFeed(feedId: String): Feed? = feeds[feedId]
        override fun hasPlayableEpisodes(feedId: String): Boolean = playable[feedId] == true
        override fun getFeedPrefs(feedId: String): FeedPrefs = FeedPrefs(feedId = feedId)
        override fun fetchAndApply(feed: Feed): SingleFeedRefreshResult {
            fetchCounts.computeIfAbsent(feed.id) { AtomicInteger(0) }.incrementAndGet()
            val res = onFetch(feed)
            if (res.error == null) {
                feeds[feed.id] = feed.copy(lastRefreshAt = System.currentTimeMillis(), lastError = null)
                if (res.newEpisodeIds.isNotEmpty()) playable[feed.id] = true
            } else {
                feeds[feed.id] = feed.copy(lastError = res.error)
            }
            return res
        }
        override fun sweepAfterBulkRefresh() { sweepCount.incrementAndGet() }
        override fun scheduleNextWake() { wakeCount.incrementAndGet() }
        override fun firstFeedError(): String? = feeds.values.firstOrNull { !it.lastError.isNullOrBlank() }?.lastError
    }

    @Test
    fun ensureFeedLoadedFetchesUnfetchedOrEmptyAndSkipsAlreadyLoaded() = runBlocking {
        val f1 = Feed(id = "f1", url = "https://a/rss", title = "Unfetched", lastRefreshAt = 0L)
        val f2 = Feed(id = "f2", url = "https://b/rss", title = "Loaded", lastRefreshAt = 1000L)
        val f3 = Feed(id = "f3", url = "https://c/rss", title = "Empty", lastRefreshAt = 1000L)
        val backend = FakeBackend(listOf(f1, f2, f3)) { feed ->
            SingleFeedRefreshResult(newEpisodeIds = listOf("${feed.id}-ep1"))
        }
        backend.playable["f2"] = true
        backend.playable["f3"] = false

        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {})

        assertTrue(coord.ensureFeedLoaded("f1"))
        assertFalse(coord.ensureFeedLoaded("f2"))
        assertTrue(coord.ensureFeedLoaded("f3"))
        // Second call for f1 skips now that it is fetched and has playable episodes
        assertFalse(coord.ensureFeedLoaded("f1"))

        assertEquals(1, backend.fetchCounts["f1"]?.get())
        assertEquals(null, backend.fetchCounts["f2"])
        assertEquals(1, backend.fetchCounts["f3"]?.get())
    }

    @Test
    fun concurrentRefreshCallsForSameFeedAreDeduplicated() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val f1 = Feed(id = "f1", url = "https://a/rss", title = "Show A")
        val backend = FakeBackend(listOf(f1)) {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            SingleFeedRefreshResult(newEpisodeIds = listOf("ep1"))
        }
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {})

        val d1 = async(Dispatchers.Default) { coord.refreshSingleFeed("f1") }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(coord.feedStates.value["f1"]?.isRefreshing == true)

        val d2 = async(Dispatchers.Default) { coord.refreshSingleFeed("f1") }
        val ensured = async(Dispatchers.Default) { coord.ensureFeedLoaded("f1") }
        // ensureFeedLoaded should immediately return false because f1 is already in flight
        assertFalse(ensured.await())

        release.countDown()
        assertEquals(listOf("ep1"), d1.await().newEpisodeIds)
        assertEquals(listOf("ep1"), d2.await().newEpisodeIds)
        assertEquals(1, backend.fetchCounts["f1"]?.get())
        assertFalse(coord.feedStates.value["f1"]?.isRefreshing == true)
        assertNull(coord.feedStates.value["f1"]?.lastFetchError)
    }

    @Test
    fun onDemandSingleFeedBypassesBulkQueueAndPreventsBulkRefetch() = runBlocking {
        val f1Started = CountDownLatch(1)
        val releaseF1 = CountDownLatch(1)
        val f1 = Feed(id = "f1", url = "https://a/rss", title = "Slow Show")
        val f2 = Feed(id = "f2", url = "https://b/rss", title = "Target Show")
        val backend = FakeBackend(listOf(f1, f2)) { feed ->
            if (feed.id == "f1") {
                f1Started.countDown()
                releaseF1.await(5, TimeUnit.SECONDS)
            }
            SingleFeedRefreshResult(newEpisodeIds = listOf("${feed.id}-ep1"))
        }
        // Concurrency 1: bulk pass blocks its single slot on f1
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {}, concurrency = 1)

        val bulkJob = launch(Dispatchers.Default) { coord.refreshFeeds(listOf("f1", "f2")) }
        assertTrue(f1Started.await(2, TimeUnit.SECONDS))
        assertTrue(coord.progress.value.active)

        // User opens f2 while f1 is still blocking the bulk queue -> must complete IMMEDIATELY!
        val res2 = coord.refreshSingleFeed("f2")
        assertNull(res2.error)
        assertEquals(listOf("f2-ep1"), res2.newEpisodeIds)
        assertEquals(1, backend.fetchCounts["f2"]?.get())

        // Release f1 so bulk pass finishes; f2 should NOT be refetched a second time
        releaseF1.countDown()
        bulkJob.join()

        assertEquals(1, backend.fetchCounts["f1"]?.get())
        assertEquals(1, backend.fetchCounts["f2"]?.get())
        assertFalse(coord.progress.value.active)
        assertEquals(2, coord.progress.value.completed)
        assertEquals(2, coord.progress.value.total)
    }

    @Test
    fun perFeedErrorStatePropagatesAndClearsOnRetryAndEmitsArtworkHook() = runBlocking {
        var shouldFail = true
        val f1 = Feed(id = "f1", url = "https://a/rss", title = "Flaky Show")
        val discovered = mutableListOf<Pair<List<String>, List<String>>>()
        val backend = FakeBackend(listOf(f1)) {
            if (shouldFail) {
                SingleFeedRefreshResult(error = "HTTP 503")
            } else {
                SingleFeedRefreshResult(
                    newEpisodeIds = listOf("ep1"),
                    feedImageUrls = listOf("https://a/cover.jpg"),
                    episodeImageUrls = listOf("https://a/ep1.jpg"),
                )
            }
        }
        val coord = FeedRefreshCoordinator(
            backend = backend,
            onAutoDownloadCandidates = {},
            onArtworkUrlsDiscovered = { f, e -> discovered += f to e },
        )

        val first = coord.refreshSingleFeed("f1")
        assertEquals("HTTP 503", first.error)
        assertEquals("HTTP 503", coord.feedStates.value["f1"]?.lastFetchError)
        assertFalse(coord.feedStates.value["f1"]?.isRefreshing == true)
        assertTrue(discovered.isEmpty())

        shouldFail = false
        val retry = coord.refreshSingleFeed("f1")
        assertNull(retry.error)
        assertNull(coord.feedStates.value["f1"]?.lastFetchError)
        assertFalse(coord.feedStates.value["f1"]?.isRefreshing == true)
        assertEquals(1, discovered.size)
        assertEquals(listOf("https://a/cover.jpg"), discovered[0].first)
        assertEquals(listOf("https://a/ep1.jpg"), discovered[0].second)
    }

    @Test
    fun concurrentRefreshAllCallsJoinInFlightPassWithoutResettingProgress() = runBlocking {
        val f1Entered = CountDownLatch(1)
        val releaseF1 = CountDownLatch(1)
        val feeds = listOf(
            Feed(id = "f1", url = "https://a/rss", title = "Show 1"),
            Feed(id = "f2", url = "https://b/rss", title = "Show 2"),
            Feed(id = "f3", url = "https://c/rss", title = "Show 3"),
        )
        val backend = FakeBackend(feeds) { feed ->
            if (feed.id == "f1") {
                f1Entered.countDown()
                releaseF1.await(3, TimeUnit.SECONDS)
            }
            SingleFeedRefreshResult(newEpisodeIds = listOf("${feed.id}-ep1"))
        }
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {}, concurrency = 2)

        val progressSamples = mutableListOf<Int>()
        val collector = launch(Dispatchers.Default) {
            coord.progress.collect { p ->
                if (p.active) progressSamples += p.completed
            }
        }

        val first = async(Dispatchers.Default) { coord.refreshFeeds(null) }
        assertTrue(f1Entered.await(2, TimeUnit.SECONDS))

        // Second refreshAll while first is still active MUST join the same pass (M4)
        val second = async(Dispatchers.Default) { coord.refreshFeeds(null) }
        releaseF1.countDown()

        assertEquals(3, first.await())
        assertEquals(3, second.await())
        collector.cancel()

        // Each feed was fetched exactly once (no overlapping second 79-feed pass!)
        assertEquals(1, backend.fetchCounts["f1"]?.get())
        assertEquals(1, backend.fetchCounts["f2"]?.get())
        assertEquals(1, backend.fetchCounts["f3"]?.get())
        assertEquals(1, backend.sweepCount.get())

        // Progress never jumped backward during the active run
        for (i in 1 until progressSamples.size) {
            assertTrue(
                "Progress must be monotonic: $progressSamples",
                progressSamples[i] >= progressSamples[i - 1],
            )
        }
    }
}
