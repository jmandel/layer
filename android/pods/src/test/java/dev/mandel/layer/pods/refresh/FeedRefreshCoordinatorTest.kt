package dev.mandel.layer.pods.refresh

import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.RefreshErrorClassifier
import dev.mandel.layer.pods.model.RefreshErrorKind
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.rss.RssParser
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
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
import org.xmlpull.v1.XmlPullParserException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.cert.CertificateException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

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
        @Volatile var networkAvailable: Boolean = true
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
                feeds[feed.id] = feed.copy(
                    lastRefreshAt = System.currentTimeMillis(),
                    lastError = null,
                    consecutiveMisses = 0,
                )
                if (res.newEpisodeIds.isNotEmpty()) playable[feed.id] = true
            } else if (!res.isTransientError && getFeedPrefs(feed.id).autoRefresh) {
                feeds[feed.id] = feed.copy(
                    lastError = res.error,
                    consecutiveMisses = feed.consecutiveMisses + 1,
                )
            }
            return res
        }
        override fun sweepAfterBulkRefresh() { sweepCount.incrementAndGet() }
        override fun scheduleNextWake() { wakeCount.incrementAndGet() }
        override fun firstFeedError(): String? = feeds.values
            .firstOrNull { getFeedPrefs(it.id).autoRefresh && !it.lastError.isNullOrBlank() }
            ?.lastError
        override fun isNetworkAvailable(): Boolean = networkAvailable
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
        val firstFeed = AtomicReference<String>()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val f1 = Feed(id = "f1", url = "https://a/rss", title = "Slow Show")
        val f2 = Feed(id = "f2", url = "https://b/rss", title = "Target Show")
        val backend = FakeBackend(listOf(f1, f2)) { feed ->
            if (firstFeed.compareAndSet(null, feed.id)) {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
            SingleFeedRefreshResult(newEpisodeIds = listOf("${feed.id}-ep1"))
        }
        // Either coroutine can acquire the single bulk permit first.
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {}, concurrency = 1)

        val bulkJob = launch(Dispatchers.Default) { coord.refreshFeeds(listOf("f1", "f2")) }
        assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
        assertTrue(coord.progress.value.active)

        val queued = if (firstFeed.get() == "f1") "f2" else "f1"
        try {
            val result = coord.refreshSingleFeed(queued)
            assertNull(result.error)
            assertEquals(listOf("$queued-ep1"), result.newEpisodeIds)
            assertEquals(1, backend.fetchCounts[queued]?.get())
            assertTrue(coord.progress.value.active)
        } finally {
            releaseFirst.countDown()
        }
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
        // Run through shared.await() on the coordinator dispatcher before releasing f1.
        val second = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { coord.refreshFeeds(null) }
        releaseF1.countDown()

        assertEquals(3, first.await())
        assertEquals(3, second.await())
        collector.cancelAndJoin()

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
        val paused = Feed(id = "rr", url = "https://rr/rss", title = "Reading Rainbow", lastRefreshAt = 0L, lastError = "HTTP 410")
        val active = Feed(id = "ok", url = "https://ok/rss", title = "Active Show", lastRefreshAt = 1000L)
        val backend = FakeBackend(listOf(paused, active)) { feed ->
            if (feed.id == "rr") SingleFeedRefreshResult(error = "HTTP 410")
            else SingleFeedRefreshResult(newEpisodeIds = listOf("ok-ep1"))
        }
        backend.playable["ok"] = true
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {})

        // First: while autoRefresh=true and one other feed succeeds, error stays scoped to feedStates (NOT global Home progress!)
        coord.refreshFeeds(null)
        assertEquals("HTTP 410", coord.feedStates.value["rr"]?.lastFetchError)
        assertNull(coord.progress.value.lastError)
        assertFalse(coord.progress.value.allFailed)
        assertEquals(1, coord.progress.value.succeededCount)
        assertEquals(1, coord.progress.value.failedCount)

        // When EVERY targeted feed fails, allFailed = true and lastError is populated
        coord.refreshFeeds(listOf("rr"))
        assertTrue(coord.progress.value.allFailed)
        assertEquals("HTTP 410", coord.progress.value.lastError)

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
        assertEquals("HTTP 410", manual.error)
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

    @Test
    fun refreshErrorClassifierDistinguishesTransientConnectivityFromPersistentFeedErrors() {
        // Transient connectivity Throwables
        val transientThrowables: List<Throwable> = listOf(
            UnknownHostException("Unable to resolve host \"feeds.npr.org\": No address associated with hostname"),
            UnknownHostException(),
            SocketTimeoutException("failed to connect to feeds.npr.org after 15000ms"),
            ConnectException("Failed to connect to feeds.npr.org/1.2.3.4:443"),
            NoRouteToHostException("No route to host"),
            SocketException("Network is unreachable"),
            SocketException("Software caused connection abort"),
            SocketException("Connection reset"),
            EOFException("unexpected end of stream"),
            SSLException("Read timed out"),
            SSLHandshakeException("Connection reset by peer"),
            SSLHandshakeException("Handshake aborted").apply { initCause(SocketException("Software caused connection abort")) },
        )
        for (t in transientThrowables) {
            assertEquals("Expected TRANSIENT for $t", RefreshErrorKind.TRANSIENT_CONNECTIVITY, RefreshErrorClassifier.classify(t))
            assertTrue("Expected isTransient for $t", RefreshErrorClassifier.isTransientConnectivityError(t))
        }

        // Persistent feed/server Throwables
        val persistentThrowables: List<Throwable> = listOf(
            UnknownServiceException("CLEARTEXT communication to www.kuow.org not permitted by network security policy"),
            XmlPullParserException("expected: END_TAG {null}item (position:END_TAG </channel>@12:10)"),
            SSLHandshakeException("Chain validation failed"),
            SSLPeerUnverifiedException("Hostname feeds.example.com not verified"),
            CertificateException("Trust anchor for certification path not found"),
            IOException("Some unrecognized feed failure"),
        )
        for (t in persistentThrowables) {
            assertEquals("Expected PERSISTENT for $t", RefreshErrorKind.PERSISTENT_FEED_ERROR, RefreshErrorClassifier.classify(t))
            assertFalse("Expected !isTransient for $t", RefreshErrorClassifier.isTransientConnectivityError(t))
        }

        // Offline catch-site fallback: generic IOException while offline is transient, explicit feed error stays persistent
        assertEquals(
            RefreshErrorKind.TRANSIENT_CONNECTIVITY,
            RefreshEngine.classifyCaughtError(IOException("Stream failed"), networkAvailable = false),
        )
        assertEquals(
            RefreshErrorKind.PERSISTENT_FEED_ERROR,
            RefreshEngine.classifyCaughtError(XmlPullParserException("bad xml"), networkAvailable = false),
        )
        assertEquals(
            RefreshErrorKind.PERSISTENT_FEED_ERROR,
            RefreshEngine.classifyCaughtError(
                UnknownServiceException("CLEARTEXT communication not permitted"),
                networkAvailable = false,
            ),
        )

        // String classifier: transient vs persistent (including HTTP 504 Gateway Timeout staying persistent!)
        val transientStrings = listOf(
            "java.net.UnknownHostException: Unable to resolve host \"feeds.npr.org\"",
            "Unable to resolve host \"feeds.npr.org\": No address associated with hostname",
            "Network is unreachable",
            "No route to host",
            "java.net.SocketTimeoutException: timeout",
            "Read timed out",
            "java.net.ConnectException: Failed to connect to example.com/1.2.3.4:443",
            "Connection reset",
            "Software caused connection abort",
            "No connection, or the server is unavailable",
            "The server took too long to respond",
            "The connection to the server failed",
            "No internet connection",
        )
        for (s in transientStrings) {
            assertEquals("Expected TRANSIENT for '$s'", RefreshErrorKind.TRANSIENT_CONNECTIVITY, RefreshErrorClassifier.classify(s))
        }

        val persistentStrings = listOf(
            "HTTP 404",
            "HTTP 410",
            "HTTP 403",
            "HTTP 401",
            "HTTP 429",
            "HTTP 500",
            "HTTP 503",
            "HTTP 504 Gateway Timeout",
            "Attr.value missing f. crossorigin (position:START_TAG <link rel='preconnect' href='https://www.kuow.org'>@1:240)",
            "This link opens a web page, not a podcast feed",
            "CLEARTEXT communication to www.kuow.org not permitted by network security policy",
            "org.xmlpull.v1.XmlPullParserException: expected: END_TAG {null}item (position:END_TAG </channel>@12:10)",
            "javax.net.ssl.SSLHandshakeException: Chain validation failed",
            "Empty response",
            "Unrecognized custom error",
        )
        for (s in persistentStrings) {
            assertEquals("Expected PERSISTENT for '$s'", RefreshErrorKind.PERSISTENT_FEED_ERROR, RefreshErrorClassifier.classify(s))
        }
    }

    @Test
    fun bulkRefreshWhileOfflineSkipsCleanlyWithoutPollutingFeedsOrBackoff() = runBlocking {
        val feeds = (1..5).map { i ->
            Feed(id = "f$i", url = "https://show$i.example/rss", title = "Show $i", lastRefreshAt = 10_000L)
        }
        val backend = FakeBackend(feeds) {
            SingleFeedRefreshResult(error = "Unable to resolve host")
        }
        backend.networkAvailable = false
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {})

        val added = coord.refreshFeeds(null)
        assertEquals(0, added)
        // Zero fetches attempted, zero sweeps, next wake still scheduled
        for (f in feeds) {
            assertNull(backend.fetchCounts[f.id])
            assertNull(backend.feeds[f.id]?.lastError)
            assertEquals(0, backend.feeds[f.id]?.consecutiveMisses)
            assertNull(coord.feedStates.value[f.id]?.lastFetchError)
        }
        assertEquals(0, backend.sweepCount.get())
        assertEquals(1, backend.wakeCount.get())
        // Progress reports allFailed with bumped runSeq (so manual Home pull can snackbar) without active hairline
        assertFalse(coord.progress.value.active)
        assertTrue(coord.progress.value.allFailed)
        assertTrue(coord.progress.value.runSeq > 0L)
    }

    @Test
    fun bulkRefreshTransientErrorsNeverStampFeedStatesOrOverwritePersistentErrors() = runBlocking {
        val healthy = Feed(id = "ok", url = "https://ok/rss", title = "Healthy Show", lastRefreshAt = 10_000L)
        val dead = Feed(
            id = "kuow",
            url = "https://kuow/rss",
            title = "KUOW Show",
            lastRefreshAt = 0L,
            consecutiveMisses = 2,
            lastError = "This link opens a web page, not a podcast feed",
        )
        val backend = FakeBackend(listOf(healthy, dead)) {
            SingleFeedRefreshResult(
                error = "Unable to resolve host \"example.com\": No address associated with hostname",
                errorKind = RefreshErrorKind.TRANSIENT_CONNECTIVITY,
            )
        }
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {})

        coord.refreshFeeds(null)

        // Healthy feed stays 100% clean in both persisted state and in-memory feedStates
        assertNull(backend.feeds["ok"]?.lastError)
        assertEquals(0, backend.feeds["ok"]?.consecutiveMisses)
        assertNull(coord.feedStates.value["ok"]?.lastFetchError)
        // Existing persistent feed error on KUOW is preserved intact (never overwritten with offline error!)
        assertEquals("This link opens a web page, not a podcast feed", backend.feeds["kuow"]?.lastError)
        assertEquals(2, backend.feeds["kuow"]?.consecutiveMisses)
        assertNull(coord.feedStates.value["kuow"]?.lastFetchError)
        assertTrue(coord.progress.value.allFailed)
    }

    @Test
    fun singleFeedTransientErrorStaysEphemeralAndAutoRecoversWhilePersistentErrorPersists() = runBlocking {
        var mode = "offline"
        val healthy = Feed(id = "f1", url = "https://a/rss", title = "Show A", lastRefreshAt = 10_000L)
        val broken = Feed(id = "f2", url = "https://b/rss", title = "Broken Show", lastRefreshAt = 10_000L)
        val backend = FakeBackend(listOf(healthy, broken)) { feed ->
            if (feed.id == "f2") {
                SingleFeedRefreshResult(error = "HTTP 404", errorKind = RefreshErrorKind.PERSISTENT_FEED_ERROR)
            } else if (mode == "offline") {
                SingleFeedRefreshResult(
                    error = "Network is unreachable",
                    errorKind = RefreshErrorKind.TRANSIENT_CONNECTIVITY,
                )
            } else {
                SingleFeedRefreshResult(newEpisodeIds = listOf("ep-new"))
            }
        }
        backend.playable["f1"] = true
        backend.playable["f2"] = true
        val coord = FeedRefreshCoordinator(backend, onAutoDownloadCandidates = {})

        // 1. Manual single-feed refresh while offline: ephemeral in feedStates, NOT persisted to SQLite/feeds
        backend.networkAvailable = false
        val offlineRes = coord.refreshSingleFeed("f1", forceUnconditional = true)
        assertTrue(offlineRes.isTransientError)
        assertEquals("Network is unreachable", coord.feedStates.value["f1"]?.lastFetchError)
        assertNull(backend.feeds["f1"]?.lastError)
        assertEquals(0, backend.feeds["f1"]?.consecutiveMisses)

        // 2. Genuine persistent error (HTTP 404) DOES persist to feeds.lastError & consecutiveMisses
        val notFoundRes = coord.refreshSingleFeed("f2", forceUnconditional = true)
        assertFalse(notFoundRes.isTransientError)
        assertEquals("HTTP 404", coord.feedStates.value["f2"]?.lastFetchError)
        assertEquals("HTTP 404", backend.feeds["f2"]?.lastError)
        assertEquals(1, backend.feeds["f2"]?.consecutiveMisses)

        // 3. Re-opening Show A while STILL offline does not spam network
        assertFalse(coord.ensureFeedLoaded("f1"))
        assertEquals(1, backend.fetchCounts["f1"]?.get())

        // 4. Network returns -> reopening Show A silently clears transient error and succeeds!
        backend.networkAvailable = true
        mode = "online"
        assertTrue(coord.ensureFeedLoaded("f1"))
        assertEquals(2, backend.fetchCounts["f1"]?.get())
        assertNull(coord.feedStates.value["f1"]?.lastFetchError)

        // 5. Network recovery clearTransientErrors() wipes transient errors while preserving HTTP 404!
        mode = "offline"
        backend.networkAvailable = false
        coord.refreshSingleFeed("f1", forceUnconditional = true)
        assertEquals("Network is unreachable", coord.feedStates.value["f1"]?.lastFetchError)
        coord.clearTransientErrors()
        assertNull(coord.feedStates.value["f1"]?.lastFetchError)
        assertEquals("HTTP 404", coord.feedStates.value["f2"]?.lastFetchError)
        assertEquals("HTTP 404", backend.feeds["f2"]?.lastError)
    }
}
