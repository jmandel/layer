package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.FeedViewMode
import dev.mandel.layer.pods.model.HomeState
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.PredictiveCacheStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class FormatTest {
    private val zone = ZoneId.of("America/Chicago")
    private val now = ZonedDateTime.of(2026, 12, 17, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val min = 60_000L
    private val hour = 60 * min
    private val day = 24 * hour

    @Test fun ago() {
        assertEquals("now", Fmt.ago(now - 10_000, now, zone))
        assertEquals("12 min", Fmt.ago(now - 12 * min, now, zone))
        assertEquals("2 h", Fmt.ago(now - 2 * hour - 5 * min, now, zone))
        assertEquals("3 d", Fmt.ago(now - 3 * day, now, zone))
        assertEquals("Dec 2", Fmt.ago(now - 15 * day, now, zone))
        assertEquals("Mar 2024", Fmt.ago(ZonedDateTime.of(2024, 3, 4, 0, 0, 0, 0, zone).toInstant().toEpochMilli(), now, zone))
        assertEquals("", Fmt.ago(0, now, zone))
    }

    @Test fun clockAndWords() {
        assertEquals("0:00", Fmt.clock(0))
        assertEquals("3:40", Fmt.clock(220_000))
        assertEquals("1:02:03", Fmt.clock(3_723_000))
        assertEquals("42 min", Fmt.words(42 * min))
        assertEquals("1 h 5 min", Fmt.words(65 * min))
        assertEquals("2 h", Fmt.words(120 * min))
        assertEquals("", Fmt.words(0))
    }

    @Test fun bytesAndCounts() {
        assertEquals("48 GB", Fmt.bytes(48L * 1024 * 1024 * 1024))
        assertEquals("1.5 GB", Fmt.bytes(1536L * 1024 * 1024))
        assertEquals("62 MB", Fmt.bytes(62L * 1024 * 1024))
        assertEquals("unknown size", Fmt.bytes(0))
        assertEquals("1,240", Fmt.count(1240).replace('\u00a0', ','))
    }

    @Test fun speeds() {
        assertEquals("1×", Fmt.speed(1f))
        assertEquals("1.2×", Fmt.speed(1.2f))
        assertEquals("1.75×", Fmt.speed(1.75f))
        assertEquals("2×", Fmt.speed(2f))
    }

    private val feed = Feed(id = "f1", url = "u", title = "Up First")

    @Test fun showSubtitleNewRelease() {
        val f = feed.copy(latestEpisodeTitle = "Ep 313", latestEpisodePublishedAt = now - 2 * hour, newestReleaseAt = now - 2 * hour, unplayedCount = 1)
        assertEquals("New · Ep 313 · 2 h", Fmt.showSubtitle(f, now, zone))
    }

    @Test fun showSubtitleListeningWins() {
        val f = feed.copy(
            latestEpisodeTitle = "Ep 313", newestReleaseAt = now - 2 * day, latestEpisodePublishedAt = now - 2 * day,
            lastListenAt = now - hour, inProgressEpisodeTitle = "Ep 312", inProgressFraction = 0.4f, unplayedCount = 1,
        )
        assertEquals("40% · Ep 312", Fmt.showSubtitle(f, now, zone))
    }

    @Test fun showSubtitleOldReleaseNotNew() {
        val f = feed.copy(latestEpisodeTitle = "Ep 300", latestEpisodePublishedAt = now - 10 * day, newestReleaseAt = now - 10 * day, unplayedCount = 3)
        assertEquals("Ep 300 · Dec 7", Fmt.showSubtitle(f, now, zone))
    }

    @Test fun showSubtitleListenedAfterRelease() {
        // Released, then listened to (and finished): no "New".
        val f = feed.copy(latestEpisodeTitle = "Ep 313", latestEpisodePublishedAt = now - 5 * hour, newestReleaseAt = now - 5 * hour, lastListenAt = now - hour, unplayedCount = 0)
        assertEquals("Ep 313 · 5 h", Fmt.showSubtitle(f, now, zone))
    }

    @Test fun cadence() {
        assertEquals("Weekdays ~6am · 1,240 eps", Fmt.cadenceLine(feed.copy(cadenceSummary = "Weekdays ~6am", episodeCount = 1240)).replace('\u00a0', ','))
        assertEquals("", Fmt.cadenceLine(feed))
        // A count already inside the cadence text isn't repeated.
        assertEquals("Weekly Thu · 789 eps", Fmt.cadenceLine(feed.copy(cadenceSummary = "Weekly Thu · 200 eps", episodeCount = 789)))
    }

    private val ep = Episode(id = "e1", feedId = "f1", mediaUrl = "m", title = "Ep 312", durationMs = 40 * min, publishedAt = now - 3 * hour)

    @Test fun episodeMeta() {
        assertEquals("3 h · 40 min", Fmt.episodeMeta(ep, now, zone))
        assertEquals("40% · 24 min left", Fmt.episodeMeta(ep.copy(positionMs = 16 * min), now, zone))
        assertEquals("3 h · 40 min · Played", Fmt.episodeMeta(ep.copy(played = true), now, zone))
        assertEquals("Downloading 50% · 3 h · 40 min", Fmt.episodeMeta(ep.copy(downloadState = DownloadState.DOWNLOADING, downloadProgress = 0.5f), now, zone))
        assertEquals("3 h · 38 min · 2 ads removed", Fmt.episodeMeta(ep.copy(programmeDurationMs = 38 * min, adCutCount = 2), now, zone))
    }

    @Test fun adSummary() {
        assertEquals("2 ads removed · 3:40", Fmt.adSummary(2, 220_000))
        assertEquals("1 ad removed", Fmt.adSummary(1, 0))
        assertEquals("", Fmt.adSummary(0, 0))
    }

    @Test fun predictionLine() {
        assertEquals("Usually weekday mornings · Up First", Fmt.predictionLine(PredictedEpisode(ep, feed, 0.9f, "Usually weekday mornings")))
        assertEquals("Up First", Fmt.predictionLine(PredictedEpisode(ep, feed, 0.5f, "  ")))
        assertEquals("In progress · 18m left · Up First", Fmt.predictionLine(PredictedEpisode(ep, feed, 0.99f, "In progress · 18m left")))
    }

    @Test fun tileColumns() {
        assertEquals(3, Fmt.tileColumns(360f)) // small phone still gets 3
        assertEquals(3, Fmt.tileColumns(411f)) // Pixel-class phone
        assertEquals(5, Fmt.tileColumns(673f)) // unfolded Fold
        assertEquals(8, Fmt.tileColumns(1280f)) // capped on tablets
    }

    @Test fun sortNames() {
        assertEquals("A–Z", Fmt.sortName(FeedSortMode.ALPHABETICAL))
        assertEquals("Newest release", Fmt.sortName(FeedSortMode.RECENT_RELEASE))
        // Home opens alphabetical, in tiles.
        assertEquals(FeedSortMode.ALPHABETICAL, HomeState().sortMode)
        assertEquals(FeedViewMode.TILES, HomeState().viewMode)
    }

    private val gib = 1024L * 1024 * 1024

    @Test fun cacheBudgetAndUsage() {
        assertEquals(listOf("1 GB", "2 GB", "5 GB", "10 GB", "20 GB"), listOf(1L, 2, 5, 10, 20).map { Fmt.budget(it * gib) })
        assertEquals("512 MB", Fmt.budget(gib / 2))
        assertEquals("1.8 / 5 GB", Fmt.cacheUsage((1.8 * gib).toLong(), 5 * gib))
        assertEquals("64 MB / 5 GB", Fmt.cacheUsage(64L * 1024 * 1024, 5 * gib))
        assertEquals("0 / 5 GB", Fmt.cacheUsage(0, 5 * gib))
        assertEquals(5 * gib, PredictiveCacheStatus().budgetBytes)
    }

    @Test fun cachePill() {
        val s = PredictiveCacheStatus(usedBytes = (1.8 * gib).toLong(), cachedCount = 14)
        assertEquals("14 cached · 1.8 / 5 GB", Fmt.cachePill(s))
        assertEquals("Smart Cache off", Fmt.cachePill(s.copy(enabled = false)))
        assertEquals("Caching… · 1.8 / 5 GB", Fmt.cachePill(s.copy(isRunning = true)))
        assertEquals("Nothing cached yet · 5 GB", Fmt.cachePill(PredictiveCacheStatus()))
        assertEquals("14 episodes · 1.8 / 5 GB", Fmt.cacheCaption(s))
    }

    @Test fun manualCaptionSaysPinnedAreSafe() {
        assertEquals("Episodes you download yourself are never touched", Fmt.manualCaption(PredictiveCacheStatus()))
        assertEquals("Your 3 downloads (420 MB) are kept separately, never removed", Fmt.manualCaption(PredictiveCacheStatus(manualCount = 3, manualUsedBytes = 420L * 1024 * 1024)))
    }

    @Test fun lastOptimized() {
        assertEquals("Not optimized yet · runs on Wi-Fi while charging", Fmt.lastOptimized(PredictiveCacheStatus(), now, zone))
        assertEquals("Last optimized 2 h ago", Fmt.lastOptimized(PredictiveCacheStatus(lastRunAt = now - 2 * hour), now, zone))
        assertEquals("Last optimized just now", Fmt.lastOptimized(PredictiveCacheStatus(lastRunAt = now - 5_000), now, zone))
        assertEquals("Optimizing · Up First", Fmt.lastOptimized(PredictiveCacheStatus(isRunning = true, currentTitle = "Up First"), now, zone))
    }

    @Test fun offlineState() {
        val done = ep.copy(downloadState = DownloadState.DOWNLOADED)
        assertEquals("Auto-cached, plays offline", Fmt.offline(done.copy(downloadOrigin = DownloadOrigin.AUTO_CACHE)))
        assertEquals("Downloaded, plays offline", Fmt.offline(done.copy(downloadOrigin = DownloadOrigin.MANUAL)))
        assertEquals("Streams", Fmt.offline(ep))
    }
}
