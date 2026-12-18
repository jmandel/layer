package dev.mandel.layer.pods.refresh

import dev.mandel.layer.pods.db.Suggest
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Pure cadence-aware next-check planner for battery-conscious feed refresh.
 *
 * - Predicts next publication window from `pubHist[168]` (60-day decayed hour-of-week histogram)
 *   and `medianGapHours` computed on Day 1 from each feed's existing `pubDate` history.
 * - On miss (HTTP 304 or no new episode), climbs the backoff ladder:
 *   `T+0, +15m, +45m, +2h, +6h`, resetting to 0 misses as soon as a new release appears.
 * - Coalesces all feeds due within [COALESCE_WINDOW_MS] (20 min) into a single `OneTimeWork(REPLACE)` wake.
 */
object RefreshPlanner {
    const val COALESCE_WINDOW_MS = 20 * 60_000L
    const val MIN_CHECK_GAP_MS = 15 * 60_000L
    const val MAX_CHECK_GAP_MS = 24 * 3_600_000L

    /** Backoff ladder in milliseconds for misses 1..N (after T+0 initial check). */
    val BACKOFF_LADDER_MS = longArrayOf(
        15 * 60_000L,   // miss 1: +15m
        45 * 60_000L,   // miss 2: +45m
        2 * 3_600_000L, // miss 3: +2h
        6 * 3_600_000L, // miss 4+: +6h
    )

    data class FeedScheduleInput(
        val feedId: String,
        val archived: Boolean,
        val lastRefreshAt: Long,
        val newestReleaseAt: Long,
        val nextCheckAt: Long,
        val consecutiveMisses: Int,
        val medianGapHours: Double,
        val pubHist: DoubleArray,
        val pinnedExactWake: Boolean = false,
        val autoRefresh: Boolean = true,
    )

    /**
     * Compute the next check timestamp for a feed after a refresh attempt.
     *
     * @param foundNewEpisode true when this refresh discovered at least one new episode (resets misses).
     * @param missesAfter consecutive miss count after this refresh (0 if [foundNewEpisode]).
     */
    fun computeNextCheckAt(
        pubHist: DoubleArray,
        medianGapHours: Double,
        newestReleaseAt: Long,
        foundNewEpisode: Boolean,
        missesAfter: Int,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        // Never refreshed / no history yet -> check in 6h
        if (pubHist.size != Suggest.BUCKETS) {
            return now + 6 * 3_600_000L
        }

        // If we just missed at a predicted release window (misses 1..3), climb the backoff ladder
        if (!foundNewEpisode && missesAfter in 1..BACKOFF_LADDER_MS.size) {
            val step = BACKOFF_LADDER_MS[(missesAfter - 1).coerceIn(0, BACKOFF_LADDER_MS.lastIndex)]
            return now + step
        }

        val totalHistWeight = pubHist.sum()
        val gapMs = (medianGapHours.coerceIn(6.0, 24.0 * 30.0) * 3_600_000.0).toLong()

        // Predict from pubHist peak hour-of-week if we have meaningful signal
        val histNext = if (totalHistWeight >= 0.4) {
            nextHistogramSlot(pubHist, now, zone)
        } else null

        val gapNext = if (newestReleaseAt > 0L) {
            // Expect next episode around newestReleaseAt + 0.9 * medianGap (at least MIN_CHECK_GAP_MS ahead)
            val est = newestReleaseAt + (gapMs * 0.9).toLong()
            if (est > now + MIN_CHECK_GAP_MS) est else now + minOf(gapMs / 2, 6 * 3_600_000L)
        } else {
            now + 6 * 3_600_000L
        }

        val candidate = when {
            histNext != null && gapNext > 0L -> {
                // For frequent shows (<= 48h median gap), trust the hour-of-week histogram directly
                if (medianGapHours <= 48.0) histNext
                else minOf(histNext, gapNext)
            }
            histNext != null -> histNext
            else -> gapNext
        }

        val clamped = candidate.coerceIn(now + MIN_CHECK_GAP_MS, now + MAX_CHECK_GAP_MS)
        return clamped
    }

    /**
     * Scans forward up to 168 hours from [now] for the earliest hour-of-week slot
     * whose weight is at least 35% of the feed's peak hour-of-week weight (and > 0.1).
     */
    internal fun nextHistogramSlot(pubHist: DoubleArray, now: Long, zone: ZoneId): Long? {
        val peak = pubHist.maxOrNull() ?: 0.0
        if (peak <= 0.1) return null
        val threshold = peak * 0.35

        val startHour = Instant.ofEpochMilli(now).atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
            .plusHours(1) // at least next hour boundary

        for (offset in 0 until Suggest.BUCKETS) {
            val slotTime = startHour.plusHours(offset.toLong())
            val ms = slotTime.toInstant().toEpochMilli()
            if (ms < now + MIN_CHECK_GAP_MS) continue
            val hw = (slotTime.dayOfWeek.value - 1) * 24 + slotTime.hour
            if (pubHist[hw] >= threshold) {
                return ms
            }
        }
        return null
    }

    /**
     * Returns all active (non-archived, auto-refreshing) feeds that are due now or within [COALESCE_WINDOW_MS] (20 min).
     */
    fun dueFeeds(feeds: List<FeedScheduleInput>, now: Long): List<FeedScheduleInput> {
        val horizon = now + COALESCE_WINDOW_MS
        return feeds.filter { !it.archived && it.autoRefresh && (it.nextCheckAt <= horizon || it.lastRefreshAt == 0L) }
            .sortedBy { it.nextCheckAt }
    }

    /**
     * Returns the single earliest wake timestamp (`min(nextCheckAt)`) among active auto-refreshing feeds,
     * or null if there are no active auto-refreshing feeds.
     */
    fun nextWakeAt(feeds: List<FeedScheduleInput>, now: Long): Long? {
        val minTs = feeds.asSequence()
            .filter { !it.archived && it.autoRefresh }
            .map { if (it.nextCheckAt <= 0L) now else it.nextCheckAt }
            .minOrNull() ?: return null
        return maxOf(minTs, now + 60_000L)
    }

    /** Returns the earliest exact-alarm wake timestamp for auto-refreshing feeds with `pinnedExactWake == true`. */
    fun nextPinnedExactWakeAt(feeds: List<FeedScheduleInput>, now: Long): Long? {
        val minTs = feeds.asSequence()
            .filter { !it.archived && it.autoRefresh && it.pinnedExactWake && it.nextCheckAt > now }
            .map { it.nextCheckAt }
            .minOrNull() ?: return null
        return maxOf(minTs, now + 60_000L)
    }
}
