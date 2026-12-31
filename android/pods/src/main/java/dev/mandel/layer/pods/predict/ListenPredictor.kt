package dev.mandel.layer.pods.predict

import dev.mandel.layer.pods.db.Suggest
import dev.mandel.layer.pods.db.UsageRecord
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PredictedEpisode
import java.time.Instant
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.max

/**
 * Pure on-device statistical + online-learning next-listen predictor.
 * Zero external ML dependencies; runs in a few milliseconds over the user's full library.
 */
object ListenPredictor {

    private const val IN_PROGRESS_THRESHOLD_MS = 15_000L
    private const val DECAY_30D_MS = 30.0 * 24.0 * 3_600_000.0
    private const val GAUSSIAN_SIGMA_HOURS = 1.1
    private const val SAME_FEED_DIVERSITY_DECAY = 0.90

    enum class OrderPattern {
        SERIALIZED,
        TIMELY,
        UNKNOWN,
    }

    data class ShowOrderInfo(
        val pattern: OrderPattern,
        val lastPlayed: Episode?,
        val orderedUnplayed: List<Episode>,
    )

    data class FeatureVector(
        val inProgress: Double,
        val timeSlotAffinity: Double,
        val showAffinity: Double,
        val orderFit: Double,
        val freshness: Double,
    )

    data class PredictorWeights(
        val bias: Double = -2.20,
        val inProgress: Double = 3.20,
        val timeSlotAffinity: Double = 1.60,
        val showAffinity: Double = 1.50,
        val orderFit: Double = 1.90,
        val freshness: Double = 1.30,
    ) {
        fun logit(f: FeatureVector): Double =
            bias +
                inProgress * f.inProgress +
                timeSlotAffinity * f.timeSlotAffinity +
                showAffinity * f.showAffinity +
                orderFit * f.orderFit +
                freshness * f.freshness

        fun score(f: FeatureVector): Float = sigmoid(logit(f)).toFloat().coerceIn(0f, 1f)

        /**
         * Regularized online logistic gradient step with L2 pull toward [DEFAULT] prior
         * and tight bounds so the model never diverges or flips feature polarity.
         */
        fun update(
            features: FeatureVector,
            label: Double,
            learningRate: Double = 0.08,
            l2PriorReg: Double = 0.05,
        ): PredictorWeights {
            val y = label.coerceIn(0.0, 1.0)
            val pred = sigmoid(logit(features))
            val err = y - pred
            val p = DEFAULT

            fun stepFeature(w: Double, prior: Double, x: Double): Double =
                (w + learningRate * (err * x - l2PriorReg * (w - prior)))
                    .coerceIn(MIN_FEATURE_WEIGHT, MAX_FEATURE_WEIGHT)

            val nextBias = (bias + learningRate * (err - l2PriorReg * (bias - p.bias)))
                .coerceIn(MIN_BIAS, MAX_BIAS)

            return PredictorWeights(
                bias = nextBias,
                inProgress = stepFeature(inProgress, p.inProgress, features.inProgress),
                timeSlotAffinity = stepFeature(timeSlotAffinity, p.timeSlotAffinity, features.timeSlotAffinity),
                showAffinity = stepFeature(showAffinity, p.showAffinity, features.showAffinity),
                orderFit = stepFeature(orderFit, p.orderFit, features.orderFit),
                freshness = stepFeature(freshness, p.freshness, features.freshness),
            )
        }

        fun toMap(): Map<String, Double> = mapOf(
            KEY_BIAS to bias,
            KEY_IN_PROGRESS to inProgress,
            KEY_TIME_SLOT to timeSlotAffinity,
            KEY_SHOW_AFFINITY to showAffinity,
            KEY_ORDER_FIT to orderFit,
            KEY_FRESHNESS to freshness,
        )

        companion object {
            const val KEY_BIAS = "bias"
            const val KEY_IN_PROGRESS = "in_progress"
            const val KEY_TIME_SLOT = "time_slot_affinity"
            const val KEY_SHOW_AFFINITY = "show_affinity"
            const val KEY_ORDER_FIT = "order_fit"
            const val KEY_FRESHNESS = "freshness"

            const val MIN_BIAS = -5.0
            const val MAX_BIAS = 1.0
            const val MIN_FEATURE_WEIGHT = 0.15
            const val MAX_FEATURE_WEIGHT = 6.0

            val DEFAULT = PredictorWeights()

            fun fromMap(map: Map<String, Double>): PredictorWeights {
                if (map.isEmpty()) return DEFAULT
                val d = DEFAULT
                return PredictorWeights(
                    bias = (map[KEY_BIAS] ?: d.bias).coerceIn(MIN_BIAS, MAX_BIAS),
                    inProgress = (map[KEY_IN_PROGRESS] ?: d.inProgress).coerceIn(MIN_FEATURE_WEIGHT, MAX_FEATURE_WEIGHT),
                    timeSlotAffinity = (map[KEY_TIME_SLOT] ?: d.timeSlotAffinity).coerceIn(MIN_FEATURE_WEIGHT, MAX_FEATURE_WEIGHT),
                    showAffinity = (map[KEY_SHOW_AFFINITY] ?: d.showAffinity).coerceIn(MIN_FEATURE_WEIGHT, MAX_FEATURE_WEIGHT),
                    orderFit = (map[KEY_ORDER_FIT] ?: d.orderFit).coerceIn(MIN_FEATURE_WEIGHT, MAX_FEATURE_WEIGHT),
                    freshness = (map[KEY_FRESHNESS] ?: d.freshness).coerceIn(MIN_FEATURE_WEIGHT, MAX_FEATURE_WEIGHT),
                )
            }
        }
    }

