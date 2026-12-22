package dev.mandel.layer.pods.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.MediaSource
import dev.mandel.layer.pods.model.AdCutSegment
import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import org.json.JSONObject
import java.io.File

/**
 * Result of non-destructive ad-unsplicing analysis (stored as JSON EditMap beside raw bytes).
 */
data class AdCutPlan(
    val cuts: List<AdCutSegment> = emptyList(),
    val rawDurationMs: Long = 0L,
    val programmeDurationMs: Long = 0L,
    val editMapJson: String? = null,
) {
    /** Sorted, merged, non-empty `[startMs, endMs)` cut intervals (tolerant of unsorted/overlapping/inverted inputs). */
    private val normalizedCuts: List<Pair<Long, Long>> by lazy {
        if (cuts.isEmpty()) return@lazy emptyList()
        val valid = cuts.mapNotNull { c ->
            val s = c.startMs.coerceAtLeast(0L)
            val e = c.endMs
            if (e > s) s to e else null
        }.sortedWith(compareBy<Pair<Long, Long>> { it.first }.thenBy { it.second })
        if (valid.isEmpty()) return@lazy emptyList()
        val merged = ArrayList<Pair<Long, Long>>(valid.size)
        var curS = valid[0].first
        var curE = valid[0].second
        for (i in 1 until valid.size) {
            val (s, e) = valid[i]
            if (s <= curE) {
                if (e > curE) curE = e
            } else {
                merged += curS to curE
                curS = s
                curE = e
            }
        }
        merged += curS to curE
        merged
    }

    val totalCutMs: Long get() = normalizedCuts.sumOf { it.second - it.first }

    /** Maps a raw file/stream position (ms) to programme-time position (ms). */
    fun rawToProgrammeMs(rawMs: Long): Long {
        if (normalizedCuts.isEmpty() || rawMs <= 0L) return rawMs.coerceAtLeast(0L)
        var removed = 0L
        for ((s, e) in normalizedCuts) {
            if (rawMs <= s) break
            removed += minOf(rawMs, e) - s
        }
        return (rawMs - removed).coerceAtLeast(0L)
    }

    /**
     * Maps a programme-time position (ms) back to raw position (ms).
     * Seeking backward across a cut boundary (e.g. Nightstand -10s triple-tap) lands cleanly
     * in programme audio before the cut, never inside an ad or triggering Undo.
     */
    fun programmeToRawMs(programmeMs: Long): Long {
        var raw = programmeMs.coerceAtLeast(0L)
        if (normalizedCuts.isEmpty()) return raw
        for ((s, e) in normalizedCuts) {
            val cutLen = e - s
            if (raw >= s) {
                raw += cutLen
            } else {
                break
            }
        }
        return raw.coerceAtLeast(0L)
    }

    /** Returns the cut segment containing [rawMs], or null if [rawMs] is inside programme audio. */
    fun cutAtRaw(rawMs: Long): AdCutSegment? =
        cuts.firstOrNull { it.endMs > it.startMs && rawMs >= it.startMs && rawMs < it.endMs - 200L }

    /** True when the entire raw interval `[rawStartMs, rawEndMs)` lies inside active cuts. */
    fun isWhollyCut(rawStartMs: Long, rawEndMs: Long): Boolean {
        if (normalizedCuts.isEmpty()) return false
        val end = maxOf(rawStartMs, rawEndMs)
        if (end == rawStartMs) {
            // Zero-length point cue: half-open [s, e) so a cue at c.endMs stays visible.
            return normalizedCuts.any { (s, e) -> rawStartMs >= s && rawStartMs < e }
        }
        return normalizedCuts.any { (s, e) -> rawStartMs >= s && end <= e }
    }

    /** True when the raw interval `[rawStartMs, rawEndMs)` intersects any active cut. */
    fun intersectsCut(rawStartMs: Long, rawEndMs: Long): Boolean {
        if (normalizedCuts.isEmpty()) return false
        val end = maxOf(rawStartMs + 1L, rawEndMs)
        return normalizedCuts.any { (s, e) -> rawStartMs < e && end > s }
    }

    /**
     * Subtracts active cuts from a raw interval `[rawStartMs, rawEndMs)`, returning 0..N
     * non-empty surviving raw programme sub-intervals in ascending order.
     */
    fun clipRawInterval(rawStartMs: Long, rawEndMs: Long): List<Pair<Long, Long>> {
        val end = maxOf(rawStartMs, rawEndMs)
        if (end <= rawStartMs) {
            return if (normalizedCuts.any { (s, e) -> rawStartMs >= s && rawStartMs < e }) emptyList() else listOf(rawStartMs to rawStartMs)
        }
        if (normalizedCuts.isEmpty()) return listOf(rawStartMs to end)
        val out = mutableListOf<Pair<Long, Long>>()
        var cursor = rawStartMs
        for ((s, e) in normalizedCuts) {
            if (e <= cursor) continue
            if (s >= end) break
            if (s > cursor) {
                out += cursor to minOf(s, end)
            }
            cursor = maxOf(cursor, e)
            if (cursor >= end) break
        }
        if (cursor < end) {
            out += cursor to end
        }
        return out
    }

    companion object {
        val EMPTY = AdCutPlan()

        private const val LOCAL_ENVELOPE_SOURCE = "local"

        /**
         * Wraps a settled [EditMap] JSON string with the exact `(fileLength, fileMtime)` fingerprint
         * of [file] so local playback never applies an untied stream map or a map from a different file.
         */
        fun bindEditMapJsonToFile(rawEditMapJson: String, file: File): String {
            val inner = extractRawEditMapJson(rawEditMapJson) ?: rawEditMapJson
            val obj = JSONObject()
            obj.put("v", 2)
            obj.put("source", LOCAL_ENVELOPE_SOURCE)
            obj.put("fileLength", file.length())
            obj.put("fileMtime", file.lastModified())
            obj.put("editMap", JSONObject(inner))
            return obj.toString()
        }

        /**
         * Returns the inner raw `EditMap` JSON from either a raw `EditMap` payload or a local-file
         * envelope (`{"v":2,"source":"local","fileLength":...,"fileMtime":...,"editMap":{...}}`).
         */
        fun extractRawEditMapJson(editMapJson: String?): String? {
            if (editMapJson.isNullOrBlank()) return null
            val trimmed = editMapJson.trim()
            if (!trimmed.startsWith("{")) return null
            return runCatching {
                val obj = JSONObject(trimmed)
                val nested = obj.optJSONObject("editMap")
                if (nested != null) nested.toString() else trimmed
            }.getOrElse { trimmed }
        }

        /**
         * Extracts a final [dev.mandel.antennapod.adcut.EditMap] ONLY if [editMapJson] is explicitly
         * bound to [file]'s exact `(length, lastModified)` and marked `isFinal == true`.
         * Returns `null` for untied stream maps, partial maps, or maps belonging to a different file.
         */
        fun extractVerifiedLocalEditMap(
            editMapJson: String?,
            file: File,
        ): dev.mandel.antennapod.adcut.EditMap? {
            if (editMapJson.isNullOrBlank() || !file.exists() || file.length() <= 0L) return null
            return runCatching {
                val obj = JSONObject(editMapJson.trim())
                if (obj.optString("source") != LOCAL_ENVELOPE_SOURCE) return null
                val len = obj.optLong("fileLength", -1L)
                val mtime = obj.optLong("fileMtime", Long.MIN_VALUE)
                if (len != file.length() || mtime != file.lastModified()) return null
                val nested = obj.optJSONObject("editMap") ?: return null
                val map = dev.mandel.antennapod.adcut.EditMap.fromJson(nested.toString())
                if (map.isFinal) map else null
            }.getOrNull()
        }

        /** True when [editMapJson] is a local-file-bound envelope (vs an untied stream map). */
        fun isLocalBoundEditMapJson(editMapJson: String?): Boolean {
            if (editMapJson.isNullOrBlank()) return false
            return runCatching {
                val obj = JSONObject(editMapJson.trim())
                obj.optString("source") == LOCAL_ENVELOPE_SOURCE && obj.has("editMap")
            }.getOrDefault(false)
        }

        /** Parses a persisted `edit_map_json` string (raw or local-file-bound) into a pure [AdCutPlan]. */
        fun fromEditMapJson(editMapJson: String?, rawDurationMs: Long = 0L): AdCutPlan {
            val rawJson = extractRawEditMapJson(editMapJson) ?: return EMPTY
            return runCatching {
                val map = dev.mandel.antennapod.adcut.EditMap.fromJson(rawJson)
                val cuts = map.activeSpans.map { span ->
                    AdCutSegment(
                        startMs = span.startMs(),
                        endMs = span.endMs(),
                        label = span.rule ?: "Ad",
                        confidence = if (span.provisional) 0.7f else 1.0f,
                    )
                }
                val progDur = if (rawDurationMs > 0L) map.virtualDurationMs(rawDurationMs) else 0L
                AdCutPlan(
                    cuts = cuts,
                    rawDurationMs = rawDurationMs,
                    programmeDurationMs = progDur,
                    editMapJson = editMapJson,
                )
            }.getOrDefault(EMPTY)
        }
    }
}

