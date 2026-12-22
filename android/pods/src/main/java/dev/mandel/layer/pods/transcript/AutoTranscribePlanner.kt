package dev.mandel.layer.pods.transcript

import dev.mandel.layer.pods.db.AutoTranscribeRunEntry
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeTranscriptMeta
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.TranscriptStatus
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class AutoTranscribePlanResult(
    val nightKey: String,
    val selected: List<Episode>,
    val remainingEpisodeSlots: Int,
    val remainingAudioBudgetMs: Long,
)

/**
 * Pure JVM planner for bounded overnight charging auto-transcription:
 * - Only active subscribed feeds whose effective preference inherits `autoTranscribe == true`
 * - Only already-downloaded, unplayed episodes published within 14 days (never backlogs!)
 * - Max 2 eligible episodes per enabled feed
 * - Global nightly cap: 3 distinct episodes AND 180 audio minutes per evening (`night_key`)
 * - Excludes already-complete (`READY`), explicitly canceled (`autoBlocked`), and non-English episodes
 * - Ranks: in-progress transcripts first -> most recently published -> round-robin across enabled feeds
 */
object AutoTranscribePlanner {
    const val OVERNIGHT_START_HOUR = 22
    const val OVERNIGHT_END_HOUR = 7
    const val MAX_EPISODE_AGE_DAYS = 14L
    const val MAX_ELIGIBLE_PER_FEED = 2
    const val MAX_EPISODES_PER_NIGHT = 3
    const val MAX_AUDIO_MINUTES_PER_NIGHT = 180L
    const val MAX_AUDIO_MS_PER_NIGHT = MAX_AUDIO_MINUTES_PER_NIGHT * 60_000L
    private const val FALLBACK_EPISODE_DURATION_MS = 45L * 60_000L
    private val DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    /** Evening's local date key (`YYYY-MM-DD`); hours 00:00..06:59 belong to the previous evening. */
    fun nightKeyFor(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val dt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val nightDate = if (dt.hour < OVERNIGHT_END_HOUR) dt.toLocalDate().minusDays(1) else dt.toLocalDate()
        return nightDate.format(DATE_FMT)
    }

    fun isInOvernightWindow(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val hour = Instant.ofEpochMilli(nowMs).atZone(zone).hour
        return hour >= OVERNIGHT_START_HOUR || hour < OVERNIGHT_END_HOUR
    }

    /** Milliseconds until the next local 22:00 window (0 if currently inside 22:00–07:00). */
    fun millisUntilNextOvernightWindow(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        if (isInOvernightWindow(nowMs, zone)) return 0L
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val nextStart = LocalDateTime.of(zdt.toLocalDate(), LocalTime.of(OVERNIGHT_START_HOUR, 0))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        return (nextStart - nowMs).coerceAtLeast(0L)
    }

    /**
     * Milliseconds until the NEXT evening's 22:00 window (always strictly in the future, even when
     * called from inside tonight's 22:00–07:00 window after completing tonight's work).
     */
    fun millisUntilTomorrowOvernightWindow(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val targetDate = if (zdt.hour >= OVERNIGHT_START_HOUR) {
            zdt.toLocalDate().plusDays(1)
        } else {
            zdt.toLocalDate()
        }
        val nextStart = LocalDateTime.of(targetDate, LocalTime.of(OVERNIGHT_START_HOUR, 0))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        return (nextStart - nowMs).coerceAtLeast(60_000L)
    }

