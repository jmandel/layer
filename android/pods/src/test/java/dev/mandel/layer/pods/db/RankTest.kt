package dev.mandel.layer.pods.db

import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedSortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class RankTest {
    private val zone = ZoneId.of("America/Chicago")

    @Test
    fun suggestBoostsWeekdayMorningHabit() {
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
    fun computePubCadenceOmitsEpisodeCountSuffix() {
        val baseMon6am = ZonedDateTime.of(2026, 12, 14, 6, 0, 0, 0, zone)
        val weekdayReleases = mutableListOf<Long>()
        for (w in 0L until 4L) {
            for (d in 0L until 5L) {
                weekdayReleases += baseMon6am.minusWeeks(w).plusDays(d).toInstant().toEpochMilli()
            }
        }
        val now = baseMon6am.plusDays(5).toInstant().toEpochMilli()
        val weekdayCadence = Suggest.computePubCadence(weekdayReleases, now, zone)
        assertEquals("Weekdays ~6am", weekdayCadence.summary)
        assertFalse("cadenceSummary must not embed eps count", weekdayCadence.summary.contains("eps"))
        assertTrue(weekdayCadence.medianGapHours in 23.0..25.0)

        val weeklyThu = ZonedDateTime.of(2026, 12, 17, 9, 0, 0, 0, zone) // Thursday
        val weeklyReleases = (0L until 8L).map { weeklyThu.minusWeeks(it).toInstant().toEpochMilli() }
        val weeklyCadence = Suggest.computePubCadence(weeklyReleases, now, zone)
        assertEquals("Weekly Thu", weeklyCadence.summary)
        assertFalse(weeklyCadence.summary.contains("eps"))
        assertEquals(168.0, weeklyCadence.medianGapHours, 1.0)

        // Legacy v1 DB rows are cleaned on read
        assertEquals("Weekly Thu", Suggest.cleanCadenceSummary("Weekly Thu · 200 eps"))
        assertEquals("Weekdays ~6am", Suggest.cleanCadenceSummary("Weekdays ~6am · 1,240 episodes"))
    }

    @Test
    fun feedSortModeAlphaIgnoresLeadingArticlesAndSupportsAllModes() {
        val feeds = listOf(
            Feed(id = "1", url = "u1", title = "The Daily", newestReleaseAt = 300L, lastListenAt = 100L, unplayedCount = 2),
            Feed(id = "2", url = "u2", title = "Acquired", newestReleaseAt = 100L, lastListenAt = 500L, unplayedCount = 0),
            Feed(id = "3", url = "u3", title = "An Arm and a Leg", newestReleaseAt = 200L, lastListenAt = 300L, unplayedCount = 5),
            Feed(id = "4", url = "u4", title = "A Problem Squared", newestReleaseAt = 400L, lastListenAt = 200L, unplayedCount = 1),
            Feed(id = "5", url = "u5", title = "The Adventure Zone", newestReleaseAt = 150L, lastListenAt = 400L, unplayedCount = 12),
            Feed(id = "6", url = "u6", title = "Up First", newestReleaseAt = 500L, lastListenAt = 600L, unplayedCount = 1),
        )

        // Default alpha ignores leading "The ", "A ", "An " (so Acquired < Adventure Zone < Arm and a Leg < Daily < Problem Squared < Up First)
        assertEquals(
            listOf("Acquired", "The Adventure Zone", "An Arm and a Leg", "The Daily", "A Problem Squared", "Up First"),
            FeedSortMode.sortFeeds(feeds, FeedSortMode.ALPHABETICAL).map { it.title },
        )

        // Recent release
        assertEquals(
            listOf("Up First", "A Problem Squared", "The Daily", "An Arm and a Leg", "The Adventure Zone", "Acquired"),
            FeedSortMode.sortFeeds(feeds, FeedSortMode.RECENT_RELEASE).map { it.title },
        )

        // Recently played
        assertEquals(
            listOf("Up First", "Acquired", "The Adventure Zone", "An Arm and a Leg", "A Problem Squared", "The Daily"),
            FeedSortMode.sortFeeds(feeds, FeedSortMode.RECENTLY_PLAYED).map { it.title },
        )

        // Unplayed count desc
        assertEquals(
            listOf("The Adventure Zone", "An Arm and a Leg", "The Daily", "Up First", "A Problem Squared", "Acquired"),
            FeedSortMode.sortFeeds(feeds, FeedSortMode.UNPLAYED).map { it.title },
        )

        // Does not strip words that merely start with "the"/"a"/"an" (no trailing space)
        assertEquals("theory of everything", FeedSortMode.alphaSortKey("Theory of Everything"))
        assertEquals("anatomy of a fall", FeedSortMode.alphaSortKey("Anatomy of a Fall"))
        assertEquals("atlantic", FeedSortMode.alphaSortKey("The Atlantic"))
    }
}