    /**
     * Ranks candidate unplayed & in-progress episodes across all active subscribed feeds.
     *
     * When [unstartedOnly] is `false` (default, used by Predictive Smart Cache), ranking is unified
     * across BOTH partially-played (in-progress) and never-played episodes by predicted play probability.
     * When [unstartedOnly] is `true` (used by the `For You` UI tab via [predictUnstarted]), only strictly
     * unstarted episodes (`!played && positionMs == 0L`) are emitted, while full listening history
     * (including played and in-progress episodes) still informs order detection, time-slot affinity,
     * and show affinity.
     */
    fun predict(
        feeds: List<Feed>,
        episodesByFeed: Map<String, List<Episode>>,
        usageByFeed: Map<String, List<UsageRecord>>,
        dismissedMediaIds: Set<String> = emptySet(),
        weights: PredictorWeights = PredictorWeights.DEFAULT,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        maxResults: Int = 40,
        unstartedOnly: Boolean = false,
        dayAheadTimeSlot: Boolean = false,
        cachedOrActiveOnly: Boolean = false,
    ): List<PredictedEpisode> {
        if (feeds.isEmpty() || maxResults <= 0) return emptyList()

        data class ScoredCandidate(
            val episode: Episode,
            val feed: Feed,
            val rawScore: Float,
            val features: FeatureVector,
            val orderPattern: OrderPattern,
        )

        val allScored = mutableListOf<ScoredCandidate>()

        for (feed in feeds) {
            if (feed.archived) continue
            val episodes = episodesByFeed[feed.id].orEmpty()
            if (episodes.isEmpty()) continue

            val orderInfo = detectOrderPattern(episodes, feed.medianGapHours)
            val usages = usageByFeed[feed.id].orEmpty()
            val timeSlot = if (dayAheadTimeSlot) {
                computeDayAheadTimeSlotAffinity(usages, episodes, now, zone)
            } else {
                computeTimeSlotAffinity(usages, episodes, now, zone)
            }
            val showAff = computeShowAffinity(feed, episodes, usages, now)

            // Collect unique candidates for this feed:
            // - Unified mode: all in-progress + top 3 unplayed in detected show order
            // - Unstarted-only mode (For You): strictly !played && positionMs == 0L
            // - When cachedOrActiveOnly is true, every cached/downloading/queued candidate is eligible
            //   (never capped at 3 per show) so all cached episodes are ranked by live score.
            val candidateMap = LinkedHashMap<String, Episode>()
            if (!unstartedOnly) {
                for (ep in episodes) {
                    if (ep.played || ep.mediaUrl.isBlank() || ep.mediaId in dismissedMediaIds) continue
                    if (cachedOrActiveOnly && !isCachedOrActiveCandidate(ep)) continue
                    if (isInProgressCandidate(ep)) {
                        candidateMap[ep.mediaId] = ep
                    }
                }
            }
            var addedOrdered = 0
            for (ep in orderInfo.orderedUnplayed) {
                if (ep.played || ep.mediaUrl.isBlank() || ep.mediaId in dismissedMediaIds) continue
                if (unstartedOnly && !isUnstartedCandidate(ep)) continue
                if (cachedOrActiveOnly && !isCachedOrActiveCandidate(ep)) continue
                if (ep.mediaId !in candidateMap) {
                    candidateMap[ep.mediaId] = ep
                    addedOrdered++
                    if (!cachedOrActiveOnly && addedOrdered >= 3) break
                }
            }

            // Rank lookup in orderedUnplayed for orderFit
            val orderRankById = HashMap<String, Int>()
            var rankIdx = 0
            for (ep in orderInfo.orderedUnplayed) {
                if (!ep.played && ep.mediaUrl.isNotBlank() && ep.mediaId !in dismissedMediaIds) {
                    if (unstartedOnly && !isUnstartedCandidate(ep)) continue
                    if (cachedOrActiveOnly && !isCachedOrActiveCandidate(ep)) continue
                    orderRankById[ep.mediaId] = rankIdx++
                }
            }

            for (ep in candidateMap.values) {
                val f = buildFeatureVector(
                    episode = ep,
                    feed = feed,
                    timeSlotAffinity = timeSlot,
                    showAffinity = showAff,
                    orderRank = orderRankById[ep.mediaId],
                    now = now,
                )
                val rawScore = weights.score(f)
                allScored += ScoredCandidate(ep, feed, rawScore, f, orderInfo.pattern)
            }
        }

        // Apply gentle per-feed diversity decay for secondary unplayed episodes from the same show
        // (never penalize in-progress items)
        val sortedRaw = allScored.sortedWith(
            compareByDescending<ScoredCandidate> { it.rawScore }
                .thenByDescending { it.episode.publishedAt },
        )
        val feedExtraCount = HashMap<String, Int>()
        val finalList = sortedRaw.map { c ->
            val adjustedScore = if (c.features.inProgress > 0.0) {
                c.rawScore
            } else {
                val seen = feedExtraCount[c.feed.id] ?: 0
                feedExtraCount[c.feed.id] = seen + 1
                var mult = 1.0
                repeat(seen) { mult *= SAME_FEED_DIVERSITY_DECAY }
                (c.rawScore * mult).toFloat().coerceIn(0f, 1f)
            }
            PredictedEpisode(
                episode = c.episode,
                feed = c.feed,
                score = adjustedScore,
                reason = buildReason(c.episode, c.features, c.orderPattern, now, zone),
                downloadOrigin = c.episode.downloadOrigin,
                estimatedBytes = estimateEpisodeBytes(c.episode),
            )
        }

        return finalList
            .sortedWith(
                compareByDescending<PredictedEpisode> { it.score }
                    .thenByDescending { it.episode.publishedAt },
            )
            .take(maxResults)
    }