    fun selectCandidates(
        feeds: List<Feed>,
        defaults: ShowDefaults,
        feedPrefsByFeedId: Map<String, FeedPrefs>,
        downloadedEpisodes: List<Episode>,
        transcriptMetaByMediaId: Map<String, EpisodeTranscriptMeta>,
        existingNightRuns: List<AutoTranscribeRunEntry>,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        feedLanguagesByFeedId: Map<String, String?> = emptyMap(),
        supportedLanguages: Set<String> = setOf("en"),
    ): AutoTranscribePlanResult {
        val nightKey = nightKeyFor(nowMs, zone)
        val activeEnabledFeeds = feeds
            .filter { !it.archived }
            .filter { f ->
                val effective = (feedPrefsByFeedId[f.id] ?: FeedPrefs(f.id)).resolve(defaults)
                effective.autoTranscribe
            }
            .associateBy { it.id }

        if (activeEnabledFeeds.isEmpty()) {
            return AutoTranscribePlanResult(nightKey, emptyList(), 0, 0L)
        }

        // Compute already-consumed slots and audio minutes for tonight
        val runsTonight = existingNightRuns.filter { it.nightKey == nightKey }
        val episodeByMediaId = downloadedEpisodes.associateBy { it.mediaId }
        val completedOrFailedMediaIds = HashSet<String>()
        val inFlightRetryMediaIds = HashSet<String>()
        var usedDistinctCount = 0
        var usedAudioMs = 0L

        for (run in runsTonight) {
            val mid = "${run.feedId}.${run.epId}"
            usedDistinctCount++
            val meta = transcriptMetaByMediaId[mid]
            val ep = episodeByMediaId[mid]
            val estDur = estimateDurationMs(ep, meta)
            if (run.result == RESULT_PAUSED || run.result == RESULT_SLICE_LIMIT || run.finishedAt == null) {
                // Retry of the same episode reuses its slot; count remaining audio toward budget
                inFlightRetryMediaIds += mid
                usedAudioMs += (meta?.coveredMs ?: 0L).coerceAtMost(estDur)
            } else {
                // READY, FAILED, CANCELLED all consume their slot and duration toward tonight's cap
                completedOrFailedMediaIds += mid
                usedAudioMs += estDur
            }
        }

        val remainingNewSlots = (MAX_EPISODES_PER_NIGHT - usedDistinctCount).coerceAtLeast(0)
        val remainingAudioBudgetMs = (MAX_AUDIO_MS_PER_NIGHT - usedAudioMs).coerceAtLeast(0L)
        if (remainingAudioBudgetMs <= 0L) {
            return AutoTranscribePlanResult(nightKey, emptyList(), remainingNewSlots, 0L)
        }

        val minPublishedAt = nowMs - MAX_EPISODE_AGE_DAYS * 86_400_000L

        // Filter eligible episodes per enabled feed, capping at latest 2 per feed
        val byFeed = LinkedHashMap<String, MutableList<Episode>>()
        for (ep in downloadedEpisodes) {
            if (ep.feedId !in activeEnabledFeeds) continue
            if (ep.played) continue
            if (ep.downloadState != DownloadState.DOWNLOADED) continue
            if (ep.localPath.isNullOrBlank()) continue
            if (ep.publishedAt <= 0L || ep.publishedAt < minPublishedAt) continue
            if (ep.mediaId in completedOrFailedMediaIds) continue

            val meta = transcriptMetaByMediaId[ep.mediaId]
            if (meta != null) {
                if (meta.status == TranscriptStatus.READY) continue
                if (meta.autoBlocked || meta.status == TranscriptStatus.CANCELLED) continue
            }
            val lang = (meta?.language ?: feedLanguagesByFeedId[ep.feedId])
                ?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT)?.substringBefore('-')
            if (!lang.isNullOrBlank() && lang !in supportedLanguages) continue

            byFeed.getOrPut(ep.feedId) { mutableListOf() }.add(ep)
        }

        val perFeedCapped = LinkedHashMap<String, MutableList<Episode>>()
        for ((fid, list) in byFeed) {
            val ordered = list.sortedWith(
                compareByDescending<Episode> { isInProgressTranscript(transcriptMetaByMediaId[it.mediaId]) }
                    .thenByDescending { it.publishedAt }
                    .thenBy { it.id },
            ).take(MAX_ELIGIBLE_PER_FEED)
            if (ordered.isNotEmpty()) {
                perFeedCapped[fid] = ordered.toMutableList()
            }
        }

