package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.NowPick
import dev.mandel.layer.pods.model.NowPickReason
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

    @Test fun nowReason() {
        assertEquals("Up First · 24 min left", Fmt.nowReason(NowPick(ep.copy(positionMs = 16 * min), feed, NowPickReason.IN_PROGRESS, 1.0), now, zone))
        assertEquals("Up First · Up next", Fmt.nowReason(NowPick(ep.copy(publishedAt = now - 5 * day), feed, NowPickReason.QUEUE_HEAD, 1.0), now, zone))
        assertEquals("Up First · New · 3 h", Fmt.nowReason(NowPick(ep, feed, NowPickReason.SUGGESTED, 1.0), now, zone))
    }
}