    /**
     * Strictly unstarted next-listen predictions (`!played && positionMs == 0L`) for the `For You` UI tab.
     * Smart Cache continues to call [predict] (unified across both in-progress and unstarted episodes).
     */
    fun predictUnstarted(
        feeds: List<Feed>,
        episodesByFeed: Map<String, List<Episode>>,
        usageByFeed: Map<String, List<UsageRecord>>,
        dismissedMediaIds: Set<String> = emptySet(),
        weights: PredictorWeights = PredictorWeights.DEFAULT,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        maxResults: Int = 40,
        cachedOrActiveOnly: Boolean = false,
    ): List<PredictedEpisode> = predict(
        feeds = feeds,
        episodesByFeed = episodesByFeed,
        usageByFeed = usageByFeed,
        dismissedMediaIds = dismissedMediaIds,
        weights = weights,
        now = now,
        zone = zone,
        maxResults = maxResults,
        unstartedOnly = true,
        dayAheadTimeSlot = false,
        cachedOrActiveOnly = cachedOrActiveOnly,
    )

    /** True iff [ep] is strictly unstarted (never played, zero progress, playable URL). */
    fun isUnstartedCandidate(ep: Episode): Boolean =
        !ep.played && ep.positionMs == 0L && ep.mediaUrl.isNotBlank()

