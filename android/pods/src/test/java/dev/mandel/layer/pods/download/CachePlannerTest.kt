package dev.mandel.layer.pods.download

import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.PredictiveCacheStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CachePlannerTest {
    private val mb = 1024L * 1024L
    private val gb = 1024L * mb

    @Test
    fun fillRequiresValidatedUnmeteredInternet() {
        assertEquals(null, smartCacheNetworkError(validated = true, unmetered = true))
        assertTrue(smartCacheNetworkError(validated = true, unmetered = false)!!.contains("unmetered"))
        for (unmetered in listOf(true, false)) {
            assertTrue(smartCacheNetworkError(validated = false, unmetered = unmetered)!!.contains("internet"))
        }
    }

    private fun pred(
        id: String,
        score: Float,
        bytes: Long,
        origin: DownloadOrigin = DownloadOrigin.NONE,
        played: Boolean = false,
    ): PredictedEpisode {
        val feed = Feed(id = "f", url = "https://f", title = "Show")
        val ep = Episode(
            id = id,
            feedId = "f",
            mediaUrl = "https://f/$id.mp3",
            title = "Ep $id",
            fileSizeBytes = bytes,
            played = played,
            downloadState = if (origin == DownloadOrigin.NONE) DownloadState.NONE else DownloadState.DOWNLOADED,
            downloadOrigin = origin,
        )
        return PredictedEpisode(ep, feed, score, "Top show", origin, bytes)
    }

    private fun cached(
        id: String,
        bytes: Long,
        played: Boolean = false,
        subscribed: Boolean = true,
    ) = CachePlanner.CachedEntry(
        feedId = "f",
        episodeId = id,
        localPath = "/files/f_$id.audio",
        sizeBytes = bytes,
        played = played,
        subscribed = subscribed,
    )

    @Test
    fun packsHighestScoredPredictionsWithinDefaultFiveGbBudget() {
        assertEquals(5L * gb, PredictiveCacheStatus.DEFAULT_BUDGET_BYTES)

        // 15 episodes x 500 MB = 7.5 GB -> exactly 10 (5.0 GB) fit, highest scores chosen!
        val preds = (1..15).map { i ->
            pred("e$i", score = 0.99f - i * 0.03f, bytes = 512L * mb)
        }
        val plan = CachePlanner.plan(
            predictions = preds,
            existingAutoCached = emptyList(),
            budgetBytes = PredictiveCacheStatus.DEFAULT_BUDGET_BYTES,
        )
        assertEquals(0, plan.evict.size)
        assertEquals(10, plan.download.size)
        assertEquals((1..10).map { "e$it" }, plan.download.map { it.episode.id })
        assertTrue(plan.projectedUsedBytes <= PredictiveCacheStatus.DEFAULT_BUDGET_BYTES)
    }

    @Test
    fun neverEvictsOrCountsManualDownloadsAgainstBudget() {
        val manualPred = pred("manual1", score = 0.99f, bytes = 4L * gb, origin = DownloadOrigin.MANUAL)
        val auto1 = pred("auto1", score = 0.90f, bytes = 300L * mb)
        val auto2 = pred("auto2", score = 0.85f, bytes = 200L * mb)
        val auto3 = pred("auto3", score = 0.80f, bytes = 200L * mb)

        // Even if a manual entry were erroneously passed in existingAutoCached, manualMediaIds protects it!
        val plan = CachePlanner.plan(
            predictions = listOf(manualPred, auto1, auto2, auto3),
            existingAutoCached = listOf(cached("manual1", 4L * gb)),
            manualMediaIds = setOf("f.manual1"),
            budgetBytes = 500L * mb,
        )

        assertFalse("manual episode must NEVER be evicted", plan.evict.any { it.episodeId == "manual1" })
        assertFalse("manual episode must NEVER be re-downloaded", plan.download.any { it.episode.id == "manual1" })
        // Full 500 MB predictive budget goes to auto1 (300 MB) + auto2 (200 MB)
        assertEquals(listOf("auto1", "auto2"), plan.download.map { it.episode.id })
        assertEquals(500L * mb, plan.projectedUsedBytes)
    }

    @Test
    fun immediatelyEvictsPlayedAndUnsubscribedAutoCacheBeforeDownloading() {
        val existing = listOf(
            cached("played_ep", 200L * mb, played = true, subscribed = true),
            cached("unsub_ep", 200L * mb, played = false, subscribed = false),
            cached("good_ep", 200L * mb, played = false, subscribed = true),
        )
        val preds = listOf(
            pred("good_ep", score = 0.85f, bytes = 200L * mb, origin = DownloadOrigin.AUTO_CACHE),
            pred("new_ep", score = 0.80f, bytes = 300L * mb),
        )
        val plan = CachePlanner.plan(
            predictions = preds,
            existingAutoCached = existing,
            budgetBytes = 500L * mb,
        )
        assertEquals(setOf("played_ep", "unsub_ep"), plan.evict.map { it.episodeId }.toSet())
        assertEquals(listOf("good_ep"), plan.keep.map { it.episodeId })
        assertEquals(listOf("new_ep"), plan.download.map { it.episode.id })
        assertEquals(500L * mb, plan.projectedUsedBytes)
    }

    @Test
    fun hysteresisMarginPreventsThrashingOnSmallScoreJitter() {
        val existing = listOf(
            cached("a", 60L * mb),
            cached("b", 40L * mb),
        )

        // Small jitter: candidate "c" scores 0.85 (only +0.05 above "a"'s 0.80, below +0.08 hysteresis)
        val jitterPlan = CachePlanner.plan(
            predictions = listOf(
                pred("c", score = 0.85f, bytes = 60L * mb),
                pred("a", score = 0.80f, bytes = 60L * mb, origin = DownloadOrigin.AUTO_CACHE),
                pred("b", score = 0.70f, bytes = 40L * mb, origin = DownloadOrigin.AUTO_CACHE),
            ),
            existingAutoCached = existing,
            budgetBytes = 100L * mb,
            hysteresisMargin = 0.08f,
        )
        assertTrue("should NOT evict on +0.05 jitter", jitterPlan.evict.isEmpty())
        assertTrue("should NOT download on +0.05 jitter", jitterPlan.download.isEmpty())
        assertEquals(setOf("a", "b"), jitterPlan.keep.map { it.episodeId }.toSet())

        // Significant gain: candidate "c" scores 0.90 (+0.10 above "a"'s 0.80, exceeds +0.08 hysteresis)
        val displacePlan = CachePlanner.plan(
            predictions = listOf(
                pred("c", score = 0.90f, bytes = 60L * mb),
                pred("a", score = 0.80f, bytes = 60L * mb, origin = DownloadOrigin.AUTO_CACHE),
                pred("b", score = 0.70f, bytes = 40L * mb, origin = DownloadOrigin.AUTO_CACHE),
            ),
            existingAutoCached = existing,
            budgetBytes = 100L * mb,
            hysteresisMargin = 0.08f,
        )
        assertEquals(listOf("a"), displacePlan.evict.map { it.episodeId })
        assertEquals(listOf("c"), displacePlan.download.map { it.episode.id })
        assertEquals(listOf("b"), displacePlan.keep.map { it.episodeId })
        assertEquals(100L * mb, displacePlan.projectedUsedBytes)
    }

    @Test
    fun shrinkingBudgetEvictsLowestUtilityAutoCache() {
        val existing = listOf(
            cached("hi", 600L * mb),
            cached("mid", 600L * mb),
            cached("lo", 600L * mb),
        )
        val preds = listOf(
            pred("hi", score = 0.95f, bytes = 600L * mb, origin = DownloadOrigin.AUTO_CACHE),
            pred("mid", score = 0.60f, bytes = 600L * mb, origin = DownloadOrigin.AUTO_CACHE),
            pred("lo", score = 0.20f, bytes = 600L * mb, origin = DownloadOrigin.AUTO_CACHE),
        )
        val plan = CachePlanner.plan(
            predictions = preds,
            existingAutoCached = existing,
            budgetBytes = 1L * gb, // Only 1 of the 600 MB files fits
        )
        assertEquals(listOf("hi"), plan.keep.map { it.episodeId })
        assertEquals(setOf("mid", "lo"), plan.evict.map { it.episodeId }.toSet())
        assertTrue(plan.projectedUsedBytes <= 1L * gb)
    }

    @Test
    fun zeroBudgetEvictsAllAutoCacheAndKeepsZero() {
        val plan = CachePlanner.plan(
            predictions = listOf(pred("e1", 0.99f, 50L * mb)),
            existingAutoCached = listOf(cached("old1", 50L * mb)),
            manualMediaIds = setOf("f.pinned"),
            budgetBytes = 0L,
        )
        assertEquals(listOf("old1"), plan.evict.map { it.episodeId })
        assertTrue(plan.download.isEmpty())
        assertTrue(plan.keep.isEmpty())
        assertEquals(0L, plan.projectedUsedBytes)
    }

    @Test fun tiersBeatScoreAndNewestStarsShareHalfTheBudget() {
        val ongoing = pred("resume", .01f, 30).let { it.copy(episode = it.episode.copy(positionMs = 20000)) }
        fun star(id: String, time: Long, size: Long) = pred(id, .02f, size).let {
            it.copy(episode = it.episode.copy(starred = true, starredAt = time))
        }
        val picks = listOf(pred("big", 1f, 100), pred("fill", .9f, 20), star("old", 1, 25),
            star("new", 3, 30), star("middle", 2, 20), ongoing, ongoing)
        val plan = CachePlanner.plan(picks, emptyList(), budgetBytes = 100)
        assertEquals(listOf("resume", "new", "middle", "fill"), plan.download.map { it.episode.id })
        assertEquals(100L, plan.projectedUsedBytes)
    }

    @Test fun existingStarsCountAgainstCapAndLoseBoostAfterPlayback() {
        val existing = cached("star", 50).copy(starred = true, starredAt = 7)
        val played = existing.copy(episodeId = "done", played = true)
        val other = pred("other", .06f, 50).let { it.copy(episode = it.episode.copy(starred = true, starredAt = 7)) }
        val plan = CachePlanner.plan(listOf(other), listOf(existing, played), budgetBytes = 100)
        assertEquals(listOf(existing), plan.keep)
        assertEquals(listOf(played), plan.evict)
        assertTrue(plan.download.isEmpty())
    }

    @Test fun cacheUnionBypassesBothPredictionLimitsWithoutRescoring() {
        val ranked = pred("0", .72f, 100)
        val stars = (0..150).map { pred("$it", .4f, 100).episode.copy(starred = true) }
        val picks = dev.mandel.layer.pods.predict.ListenPredictor.cacheCandidates(
            listOf(ranked), stars + stars.first().copy(id = "played", played = true), mapOf("f" to ranked.feed))
        assertEquals(151, picks.size)
        assertEquals(.72f, picks.first().score)
        assertTrue(picks.all { it.episode.starred })
        assertFalse(ranked.episode.starred)
    }
}