/**
 * Plug-in boundary for shared `android/adcut` (`EpisodeStreamStore`, `StreamingMp3Analyzer`,
 * `IndexedMp3Extractor`, `UnsplicingTimeline`, `AdSkipController`, `CrossfadeAudioProcessor`,
 * `UserAgentChoiceInterceptor`).
 *
 * Upgraded in-place once `android/adcut` is extracted from `antennapod-adfree`.
 */
interface AdCutEngine {
    /** Optional AudioProcessor (e.g. `CrossfadeAudioProcessor`) added to the ExoPlayer audio sink. */
    fun createAudioProcessor(): AudioProcessor? = null

    /**
     * Prepares a MediaSource for either a local downloaded file or remote stream.
     * May perform a quick pre-roll probe and deliver an initial or updated [AdCutPlan] via [onPlanUpdated].
     */
    fun createMediaSource(
        context: Context,
        episode: Episode,
        feed: Feed? = null,
        prefs: EffectiveFeedPrefs,
        cachedEditMapJson: String?,
        dataSourceFactory: DataSource.Factory,
        onProbingChanged: (Boolean) -> Unit,
        onPlanUpdated: (AdCutPlan) -> Unit,
        onStageChanged: (PlaybackLoadStage) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        mediaItem: MediaItem? = null,
    ): MediaSource? = null

    /** Cancels any in-flight stream probe for [url] (or the currently active probe if null). */
    fun cancelActiveProbe(url: String? = null) {}

    /** Analyze a freshly downloaded raw audio file non-destructively and return its [AdCutPlan]. */
    fun analyzeDownloadedFile(
        file: File,
        episode: Episode,
        prefs: EffectiveFeedPrefs,
    ): AdCutPlan = AdCutPlan.EMPTY
}

/** Default pass-through implementation used until `android/adcut` is wired in. */
object PassthroughAdCutEngine : AdCutEngine
