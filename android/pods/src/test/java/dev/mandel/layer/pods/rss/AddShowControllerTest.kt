package dev.mandel.layer.pods.rss

import dev.mandel.layer.pods.model.AddShowResult
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.sync.Keys
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import javax.net.ssl.SSLHandshakeException

class AddShowControllerTest {

    private class FakeBackend(initial: List<Feed> = emptyList()) : AddShowBackend {
        val feeds = LinkedHashMap<String, Feed>().apply {
            for (f in initial) put(f.id, f)
        }
        val episodesByFeed = LinkedHashMap<String, List<ParsedEpisode>>()
        var saveCalls = 0
        var addedCallbacks = 0

        override fun getAllSubscribedFeeds(): List<Feed> = feeds.values.toList()

        override fun saveValidatedFeed(
            feedId: String,
            feedUrl: String,
            parsed: ParsedFeed,
            etag: String?,
            lastModified: String?,
        ): Feed {
            saveCalls++
            episodesByFeed[feedId] = parsed.episodes
            val feed = Feed(
                id = feedId,
                url = feedUrl,
                title = parsed.title,
                author = parsed.author,
                description = parsed.description,
                imageUrl = parsed.imageUrl,
                archived = false,
                lastRefreshAt = 1234L,
                etag = etag,
                lastModified = lastModified,
                episodeCount = parsed.episodes.size,
            )
            feeds[feedId] = feed
            return feed
        }

        override fun onFeedAdded(feed: Feed, parsed: ParsedFeed) {
            addedCallbacks++
        }
    }

    private fun response(
        req: Request,
        code: Int,
        body: String,
        contentType: String,
        finalUrl: String? = null,
        etag: String? = null,
    ): Response {
        val effectiveReq = if (finalUrl != null) req.newBuilder().url(finalUrl).build() else req
        return Response.Builder()
            .request(effectiveReq)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .apply { if (etag != null) header("ETag", etag) }
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()
    }

