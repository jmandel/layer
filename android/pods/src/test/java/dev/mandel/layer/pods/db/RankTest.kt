package dev.mandel.layer.pods.db

import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.NowPickReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class RankTest {
    private val zone = ZoneId.of("America/Chicago")

    @Test
    fun suggestBoostsWeekdayMorningHabit() {
        // Mon..Fri at 7:15 AM
        val weekday7am = ZonedDateTime.of(2026, 12, 14, 7, 15, 0, 0, zone) // Monday
        var usage: UsageRecord? = null
        for (d in 0L until 5L) {
            val ts = weekday7am.plusDays(d).toInstant().toEpochMilli()
            usage = Suggest.record(usage, "upfirst", "dev1", ts, zone)
        }
        val queryMorning = weekday7am.plusWeeks(1).toInstant().toEpochMilli()
        val queryMidnight = weekday7am.plusWeeks(1).withHour(23).toInstant().toEpochMilli()

        val morningScore = Suggest.score(listOf(usage!!), queryMorning, zone)
        val midnightScore = Suggest.score(listOf(usage), queryMidnight, zone)
        assertTrue("expected morning score ($morningScore) > midnight score ($midnightScore)", morningScore > midnightScore * 2.0)

        // JSON round-trip preserves histogram
        val rt = UsageRecord.fromJson(usage.recordId, usage.toJson())!!
        assertEquals(usage.feedId, rt.feedId)
        assertEquals(usage.deviceTag, rt.deviceTag)
        assertEquals(usage.last, rt.last)
        assertEquals(morningScore, Suggest.score(listOf(rt), queryMorning, zone), 0.05)
    }

    @Test
    fun computePubCadenceDetectsWeekdayShowAndWeeklyShow() {
        val baseMon6am = ZonedDateTime.of(2026, 12, 14, 6, 0, 0, 0, zone)
        val weekdayReleases = mutableListOf<Long>()
        for (w in 0L until 4L) {
            for (d in 0L until 5L) {
                weekdayReleases += baseMon6am.minusWeeks(w).plusDays(d).toInstant().toEpochMilli()
            }
        }
        val now = baseMon6am.plusDays(5).toInstant().toEpochMilli()
        val weekdayCadence = Suggest.computePubCadence(weekdayReleases, now, zone)
        assertTrue("expected Weekdays in '${weekdayCadence.summary}'", weekdayCadence.summary.startsWith("Weekdays ~6am"))
        assertTrue(weekdayCadence.medianGapHours in 23.0..25.0)

        val weeklyThu = ZonedDateTime.of(2026, 12, 17, 9, 0, 0, 0, zone) // Thursday
        val weeklyReleases = (0L until 8L).map { weeklyThu.minusWeeks(it).toInstant().toEpochMilli() }
        val weeklyCadence = Suggest.computePubCadence(weeklyReleases, now, zone)
        assertTrue("expected Weekly Thu in '${weeklyCadence.summary}'", weeklyCadence.summary.startsWith("Weekly Thu"))
        assertEquals(168.0, weeklyCadence.medianGapHours, 1.0)
    }

    @Test
    fun rankNowPicksBlendsInProgressSuggestedAndQueueWithoutDuplicateFeeds() {
        val now = ZonedDateTime.of(2026, 12, 14, 7, 30, 0, 0, zone).toInstant().toEpochMilli()
        val f1 = Feed(id = "f1", url = "https://a", title = "Show A")
        val f2 = Feed(id = "f2", url = "https://b", title = "Up First")
        val f3 = Feed(id = "f3", url = "https://c", title = "Show C")
        val epInProg = Episode(id = "e1", feedId = "f1", mediaUrl = "https://a/1.mp3", title = "In Prog", positionMs = 300_000L, durationMs = 1_800_000L, playedAt = now - 600_000L)
        val epUpFirst = Episode(id = "e2", feedId = "f2", mediaUrl = "https://b/2.mp3", title = "Morning News", publishedAt = now - 3_600_000L)
        val epQueue = Episode(id = "e3", feedId = "f3", mediaUrl = "https://c/3.mp3", title = "Queued Ep", inQueue = true, queueIndex = 0)

        val u2 = Suggest.record(null, "f2", "dev", now - 7 * 86_400_000L, zone)
        val picks = Suggest.rankNowPicks(
            feeds = listOf(f1, f2, f3),
            inProgressEpisodes = listOf(epInProg),
            latestUnplayedByFeed = mapOf("f1" to epInProg, "f2" to epUpFirst),
            queueHead = epQueue,
            usageByFeed = mapOf("f2" to listOf(u2)),
            now = now,
            zone = zone,
            maxPicks = 3,
        )
        assertEquals(3, picks.size)
        assertEquals(setOf("f1", "f2", "f3"), picks.map { it.feed.id }.toSet())
        assertEquals(NowPickReason.IN_PROGRESS, picks[0].reason)
    }
}
