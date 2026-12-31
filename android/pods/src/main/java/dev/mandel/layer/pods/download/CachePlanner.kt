package dev.mandel.layer.pods.download

import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.predict.ListenPredictor

/**
 * Pure predictive cache planner: decides which `AUTO_CACHE` files to evict (FIRST)
 * and which predicted episodes to download (SECOND) within `budgetBytes`.
 *
 * Invariants:
 * 1. NEVER evicts or counts `MANUAL` downloads against `budgetBytes`.
 * 2. Immediately marks `played` or unsubscribed `AUTO_CACHE` files for eviction.
 * 3. Applies [hysteresisMargin] (default +0.08) to already-cached episodes so small score
 *    jitter does not thrash Wi-Fi / flash storage.
 * 4. Guarantees `projectedUsedBytes <= budgetBytes` (for `budgetBytes >= 0`).
 */
object CachePlanner {
    const val DEFAULT_HYSTERESIS_MARGIN = 0.08f

    data class CachedEntry(
        val feedId: String,
        val episodeId: String,
        val localPath: String,
        val sizeBytes: Long,
        val played: Boolean,
        val subscribed: Boolean,
        val starred: Boolean = false,
        val starredAt: Long = 0,
        val inProgress: Boolean = false,
    ) {
        val mediaId: String get() = "$feedId.$episodeId"
    }

    data class CachePlan(
        val evict: List<CachedEntry>,
        val download: List<PredictedEpisode>,
        val keep: List<CachedEntry>,
        val projectedUsedBytes: Long,
    )

    private sealed interface PackItem {
        val mediaId: String
        val effectiveScore: Float
        val sizeBytes: Long
        val isExisting: Boolean

        data class Existing(
            val entry: CachedEntry,
            override val effectiveScore: Float,
            override val sizeBytes: Long,
        ) : PackItem {
            override val mediaId: String get() = entry.mediaId
            override val isExisting: Boolean get() = true
        }

        data class Candidate(
            val prediction: PredictedEpisode,
            override val effectiveScore: Float,
            override val sizeBytes: Long,
        ) : PackItem {
            override val mediaId: String get() = prediction.episode.mediaId
            override val isExisting: Boolean get() = false
        }
    }

    fun plan(
        predictions: List<PredictedEpisode>,
        existingAutoCached: List<CachedEntry>,
        manualMediaIds: Set<String> = emptySet(),
        budgetBytes: Long,
        hysteresisMargin: Float = DEFAULT_HYSTERESIS_MARGIN,
    ): CachePlan {
        // Defensive guard: never touch MANUAL downloads even if passed in
        val safeAuto = existingAutoCached.filter { it.mediaId !in manualMediaIds }

        val safeBudget = budgetBytes.coerceAtLeast(0L)
        if (safeBudget == 0L) {
            return CachePlan(
                evict = safeAuto,
                download = emptyList(),
                keep = emptyList(),
                projectedUsedBytes = 0L,
            )
        }

        val mandatoryEvict = mutableListOf<CachedEntry>()
        val retained = mutableListOf<CachedEntry>()
        for (entry in safeAuto) {
            if (entry.played || !entry.subscribed) {
                mandatoryEvict += entry
            } else {
                retained += entry
            }
        }

        val predById = predictions.associateBy { it.episode.mediaId }
        val retainedIds = retained.mapTo(HashSet()) { it.mediaId }

        val pool = mutableListOf<PackItem>()
        for (entry in retained) {
            val baseScore = predById[entry.mediaId]?.score ?: 0f
            pool += PackItem.Existing(
                entry = entry,
                effectiveScore = baseScore + hysteresisMargin.coerceAtLeast(0f),
                sizeBytes = entry.sizeBytes.coerceAtLeast(1L),
            )
        }

        val seenCandidates = HashSet<String>()
        for (pred in predictions) {
            val mid = pred.episode.mediaId
            if (mid in manualMediaIds) continue
            if (pred.downloadOrigin == DownloadOrigin.MANUAL || pred.episode.downloadOrigin == DownloadOrigin.MANUAL) continue
            if (mid in retainedIds) continue
            if (pred.episode.played || pred.episode.mediaUrl.isBlank()) continue
            if (!seenCandidates.add(mid)) continue

            val estBytes = pred.estimatedBytes.takeIf { it > 0L }
                ?: ListenPredictor.estimateEpisodeBytes(pred.episode)
            pool += PackItem.Candidate(
                prediction = pred,
                effectiveScore = pred.score,
                sizeBytes = estBytes.coerceAtLeast(1L),
            )
        }

        fun tier(item: PackItem): Int {
            val ep = predById[item.mediaId]?.episode
            val copy = (item as? PackItem.Existing)?.entry
            return when {
                ep?.isInProgress == true || copy?.inProgress == true -> 1
                ep?.starred == true || copy?.starred == true -> 2
                else -> 3
            }
        }

        val sortedPool = pool.sortedWith(
            compareBy<PackItem> { tier(it) }
                .thenByDescending {
                    if (tier(it) == 2) predById[it.mediaId]?.episode?.starredAt
                        ?: (it as? PackItem.Existing)?.entry?.starredAt ?: 0L else 0L
                }
                .thenByDescending { it.effectiveScore }
                .thenByDescending { it.isExisting }
                .thenBy { it.sizeBytes },
        )

        var usedBytes = 0L
        var starBytes = 0L
        val selectedIds = HashSet<String>()
        for (item in sortedPool) {
            val star = tier(item) == 2
            if (star && item.sizeBytes > safeBudget / 2 - starBytes) continue
            if (item.sizeBytes <= safeBudget - usedBytes) {
                if (star) starBytes += item.sizeBytes
                selectedIds += item.mediaId
                usedBytes += item.sizeBytes
            }
        }

        val keep = retained.filter { it.mediaId in selectedIds }
        val displaced = retained.filter { it.mediaId !in selectedIds }
        val toDownload = sortedPool
            .filterIsInstance<PackItem.Candidate>()
            .filter { it.mediaId in selectedIds }
            .map { it.prediction }

        return CachePlan(
            evict = mandatoryEvict + displaced,
            download = toDownload,
            keep = keep,
            projectedUsedBytes = usedBytes,
        )
    }
}
