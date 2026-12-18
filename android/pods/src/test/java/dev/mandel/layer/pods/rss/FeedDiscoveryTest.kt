package dev.mandel.layer.pods.rss

import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.sync.Keys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedDiscoveryTest {

    @Test
    fun classifiesSearchQueriesVsUrlsAccurately() {
        assertEquals(AddShowInput.Empty, FeedDiscovery.classifyInput(""))
        assertEquals(AddShowInput.Empty, FeedDiscovery.classifyInput("   \t\n "))

        // Plain names, multi-word queries, numbers, and abbreviations stay Search
        assertEquals(AddShowInput.Search("trailblazers"), FeedDiscovery.classifyInput("trailblazers"))
        assertEquals(
            AddShowInput.Search("Trailblazers with Walter Isaacson"),
            FeedDiscovery.classifyInput("  Trailblazers with Walter Isaacson "),
        )
        assertEquals(AddShowInput.Search("Dr. Death"), FeedDiscovery.classifyInput("Dr. Death"))
        assertEquals(AddShowInput.Search("99.9% Invisible"), FeedDiscovery.classifyInput("99.9% Invisible"))
        assertEquals(AddShowInput.Search("3.14"), FeedDiscovery.classifyInput("3.14"))
        assertEquals(AddShowInput.Search("S2.E4"), FeedDiscovery.classifyInput("S2.E4"))
        assertEquals(AddShowInput.Search("Mr."), FeedDiscovery.classifyInput("Mr."))

        // Explicit schemes
        assertEquals(
            AddShowInput.Url("https://feeds.npr.org/510318/podcast.xml", "feeds.npr.org/510318/podcast.xml"),
            FeedDiscovery.classifyInput("https://feeds.npr.org/510318/podcast.xml"),
        )
        assertEquals(
            AddShowInput.Url("http://feeds.npr.org/510318/podcast.xml", "feeds.npr.org/510318/podcast.xml"),
            FeedDiscovery.classifyInput("http://feeds.npr.org/510318/podcast.xml"),
        )
        assertEquals(
            AddShowInput.Url("https://feeds.npr.org/510318/podcast.xml", "feeds.npr.org/510318/podcast.xml"),
            FeedDiscovery.classifyInput("podcast://feeds.npr.org/510318/podcast.xml"),
        )
        assertEquals(
            AddShowInput.Url("https://feeds.npr.org/510318/podcast.xml", "feeds.npr.org/510318/podcast.xml"),
            FeedDiscovery.classifyInput("pcast://feeds.npr.org/510318/podcast.xml"),
        )
        assertEquals(
            AddShowInput.Url("https://feeds.npr.org/510318/podcast.xml", "feeds.npr.org/510318/podcast.xml"),
            FeedDiscovery.classifyInput("itpc://https://feeds.npr.org/510318/podcast.xml"),
        )
        assertEquals(
            AddShowInput.Url("https://feeds.npr.org/510318/podcast.xml", "feeds.npr.org/510318/podcast.xml"),
            FeedDiscovery.classifyInput("feed://feeds.npr.org/510318/podcast.xml"),
        )

        // Bare domains with or without path normalize cleanly to https://
        assertEquals(
            AddShowInput.Url("https://feeds.npr.org/510318/podcast.xml", "feeds.npr.org/510318/podcast.xml"),
            FeedDiscovery.classifyInput("feeds.npr.org/510318/podcast.xml"),
        )
        assertEquals(
            AddShowInput.Url("https://npr.org", "npr.org"),
            FeedDiscovery.classifyInput("npr.org"),
        )
        assertEquals(
            AddShowInput.Url("https://example.com/podcast/demo/", "example.com/podcast/demo"),
            FeedDiscovery.classifyInput("example.com/podcast/demo/"),
        )
    }

    @Test
    fun canonicalFeedUrlAndSubscribedMatchingHandleSchemeWwwAndTrailingSlash() {
        val feed = Feed(
            id = Keys.feed("https://feeds.npr.org/510318/podcast.xml"),
            url = "https://feeds.npr.org/510318/podcast.xml",
            title = "Up First",
        )
        val wwwFeed = Feed(
            id = Keys.feed("https://www.example.org/ShowId/Feed.xml"),
            url = "https://www.example.org/ShowId/Feed.xml",
            title = "Example Show",
        )
        val feeds = listOf(feed, wwwFeed)

        assertEquals(feed, FeedDiscovery.findSubscribedFeed("https://feeds.npr.org/510318/podcast.xml", feeds))
        assertEquals(feed, FeedDiscovery.findSubscribedFeed("http://feeds.npr.org/510318/podcast.xml/", feeds))
        assertEquals(feed, FeedDiscovery.findSubscribedFeed("https://WWW.feeds.npr.org/510318/podcast.xml", feeds))
        assertEquals(wwwFeed, FeedDiscovery.findSubscribedFeed("http://example.org/ShowId/Feed.xml/", feeds))
        // Path case sensitivity is preserved (important for Simplecast/Megaphone tokens)
        assertNull(FeedDiscovery.findSubscribedFeed("https://example.org/showid/feed.xml", feeds))
    }

    @Test
    fun discoversRelativeAbsoluteAndPrioritizedLinksFromHtml() {
        val html = """
            <!doctype html>
            <html>
              <head>
                <link rel="stylesheet" href="/style.css" type="text/css">
                <link rel="alternate" type="application/json+oembed" href="/oembed.json">
                <link rel="alternate" type="application/atom+xml" title="Atom Feed" href="atom/episodes.xml">
                <link rel='alternate'
                      title='Comments Feed'
                      type='application/rss+xml'
                      href='/comments/feed/' />
                <link href="/feeds/podcast.xml?fmt=rss&amp;v=2" rel="alternate" type="application/rss+xml">
                <link rel="alternate" type="application/rss+xml" href="//cdn.example.net/show.rss">
                <link rel="alternate" type="application/rss+xml" href="https://feeds.example.com/main.xml">
              </head>
              <body>Hello</body>
            </html>
        """.trimIndent()

        val found = FeedDiscovery.discoverFeedUrlsFromHtml(html, baseUrl = "https://show.example.com/episodes/latest")
        assertEquals(
            listOf(
                "https://show.example.com/feeds/podcast.xml?fmt=rss&v=2",
                "https://cdn.example.net/show.rss",
                "https://feeds.example.com/main.xml",
                "https://show.example.com/episodes/atom/episodes.xml",
                "https://show.example.com/comments/feed/",
            ),
            found,
        )
    }

    @Test
    fun returnsEmptyListWhenHtmlHasNoFeedLinks() {
        val html = """
            <!DOCTYPE html>
            <html>
              <head>
                <title>Just a webpage</title>
                <link rel="canonical" href="https://example.com/podcast/demo/">
                <link rel="icon" href="/favicon.ico">
              </head>
              <body><h1>Demo Show</h1></body>
            </html>
        """.trimIndent()

        assertTrue(FeedDiscovery.discoverFeedUrlsFromHtml(html, "https://example.com/podcast/demo/").isEmpty())
    }

    @Test
    fun suggestsHelpfulSearchQueryFromFailedUrls() {
        assertEquals(
            "trailblazers",
            FeedDiscovery.suggestSearchQueryFromUrl("https://pacific-content.com/podcast/trailblazers/"),
        )
        assertEquals(
            "trailblazers",
            FeedDiscovery.suggestSearchQueryFromUrl("https://trailblazers.fm"),
        )
        assertEquals(
            "trailblazers with walter isaacson",
            FeedDiscovery.suggestSearchQueryFromUrl("https://podcasts.apple.com/us/podcast/trailblazers-with-walter-isaacson/id1223764016"),
        )
        assertNotNull(FeedDiscovery.suggestSearchQueryFromUrl("https://feeds.megaphone.fm/spilledmilk"))
    }

    @Test
    fun extractsApplePodcastId() {
        assertEquals(
            "1223764016",
            FeedDiscovery.extractApplePodcastId("https://podcasts.apple.com/us/podcast/trailblazers/id1223764016?uo=4"),
        )
        assertEquals(
            "123456",
            FeedDiscovery.extractApplePodcastId("https://itunes.apple.com/podcast/id123456"),
        )
        assertNull(FeedDiscovery.extractApplePodcastId("https://feeds.npr.org/510318/podcast.xml"))
    }

    @Test
    fun detectsSpotifyShowUrlAndExtractsOgTitle() {
        assertTrue(FeedDiscovery.isSpotifyShowUrl("https://open.spotify.com/show/4rOoJ6Egrf8K2IrywzwOMk"))
        assertTrue(FeedDiscovery.isSpotifyShowUrl("https://open.spotify.com/intl-en/show/4rOoJ6Egrf8K2IrywzwOMk?si=abc"))
        assertTrue(!FeedDiscovery.isSpotifyShowUrl("https://open.spotify.com/episode/12345"))
        assertTrue(!FeedDiscovery.isSpotifyShowUrl("https://feeds.npr.org/510318/podcast.xml"))

        val html1 = """<html><head><meta property="og:title" content="Trailblazers with Walter Isaacson | Podcast on Spotify" /></head></html>"""
        assertEquals("Trailblazers with Walter Isaacson", FeedDiscovery.extractSpotifyShowTitle(html1))

        val html2 = """<html><head><meta content='99% Invisible &amp; Friends - Podcast on Spotify' property='og:title'></head></html>"""
        assertEquals("99% Invisible & Friends", FeedDiscovery.extractSpotifyShowTitle(html2))

        val htmlBare = """<html><head><meta property="og:title" content="Spotify"></head></html>"""
        assertNull(FeedDiscovery.extractSpotifyShowTitle(htmlBare))
    }
}
