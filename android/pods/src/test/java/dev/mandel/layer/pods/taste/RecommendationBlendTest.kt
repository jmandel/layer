package dev.mandel.layer.pods.taste

import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeAiScore
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PredictedEpisode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RecommendationBlendTest {

    private val nowMs = 1_798_000_000_000L

    private fun makeBaseline(count: Int): List<PredictedEpisode> {
        val feed = Feed(id = "f1", url = "https://a/1", title = "Show")
        return (0 until count).map { i ->
            val ep = Episode(
                id = "ep$i",
                feedId = "f1",
                mediaUrl = "https://m/$i.mp3",
                title = "Episode $i",
                publishedAt = nowMs - i * 3_600_000L,
            )
            // Tightly spaced scores around 0.60 so AI +-0.10 strongly tries to reorder across many positions
            val score = (0.65f - i * 0.004f).coerceIn(0f, 1f)
            PredictedEpisode(episode = ep, feed = feed, score = score, reason = "Ready to listen")
        }
    }

    private fun aiScore(idx: Int, score: Float, source: String = EpisodeAiScore.SOURCE_CLOUD, expired: Boolean = false) =
        EpisodeAiScore(
            feedId = "f1",
            epId = "ep$idx",
            score = score,
            rationale = "Matches interest #$idx",
            profileRevision = "rev1",
            digestHash = "hash$idx",
            modelId = if (source == EpisodeAiScore.SOURCE_LOCAL) "gemma-4" else "gpt-mini",
            promptVersion = 1,
            scoredAt = nowMs - 1000L,
            expiresAt = if (expired) nowMs - 1L else nowMs + 86_400_000L,
            source = source,
        )

    @Test
    fun disabledBlendReturnsBaselineIdenticalToListenPredictor() {
        val baseline = makeBaseline(25)
        val scores = (0 until 25).associate { i ->
            val s = aiScore(i, if (i % 2 == 0) -1f else 1f)
            s.mediaId to s
        }
        val result = RecommendationBlend.blend(baseline, scores, enabled = false, nowMs = nowMs)
        assertEquals(baseline, result)
        assertTrue(result.all { it.aiRationale == null && it.aiScore == null })
    }

    @Test
    fun enforcesMaxPlusMinusThreeRankShiftWithinTop20AndLeavesTailUntouched() {
        val baseline = makeBaseline(25)
        // Adversarial AI scores: heavily penalize top ranks (0..9 = -1.0) and boost lower ranks (10..24 = +1.0)
        val scores = (0 until 25).associate { i ->
            val s = aiScore(i, if (i < 10) -1.0f else 1.0f, source = if (i == 10) EpisodeAiScore.SOURCE_LOCAL else EpisodeAiScore.SOURCE_CLOUD)
            s.mediaId to s
        }

        val blended = RecommendationBlend.blend(baseline, scores, enabled = true, nowMs = nowMs)
        assertEquals(baseline.size, blended.size)

        val origRankById = baseline.mapIndexed { idx, p -> p.episode.id to idx }.toMap()
        // Top 20 is a permutation of original top 20, and EVERY item moved at most +-3 positions!
        for (newRank in 0 until RecommendationBlend.TOP_N) {
            val id = blended[newRank].episode.id
            val origRank = origRankById.getValue(id)
            assertTrue("Top-20 item $id came from tail ($origRank)", origRank < RecommendationBlend.TOP_N)
            assertTrue(
                "Item $id shifted by ${newRank - origRank} (orig=$origRank -> new=$newRank), exceeding ±3",
                abs(newRank - origRank) <= RecommendationBlend.MAX_RANK_SHIFT,
            )
            assertEquals("Matches interest #$origRank", blended[newRank].aiRationale)
        }

        // Verify local source metadata preserved cleanly
        val ep10 = blended.first { it.episode.id == "ep10" }
        assertEquals(EpisodeAiScore.SOURCE_LOCAL, ep10.aiSource)

        // Tail (index >= 20) is 100% untouched in order and unannotated
        for (idx in RecommendationBlend.TOP_N until baseline.size) {
            assertEquals(baseline[idx], blended[idx])
            assertNull(blended[idx].aiRationale)
        }
    }

    @Test
    fun annotateOnlyFreezesVisibleOrderWhileUpdatingRationalesInPlaceAndIgnoresExpiredScores() {
        val baseline = makeBaseline(10)
        val scores = mapOf(
            "f1.ep0" to aiScore(0, -1.0f, expired = true),
            "f1.ep5" to aiScore(5, 1.0f),
        )
        val frozen = RecommendationBlend.blend(
            baseline = baseline,
            scoresByMediaId = scores,
            enabled = true,
            annotateOnly = true,
            nowMs = nowMs,
        )
        assertEquals(baseline.map { it.episode.id }, frozen.map { it.episode.id })
        assertNull("Expired score must be ignored", frozen[0].aiRationale)
        assertEquals("Matches interest #5", frozen[5].aiRationale)
    }
}
