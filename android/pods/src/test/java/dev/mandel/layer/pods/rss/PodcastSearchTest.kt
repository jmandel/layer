package dev.mandel.layer.pods.rss

import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.sync.Keys
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PodcastSearchTest {

    @Test
    fun buildsExpectedItunesSearchUrl() {
        val url = PodcastSearchClient.buildSearchUrl("  trailblazers with walter  ", limit = 20)
        assertEquals("https", url.scheme)
        assertEquals("itunes.apple.com", url.host)
        assertEquals("/search", url.encodedPath)
        assertEquals("podcast", url.queryParameter("media"))
        assertEquals("podcast", url.queryParameter("entity"))
        assertEquals("20", url.queryParameter("limit"))
        assertEquals("trailblazers with walter", url.queryParameter("term"))
    }

    @Test
    fun parsesItunesJsonFiltersMissingFeedUrlsDeduplicatesAndUpgradesArtwork() {
        val json = """
            {
              "resultCount": 5,
              "results": [
                {
                  "collectionName": "Trailblazers with Walter Isaacson",
                  "artistName": "Dell Technologies",
                  "feedUrl": "https://feeds.example.com/trailblazers.xml",
                  "artworkUrl600": "http://is1-ssl.mzstatic.com/image/thumb/art600.jpg",
                  "trackCount": 78,
                  "primaryGenreName": "Technology"
                },
                {
                  "collectionName": "No Feed URL Show",
                  "artistName": "Locked Network",
                  "artworkUrl600": "https://cdn.example.com/locked.jpg",
                  "trackCount": 12
                },
                {
                  "collectionName": "Duplicate Trailblazers (http)",
                  "artistName": "Dell Technologies",
                  "feedUrl": "http://www.feeds.example.com/trailblazers.xml/",
                  "artworkUrl600": "https://cdn.example.com/dup.jpg",
                  "trackCount": 78
                },
                {
                  "trackName": "Fallback Track Name",
                  "artistName": "Indie Creator",
                  "feedUrl": "https://indie.example.org/rss",
                  "artworkUrl100": "https://cdn.example.org/art100.png",
                  "trackCount": 4
                },
                {
                  "collectionName": "Invalid Scheme Show",
                  "artistName": "Weird",
                  "feedUrl": "ftp://example.com/feed.xml"
                }
              ]
            }
        """.trimIndent()

        val results = PodcastSearchClient.parseItunesSearchJson(json)
        assertEquals(2, results.size)

        val first = results[0]
        assertEquals("Trailblazers with Walter Isaacson", first.title)
        assertEquals("Dell Technologies", first.author)
        assertEquals("https://feeds.example.com/trailblazers.xml", first.feedUrl)
        assertEquals("https://is1-ssl.mzstatic.com/image/thumb/art600.jpg", first.artworkUrl)
        assertEquals(78, first.episodeCount)
        assertEquals("Technology", first.genre)

        val second = results[1]
        assertEquals("Fallback Track Name", second.title)
        assertEquals("Indie Creator", second.author)
        assertEquals("https://cdn.example.org/art100.png", second.artworkUrl)
        assertEquals(4, second.episodeCount)

        // Subscribed detection matches normalized URL even across http/https + trailing slash
        val subscribed = listOf(
            Feed(
                id = Keys.feed("http://feeds.example.com/trailblazers.xml/"),
                url = "http://feeds.example.com/trailblazers.xml/",
                title = "Trailblazers",
            ),
        )
        assertNotNull(FeedDiscovery.findSubscribedFeed(first.feedUrl, subscribed))
        assertNull(FeedDiscovery.findSubscribedFeed(second.feedUrl, subscribed))
    }

    @Test
    fun searchClientReturnsPlainEnglishErrorsOnHttpOrNetworkFailure() {
        val http500Client = PodcastSearchClient { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .body("<html>error</html>".toResponseBody("text/html".toMediaType()))
                .build()
        }
        val res500 = http500Client.search("trailblazers")
        assertTrue(res500.isFailure)
        assertEquals("Couldn't search podcasts right now.", res500.exceptionOrNull()?.message)

        val offlineClient = PodcastSearchClient { throw IOException("Unable to resolve host") }
        val resOffline = offlineClient.search("trailblazers")
        assertTrue(resOffline.isFailure)
        assertTrue(resOffline.exceptionOrNull()?.message?.contains("Check your connection") == true)

        // Blank query short-circuits without network call
        var called = false
        val emptyClient = PodcastSearchClient {
            called = true
            error("should not be called")
        }
        assertEquals(emptyList<Any>(), emptyClient.search("   ").getOrThrow())
        assertTrue(!called)
    }
}
