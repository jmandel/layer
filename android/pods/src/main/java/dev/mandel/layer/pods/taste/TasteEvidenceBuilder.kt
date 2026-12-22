package dev.mandel.layer.pods.taste

import dev.mandel.layer.pods.db.QuoteActivitySignal
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.predict.ListenPredictor

enum class TasteSignal {
    FINISHED,
    STUCK_WITH,
    ABANDONED_EARLY,
    ABANDONED_MID,
    PASSED_OVER,
}

data class TasteEvidenceItem(
    val episode: Episode,
    val feed: Feed,
    val signal: TasteSignal,
    val listenedFraction: Double? = null,
    val daysInactive: Int? = null,
    val newerSiblingsChosen: Int? = null,
    val savedQuote: Boolean = false,
    val copiedQuote: Boolean = false,
    val highConfidence: Boolean = true,
)

/**
 * Pure JVM behavioral evidence extractor for Taste Memory.
 *
 * Derives preferences from the user's 3 real behavioral signals (without requiring explicit skips or ratings):
 * 1. **Chose to play & stuck with / finished** (`FINISHED`, `STUCK_WITH`, reinforced by saved/copied quotes)
 * 2. **Started playing & stopped** (`ABANDONED_EARLY`, `ABANDONED_MID` after inactivity grace window +
 *    >= 2 subsequent meaningful listens elsewhere, excluding the active playback session)
 * 3. **Chose not to play** (`PASSED_OVER` strictly on `TIMELY` shows via [ListenPredictor.detectOrderPattern],
 *    excluding `SERIALIZED`/`UNKNOWN` shows, dormant shows, and pre-subscription backlogs)
 */
object TasteEvidenceBuilder {
    const val OBSERVATION_WINDOW_DAYS = 90L
    const val ABANDON_GRACE_DAYS = 7L
    const val ABANDON_LATE_GRACE_DAYS = 14L
    const val PASSED_OVER_MIN_AGE_DAYS = 14L
    const val PASSED_OVER_DISCOVERY_DAYS = 7L
    const val ACTIVE_SHOW_RECENT_DAYS = 30L

    const val MIN_ABANDON_POSITION_MS = 60_000L
    const val MEANINGFUL_LISTEN_MS = 300_000L
    const val STUCK_WITH_MIN_POSITION_MS = 15L * 60_000L

    const val MAX_BATCH_SIZE = 16
    const val POSITIVE_BUDGET = 6
    const val ABANDONED_BUDGET = 5
    const val PASSED_OVER_BUDGET = 5
    const val MAX_PER_SHOW = 3

    private const val DAY_MS = 86_400_000L

