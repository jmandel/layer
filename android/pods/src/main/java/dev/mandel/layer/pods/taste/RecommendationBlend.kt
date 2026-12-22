package dev.mandel.layer.pods.taste

import dev.mandel.layer.pods.model.EpisodeAiScore
import dev.mandel.layer.pods.model.PredictedEpisode

/**
 * Pure JVM bounded reranker & annotation blender for For You predictions.
 *
 * Guarantees:
 * - Never mutates [dev.mandel.layer.pods.predict.ListenPredictor] weights or Smart Cache selection.
 * - When [enabled] is `false`, returns [baseline] untouched (100% identical to `ListenPredictor`).
 * - Reranks strictly within the original top [TOP_N] (20) items; items at index >= 20 never move.
 * - Every item in the top 20 moves at most [MAX_RANK_SHIFT] (±3) positions from its original rank.
 * - Supports [annotateOnly] mode to update rationales in place while keeping visible order frozen
 *   during an active reading session (§3).
 */
object RecommendationBlend {
    const val TOP_N = 20
    const val MAX_RANK_SHIFT = 3
    const val AI_WEIGHT = 0.10f

    fun blend(
        baseline: List<PredictedEpisode>,
        scoresByMediaId: Map<String, EpisodeAiScore>,
        enabled: Boolean,
        annotateOnly: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PredictedEpisode> {
        if (!enabled || baseline.isEmpty() || scoresByMediaId.isEmpty()) {
            return baseline
        }

        val topCount = minOf(TOP_N, baseline.size)
        val topSlice = baseline.subList(0, topCount)
        val tailSlice = if (baseline.size > topCount) baseline.subList(topCount, baseline.size) else emptyList()

        data class Entry(
            val origRank: Int,
            val item: PredictedEpisode,
            val blendedScore: Float,
        )

        var anyValid = false
        val entries = topSlice.mapIndexed { idx, pred ->
            val ai = scoresByMediaId[pred.episode.mediaId]?.takeIf { it.expiresAt > nowMs }
            if (ai != null) {
                anyValid = true
                val blended = (pred.score + AI_WEIGHT * ai.score.coerceIn(-1f, 1f)).coerceIn(0f, 1f)
                Entry(
                    origRank = idx,
                    item = pred.copy(
                        aiScore = ai.score,
                        aiRationale = ai.rationale,
                        aiSource = ai.source,
                    ),
                    blendedScore = blended,
                )
            } else {
                Entry(
                    origRank = idx,
                    item = pred,
                    blendedScore = pred.score,
                )
            }
        }

        if (!anyValid) return baseline
        if (annotateOnly) {
            return entries.map { it.item } + tailSlice
        }

        // Provably bounded stable permutation: for each target slot `pos` in 0 until topCount:
        // - If the unique unplaced item with `origRank == pos - MAX_RANK_SHIFT` exists, place it
        //   now (otherwise it would exceed +MAX_RANK_SHIFT in any later slot).
        // - Otherwise choose the highest blendedScore unplaced item with `origRank <= pos + MAX_RANK_SHIFT`
        //   (tie-break by smaller origRank for deterministic stability).
        val remaining = entries.toMutableList()
        val reordered = ArrayList<PredictedEpisode>(topCount)
        for (pos in 0 until topCount) {
            val urgentIdx = remaining.indexOfFirst { it.origRank <= pos - MAX_RANK_SHIFT }
            val pickIdx = if (urgentIdx >= 0) {
                urgentIdx
            } else {
                var bestIdx = -1
                var bestScore = Float.NEGATIVE_INFINITY
                var bestOrigRank = Int.MAX_VALUE
                for (i in remaining.indices) {
                    val e = remaining[i]
                    if (e.origRank > pos + MAX_RANK_SHIFT) continue
                    if (e.blendedScore > bestScore || (e.blendedScore == bestScore && e.origRank < bestOrigRank)) {
                        bestIdx = i
                        bestScore = e.blendedScore
                        bestOrigRank = e.origRank
                    }
                }
                if (bestIdx >= 0) bestIdx else 0
            }
            reordered += remaining.removeAt(pickIdx).item
        }

        return reordered + tailSlice
    }
}
