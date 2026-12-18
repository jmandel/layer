package dev.mandel.layer.pods.refresh

import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.rss.RssParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException

class FeedRefreshCoordinatorTest {

    private class FakeBackend(
        initialFeeds: List<Feed>,
        private val onFetch: (Feed) -> SingleFeedRefreshResult,
    ) : FeedRefreshBackend {
        val feeds = ConcurrentHashMap<String, Feed>().apply {
            for (f in initialFeeds) put(f.id, f)
        }
        val prefsById = ConcurrentHashMap<String, FeedPrefs>()
        @Volatile var defaults: ShowDefaults = ShowDefaults.DEFAULT
        val playable = ConcurrentHashMap<String, Boolean>()
        val fetchCounts = ConcurrentHashMap<String, AtomicInteger>()
        val unconditionalFlags = ConcurrentHashMap<String, MutableList<Boolean>>()
        val wakeCount = AtomicInteger(0)
        val sweepCount = AtomicInteger(0)

        override fun getAllActiveFeeds(): List<Feed> = feeds.values.filter { !it.archived }.sortedBy { it.id }
        override fun getFeed(feedId: String): Feed? = feeds[feedId]
        override fun hasPlayableEpisodes(feedId: String): Boolean = playable[feedId] == true
        override fun getFeedPrefs(feedId: String): EffectiveFeedPrefs =
            (prefsById[feedId] ?: FeedPrefs(feedId = feedId)).resolve(defaults)
        override fun fetchAndApply(feed: Feed, forceUnconditional: Boolean): SingleFeedRefreshResult {
            fetchCounts.computeIfAbsent(feed.id) { AtomicInteger(0) }.incrementAndGet()
            unconditionalFlags.computeIfAbsent(feed.id) { java.util.Collections.synchronizedList(mutableListOf()) }
                .add(forceUnconditional)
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
        override fun firstFeedError(): String? = feeds.values
            .firstOrNull { getFeedPrefs(it.id).autoRefresh && !it.lastError.isNullOrBlank() }
            ?.lastError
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

    @Test
    fun ensureFeedLoadedForcesUnconditionalOnEmptyAndRespectsCooldown() = runBlocking {
        val now = AtomicLong(10_000L)
        val emptyFetched = Feed(
            id = "empty",
            url = "https://example.com/empty.xml",
            title = "Genuinely Empty",
            lastRefreshAt = 5_000L,
            etag = "\"abc\"",
            lastModified = "Wed, 16 Dec 2026 00:00:00 GMT",
        )
        val loaded = Feed(id = "loaded", url = "https://example.com/ok.xml", title = "Loaded", lastRefreshAt = 5_000L)
        val backend = FakeBackend(listOf(emptyFetched, loaded)) {
            // Still returns 0 episodes
            SingleFeedRefreshResult(newEpisodeIds = emptyList())
        }
        backend.playable["empty"] = false
        backend.playable["loaded"] = true

        val coord = FeedRefreshCoordinator(
            backend = backend,
            onAutoDownloadCandidates = {},
            clockMs = { now.get() },
            emptyAutoRefreshCooldownMs = 60_000L,
        )

        // Marking pending synchronously does NOT cause ensureFeedLoaded to skip itself!
        coord.markRefreshingPending("empty")
        assertTrue(coord.feedStates.value["empty"]?.isRefreshing == true)
        assertTrue(coord.ensureFeedLoaded("empty"))
        assertEquals(1, backend.fetchCounts["empty"]?.get())
        assertEquals(listOf(true), backend.unconditionalFlags["empty"])
        assertFalse(coord.feedStates.value["empty"]?.isRefreshing == true)

        // Within 60s cooldown -> skipped so genuinely empty feeds never infinite-loop
        assertFalse(coord.canAutoRefreshEmpty("empty"))
        assertFalse(coord.ensureFeedLoaded("empty"))
        assertEquals(1, backend.fetchCounts["empty"]?.get())

        // After 60s cooldown elapses -> auto-refreshes again unconditionally
        now.addAndGet(60_000L)
        assertTrue(coord.canAutoRefreshEmpty("empty"))
        assertTrue(coord.ensureFeedLoaded("empty"))
        assertEquals(2, backend.fetchCounts["empty"]?.get())

        // Pending flag clears cleanly if feed already has playable episodes
        coord.markRefreshingPending("loaded")
        assertTrue(coord.feedStates.value["loaded"]?.isRefreshing == true)
        assertFalse(coord.ensureFeedLoaded("loaded"))
        assertFalse(coord.feedStates.value["loaded"]?.isRefreshing == true)
    }

    @Test
    fun buildFeedRequestOmitsConditionalHeadersWhenEmptyOrForcedUnconditional() {
        val feed = Feed(
            id = "f1",
            url = "https://example.com/rss.xml",
            title = "Show",
            etag = "\"etag-123\"",
            lastModified = "Wed, 16 Dec 2026 23:31:35 GMT",
        )

        // 0 existing playable episodes -> MUST omit If-None-Match and If-Modified-Since (no 304 trap!)
        val emptyReq = RefreshEngine.buildFeedRequest(
            feed = feed,
            userAgent = UserAgentMode.AUTO,
            existingPlayableEpisodeCount = 0,
            forceUnconditional = false,
        )
        assertNull(emptyReq.header("If-None-Match"))
        assertNull(emptyReq.header("If-Modified-Since"))

        // forceUnconditional = true even with existing episodes -> omits conditional headers
        val forcedReq = RefreshEngine.buildFeedRequest(
            feed = feed,
            userAgent = UserAgentMode.AUTO,
            existingPlayableEpisodeCount = 42,
            forceUnconditional = true,
        )
        assertNull(forcedReq.header("If-None-Match"))
        assertNull(forcedReq.header("If-Modified-Since"))

        // Existing episodes + normal refresh -> sends conditional headers to save bandwidth
        val normalReq = RefreshEngine.buildFeedRequest(
            feed = feed,
            userAgent = UserAgentMode.AUTO,
            existingPlayableEpisodeCount = 42,
            forceUnconditional = false,
        )
        assertEquals("\"etag-123\"", normalReq.header("If-None-Match"))
        assertEquals("Wed, 16 Dec 2026 23:31:35 GMT", normalReq.header("If-Modified-Since"))
    }

    @Test
    fun autoRefreshFalseSkipsBulkAndEnsureFeedLoadedClearsErrorsAndAllowsManualRefresh() = runBlocking {
        val paused = Feed(id = "rr", url = "https://rr/rss", title = "Reading Rainbow", lastRefreshAt = 0L, lastError = "Connection refused")
        val active = Feed(id = "ok", url = "https://ok/rss", title = "Active Show", lastRefreshAt = 1000L)
        val backend = FakeBackend(listOf(paused, active)) { feed ->
            if (feed.id == "rr") SingleFeedRefreshResult(error = "Connection refused")
            else SingleFeedRefreshResult(newEpisodeIds = listOf("ok-ep1"))
        }
        backend.playable["ok"] = true
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {})

        // First: while autoRefresh=true and one other feed succeeds, error stays scoped to feedStates (NOT global Home progress!)
        coord.refreshFeeds(null)
        assertEquals("Connection refused", coord.feedStates.value["rr"]?.lastFetchError)
        assertNull(coord.progress.value.lastError)
        assertFalse(coord.progress.value.allFailed)
        assertEquals(1, coord.progress.value.succeededCount)
        assertEquals(1, coord.progress.value.failedCount)

        // When EVERY targeted feed fails (e.g. phone offline), allFailed = true and lastError is populated
        coord.refreshFeeds(listOf("rr"))
        assertTrue(coord.progress.value.allFailed)
        assertEquals("Connection refused", coord.progress.value.lastError)

        // Pause auto-refresh & clear error
        backend.prefsById["rr"] = FeedPrefs(feedId = "rr", autoRefresh = false)
        backend.feeds["rr"] = paused.copy(lastError = null)
        coord.clearFeedError("rr")
        assertNull(coord.feedStates.value["rr"]?.lastFetchError)
        assertNull(coord.progress.value.lastError)

        val fetchesBefore = backend.fetchCounts["rr"]?.get() ?: 0
        // Bulk refreshAll, targeted bulk refresh, and ensureFeedLoaded MUST skip paused feed
        coord.refreshFeeds(null)
        coord.refreshFeeds(listOf("rr"))
        assertFalse(coord.ensureFeedLoaded("rr"))
        assertEquals(fetchesBefore, backend.fetchCounts["rr"]?.get() ?: 0)
        assertNull(coord.progress.value.lastError)

        // Explicit manual pull-to-refresh still runs on demand, returning error to UI without polluting persistent banner
        val manual = coord.refreshSingleFeed("rr", forceUnconditional = true)
        assertEquals("Connection refused", manual.error)
        assertEquals(fetchesBefore + 1, backend.fetchCounts["rr"]?.get())
        assertNull(coord.feedStates.value["rr"]?.lastFetchError)
    }

    @Test
    fun ensureFeedLoadedSkipsPermanentlyFailingDeadFeedInsteadOfHammering() = runBlocking {
        val dead = Feed(
            id = "kuow",
            url = "http://www.kuow.org/rss",
            title = "Morning Edition",
            lastRefreshAt = 0L,
            consecutiveMisses = 5,
            lastError = "CLEARTEXT not permitted",
        )
        val backend = FakeBackend(listOf(dead)) { SingleFeedRefreshResult(error = "CLEARTEXT not permitted") }
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {})

        assertFalse(coord.ensureFeedLoaded("kuow"))
        assertEquals(null, backend.fetchCounts["kuow"])
    }