    private fun validRss(title: String = "Trailblazers", epTitle: String = "Ep 1"): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>$title</title>
            <itunes:author>Host Name</itunes:author>
            <itunes:image href="https://cdn.example.com/art.jpg" />
            <item>
              <title>$epTitle</title>
              <guid>ep-1</guid>
              <pubDate>Thu, 17 Dec 2026 09:00:00 +0000</pubDate>
              <enclosure url="https://cdn.example.com/ep1.mp3" length="12345678" type="audio/mpeg" />
            </item>
          </channel>
        </rss>
    """.trimIndent()

    @Test
    fun validRssPersistsFeedAndEpisodesAtomically() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            response(req, 200, validRss("Demo Show"), "application/rss+xml", etag = "\"v1\"")
        }
        val service = AddShowService(validator, backend)

        val result = service.addShow("feeds.example.com/demo.xml")
        assertTrue(result is AddShowResult.Success)
        val ok = result as AddShowResult.Success
        assertFalse(ok.alreadySubscribed)
        assertEquals("Demo Show", ok.feed.title)
        assertEquals("https://feeds.example.com/demo.xml", ok.feed.url)
        assertEquals("https://cdn.example.com/art.jpg", ok.feed.imageUrl)
        assertEquals(1, ok.feed.episodeCount)
        assertEquals(1, backend.saveCalls)
        assertEquals(1, backend.addedCallbacks)
        assertEquals(1, backend.episodesByFeed[ok.feed.id]?.size)
    }

    @Test
    fun htmlPageWithAlternateRssLinkAutoDiscoversAndPersistsDiscoveredFeed() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            when (req.url.toString()) {
                "https://show.example.com/trailblazers" -> response(
                    req = req,
                    code = 200,
                    finalUrl = "https://show.example.com/podcasts/trailblazers/",
                    contentType = "text/html; charset=utf-8",
                    body = """
                        <!doctype html>
                        <html>
                          <head>
                            <link rel="alternate" type="application/rss+xml" href="../feeds/trailblazers.rss" />
                          </head>
                          <body><h1>Trailblazers</h1></body>
                        </html>
                    """.trimIndent(),
                )
                "https://show.example.com/podcasts/feeds/trailblazers.rss" -> response(
                    req = req,
                    code = 200,
                    contentType = "application/xml",
                    body = validRss("Trailblazers with Walter Isaacson"),
                )
                else -> error("Unexpected URL: ${req.url}")
            }
        }
        val service = AddShowService(validator, backend)

        val result = service.addShow("show.example.com/trailblazers")
        assertTrue(result is AddShowResult.Success)
        val ok = result as AddShowResult.Success
        assertEquals("https://show.example.com/podcasts/feeds/trailblazers.rss", ok.feed.url)
        assertEquals("Trailblazers with Walter Isaacson", ok.feed.title)
        assertEquals(1, backend.saveCalls)
        assertEquals(1, backend.addedCallbacks)
    }

    @Test
    fun htmlPageFallsThroughFirstNonPodcastBlogRssToSecondPodcastRss() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            when (req.url.toString()) {
                "https://example.org/show" -> response(
                    req = req,
                    code = 200,
                    contentType = "text/html",
                    body = """
                        <html><head>
                          <link rel="alternate" type="application/rss+xml" href="/blog.xml" />
                          <link rel="alternate" type="application/rss+xml" href="/podcast.xml" />
                        </head></html>
                    """.trimIndent(),
                )
                "https://example.org/blog.xml" -> response(
                    req = req,
                    code = 200,
                    contentType = "application/rss+xml",
                    body = "<rss><channel><title>Blog</title><item><title>Post 1</title></item></channel></rss>",
                )
                "https://example.org/podcast.xml" -> response(
                    req = req,
                    code = 200,
                    contentType = "application/rss+xml",
                    body = validRss("Real Podcast"),
                )
                else -> error("Unexpected URL: ${req.url}")
            }
        }
        val result = AddShowService(validator, backend).addShow("https://example.org/show")
        assertTrue(result is AddShowResult.Success)
        assertEquals("https://example.org/podcast.xml", (result as AddShowResult.Success).feed.url)
        assertEquals(1, backend.saveCalls)
    }

    @Test
    fun cleartextHttpBlockUpgradesToHttpsAndPersistsHttpsUrl() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            if (req.url.scheme == "http") {
                throw UnknownServiceException("CLEARTEXT communication to feeds.example.com not permitted by network security policy")
            }
            response(req, 200, validRss("Secure Show"), "application/rss+xml")
        }
        val result = AddShowService(validator, backend).addShow("http://feeds.example.com/show.xml")
        assertTrue(result is AddShowResult.Success)
        val ok = result as AddShowResult.Success
        assertEquals("https://feeds.example.com/show.xml", ok.feed.url)
        assertEquals(1, backend.saveCalls)
    }

    @Test
    fun applePodcastShareUrlResolvesViaItunesLookup() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            when {
                req.url.host == "itunes.apple.com" -> response(
                    req = req,
                    code = 200,
                    contentType = "application/json",
                    body = """{"results":[{"collectionName":"Trailblazers","feedUrl":"https://feeds.example.com/tb.xml"}]}""",
                )
                req.url.toString() == "https://feeds.example.com/tb.xml" -> response(
                    req = req,
                    code = 200,
                    contentType = "application/rss+xml",
                    body = validRss("Trailblazers"),
                )
                else -> error("Unexpected URL: ${req.url}")
            }
        }
        val result = AddShowService(validator, backend)
            .addShow("https://podcasts.apple.com/us/podcast/trailblazers/id1223764016")
        assertTrue(result is AddShowResult.Success)
        assertEquals("https://feeds.example.com/tb.xml", (result as AddShowResult.Success).feed.url)
        assertEquals(1, backend.saveCalls)
    }

    @Test
    fun broken404PersistsZeroRowsAndReturnsPlainEnglishError() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            response(req, 404, "<html>Not Found</html>", "text/html")
        }
        val result = AddShowService(validator, backend).addShow("https://example.com/podcast/missing/")
        assertTrue(result is AddShowResult.Failure)
        val fail = result as AddShowResult.Failure
        assertEquals("No podcast feed was found at that link.", fail.message)
        assertTrue(fail.canSuggestSearch)
        assertEquals("missing", fail.suggestedSearchQuery)
        assertEquals(0, backend.saveCalls)
        assertEquals(0, backend.addedCallbacks)
        assertTrue(backend.feeds.isEmpty())
    }

    @Test
    fun htmlWithoutRssPersistsZeroRowsAndSuggestsSearch() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            response(
                req = req,
                code = 200,
                contentType = "text/html",
                body = "<!doctype html><html><head><title>Trailblazers</title></head><body>Web page only</body></html>",
            )
        }
        val result = AddShowService(validator, backend).addShow("https://pacific-content.com/podcast/trailblazers/")
        assertTrue(result is AddShowResult.Failure)
        val fail = result as AddShowResult.Failure
        assertEquals("That page doesn't link to a podcast audio feed — try searching by show name.", fail.message)
        assertTrue(fail.canSuggestSearch)
        assertEquals("trailblazers", fail.suggestedSearchQuery)
        assertEquals(0, backend.saveCalls)
        assertEquals(0, backend.addedCallbacks)
        assertTrue(backend.feeds.isEmpty())
    }

    @Test
    fun htmlLinkingOnlyToWordPressBlogFeedRejectsWithZeroRowsAndSuggestsShowSlug() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            when (req.url.toString()) {
                "https://pacific-content.com/podcast/trailblazers/" -> response(
                    req = req,
                    code = 200,
                    contentType = "text/html; charset=utf-8",
                    body = """
                        <!doctype html>
                        <html>
                          <head>
                            <link rel="alternate" type="application/rss+xml" title="Pacific Content » Feed" href="https://pacific-content.com/feed/" />
                          </head>
                          <body><h1>Trailblazers</h1></body>
                        </html>
                    """.trimIndent(),
                )
                "https://pacific-content.com/feed/" -> response(
                    req = req,
                    code = 200,
                    contentType = "application/rss+xml",
                    body = """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <rss version="2.0"><channel>
                          <title>Pacific Content</title>
                          <item><title>Blog post about podcasting</title><description>No audio here.</description></item>
                        </channel></rss>
                    """.trimIndent(),
                )
                else -> error("Unexpected URL: ${req.url}")
            }
        }
        val result = AddShowService(validator, backend).addShow("https://pacific-content.com/podcast/trailblazers/")
        assertTrue(result is AddShowResult.Failure)
        val fail = result as AddShowResult.Failure
        assertEquals("That page doesn't link to a podcast audio feed — try searching by show name.", fail.message)
        assertTrue(fail.canSuggestSearch)
        assertEquals("trailblazers", fail.suggestedSearchQuery)
        assertEquals(0, backend.saveCalls)
        assertEquals(0, backend.addedCallbacks)
        assertTrue(backend.feeds.isEmpty())
    }

    @Test
    fun spotifyShowLinkResolvesOgTitleToPublicSearchMatchesWithoutSilentSubscribe() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            when {
                req.url.host == "open.spotify.com" -> response(
                    req = req,
                    code = 200,
                    contentType = "text/html; charset=utf-8",
                    body = """
                        <html><head>
                          <meta property="og:title" content="Trailblazers with Walter Isaacson | Podcast on Spotify" />
                        </head></html>
                    """.trimIndent(),
                )
                req.url.host == "itunes.apple.com" -> {
                    assertEquals("Trailblazers with Walter Isaacson", req.url.queryParameter("term"))
                    response(
                        req = req,
                        code = 200,
                        contentType = "application/json",
                        body = """
                            {"results":[{
                              "collectionName":"Trailblazers with Walter Isaacson",
                              "artistName":"Dell Technologies",
                              "feedUrl":"https://feeds.example.com/trailblazers.xml",
                              "artworkUrl600":"https://cdn.example.com/tb.jpg",
                              "trackCount":74
                            }]}
                        """.trimIndent(),
                    )
                }
                else -> error("Unexpected URL: ${req.url}")
            }
        }

        val result = AddShowService(validator, backend).addShow("https://open.spotify.com/show/2mTUnDptKhPjMEOxPkhSZq")
        assertTrue(result is AddShowResult.SearchMatches)
        val matches = result as AddShowResult.SearchMatches
        assertEquals("Trailblazers with Walter Isaacson", matches.query)
        assertEquals(1, matches.results.size)
        assertEquals("https://feeds.example.com/trailblazers.xml", matches.results[0].feedUrl)
        // NEVER silently subscribes or writes rows to DB!
        assertEquals(0, backend.saveCalls)
        assertEquals(0, backend.addedCallbacks)
        assertTrue(backend.feeds.isEmpty())
    }

    @Test
    fun spotifyExclusiveShowWithNoPublicFeedReturnsPlainEnglishError() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            when {
                req.url.host == "open.spotify.com" -> response(
                    req = req,
                    code = 200,
                    contentType = "text/html",
                    body = """<html><head><meta property="og:title" content="Exclusive Show | Podcast on Spotify"></head></html>""",
                )
                req.url.host == "itunes.apple.com" -> response(
                    req = req,
                    code = 200,
                    contentType = "application/json",
                    body = """{"resultCount":0,"results":[]}""",
                )
                else -> error("Unexpected URL: ${req.url}")
            }
        }

        val result = AddShowService(validator, backend).addShow("https://open.spotify.com/show/abc123")
        assertTrue(result is AddShowResult.Failure)
        val fail = result as AddShowResult.Failure
        assertEquals(
            "Spotify links don't include a public RSS feed, and no matching public feed was found for \"Exclusive Show\".",
            fail.message,
        )
        assertEquals(0, backend.saveCalls)
        assertTrue(backend.feeds.isEmpty())
    }

    @Test
    fun zeroEpisodeXmlPersistsZeroRowsAndExplainsNoPlayableEpisodes() {
        val backend = FakeBackend()
        val blogXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0">
              <channel>
                <title>Engineering Blog</title>
                <item>
                  <title>Text Article Only</title>
                  <description>No audio enclosure here.</description>
                </item>
              </channel>
            </rss>
        """.trimIndent()
        val validator = FeedValidator { req ->
            response(req, 200, blogXml, "application/rss+xml")
        }
        val result = AddShowService(validator, backend).addShow("https://example.com/blog.xml")
        assertTrue(result is AddShowResult.Failure)
        val fail = result as AddShowResult.Failure
        assertEquals("This feed doesn't have any playable episodes.", fail.message)
        assertTrue(fail.canSuggestSearch)
        assertEquals("Engineering Blog", fail.suggestedSearchQuery)
        assertEquals(0, backend.saveCalls)
        assertEquals(0, backend.addedCallbacks)
        assertTrue(backend.feeds.isEmpty())
    }

    @Test
    fun malformedXmlAndNetworkErrorsPersistZeroRowsWithoutRawExceptionJargon() {
        val cases: List<(Request) -> Response> = listOf(
            { req -> response(req, 200, "<<<not xml at all>>>", "application/xml") },
            { _ -> throw UnknownHostException("Unable to resolve host \"dead.example.com\"") },
            { _ -> throw SocketTimeoutException("Read timed out after 15000ms") },
            { _ -> throw SSLHandshakeException("CertPathValidatorException: Trust anchor not found") },
        )
        for (executor in cases) {
            val backend = FakeBackend()
            val result = AddShowService(FeedValidator(executor), backend).addShow("https://dead.example.com/rss")
            assertTrue(result is AddShowResult.Failure)
            val msg = (result as AddShowResult.Failure).message
            assertFalse("Raw exception leaked: $msg", msg.contains("Exception") || msg.contains("XmlPullParser") || msg.contains("CertPath"))
            assertEquals(0, backend.saveCalls)
            assertEquals(0, backend.addedCallbacks)
            assertTrue(backend.feeds.isEmpty())
        }
    }

    @Test
    fun alreadySubscribedActiveFeedShortCircuitsWithoutDuplicating() {
        val existing = Feed(
            id = Keys.feed("https://feeds.npr.org/510318/podcast.xml"),
            url = "https://feeds.npr.org/510318/podcast.xml",
            title = "Up First",
            episodeCount = 12,
        )
        val backend = FakeBackend(listOf(existing))
        var networkCalled = false
        val validator = FeedValidator {
            networkCalled = true
            error("Should not hit network for already-active exact match")
        }

        val result = AddShowService(validator, backend).addShow("http://feeds.npr.org/510318/podcast.xml/")
        assertTrue(result is AddShowResult.Success)
        val ok = result as AddShowResult.Success
        assertTrue(ok.alreadySubscribed)
        assertEquals(existing.id, ok.feed.id)
        assertFalse(networkCalled)
        assertEquals(0, backend.saveCalls)
    }

    @Test
    fun zeroEpisodeGhostFeedIsRepairedInPlaceInsteadOfReturningAlreadySubscribed() {
        val ghost = Feed(
            id = Keys.feed("https://feeds.example.com/ghost.xml"),
            url = "https://feeds.example.com/ghost.xml",
            title = "https://feeds.example.com/ghost.xml",
            episodeCount = 0,
        )
        val backend = FakeBackend(listOf(ghost))
        val validator = FeedValidator { req ->
            response(req, 200, validRss("Repaired Show"), "application/rss+xml")
        }

        val result = AddShowService(validator, backend).addShow("https://feeds.example.com/ghost.xml")
        assertTrue(result is AddShowResult.Success)
        val ok = result as AddShowResult.Success
        assertFalse(ok.alreadySubscribed)
        assertEquals("Repaired Show", ok.feed.title)
        assertEquals(1, ok.feed.episodeCount)
        assertEquals(1, backend.saveCalls)
    }

    @Test
    fun cancellationBeforePersistPropagatesAndPersistsZeroRows() {
        val backend = FakeBackend()
        val validator = FeedValidator { req ->
            response(req, 200, validRss("Cancelled Show"), "application/rss+xml")
        }
        var caughtCancel = false
        try {
            AddShowService(validator, backend).addShow(
                rawUrl = "https://feeds.example.com/cancel.xml",
                beforePersist = { throw kotlin.coroutines.cancellation.CancellationException("cancelled") },
            )
        } catch (_: kotlin.coroutines.cancellation.CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        assertEquals(0, backend.saveCalls)
        assertEquals(0, backend.addedCallbacks)
        assertTrue(backend.feeds.isEmpty())
    }

    @Test
    fun reAddingArchivedFeedValidatesAndRestoresCleanly() {
        val archived = Feed(
            id = Keys.feed("https://feeds.example.com/old.xml"),
            url = "https://feeds.example.com/old.xml",
            title = "Old Show",
            archived = true,
        )
        val backend = FakeBackend(listOf(archived))
        val validator = FeedValidator { req ->
            response(req, 200, validRss("Old Show"), "application/rss+xml")
        }

        val result = AddShowService(validator, backend).addShow("https://feeds.example.com/old.xml")
        assertTrue(result is AddShowResult.Success)
        val ok = result as AddShowResult.Success
        assertFalse(ok.alreadySubscribed)
        assertFalse(ok.feed.archived)
        assertEquals(archived.id, ok.feed.id)
        assertEquals(1, backend.saveCalls)
        assertEquals(1, backend.addedCallbacks)
    }
}