    fun build(
        feeds: List<Feed>,
        episodesByFeed: Map<String, List<Episode>>,
        feedAddedAtByFeedId: Map<String, Long>,
        quoteSignalsByMediaId: Map<String, QuoteActivitySignal> = emptyMap(),
        activeSessionMediaId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): List<TasteEvidenceItem> {
        val windowStart = nowMs - OBSERVATION_WINDOW_DAYS * DAY_MS
        val recent7dCutoff = nowMs - ABANDON_GRACE_DAYS * DAY_MS
        val recent14dCutoff = nowMs - ABANDON_LATE_GRACE_DAYS * DAY_MS
        val activeShow30dCutoff = nowMs - ACTIVE_SHOW_RECENT_DAYS * DAY_MS

        val activeFeeds = feeds.filter { !it.archived }
        if (activeFeeds.isEmpty()) return emptyList()
        val feedById = activeFeeds.associateBy { it.id }

        // Pre-index all meaningful listening events across the library for O(1) subsequent-listen checks
        data class ListenStamp(val mediaId: String, val playedAt: Long)

        val meaningfulListensGlobal = mutableListOf<ListenStamp>()
        for (feed in activeFeeds) {
            for (ep in episodesByFeed[feed.id].orEmpty()) {
                if (ep.mediaUrl.isBlank()) continue
                val activityAt = maxOf(ep.playedAt, ep.completedAt)
                if (isMeaningfulListen(ep) && activityAt >= windowStart) {
                    meaningfulListensGlobal += ListenStamp(ep.mediaId, activityAt)
                }
            }
        }

        val positives = mutableListOf<TasteEvidenceItem>()
        val abandoned = mutableListOf<TasteEvidenceItem>()
        val passedOver = mutableListOf<TasteEvidenceItem>()

        for (feed in activeFeeds) {
            val eps = episodesByFeed[feed.id].orEmpty().filter { it.mediaUrl.isNotBlank() }
            if (eps.isEmpty()) continue

            val orderInfo = ListenPredictor.detectOrderPattern(eps, feed.medianGapHours)
            val feedAddedAt = feedAddedAtByFeedId[feed.id] ?: 0L

            // Precompute qualifying meaningful listens in this feed within 90d for passed-over checks
            val feedMeaningful90d = eps.filter { ep ->
                isMeaningfulListen(ep) && maxOf(ep.playedAt, ep.completedAt) >= windowStart
            }
            val feedActiveForPassedOver = orderInfo.pattern == ListenPredictor.OrderPattern.TIMELY &&
                feedMeaningful90d.size >= 3 &&
                feedMeaningful90d.any { maxOf(it.playedAt, it.completedAt) >= activeShow30dCutoff }

            for (ep in eps) {
                val effMs = ep.effectiveDurationMs
                val fraction = if (effMs > 0L) (ep.positionMs.toDouble() / effMs.toDouble()).coerceIn(0.0, 1.0) else null
                val qSig = quoteSignalsByMediaId[ep.mediaId]
                val savedQuote = qSig?.hasSavedQuote == true
                val copiedQuote = qSig?.hasCopiedQuote == true
                val latestActivityAt = maxOf(ep.playedAt, ep.completedAt)

                // 1. FINISHED (prioritized over all other signals)
                val isCompleted = ep.completedAt > 0L && ep.completedAt >= windowStart
                val isMarkedPlayedRecently = ep.played && ep.playedAt >= windowStart
                val isHighFractionRecently = fraction != null && fraction >= 0.85 && latestActivityAt >= windowStart
                if (isCompleted || isMarkedPlayedRecently || isHighFractionRecently) {
                    // Omit fabricated listenedFraction when manually marked played without playback progress.
                    val isManualMarkWithoutProgress = !isCompleted && ep.positionMs == 0L
                    val highConf = isCompleted || (fraction != null && fraction >= 0.85)
                    val listenedFraction = when {
                        isManualMarkWithoutProgress -> null
                        isCompleted -> maxOf(fraction ?: 1.0, 0.95)
                        else -> fraction
                    }
                    positives += TasteEvidenceItem(
                        episode = ep,
                        feed = feed,
                        signal = TasteSignal.FINISHED,
                        listenedFraction = listenedFraction,
                        savedQuote = savedQuote,
                        copiedQuote = copiedQuote,
                        highConfidence = highConf,
                    )
                    continue
                }

                // 2. STUCK_WITH (unplayed, 50%-85%, >=15 min listened, active within 7 days)
                if (!ep.played &&
                    fraction != null &&
                    fraction >= 0.50 &&
                    fraction < 0.85 &&
                    ep.positionMs >= STUCK_WITH_MIN_POSITION_MS &&
                    ep.playedAt >= recent7dCutoff
                ) {
                    positives += TasteEvidenceItem(
                        episode = ep,
                        feed = feed,
                        signal = TasteSignal.STUCK_WITH,
                        listenedFraction = fraction,
                        savedQuote = savedQuote,
                        copiedQuote = copiedQuote,
                        highConfidence = true,
                    )
                    continue
                }

                // 3. ABANDONED_EARLY / ABANDONED_MID
                if (!ep.played &&
                    ep.completedAt == 0L &&
                    ep.positionMs > MIN_ABANDON_POSITION_MS &&
                    effMs > 0L &&
                    fraction != null &&
                    fraction < 0.85 &&
                    ep.mediaId != activeSessionMediaId
                ) {
                    val inactivityCutoff = if (fraction >= 0.50) recent14dCutoff else recent7dCutoff
                    if (ep.playedAt in windowStart..inactivityCutoff) {
                        val subsequentOthers = meaningfulListensGlobal
                            .asSequence()
                            .filter { it.mediaId != ep.mediaId && it.playedAt > ep.playedAt }
                            .map { it.mediaId }
                            .distinct()
                            .take(2)
                            .count()
                        if (subsequentOthers >= 2) {
                            val daysInactive = ((nowMs - ep.playedAt).coerceAtLeast(0L) / DAY_MS).toInt()
                            abandoned += TasteEvidenceItem(
                                episode = ep,
                                feed = feed,
                                signal = if (fraction < 0.25) TasteSignal.ABANDONED_EARLY else TasteSignal.ABANDONED_MID,
                                listenedFraction = fraction,
                                daysInactive = daysInactive,
                                savedQuote = savedQuote,
                                copiedQuote = copiedQuote,
                                highConfidence = true,
                            )
                        }
                    }
                    continue
                }

                // 4. PASSED_OVER (TIMELY active show, never started, published after sub, >=2 newer siblings chosen)
                if (feedActiveForPassedOver &&
                    !ep.played &&
                    ep.positionMs == 0L &&
                    ep.playedAt == 0L &&
                    ep.completedAt == 0L &&
                    feedAddedAt > 0L &&
                    ep.publishedAt >= feedAddedAt &&
                    ep.publishedAt in windowStart..recent14dCutoff
                ) {
                    val qualifyingSiblings = feedMeaningful90d.filter { s ->
                        s.id != ep.id &&
                            s.publishedAt > ep.publishedAt &&
                            s.playedAt > ep.publishedAt
                    }
                    if (qualifyingSiblings.size >= 2) {
                        val latestSiblingChoice = qualifyingSiblings.maxOf { it.playedAt }
                        if (latestSiblingChoice - ep.publishedAt >= PASSED_OVER_DISCOVERY_DAYS * DAY_MS) {
                            passedOver += TasteEvidenceItem(
                                episode = ep,
                                feed = feed,
                                signal = TasteSignal.PASSED_OVER,
                                newerSiblingsChosen = qualifyingSiblings.size,
                                savedQuote = false,
                                copiedQuote = false,
                                highConfidence = true,
                            )
                        }
                    }
                }
            }
        }

        // Identify shows that have BOTH positive and negative signals so we favor within-show contrasts
        val positiveShows = positives.map { it.feed.id }.toHashSet()
        val negativeShows = (abandoned + passedOver).map { it.feed.id }.toHashSet()
        val contrastingShows = positiveShows intersect negativeShows

        // Sort each bucket prioritizing signal quality, within-show contrast, quote boost, and recency
        val sortedPos = positives.sortedWith(
            compareByDescending<TasteEvidenceItem> { it.savedQuote }
                .thenByDescending { it.highConfidence }
                .thenByDescending { it.copiedQuote }
                .thenByDescending { it.feed.id in contrastingShows }
                .thenByDescending { maxOf(it.episode.completedAt, it.episode.playedAt) }
                .thenBy { it.episode.id },
        )

        // Mix early and mid-episode stops fairly
        val earlyAb = abandoned.filter { it.signal == TasteSignal.ABANDONED_EARLY }.sortedWith(
            compareByDescending<TasteEvidenceItem> { it.feed.id in contrastingShows }
                .thenByDescending { it.episode.playedAt }
                .thenBy { it.episode.id },
        )
        val midAb = abandoned.filter { it.signal == TasteSignal.ABANDONED_MID }.sortedWith(
            compareByDescending<TasteEvidenceItem> { it.feed.id in contrastingShows }
                .thenByDescending { it.episode.playedAt }
                .thenBy { it.episode.id },
        )
        val interleavedAbandoned = interleave(earlyAb, midAb)

        val sortedPassedOver = passedOver.sortedWith(
            compareByDescending<TasteEvidenceItem> { it.feed.id in contrastingShows }
                .thenByDescending { it.newerSiblingsChosen ?: 0 }
                .thenByDescending { it.episode.publishedAt }
                .thenBy { it.episode.id },
        )

        val selected = mutableListOf<TasteEvidenceItem>()
        val perShowCount = HashMap<String, Int>()
        val selectedMediaIds = HashSet<String>()

        var posPicked = 0
        var abPicked = 0
        var passPicked = 0

        fun pickPass(
            pool: List<TasteEvidenceItem>,
            alreadyPicked: Int,
            bucketLimit: Int,
            maxForShowInThisPass: Int,
            requireDistinctInBucket: Boolean,
        ): Int {
            var picked = alreadyPicked
            val bucketShows = HashSet<String>()
            for (item in pool) {
                if (picked >= bucketLimit || selected.size >= MAX_BATCH_SIZE) break
                if (item.episode.mediaId in selectedMediaIds) continue
                val used = perShowCount[item.feed.id] ?: 0
                if (used >= maxForShowInThisPass || used >= MAX_PER_SHOW) continue
                if (requireDistinctInBucket && !bucketShows.add(item.feed.id)) continue
                selected += item
                selectedMediaIds += item.episode.mediaId
                perShowCount[item.feed.id] = used + 1
                picked++
            }
            return picked
        }

        // Pass 1: at most 1 per show in each bucket so contrasting shows contribute positive +
        // abandoned + passed-over examples within the 3-episode per-show cap.
        posPicked = pickPass(sortedPos, posPicked, POSITIVE_BUDGET, maxForShowInThisPass = MAX_PER_SHOW, requireDistinctInBucket = true)
        abPicked = pickPass(interleavedAbandoned, abPicked, ABANDONED_BUDGET, maxForShowInThisPass = MAX_PER_SHOW, requireDistinctInBucket = true)
        passPicked = pickPass(sortedPassedOver, passPicked, PASSED_OVER_BUDGET, maxForShowInThisPass = MAX_PER_SHOW, requireDistinctInBucket = true)

        // Pass 2: fill remaining bucket budgets up to MAX_PER_SHOW (3) across all buckets.
        posPicked = pickPass(sortedPos, posPicked, POSITIVE_BUDGET, maxForShowInThisPass = MAX_PER_SHOW, requireDistinctInBucket = false)
        abPicked = pickPass(interleavedAbandoned, abPicked, ABANDONED_BUDGET, maxForShowInThisPass = MAX_PER_SHOW, requireDistinctInBucket = false)
        pickPass(sortedPassedOver, passPicked, PASSED_OVER_BUDGET, maxForShowInThisPass = MAX_PER_SHOW, requireDistinctInBucket = false)

        return selected
    }

    private fun isMeaningfulListen(ep: Episode): Boolean =
        ep.positionMs >= MEANINGFUL_LISTEN_MS || ep.completedAt > 0L

    private fun <T> interleave(a: List<T>, b: List<T>): List<T> {
        val out = ArrayList<T>(a.size + b.size)
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            if (i < a.size) out += a[i]
            if (i < b.size) out += b[i]
        }
        return out
    }
}
