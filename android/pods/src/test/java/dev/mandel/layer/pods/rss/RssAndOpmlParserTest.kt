package dev.mandel.layer.pods.rss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RssAndOpmlParserTest {

    @Test
    fun parsesPodcastRssWithItunesAndPodloveChapters() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"
                 xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
                 xmlns:psc="http://podlove.org/simple-chapters">
              <channel>
                <title>Spilled Milk</title>
                <itunes:author>Molly &amp; Matthew</itunes:author>
                <description>&lt;p&gt;Comedy podcast about food.&lt;/p&gt;</description>
                <itunes:image href="https://example.com/art.jpg" />
                <item>
                  <title>Episode 771: Naan</title>
                  <guid>spilled-771</guid>
                  <pubDate>Thu, 17 Dec 2026 09:00:00 +0000</pubDate>
                  <itunes:duration>42:15</itunes:duration>
                  <itunes:season>14</itunes:season>
                  <itunes:episode>771</itunes:episode>
                  <itunes:image href="https://example.com/ep771.jpg" />
                  <enclosure url="https://cdn.example.com/771.mp3" length="40234567" type="audio/mpeg" />
                  <itunes:summary>&lt;b&gt;Delicious&lt;/b&gt; flatbread talk &amp;mdash; don&#8217;t miss it.</itunes:summary>
                  <psc:chapters version="1.2">
                    <psc:chapter start="00:00:00" title="Intro" />
                    <psc:chapter start="00:05:30" title="History of Naan" />
                  </psc:chapters>
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val feed = RssParser.parse(xml)
        assertEquals("Spilled Milk", feed.title)
        assertEquals("Molly & Matthew", feed.author)
        assertEquals("https://example.com/art.jpg", feed.imageUrl)
        assertEquals(1, feed.episodes.size)

        val ep = feed.episodes[0]
        assertEquals("Episode 771: Naan", ep.title)
        assertEquals("spilled-771", ep.guid)
        assertEquals("https://cdn.example.com/771.mp3", ep.mediaUrl)
        assertEquals((42 * 60 + 15) * 1000L, ep.durationMs)
        assertEquals(40234567L, ep.fileSizeBytes)
        assertEquals(14, ep.season)
        assertEquals(771, ep.episodeNumber)
        assertEquals("https://example.com/ep771.jpg", ep.imageUrl)
        assertEquals("Delicious flatbread talk — don’t miss it.", ep.summary)
        assertTrue(ep.publishedAt > 0L)
        assertEquals(2, ep.chapters.size)
        assertEquals("Intro", ep.chapters[0].title)
        assertEquals(330_000L, ep.chapters[0].endMs)
        assertEquals("History of Naan", ep.chapters[1].title)
    }

    @Test
    fun parsesOpmlAndFeedsTsv() {
        val opml = """
            <opml version="2.0">
              <body>
                <outline text="Up First" xmlUrl="https://feeds.npr.org/510318/podcast.xml" />
                <outline title="Spilled Milk" xmlUrl="https://feeds.megaphone.fm/spilledmilk" />
              </body>
            </opml>
        """.trimIndent()
        val entries = OpmlParser.parseOpml(opml)
        assertEquals(2, entries.size)
        assertEquals("Up First", entries[0].title)
        assertEquals("https://feeds.megaphone.fm/spilledmilk", entries[1].url)

        val tsv = "Up First\thttps://feeds.npr.org/510318/podcast.xml\nhttps://feeds.megaphone.fm/spilledmilk\tSpilled Milk\n"
        val tsvEntries = OpmlParser.parseTsv(tsv)
        assertEquals(2, tsvEntries.size)
        assertEquals("Spilled Milk", tsvEntries[1].title)
    }
}
