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
    val totalCutMs: Long get() = cuts.sumOf { (it.endMs - it.startMs).coerceAtLeast(0L) }

    /** Maps a raw file/stream position (ms) to programme-time position (ms). */
    fun rawToProgrammeMs(rawMs: Long): Long {
        if (cuts.isEmpty() || rawMs <= 0L) return rawMs.coerceAtLeast(0L)
        var removed = 0L
        for (c in cuts) {
            if (rawMs <= c.startMs) break
            removed += minOf(rawMs, c.endMs) - c.startMs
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
        if (cuts.isEmpty()) return raw
        for (c in cuts) {
            val cutLen = (c.endMs - c.startMs).coerceAtLeast(0L)
            if (raw >= c.startMs) {
                raw += cutLen
            } else {
                break
            }
        }
        return raw.coerceAtLeast(0L)
    }

    /** Returns the cut segment containing [rawMs], or null if [rawMs] is inside programme audio. */
    fun cutAtRaw(rawMs: Long): AdCutSegment? =
        cuts.firstOrNull { rawMs >= it.startMs && rawMs < it.endMs - 200L }

    companion object {
        val EMPTY = AdCutPlan()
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
