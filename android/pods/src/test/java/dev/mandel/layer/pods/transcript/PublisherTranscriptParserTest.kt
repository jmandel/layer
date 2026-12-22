package dev.mandel.layer.pods.transcript

import dev.mandel.layer.pods.model.TranscriptSource
import dev.mandel.layer.pods.rss.RssParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PublisherTranscriptParserTest {

    @Test
    fun parsesWebVttWithHeaderNotesVoiceTagsSettingsAndMalformedBlocks() {
        val vtt = """
            WEBVTT - Episode 42
            Kind: captions
            Language: en

            NOTE This comment block should be skipped completely.
            Even multi-line notes.

            STYLE
            ::cue { color: white; }

            intro-1
            00:00:01.250 --> 00:00:04.500 align:start position:10%
            <v Alice>Welcome to <i>the show</i> &amp; friends.</v>

            malformed-block
            not-a-timestamp-line
            Should be ignored safely

            00:05.000 --> 00:08.100
            <v.loud Bob>Let's talk about <00:06.000>schedulers.</v>

            00:09.000 --> 00:08.500
            Inverted end clamps cleanly.
        """.trimIndent()

        val parsed = PublisherTranscriptParser.parse(vtt, "text/vtt; charset=utf-8", language = "en")
        assertTrue(parsed.timed)
        assertEquals(3, parsed.cues.size)

        assertEquals(1_250L, parsed.cues[0].startMs)
        assertEquals(4_500L, parsed.cues[0].endMs)
        assertEquals("Alice", parsed.cues[0].speaker)
        assertEquals("Welcome to the show & friends.", parsed.cues[0].text)

        assertEquals(5_000L, parsed.cues[1].startMs)
        assertEquals(8_100L, parsed.cues[1].endMs)
        assertEquals("Bob", parsed.cues[1].speaker)
        assertEquals("Let's talk about schedulers.", parsed.cues[1].text)

        assertEquals(9_000L, parsed.cues[2].startMs)
        assertEquals(9_000L, parsed.cues[2].endMs)
        assertNull(parsed.cues[2].speaker)
    }

    @Test
    fun parsesSrtWithCommaAndDotMillisecondsAndStripsFormatting() {
        val srt = """
            1
            00:01:02,500 --> 00:01:05,750
            <b>Hello</b> world
            second line

            2
            00:01:06.100 --> 00:01:09.250
            {\an8}Dot milliseconds work too.

            3
            broken --> timing
            Skipped safely
        """.trimIndent()

        val parsed = PublisherTranscriptParser.parse(srt, "application/x-subrip")
        assertTrue(parsed.timed)
        assertEquals(2, parsed.cues.size)
        assertEquals(62_500L, parsed.cues[0].startMs)
        assertEquals(65_750L, parsed.cues[0].endMs)
        assertEquals("Hello world second line", parsed.cues[0].text)
        assertEquals(66_100L, parsed.cues[1].startMs)
        assertEquals(69_250L, parsed.cues[1].endMs)
        assertEquals("Dot milliseconds work too.", parsed.cues[1].text)
    }

    @Test
    fun parsesPodcasting20JsonWithSpeakersAndFractionalSeconds() {
        val json = """
            {
              "version": "1.0.0",
              "segments": [
                {"speaker": "Host", "startTime": 0.5, "endTime": 3.25, "body": "Opening remarks."},
                {"speaker": "Guest", "startTime": "4.0", "endTime": "9.5", "body": "Deep dive on <em>storage</em>."},
                {"startTime": 10.0, "endTime": 11.0, "body": "   "}
              ]
            }
        """.trimIndent()

        val parsed = PublisherTranscriptParser.parse(json, "application/json")
        assertTrue(parsed.timed)
        assertEquals(2, parsed.cues.size)
        assertEquals("Host", parsed.cues[0].speaker)
        assertEquals(500L, parsed.cues[0].startMs)
        assertEquals(3_250L, parsed.cues[0].endMs)
        assertEquals("Guest", parsed.cues[1].speaker)
        assertEquals(4_000L, parsed.cues[1].startMs)
        assertEquals("Deep dive on storage.", parsed.cues[1].text)
    }

    @Test
    fun parsesPlainTextIntoUntimedParagraphs() {
        val plain = """
            First paragraph line one
            still first paragraph.

            Second paragraph here.
        """.trimIndent()

        val parsed = PublisherTranscriptParser.parse(plain, "text/plain")
        assertFalse(parsed.timed)
        assertEquals(2, parsed.cues.size)
        assertEquals(0L, parsed.cues[0].sortMs)
        assertNull(parsed.cues[0].startMs)
        assertEquals("First paragraph line one still first paragraph.", parsed.cues[0].text)
        assertEquals(1L, parsed.cues[1].sortMs)
        assertEquals("Second paragraph here.", parsed.cues[1].text)
    }

    @Test
    fun rssParserDiscoversPodcast20TranscriptsWithNamespaceRelativeUrlsAndLanguageInheritance() {
        val rss = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:p="https://podcastindex.org/namespace/1.0">
              <channel>
                <title>Systems Cast</title>
                <language>en-US</language>
                <item>
                  <title>Ep 1</title>
                  <guid>ep-1</guid>
                  <enclosure url="https://cdn.example.org/ep1.mp3" type="audio/mpeg" length="12345"/>
                  <p:transcript url="/transcripts/ep1.vtt" type="text/vtt; charset=utf-8" rel="captions"/>
                  <p:transcript url="https://cdn.example.org/ep1.srt" type="application/srt" language="es"/>
                  <p:transcript url="/transcripts/ep1.vtt" type="text/vtt"/>
                  <p:transcript url="javascript:alert(1)" type="text/plain"/>
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val feed = RssParser.parse(rss, baseUrl = "https://example.org/feeds/main.xml")
        assertEquals("en-us", feed.language)
        assertEquals(1, feed.episodes.size)
        val sources = feed.episodes[0].transcriptSources
        assertEquals(2, sources.size)

        assertEquals("https://example.org/transcripts/ep1.vtt", sources[0].url)
        assertEquals("text/vtt", sources[0].mime)
        assertEquals("en-us", sources[0].language)
        assertEquals("captions", sources[0].rel)

        assertEquals("https://cdn.example.org/ep1.srt", sources[1].url)
        assertEquals("application/x-subrip", sources[1].mime)
        assertEquals("es", sources[1].language)
        assertNull(sources[1].rel)
    }

    @Test
    fun resolverRanksLanguageFirstThenFormatPriority() {
        val sources = listOf(
            TranscriptSource("https://a/1.txt", "text/plain", "en"),
            TranscriptSource("https://a/2.vtt", "text/vtt", "es"),
            TranscriptSource("https://a/3.json", "application/json", "en"),
            TranscriptSource("https://a/4.srt", "application/x-subrip", "en-us"),
            TranscriptSource("https://a/5.vtt", "text/vtt", "en"),
        )
        val ranked = TranscriptResolver.rankSources(sources, preferredLanguage = "en")
        assertEquals(
            listOf(
                "https://a/5.vtt", // exact lang + vtt
                "https://a/3.json", // exact lang + json
                "https://a/1.txt", // exact lang + plain
                "https://a/4.srt", // primary subtag match (en-us)
                "https://a/2.vtt", // other language
            ),
            ranked.map { it.url },
        )
    }
}