    /** True iff [ep] is ready offline or actively downloading/queued. */
    fun isCachedOrActiveCandidate(ep: Episode): Boolean = ep.isCachedOrActive

    /**
     * Extracts the [FeatureVector] for a single episode at [now], used for online weight updates
     * whenever the user plays, completes, or dismisses an episode.
     */
    fun extractFeaturesForEpisode(
        episode: Episode,
        feed: Feed,
        feedEpisodes: List<Episode>,
        usages: List<UsageRecord>,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): FeatureVector {
        val orderInfo = detectOrderPattern(feedEpisodes, feed.medianGapHours)
        val timeSlot = computeTimeSlotAffinity(usages, feedEpisodes, now, zone)
        val showAff = computeShowAffinity(feed, feedEpisodes, usages, now)
        val rank = orderInfo.orderedUnplayed.indexOfFirst { it.id == episode.id }.takeIf { it >= 0 }
        return buildFeatureVector(episode, feed, timeSlot, showAff, rank, now)
    }

    /**
     * Detects whether the user listens to a show in chronological **SERIALIZED** order
     * (working forward through older episodes while newer unplayed episodes exist) or
     * **TIMELY** newest-first order.
     */
    fun detectOrderPattern(
        episodes: List<Episode>,
        medianGapHours: Double = 168.0,
    ): ShowOrderInfo {
        val unplayed = episodes.filter { !it.played && it.mediaUrl.isNotBlank() }
        val touched = episodes
            .filter { (it.played || it.positionMs > IN_PROGRESS_THRESHOLD_MS) && it.playedAt > 0L }
            .sortedBy { it.playedAt }

        val lastPlayed = touched.lastOrNull { it.played } ?: touched.lastOrNull()
        if (lastPlayed == null) {
            return ShowOrderInfo(
                pattern = OrderPattern.UNKNOWN,
                lastPlayed = null,
                orderedUnplayed = unplayed.sortedByDescending { it.publishedAt },
            )
        }

        val withPub = touched.filter { it.publishedAt > 0L }
        var ascTransitions = 0
        var descTransitions = 0
        val lagsHours = mutableListOf<Double>()

        for (i in 1 until withPub.size) {
            val prev = withPub[i - 1]
            val curr = withPub[i]
            if (curr.publishedAt > prev.publishedAt) ascTransitions++
            else if (curr.publishedAt < prev.publishedAt) descTransitions++
        }
        for (ep in withPub) {
            val lagH = ((ep.playedAt - ep.publishedAt).coerceAtLeast(0L)) / 3_600_000.0
            lagsHours += lagH
        }
        lagsHours.sort()
        val medianLagHours = if (lagsHours.isEmpty()) 0.0 else lagsHours[lagsHours.size / 2]

        val newerUnplayedAfterLast = if (lastPlayed.publishedAt > 0L) {
            unplayed.filter { it.publishedAt > lastPlayed.publishedAt }.sortedBy { it.publishedAt }
        } else {
            emptyList()
        }
        val olderTotalCount = if (lastPlayed.publishedAt > 0L) {
            episodes.count { it.publishedAt > 0L && it.publishedAt < lastPlayed.publishedAt }
        } else {
            0
        }

        val backlogLagThreshold = max(medianGapHours * 3.0, 72.0)
        val pattern = when {
            descTransitions > ascTransitions -> OrderPattern.TIMELY
            newerUnplayedAfterLast.size >= 2 && ascTransitions >= 1 && ascTransitions >= descTransitions * 2 ->
                OrderPattern.SERIALIZED
            newerUnplayedAfterLast.size >= 3 && withPub.size == 1 && olderTotalCount <= (episodes.size * 0.25).toInt() ->
                OrderPattern.SERIALIZED
            ascTransitions >= 2 && descTransitions == 0 && newerUnplayedAfterLast.isNotEmpty() && medianLagHours > backlogLagThreshold ->
                OrderPattern.SERIALIZED
            else -> OrderPattern.TIMELY
        }

        val orderedUnplayed = if (pattern == OrderPattern.SERIALIZED && lastPlayed.publishedAt > 0L) {
            val rest = unplayed
                .filter { it.publishedAt <= lastPlayed.publishedAt }
                .sortedBy { it.publishedAt }
            newerUnplayedAfterLast + rest
        } else {
            unplayed.sortedByDescending { it.publishedAt }
        }

        return ShowOrderInfo(
            pattern = pattern,
            lastPlayed = lastPlayed,
            orderedUnplayed = orderedUnplayed,
        )
    }

