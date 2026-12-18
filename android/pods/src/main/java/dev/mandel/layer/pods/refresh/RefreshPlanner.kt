package dev.mandel.layer.pods.refresh

import dev.mandel.layer.pods.db.Suggest
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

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
    const val RECENT_CHECK_GUARD_MS = 10 * 60_000L
    const val DEFAULT_UPDATE_PROBABILITY_THRESHOLD = 0.05
    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 24 * HOUR_MS
    private const val DORMANT_MIN_AGE_MS = 180L * DAY_MS
    private const val WEIBULL_SHAPE = 4.0
    // Scale chosen so median of Weibull(k=4, s) equals 1.0 * medianGap
    private val WEIBULL_SCALE = 1.0 / ln(2.0).pow(1.0 / WEIBULL_SHAPE)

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
        val lastError: String? = null,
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
        isError: Boolean = false,
    ): Long {
        // Hard fetch/parse failures back off along the ladder, then settle to once per day (24h)
        // so permanently dead/retired feeds never get hammered every few hours.
        if (isError && !foundNewEpisode) {
            if (missesAfter in 1..BACKOFF_LADDER_MS.size) {
                val step = BACKOFF_LADDER_MS[(missesAfter - 1).coerceIn(0, BACKOFF_LADDER_MS.lastIndex)]
                return now + step
            }
            if (missesAfter > BACKOFF_LADDER_MS.size) {
                return now + MAX_CHECK_GAP_MS
            }
        }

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
        return feeds.filter {
            !it.archived && it.autoRefresh && (
                it.nextCheckAt <= horizon || (it.lastRefreshAt == 0L && it.consecutiveMisses == 0)
                )
        }.sortedBy { it.nextCheckAt }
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

    /**
     * Estimates the probability in `[0.0, 1.0]` that [input] has published a new episode since
     * `lastRefreshAt`, using its empirical release cadence (`medianGapHours`, `pubHist`), recency,
     * dormancy tail, and failure backoff. Used by Home manual refresh so pulling to refresh only
     * fetches shows with a non-negligible chance of having updated.
     */
    fun updateProbability(
        input: FeedScheduleInput,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Double {
        if (input.archived || !input.autoRefresh) return 0.0

        val hasError = !input.lastError.isNullOrBlank()
        // Never-fetched healthy feed: always include
        if (input.lastRefreshAt <= 0L && input.consecutiveMisses == 0 && !hasError) return 1.0

        val dtMs = if (input.lastRefreshAt > 0L) (now - input.lastRefreshAt).coerceAtLeast(0L) else 0L
        // Recently checked guard (<10 min): negligible chance of another update
        if (input.lastRefreshAt > 0L && dtMs < RECENT_CHECK_GUARD_MS) return 0.0

        // Permanently failing / dead feeds: skip until backoff expires (at most daily)
        if (hasError || (input.lastRefreshAt <= 0L && input.consecutiveMisses > 0)) {
            val backoffExpired = input.nextCheckAt in 1L..now && (input.lastRefreshAt <= 0L || dtMs >= DAY_MS)
            return if (backoffExpired) 0.06 else 0.0
        }

        // Dormant / hiatus feeds (silent for > max(180d, 6 * medianGap)): low-rate Poisson tail
        // Evaluated BEFORE `nextCheckAt <= now` because `nextCheckAt` is capped at 24h.
        if (input.medianGapHours > 0.0 && input.newestReleaseAt > 0L) {
            val gapMs = (input.medianGapHours.coerceAtLeast(6.0) * HOUR_MS).toLong()
            val ageMs = (now - input.newestReleaseAt).coerceAtLeast(0L)
            if (ageMs > maxOf(DORMANT_MIN_AGE_MS, 6L * gapMs)) {
                return (1.0 - exp(-dtMs.toDouble() / ageMs.toDouble())).coerceIn(0.0, 1.0)
            }
        }

        // Deeply backed-off active feeds (4+ consecutive misses without new release):
        // skip until `nextCheckAt` expires, then fall through to empirical cadence check.
        if (input.consecutiveMisses >= BACKOFF_LADDER_MS.size && !(input.nextCheckAt in 1L..now)) {
            return 0.0
        }

        // Active feed whose predicted release window is already due (and not deeply backed off)
        if (input.consecutiveMisses < BACKOFF_LADDER_MS.size && input.nextCheckAt in 1L..now) {
            return 1.0
        }

        // Unknown cadence / no episodes yet: smooth Poisson hazard crossing 5% at ~3.7h (~4h)
        if (input.medianGapHours <= 0.0 || input.newestReleaseAt <= 0L) {
            return (1.0 - exp(-dtMs.toDouble() / (72.0 * HOUR_MS))).coerceIn(0.0, 1.0)
        }

        val gapMs = input.medianGapHours.coerceAtLeast(6.0) * HOUR_MS
        val t0 = (input.lastRefreshAt - input.newestReleaseAt).coerceAtLeast(0L).toDouble() / gapMs
        val t1 = (now - input.newestReleaseAt).coerceAtLeast(0L).toDouble() / gapMs
        val hazardDelta = ((t1 / WEIBULL_SCALE).pow(WEIBULL_SHAPE) - (t0 / WEIBULL_SCALE).pow(WEIBULL_SHAPE))
            .coerceAtLeast(0.0)
        val weibullProb = (1.0 - exp(-hazardDelta)).coerceIn(0.0, 1.0)

        // Histogram window boost once past early post-release cooldown
        val histProb = if (t1 >= 0.45 && input.pubHist.size == Suggest.BUCKETS) {
            crossedHistogramMass(input.pubHist, input.lastRefreshAt, now, zone)
        } else {
            0.0
        }
        return maxOf(weibullProb, histProb).coerceIn(0.0, 1.0)
    }

    /**
     * Fraction of `pubHist` probability mass whose hour-of-week slots fell inside `(fromMs, toMs]`.
     * Returns 0.0 when the histogram has insufficient signal (`sum < 0.4` or `peak <= 0.1`).
     */
    internal fun crossedHistogramMass(
        pubHist: DoubleArray,
        fromMs: Long,
        toMs: Long,
        zone: ZoneId,
    ): Double {
        if (toMs <= fromMs || pubHist.size != Suggest.BUCKETS) return 0.0
        val total = pubHist.sum()
        val peak = pubHist.maxOrNull() ?: 0.0
        if (total < 0.4 || peak <= 0.1) return 0.0

        val startHour = Instant.ofEpochMilli(fromMs).atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
            .plusHours(1)
        val endHour = Instant.ofEpochMilli(toMs).atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
        if (startHour.isAfter(endHour)) return 0.0

        val hoursToScan = ChronoUnit.HOURS.between(startHour, endHour).coerceAtMost(Suggest.BUCKETS.toLong() - 1L).toInt()
        var mass = 0.0
        for (offset in 0..hoursToScan) {
            val slot = startHour.plusHours(offset.toLong())
            val hw = (slot.dayOfWeek.value - 1) * 24 + slot.hour
            mass += pubHist[hw]
        }
        return (mass / total).coerceIn(0.0, 1.0)
    }

    /**
     * Filters [inputs] to active feeds whose [updateProbability] at [now] is at least [threshold],
     * ordered highest-probability first.
     */
    fun likelyUpdatedFeeds(
        inputs: List<FeedScheduleInput>,
        now: Long,
        threshold: Double = DEFAULT_UPDATE_PROBABILITY_THRESHOLD,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<FeedScheduleInput> =
        inputs.asSequence()
            .map { it to updateProbability(it, now, zone) }
            .filter { (_, p) -> p >= threshold }
            .sortedByDescending { (_, p) -> p }
            .map { (input, _) -> input }
            .toList()
}