        if (perFeedCapped.isEmpty()) {
            return AutoTranscribePlanResult(nightKey, emptyList(), remainingNewSlots, remainingAudioBudgetMs)
        }

        // Build ranked candidate order:
        // 1. In-progress transcripts (including retries of tonight's paused slices), newest first
        // 2. Round-robin across enabled feeds ordered by their newest candidate's publishedAt DESC
        val inProgress = mutableListOf<Episode>()
        val roundRobinQueues = mutableListOf<MutableList<Episode>>()
        val feedOrder = perFeedCapped.entries.sortedByDescending { it.value.first().publishedAt }
        for ((_, list) in feedOrder) {
            val rest = mutableListOf<Episode>()
            for (ep in list) {
                if (isInProgressTranscript(transcriptMetaByMediaId[ep.mediaId])) {
                    inProgress += ep
                } else {
                    rest += ep
                }
            }
            if (rest.isNotEmpty()) roundRobinQueues += rest
        }
        inProgress.sortWith(
            compareByDescending<Episode> { it.mediaId in inFlightRetryMediaIds }
                .thenByDescending { it.publishedAt },
        )

        val roundRobin = mutableListOf<Episode>()
        var round = 0
        while (true) {
            var added = false
            for (q in roundRobinQueues) {
                if (round < q.size) {
                    roundRobin += q[round]
                    added = true
                }
            }
            if (!added) break
            round++
        }

        val rankedAll = inProgress + roundRobin

        // Apply remaining episode slot cap (retries reuse their slot!) and 180-min audio budget
        val selected = mutableListOf<Episode>()
        var newSlotsLeft = remainingNewSlots
        var budgetLeftMs = remainingAudioBudgetMs

        for (ep in rankedAll) {
            val isRetry = ep.mediaId in inFlightRetryMediaIds
            if (!isRetry && newSlotsLeft <= 0) continue

            val meta = transcriptMetaByMediaId[ep.mediaId]
            val remainingEpMs = remainingDurationMs(ep, meta)
            if (remainingEpMs > budgetLeftMs) continue

            selected += ep
            if (!isRetry) newSlotsLeft--
            budgetLeftMs -= remainingEpMs
        }

        return AutoTranscribePlanResult(
            nightKey = nightKey,
            selected = selected,
            remainingEpisodeSlots = newSlotsLeft,
            remainingAudioBudgetMs = budgetLeftMs,
        )
    }

    private fun isInProgressTranscript(meta: EpisodeTranscriptMeta?): Boolean =
        meta != null && meta.coveredMs > 0L &&
            (meta.status == TranscriptStatus.PAUSED || meta.status == TranscriptStatus.RUNNING || meta.status == TranscriptStatus.QUEUED)

    private fun estimateDurationMs(ep: Episode?, meta: EpisodeTranscriptMeta?): Long {
        val raw = ep?.durationMs?.takeIf { it > 0L }
            ?: meta?.durationMs?.takeIf { it > 0L }
            ?: ep?.effectiveDurationMs?.takeIf { it > 0L }
            ?: FALLBACK_EPISODE_DURATION_MS
        return raw.coerceAtLeast(60_000L)
    }

    private fun remainingDurationMs(ep: Episode, meta: EpisodeTranscriptMeta?): Long {
        val total = estimateDurationMs(ep, meta)
        val covered = (meta?.coveredMs ?: 0L).coerceIn(0L, total)
        return (total - covered).coerceAtLeast(60_000L)
    }

    const val RESULT_READY = "ready"
    const val RESULT_PAUSED = "paused"
    const val RESULT_SLICE_LIMIT = "slice_limit"
    const val RESULT_FAILED = "failed"
    const val RESULT_CANCELLED = "cancelled"
}