    /**
     * Smoothed 168-bucket hour-of-week affinity combining Gaussian smoothing across ±2 hours
     * and weekday/weekend prior, fed by both `pods.usage` and episode `playedAt` history.
     */
    fun computeTimeSlotAffinity(
        usages: List<UsageRecord>,
        episodes: List<Episode>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Double {
        val h = buildTimeSlotHistogram(usages, episodes, now, zone) ?: return 0.0
        val hw = Suggest.hourOfWeek(now, zone)
        return evaluateTimeSlotAt(h, hw)
    }

    /**
     * Day-ahead peak time-slot affinity across the next 24 hours (`offset in 0 until 24`).
     * Builds the decayed 168-bucket histogram once and evaluates the maximum smoothed affinity
     * over 24 hourly samples, so overnight Smart Cache runs while charging pre-cache morning,
     * afternoon, and evening picks rather than only 2 AM picks.
     */
    fun computeDayAheadTimeSlotAffinity(
        usages: List<UsageRecord>,
        episodes: List<Episode>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Double {
        val h = buildTimeSlotHistogram(usages, episodes, now, zone) ?: return 0.0
        var best = 0.0
        for (offset in 0 until 24) {
            // Map elapsed hours individually so skipped/repeated local hours follow DST.
            val v = evaluateTimeSlotAt(h, Suggest.hourOfWeek(now + offset * 3_600_000L, zone))
            if (v > best) best = v
        }
        return best
    }

    private fun buildTimeSlotHistogram(
        usages: List<UsageRecord>,
        episodes: List<Episode>,
        now: Long,
        zone: ZoneId,
    ): DoubleArray? {
        val usageHist = DoubleArray(Suggest.BUCKETS)
        for (u in usages) {
            val d = Suggest.decayed(u, now)
            for (i in 0 until Suggest.BUCKETS) usageHist[i] += d[i]
        }

        val epHist = DoubleArray(Suggest.BUCKETS)
        for (ep in episodes) {
            if (ep.playedAt > 0L && (ep.played || ep.positionMs > IN_PROGRESS_THRESHOLD_MS)) {
                val age = (now - ep.playedAt).coerceAtLeast(0L)
                val w = exp(-age / DECAY_30D_MS)
                if (w > 0.01) {
                    epHist[Suggest.hourOfWeek(ep.playedAt, zone)] += w
                }
            }
        }

        // Take elementwise max so Layer-imported history works on Day 1 without double-counting local plays
        val h = DoubleArray(Suggest.BUCKETS) { i -> max(usageHist[i], epHist[i]) }
        val totalMass = h.sum()
        return if (totalMass <= 0.001) null else h
    }

    private fun evaluateTimeSlotAt(h: DoubleArray, rawHw: Int): Double {
        val hw = ((rawHw % Suggest.BUCKETS) + Suggest.BUCKETS) % Suggest.BUCKETS
        val day = hw / 24
        val hod = hw % 24
        val isWeekend = day >= 5

        fun at(idx: Int): Double = h[((idx % Suggest.BUCKETS) + Suggest.BUCKETS) % Suggest.BUCKETS]

        // Gaussian smoothing across ±2 hours at exact day+hour
        var direct = 0.0
        for (delta in -2..2) {
            val kernel = exp(-0.5 * (delta / GAUSSIAN_SIGMA_HOURS) * (delta / GAUSSIAN_SIGMA_HOURS))
            direct += kernel * at(hw + delta)
        }

        // Weekday / weekend prior across other days in the same group (Mon-Fri or Sat-Sun)
        var sameGroupSum = 0.0
        var sameGroupDays = 0
        var otherGroupSum = 0.0
        var otherGroupDays = 0
        for (d in 0 until 7) {
            if (d == day) continue
            val dIsWeekend = d >= 5
            val center = d * 24 + hod
            val smoothed = at(center) + 0.6 * (at(center - 1) + at(center + 1)) + 0.2 * (at(center - 2) + at(center + 2))
            if (dIsWeekend == isWeekend) {
                sameGroupSum += smoothed
                sameGroupDays++
            } else {
                otherGroupSum += smoothed
                otherGroupDays++
            }
        }
        val sameGroupAvg = if (sameGroupDays > 0) sameGroupSum / sameGroupDays else 0.0
        val otherGroupAvg = if (otherGroupDays > 0) otherGroupSum / otherGroupDays else 0.0

        val raw = direct + 0.45 * sameGroupAvg + 0.10 * otherGroupAvg
        return (1.0 - exp(-raw / 1.5)).coerceIn(0.0, 1.0)
    }

    /**
     * Show-level listening affinity: recency-decayed plays + Laplace-smoothed completion ratio +
     * recency of last listen on the show.
     */
    fun computeShowAffinity(
        feed: Feed,
        episodes: List<Episode>,
        usages: List<UsageRecord>,
        now: Long,
    ): Double {
        var decayedPlays = 0.0
        var started = 0
        var completed = 0
        var latestTouch = feed.lastListenAt

        for (ep in episodes) {
            val isStarted = ep.played || ep.positionMs > IN_PROGRESS_THRESHOLD_MS
            if (isStarted) {
                started++
                if (ep.played) completed++
                if (ep.playedAt > latestTouch) latestTouch = ep.playedAt
                val age = if (ep.playedAt > 0L) (now - ep.playedAt).coerceAtLeast(0L).toDouble() else DECAY_30D_MS
                decayedPlays += exp(-age / DECAY_30D_MS)
            }
        }

        var usageMass = 0.0
        for (u in usages) {
            usageMass += Suggest.decayed(u, now).sum()
            if (u.last > latestTouch) latestTouch = u.last
        }

        val effectivePlays = max(decayedPlays, usageMass)
        if (started == 0 && effectivePlays <= 0.01 && latestTouch <= 0L) {
            return 0.15 // Neutral cold-start prior for newly subscribed shows
        }

        val engagement = 1.0 - exp(-effectivePlays / 3.5)
        val completionRatio = (completed + 1.0) / (started + 2.0) // Laplace-smoothed
        val listenRecency = if (latestTouch > 0L) {
            val ageDays = ((now - latestTouch).coerceAtLeast(0L)) / 86_400_000.0
            exp(-ageDays / 21.0)
        } else {
            0.0
        }

        return (0.50 * engagement + 0.30 * completionRatio + 0.20 * listenRecency).coerceIn(0.0, 1.0)
    }

    /**
     * Exponential age decay scaled by the show's release cadence (`medianGapHours`),
     * so daily news decays rapidly after 24-48h while weekly/monthly shows stay fresh longer.
     */
    fun computeFreshness(publishedAt: Long, medianGapHours: Double, now: Long): Double {
        if (publishedAt <= 0L) return 0.0
        val ageHours = ((now - publishedAt).coerceAtLeast(0L)) / 3_600_000.0
        val tauHours = (medianGapHours * 1.5).coerceIn(24.0, 24.0 * 45.0)
        return exp(-ageHours / tauHours).coerceIn(0.0, 1.0)
    }

    /** Extend only the cache plan. Learned scores and the For You candidate pool stay unchanged. */
    fun cacheCandidates(
        ranked: List<PredictedEpisode>,
        priority: List<Episode>,
        feeds: Map<String, Feed>,
    ): List<PredictedEpisode> {
        val picks = ranked.associateByTo(linkedMapOf()) { it.episode.mediaId }
        for (episode in priority) {
            val feed = feeds[episode.feedId] ?: continue
            if (feed.archived || episode.played || episode.mediaUrl.isBlank()) continue
            if (!episode.starred && !episode.isInProgress) continue
            picks[episode.mediaId] = picks[episode.mediaId]?.copy(episode = episode)
                ?: PredictedEpisode(episode, feed, 0f, if (episode.isInProgress) "In progress" else "Starred",
                    estimatedBytes = estimateEpisodeBytes(episode))
        }
        return picks.values.toList()
    }

    fun estimateEpisodeBytes(ep: Episode): Long = when {
        ep.fileSizeBytes > 0L -> ep.fileSizeBytes
        ep.effectiveDurationMs > 0L -> (ep.effectiveDurationMs / 1000L) * 16_000L // ~128 kbps
        else -> 30L * 1024L * 1024L // 30 MiB fallback
    }

    private fun isInProgressCandidate(ep: Episode): Boolean =
        !ep.played &&
            ep.positionMs > IN_PROGRESS_THRESHOLD_MS &&
            (ep.effectiveDurationMs <= 0L || ep.positionMs < ep.effectiveDurationMs - 30_000L)

    private fun buildFeatureVector(
        episode: Episode,
        feed: Feed,
        timeSlotAffinity: Double,
        showAffinity: Double,
        orderRank: Int?,
        now: Long,
    ): FeatureVector {
        val inProg = if (isInProgressCandidate(episode)) {
            if (episode.playedAt > 0L) {
                val ageHours = ((now - episode.playedAt).coerceAtLeast(0L)) / 3_600_000.0
                (0.35 + 0.65 * exp(-ageHours / 72.0)).coerceIn(0.0, 1.0)
            } else {
                0.55
            }
        } else {
            0.0
        }

        val orderFit = when (orderRank) {
            0 -> 1.0
            1 -> 0.55
            2 -> 0.25
            else -> 0.05
        }

        val freshness = computeFreshness(episode.publishedAt, feed.medianGapHours, now)

        return FeatureVector(
            inProgress = inProg,
            timeSlotAffinity = timeSlotAffinity,
            showAffinity = showAffinity,
            orderFit = orderFit,
            freshness = freshness,
        )
    }

    private fun buildReason(
        ep: Episode,
        f: FeatureVector,
        pattern: OrderPattern,
        now: Long,
        zone: ZoneId,
    ): String {
        if (f.inProgress > 0.0) {
            val rem = (ep.effectiveDurationMs - ep.positionMs).coerceAtLeast(0L)
            return if (ep.effectiveDurationMs > 0L && rem > 0L) {
                "In progress · ${formatShortDuration(rem)} left"
            } else {
                "In progress"
            }
        }
        if (pattern == OrderPattern.SERIALIZED && f.orderFit >= 0.9) return "Next in series"
        if (f.timeSlotAffinity >= 0.50) return describeTimeSlot(now, zone)
        if (f.freshness >= 0.65 && f.showAffinity >= 0.50) return "New · top show"
        if (f.freshness >= 0.65) return "New episode"
        if (f.showAffinity >= 0.50) return "Top show"
        return "Ready to listen"
    }

    private fun describeTimeSlot(now: Long, zone: ZoneId): String {
        val dt = Instant.ofEpochMilli(now).atZone(zone)
        val dayKind = if (dt.dayOfWeek.value >= 6) "weekend" else "weekday"
        val part = when (dt.hour) {
            in 5..11 -> "mornings"
            in 12..16 -> "afternoons"
            in 17..21 -> "evenings"
            else -> "nights"
        }
        return "Usually $dayKind $part"
    }

    private fun formatShortDuration(ms: Long): String {
        val totalMin = ((ms + 30_000L) / 60_000L).coerceAtLeast(1L)
        val h = totalMin / 60L
        val m = totalMin % 60L
        return when {
            h == 0L -> "${m}m"
            m == 0L -> "${h}h"
            else -> "${h}h ${m}m"
        }
    }

    private fun sigmoid(z: Double): Double = 1.0 / (1.0 + exp(-z.coerceIn(-20.0, 20.0)))
}
