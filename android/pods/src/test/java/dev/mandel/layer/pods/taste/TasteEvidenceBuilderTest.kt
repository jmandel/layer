package dev.mandel.layer.pods.taste

import dev.mandel.layer.pods.db.QuoteActivitySignal
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.TranscriptParagraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TasteEvidenceBuilderTest {

    private val dayMs = 86_400_000L
    private val minMs = 60_000L
    private val nowMs = 1_798_000_000_000L

    @Test
    fun distinguishesFinishedStuckWithAbandonedGraceWindowAndTimelyPassedOverExcludingSerialized() {
        val timelyFeed = Feed(id = "timely", url = "https://a/t", title = "Daily Tech", medianGapHours = 24.0)
        val serialFeed = Feed(id = "serial", url = "https://a/s", title = "History Series", medianGapHours = 168.0)

        // TIMELY show: 3 recent finished episodes (newest-first descending transitions -> TIMELY),
        // 1 early abandon (>7d inactive + 2 subsequent listens), 1 recently paused (2d ago -> NOT abandoned!),
        // 1 active-session paused (10d ago -> excluded because currently loaded!),
        // 1 passed-over episode published after subscription with >=2 newer siblings chosen (>7d discovery),
        // 1 pre-subscription episode (MUST NOT be passed-over!).
        val timelyEps = listOf(
            // Finished 2 days ago
            Episode(
                id = "fin_1", feedId = "timely", mediaUrl = "https://m/1.mp3", title = "Systems Deep Dive",
                publishedAt = nowMs - 3 * dayMs, durationMs = 60 * minMs, positionMs = 60 * minMs,
                played = true, playedAt = nowMs - 2 * dayMs, completedAt = nowMs - 2 * dayMs,
            ),
            // Finished 5 days ago
            Episode(
                id = "fin_2", feedId = "timely", mediaUrl = "https://m/2.mp3", title = "Compiler Tricks",
                publishedAt = nowMs - 6 * dayMs, durationMs = 60 * minMs, positionMs = 60 * minMs,
                played = true, playedAt = nowMs - 5 * dayMs, completedAt = nowMs - 5 * dayMs,
            ),
            // Finished 25 days ago (published 20 days ago -> played before fin_2 -> TIMELY pattern!)
            Episode(
                id = "fin_3", feedId = "timely", mediaUrl = "https://m/3.mp3", title = "Database Internals",
                publishedAt = nowMs - 20 * dayMs, durationMs = 60 * minMs, positionMs = 60 * minMs,
                played = true, playedAt = nowMs - 19 * dayMs, completedAt = nowMs - 19 * dayMs,
            ),
            // Started and abandoned early (10% listened, 15d inactive, >=2 subsequent listens)
            Episode(
                id = "ab_early", feedId = "timely", mediaUrl = "https://m/4.mp3", title = "Crypto Hype Roundup",
                publishedAt = nowMs - 16 * dayMs, durationMs = 60 * minMs, positionMs = 6 * minMs,
                played = false, playedAt = nowMs - 15 * dayMs,
            ),
            // Recently paused (only 2 days inactive -> MUST NOT be classified as abandoned!)
            Episode(
                id = "paused_recent", feedId = "timely", mediaUrl = "https://m/5.mp3", title = "Work In Progress",
                publishedAt = nowMs - 4 * dayMs, durationMs = 60 * minMs, positionMs = 10 * minMs,
                played = false, playedAt = nowMs - 2 * dayMs,
            ),
            // Paused 10 days ago BUT currently loaded in playback session -> MUST NOT be abandoned!
            Episode(
                id = "paused_active_session", feedId = "timely", mediaUrl = "https://m/6.mp3", title = "Still In Player",
                publishedAt = nowMs - 12 * dayMs, durationMs = 60 * minMs, positionMs = 12 * minMs,
                played = false, playedAt = nowMs - 10 * dayMs,
            ),
            // Passed over: published 22 days ago (after sub), never started, >=2 newer siblings (fin_1, fin_2) played after!
            Episode(
                id = "passed_1", feedId = "timely", mediaUrl = "https://m/7.mp3", title = "Celebrity Gossip",
                publishedAt = nowMs - 22 * dayMs, durationMs = 60 * minMs, positionMs = 0L,
                played = false, playedAt = 0L,
            ),
            // Pre-subscription backlog episode (published BEFORE feedAddedAt) -> MUST NOT be passed over!
            Episode(
                id = "pre_sub", feedId = "timely", mediaUrl = "https://m/8.mp3", title = "Ancient Episode",
                publishedAt = nowMs - 70 * dayMs, durationMs = 60 * minMs, positionMs = 0L,
                played = false, playedAt = 0L,
            ),
        )

        // SERIALIZED show: ascending chronological listens with newer unplayed episodes -> SERIALIZED!
        val serialEps = listOf(
            Episode(
                id = "s1", feedId = "serial", mediaUrl = "https://s/1.mp3", title = "Part 1",
                publishedAt = nowMs - 60 * dayMs, durationMs = 60 * minMs, positionMs = 60 * minMs,
                played = true, playedAt = nowMs - 20 * dayMs, completedAt = nowMs - 20 * dayMs,
            ),
            Episode(
                id = "s2", feedId = "serial", mediaUrl = "https://s/2.mp3", title = "Part 2",
                publishedAt = nowMs - 53 * dayMs, durationMs = 60 * minMs, positionMs = 60 * minMs,
                played = true, playedAt = nowMs - 10 * dayMs, completedAt = nowMs - 10 * dayMs,
            ),
            Episode(
                id = "s3", feedId = "serial", mediaUrl = "https://s/3.mp3", title = "Part 3",
                publishedAt = nowMs - 46 * dayMs, durationMs = 60 * minMs, positionMs = 60 * minMs,
                played = true, playedAt = nowMs - 3 * dayMs, completedAt = nowMs - 3 * dayMs,
            ),
            // Newer unplayed parts in serialized show -> MUST NEVER be classified as PASSED_OVER!
            Episode(
                id = "s4", feedId = "serial", mediaUrl = "https://s/4.mp3", title = "Part 4",
                publishedAt = nowMs - 30 * dayMs, durationMs = 60 * minMs, positionMs = 0L, played = false,
            ),
            Episode(
                id = "s5", feedId = "serial", mediaUrl = "https://s/5.mp3", title = "Part 5",
                publishedAt = nowMs - 20 * dayMs, durationMs = 60 * minMs, positionMs = 0L, played = false,
            ),
        )

        val evidence = TasteEvidenceBuilder.build(
            feeds = listOf(timelyFeed, serialFeed),
            episodesByFeed = mapOf("timely" to timelyEps, "serial" to serialEps),
            feedAddedAtByFeedId = mapOf("timely" to nowMs - 50 * dayMs, "serial" to nowMs - 80 * dayMs),
            quoteSignalsByMediaId = mapOf("timely.fin_1" to QuoteActivitySignal(hasSavedQuote = true, hasCopiedQuote = false)),
            activeSessionMediaId = "timely.paused_active_session",
            nowMs = nowMs,
        )

        val byId = evidence.associateBy { it.episode.id }
        // Positive signal with quote boost present
        assertEquals(TasteSignal.FINISHED, byId["fin_1"]?.signal)
        assertTrue(byId["fin_1"]?.savedQuote == true)
        // Abandoned early detected cleanly
        assertEquals(TasteSignal.ABANDONED_EARLY, byId["ab_early"]?.signal)
        // Recently paused & active-session paused strictly excluded
        assertNull(byId["paused_recent"])
        assertNull(byId["paused_active_session"])
        // TIMELY passed-over detected; pre-subscription & SERIALIZED strictly excluded!
        assertEquals(TasteSignal.PASSED_OVER, byId["passed_1"]?.signal)
        assertTrue((byId["passed_1"]?.newerSiblingsChosen ?: 0) >= 2)
        assertNull(byId["pre_sub"])
        assertFalse(evidence.any { it.feed.id == "serial" && it.signal == TasteSignal.PASSED_OVER })
        // Max 3 per show invariant respected
        assertTrue(evidence.groupBy { it.feed.id }.values.all { it.size <= TasteEvidenceBuilder.MAX_PER_SHOW })
    }

    @Test
    fun digestBuilderStripsPromoFootersEnforcesLimitsAndSelectsPreStopExcerptForAbandoned() {
        val ep = Episode(
            id = "e1",
            feedId = "f1",
            mediaUrl = "https://private.example.org/secret.mp3?sig=123",
            title = "Linux io_uring Internals",
            summary = "Deep dive into async I/O rings.",
            durationMs = 45 * minMs,
        )
        val html = """
            <p>We explore <b>io_uring</b> submission queues and zero-copy networking.
            Contact host@example.org or visit https://track.example.org/?utm_source=rss.
            Learn more about your ad choices. Visit podcastchoices.com/adchoices</p>
        """.trimIndent()

        val paragraphs = listOf(
            TranscriptParagraph("0:0", 0L, 60_000L, 0L, null, emptyList(), "Intro banter about weather and coffee for a minute."),
            TranscriptParagraph("1:0", 300_000L, 340_000L, 300_000L, null, emptyList(), "Right before stopping they pivoted to generic sponsor talk and surface level hype."),
            TranscriptParagraph("2:0", 600_000L, 640_000L, 600_000L, null, emptyList(), "Later unheard segment."),
        )

        val abandonedExcerpt = EpisodeDigestBuilder.selectTranscriptExcerpt(
            paragraphs = paragraphs,
            signal = TasteSignal.ABANDONED_EARLY,
            stoppingRawMs = 360_000L,
        )
        assertNotNull(abandonedExcerpt)
        assertTrue(abandonedExcerpt!!.contains("generic sponsor talk"))
        // Never include excerpt for PASSED_OVER
        assertNull(EpisodeDigestBuilder.selectTranscriptExcerpt(paragraphs, signal = TasteSignal.PASSED_OVER))

        val digest = EpisodeDigestBuilder.build(
            ephemeralId = "e01",
            showTitle = "Kernel Engineering Weekly",
            episode = ep,
            rawShowNotesHtml = html,
            excerpt = abandonedExcerpt,
        )
        assertFalse(digest.notes.contains("ad choices", ignoreCase = true))
        assertFalse(digest.notes.contains("host@example.org"))
        assertFalse(digest.notes.contains("utm_source"))
        assertTrue(digest.show.length + digest.title.length + digest.notes.length + (digest.excerpt?.length ?: 0) <= 1000)
    }

    @Test
    fun tasteInferenceValidatesStrictScoringJsonAndRejectsMalformedOrExtraIds() {
        val goodJson = """
            ```json
            {
              "scores": [
                {"id": "e01", "score": 0.85, "reason": "Deep Linux kernel discussion matches your systems rules."},
                {"id": "e02", "score": -0.4, "reason": "Broad news roundup with little technical depth."}
              ]
            }
            ```
        """.trimIndent()
        val parsed = TasteInference.parseScoringResponse(goodJson, listOf("e01", "e02"))
        assertNotNull(parsed)
        assertEquals(2, parsed!!.size)
        assertEquals(0.85f, parsed[0].score, 0.001f)
        assertEquals(-0.4f, parsed[1].score, 0.001f)

        // Missing ID rejected
        assertNull(TasteInference.parseScoringResponse(goodJson, listOf("e01", "e02", "e03")))
        // Out-of-bounds score rejected
        assertNull(
            TasteInference.parseScoringResponse(
                """{"scores":[{"id":"e01","score":1.5,"reason":"Too high"}]}""",
                listOf("e01"),
            ),
        )
        // Markup/URL in reason rejected
        assertNull(
            TasteInference.parseScoringResponse(
                """{"scores":[{"id":"e01","score":0.5,"reason":"See https://evil.example.org"}]}""",
                listOf("e01"),
            ),
        )
    }

    @Test
    fun omitsFabricatedFractionOnManualMarkPlayedCountsCompletedAtAndScrubsExcerptPii() {
        val feed = Feed(id = "f1", url = "https://a/1", title = "Systems Show", medianGapHours = 168.0)
        val manualMarked = Episode(
            id = "manual", feedId = "f1", mediaUrl = "https://m/manual.mp3", title = "Manually Marked",
            publishedAt = nowMs - 5 * dayMs, durationMs = 60 * minMs, positionMs = 0L,
            played = true, playedAt = nowMs - 2 * dayMs, completedAt = 0L,
        )
        // Completed episode with completedAt set but playedAt == 0 -> still counts toward meaningful listens!
        val completedOnlyA = Episode(
            id = "comp_a", feedId = "f1", mediaUrl = "https://m/a.mp3", title = "Completed A",
            publishedAt = nowMs - 4 * dayMs, durationMs = 60 * minMs, positionMs = 0L,
            played = true, playedAt = 0L, completedAt = nowMs - 3 * dayMs,
        )
        val completedOnlyB = Episode(
            id = "comp_b", feedId = "f1", mediaUrl = "https://m/b.mp3", title = "Completed B",
            publishedAt = nowMs - 3 * dayMs, durationMs = 60 * minMs, positionMs = 0L,
            played = true, playedAt = 0L, completedAt = nowMs - 1 * dayMs,
        )
        val abandoned = Episode(
            id = "ab", feedId = "f1", mediaUrl = "https://m/ab.mp3", title = "Stopped Early",
            publishedAt = nowMs - 16 * dayMs, durationMs = 60 * minMs, positionMs = 5 * minMs,
            played = false, playedAt = nowMs - 15 * dayMs, completedAt = 0L,
        )

        val evidence = TasteEvidenceBuilder.build(
            feeds = listOf(feed),
            episodesByFeed = mapOf("f1" to listOf(manualMarked, completedOnlyA, completedOnlyB, abandoned)),
            feedAddedAtByFeedId = mapOf("f1" to nowMs - 60 * dayMs),
            nowMs = nowMs,
        )
        val byId = evidence.associateBy { it.episode.id }
        // Manual mark-played with 0 progress must NOT fabricate 0.95 listenedFraction
        if (byId["manual"] != null) {
            assertNull(byId["manual"]!!.listenedFraction)
            assertFalse(byId["manual"]!!.highConfidence)
        }
        // Abandoned episode detected because comp_a & comp_b counted via completedAt!
        assertEquals(TasteSignal.ABANDONED_EARLY, byId["ab"]?.signal)

        // Excerpt PII scrubbing strips URLs, emails, and phone numbers
        val digest = EpisodeDigestBuilder.build(
            ephemeralId = "e01",
            showTitle = "Systems Show",
            episode = manualMarked,
            excerpt = "Reach out at alice@example.org or https://secret.example.org/p?k=1 or call +1 (555) 867-5309 for kernel notes.",
        )
        val excerpt = digest.excerpt
        assertNotNull(excerpt)
        assertFalse(excerpt!!.contains("alice@example.org"))
        assertFalse(excerpt.contains("https://"))
        assertFalse(excerpt.contains("867-5309"))
        assertTrue(excerpt.contains("kernel notes"))
    }
}
