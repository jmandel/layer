package dev.mandel.layer.pods.refresh

import dev.mandel.layer.pods.db.Suggest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class RefreshPlannerTest {
    private val zone = ZoneId.of("America/Chicago")

    @Test
    fun backoffLadderClimbsOnMissesAndResetsOnNewRelease() {
        val hist = DoubleArray(Suggest.BUCKETS)
        hist[6] = 4.0 // Monday 6am
        val now = ZonedDateTime.of(2026, 12, 14, 6, 5, 0, 0, zone).toInstant().toEpochMilli()

        assertEquals(now + 15 * 60_000L, RefreshPlanner.computeNextCheckAt(hist, 24.0, now - 86_400_000L, false, 1, now, zone))
        assertEquals(now + 45 * 60_000L, RefreshPlanner.computeNextCheckAt(hist, 24.0, now - 86_400_000L, false, 2, now, zone))
        assertEquals(now + 2 * 3_600_000L, RefreshPlanner.computeNextCheckAt(hist, 24.0, now - 86_400_000L, false, 3, now, zone))
        assertEquals(now + 6 * 3_600_000L, RefreshPlanner.computeNextCheckAt(hist, 24.0, now - 86_400_000L, false, 4, now, zone))

        // On new release, schedules next predicted histogram slot (not +15m)
        val histDaily = DoubleArray(Suggest.BUCKETS)
        for (d in 0 until 5) histDaily[d * 24 + 6] = 3.0 // Weekdays 6am
        val nextAfterNew = RefreshPlanner.computeNextCheckAt(histDaily, 24.0, now, true, 0, now, zone)
        val expectedTue6am = ZonedDateTime.of(2026, 12, 15, 6, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(expectedTue6am, nextAfterNew)
    }

    @Test
    fun dueFeedsCoalescesWithin20Minutes() {
        val now = 1_700_000_000_000L
        val feeds = listOf(
            RefreshPlanner.FeedScheduleInput("a", false, now - 3600_000L, now - 3600_000L, now + 5 * 60_000L, 0, 24.0, DoubleArray(168)),
            RefreshPlanner.FeedScheduleInput("b", false, now - 3600_000L, now - 3600_000L, now + 19 * 60_000L, 0, 24.0, DoubleArray(168)),
            RefreshPlanner.FeedScheduleInput("c", false, now - 3600_000L, now - 3600_000L, now + 45 * 60_000L, 0, 24.0, DoubleArray(168)),
            RefreshPlanner.FeedScheduleInput("arch", true, now - 3600_000L, now - 3600_000L, now - 1000L, 0, 24.0, DoubleArray(168)),
        )
        val due = RefreshPlanner.dueFeeds(feeds, now)
        assertEquals(listOf("a", "b"), due.map { it.feedId })
        assertTrue(RefreshPlanner.nextWakeAt(feeds, now)!! <= now + 5 * 60_000L)
    }

    @Test
    fun autoRefreshFalseSkipsDueNextWakeAndPinnedExactWake() {
        val now = 1_700_000_000_000L
        val paused = RefreshPlanner.FeedScheduleInput(
            feedId = "rr",
            archived = false,
            lastRefreshAt = 0L,
            newestReleaseAt = 0L,
            nextCheckAt = now + 5 * 60_000L,
            consecutiveMisses = 0,
            medianGapHours = 24.0,
            pubHist = DoubleArray(168),
            pinnedExactWake = true,
            autoRefresh = false,
        )
        val active = paused.copy(feedId = "active", nextCheckAt = now + 30 * 60_000L, autoRefresh = true)

        assertEquals(emptyList<String>(), RefreshPlanner.dueFeeds(listOf(paused), now).map { it.feedId })
        assertEquals(null, RefreshPlanner.nextWakeAt(listOf(paused), now))
        assertEquals(null, RefreshPlanner.nextPinnedExactWakeAt(listOf(paused), now))
        assertEquals(now + 30 * 60_000L, RefreshPlanner.nextWakeAt(listOf(paused, active), now))
        assertEquals(now + 30 * 60_000L, RefreshPlanner.nextPinnedExactWakeAt(listOf(paused, active), now))
    }

    @Test
    fun deadFailingFeedsBackOffTo24hAndAreSkippedByDueFeedsUntilDue() {
        val now = 1_760_000_000_000L
        val hour = 3_600_000L
        val emptyHist = DoubleArray(Suggest.BUCKETS)

        // 5th consecutive hard error backs off to 24h (MAX_CHECK_GAP_MS)
        val next = RefreshPlanner.computeNextCheckAt(
            pubHist = emptyHist,
            medianGapHours = 168.0,
            newestReleaseAt = 0L,
            foundNewEpisode = false,
            missesAfter = 5,
            now = now,
            zone = zone,
            isError = true,
        )
        assertEquals(now + RefreshPlanner.MAX_CHECK_GAP_MS, next)

        // Never-succeeded dead feed with consecutiveMisses > 0 & future nextCheckAt MUST NOT be due immediately!
        val deadBackedOff = RefreshPlanner.FeedScheduleInput(
            feedId = "dead",
            archived = false,
            lastRefreshAt = 0L,
            newestReleaseAt = 0L,
            nextCheckAt = now + 12 * hour,
            consecutiveMisses = 5,
            medianGapHours = 168.0,
            pubHist = emptyHist,
            lastError = "HTTP 404",
        )
        // Brand-new healthy feed with lastRefreshAt == 0 & consecutiveMisses == 0 IS due immediately
        val brandNew = deadBackedOff.copy(feedId = "new", consecutiveMisses = 0, lastError = null)
        assertEquals(listOf("new"), RefreshPlanner.dueFeeds(listOf(deadBackedOff, brandNew), now).map { it.feedId })
    }

    @Test
    fun likelyUpdatedFeedsFiltersByEmpiricalCadenceDormancyRecencyAndBackoff() {
        val hour = 3_600_000L
        val day = 24 * hour
        val now = ZonedDateTime.of(2026, 12, 18, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        val emptyHist = DoubleArray(Suggest.BUCKETS)

        // 1. Weekly show just published 8h ago, fetched 4h ago -> negligible (< 5%) -> SKIP
        val weeklyFresh = RefreshPlanner.FeedScheduleInput(
            feedId = "weekly-fresh",
            archived = false,
            lastRefreshAt = now - 4 * hour,
            newestReleaseAt = now - 8 * hour,
            nextCheckAt = now + 6 * day,
            consecutiveMisses = 0,
            medianGapHours = 168.0,
            pubHist = emptyHist,
        )
        // 2. Weekly show approaching/past due (published 6.5d ago, fetched 6h ago) -> INCLUDE
        val weeklyApproaching = weeklyFresh.copy(
            feedId = "weekly-due",
            lastRefreshAt = now - 6 * hour,
            newestReleaseAt = now - (6 * day + 12 * hour),
            nextCheckAt = now + 12 * hour,
        )
        // 3. Daily show stale > 2h near release (published 20h ago, fetched 2h ago) -> INCLUDE
        val dailyStale = weeklyFresh.copy(
            feedId = "daily-stale",
            lastRefreshAt = now - 2 * hour,
            newestReleaseAt = now - 20 * hour,
            nextCheckAt = now + 4 * hour,
            medianGapHours = 24.0,
        )
        // 4. Dormant 1-year-hiatus show checked yesterday -> SKIP (even if nextCheckAt expired!)
        val dormantRecent = weeklyFresh.copy(
            feedId = "dormant-recent",
            lastRefreshAt = now - 1 * day,
            newestReleaseAt = now - 365 * day,
            nextCheckAt = now - 1 * hour,
            medianGapHours = 168.0,
        )
        // 5. Dormant 1-year-hiatus show checked 30 days ago -> INCLUDE (~7.9% >= 5%)
        val dormantOld = dormantRecent.copy(
            feedId = "dormant-old",
            lastRefreshAt = now - 30 * day,
        )
        // 6. Recently checked < 10 min ago -> SKIP even if overdue
        val justChecked = weeklyApproaching.copy(
            feedId = "just-checked",
            lastRefreshAt = now - 3 * 60_000L,
            nextCheckAt = now - 1 * 60_000L,
        )
        // 7. Backed-off dead/error feed -> SKIP
        val backedOffDead = weeklyFresh.copy(
            feedId = "dead-backed-off",
            lastRefreshAt = now - 5 * hour,
            newestReleaseAt = 0L,
            nextCheckAt = now + 18 * hour,
            consecutiveMisses = 5,
            lastError = "CLEARTEXT not permitted",
        )
        // 8. Never-fetched healthy feed -> INCLUDE (prob = 1.0)
        val neverFetchedHealthy = weeklyFresh.copy(
            feedId = "never-fetched",
            lastRefreshAt = 0L,
            newestReleaseAt = 0L,
            nextCheckAt = now,
            consecutiveMisses = 0,
        )
        // 9. Paused & archived feeds -> always EXCLUDE
        val paused = neverFetchedHealthy.copy(feedId = "paused", autoRefresh = false)
        val archived = neverFetchedHealthy.copy(feedId = "archived", archived = true)

        assertTrue(RefreshPlanner.updateProbability(weeklyFresh, now, zone) < 0.05)
        assertTrue(RefreshPlanner.updateProbability(weeklyApproaching, now, zone) >= 0.05)
        assertTrue(RefreshPlanner.updateProbability(dailyStale, now, zone) >= 0.05)
        assertTrue(RefreshPlanner.updateProbability(dormantRecent, now, zone) < 0.05)
        assertTrue(RefreshPlanner.updateProbability(dormantOld, now, zone) >= 0.05)
        assertEquals(0.0, RefreshPlanner.updateProbability(justChecked, now, zone), 0.0001)
        assertEquals(0.0, RefreshPlanner.updateProbability(backedOffDead, now, zone), 0.0001)
        assertEquals(1.0, RefreshPlanner.updateProbability(neverFetchedHealthy, now, zone), 0.0001)
        assertEquals(0.0, RefreshPlanner.updateProbability(paused, now, zone), 0.0001)
        assertEquals(0.0, RefreshPlanner.updateProbability(archived, now, zone), 0.0001)

        val picked = RefreshPlanner.likelyUpdatedFeeds(
            listOf(
                weeklyFresh,
                weeklyApproaching,
                dailyStale,
                dormantRecent,
                dormantOld,
                justChecked,
                backedOffDead,
                neverFetchedHealthy,
                paused,
                archived,
            ),
            now = now,
            zone = zone,
        ).map { it.feedId }.toSet()

        assertEquals(
            setOf("weekly-due", "daily-stale", "dormant-old", "never-fetched"),
            picked,
        )
    }
}