    @Test
    fun refreshEngineDetectsHtmlResponsesWithoutConsumingValidRssStreams() {
        // 1. text/html Content-Type is rejected cleanly even before inspecting XML
        val htmlBuf1 = Buffer().writeUtf8("<html><body>Not a podcast</body></html>")
        assertEquals(
            RefreshEngine.HTML_FEED_ERROR,
            RefreshEngine.inspectResponseForHtml("text/html; charset=utf-8", htmlBuf1),
        )

        // 2. <!doctype html> or <html> body caught even when Content-Type is text/plain or missing
        val htmlBuf2 = Buffer().writeUtf8("\uFEFF  \n<!-- cache -->\n<!DOCTYPE html>\n<html lang=\"en\"><head><link rel='preconnect' crossorigin></head></html>")
        assertEquals(
            RefreshEngine.HTML_FEED_ERROR,
            RefreshEngine.inspectResponseForHtml("text/plain", htmlBuf2),
        )

        // 3. Valid RSS feed containing HTML inside <description> is NOT flagged AND stream stays intact for RssParser!
        val rssXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel>
              <title>Good Show</title>
              <item>
                <guid>ep-1</guid>
                <title>Episode 1</title>
                <description><![CDATA[<p>See <a href="https://example.com">notes</a></p>]]></description>
                <enclosure url="https://cdn.example.com/1.mp3" type="audio/mpeg" length="12345" />
              </item>
            </channel></rss>
        """.trimIndent()
        val rssBuf = Buffer().writeUtf8(rssXml)
        assertNull(RefreshEngine.inspectResponseForHtml("application/rss+xml; charset=utf-8", rssBuf))
        val parsed = RssParser.parse(rssBuf.inputStream())
        assertEquals("Good Show", parsed.title)
        assertEquals(1, parsed.episodes.size)
        assertEquals("Episode 1", parsed.episodes.first().title)
    }

    @Test
    fun refreshEngineAutoRetriesHttpsWhenCleartextBlocked() {
        val httpReq = Request.Builder().url("http://www.kuow.org/feeds/morning-edition").build()
        val seenUrls = mutableListOf<String>()

        // 1. Cleartext blocked -> automatically retries https:// and succeeds
        val okResp = RefreshEngine.executeWithCleartextHttpsFallback(httpReq) { req ->
            seenUrls += req.url.toString()
            if (req.url.scheme == "http") {
                throw UnknownServiceException("CLEARTEXT communication to www.kuow.org not permitted by network security policy")
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("<rss/>".toResponseBody("application/rss+xml".toMediaType()))
                .build()
        }
        assertEquals(200, okResp.code)
        assertEquals(
            listOf("http://www.kuow.org/feeds/morning-edition", "https://www.kuow.org/feeds/morning-edition"),
            seenUrls,
        )

        // 2. If host does not support HTTPS (SSL error), preserve the original cleartext error
        var thrown: Throwable? = null
        try {
            RefreshEngine.executeWithCleartextHttpsFallback(httpReq) { req ->
                if (req.url.scheme == "http") {
                    throw UnknownServiceException("CLEARTEXT communication to old.example.com not permitted")
                }
                throw SSLHandshakeException("Handshake failed")
            }
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is UnknownServiceException)
        assertTrue(thrown!!.message!!.contains("CLEARTEXT"))

        // 3. If offline (UnknownHostException on https retry), surface the connectivity error
        var offlineThrown: Throwable? = null
        try {
            RefreshEngine.executeWithCleartextHttpsFallback(httpReq) { req ->
                if (req.url.scheme == "http") {
                    throw UnknownServiceException("CLEARTEXT communication to www.kuow.org not permitted")
                }
                throw UnknownHostException("Unable to resolve host \"www.kuow.org\"")
            }
        } catch (t: Throwable) {
            offlineThrown = t
        }
        assertTrue(offlineThrown is UnknownHostException)
    }
}
