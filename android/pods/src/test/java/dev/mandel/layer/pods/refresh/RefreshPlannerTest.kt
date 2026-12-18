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
}
