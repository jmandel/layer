package dev.mandel.layer.pods.playback

import androidx.media3.common.C
import dev.mandel.layer.pods.model.Episode

/**
 * Pure, JVM-testable persistence & power-hygiene policy for [PodsPlaybackService]:
 * - During continuous playback, writes progress ONLY to local SQLite every
 *   [localSaveIntervalMs] (default 20 s) — ZERO Layer IPC or radio wakeups while playing.
 * - Pushes ONLY the single changed episode to Layer when playback stops (pause, episode
 *   completion, track switch, service teardown, or seek while paused).
 * - Deduplicates identical back-to-back Layer pushes (e.g. `pauseImmediately` followed
 *   immediately by `onIsPlayingChanged(false)` at the same position).
 */
internal class PlaybackPersistenceTracker(
    private val localSaveIntervalMs: Long = DEFAULT_LOCAL_SAVE_INTERVAL_MS,
) {
    data class Decision(
        val saveLocal: Boolean,
        val pushLayer: Boolean,
    )

    private data class PushedKey(
        val feedId: String,
        val episodeId: String,
        val positionMs: Long,
        val played: Boolean,
    )

    private var lastLocalSaveAtMs: Long = UNSET
    private var lastPushedKey: PushedKey? = null

    /** Resets local save cadence when a new episode starts playing. */
    fun onEpisodeStarted(nowMs: Long) {
        lastLocalSaveAtMs = nowMs
    }

    /**
     * Evaluates whether this tick or boundary event should write local SQLite and/or
     * push the single episode to Layer.
     *
     * @param force Write local SQLite immediately regardless of [localSaveIntervalMs].
     * @param pushToLayer Push the single episode to Layer (true ONLY on pause, completion,
     *   track switch, service teardown, or seek while paused — never on continuous playback ticks).
     */
    fun evaluate(
        episode: Episode,
        nowMs: Long,
        force: Boolean,
        pushToLayer: Boolean = force,
    ): Decision {
        val dueLocal = force || lastLocalSaveAtMs == UNSET || (nowMs - lastLocalSaveAtMs >= localSaveIntervalMs)
        if (!dueLocal && !pushToLayer) {
            return Decision(saveLocal = false, pushLayer = false)
        }
        if (dueLocal) {
            lastLocalSaveAtMs = nowMs
        }
        val key = PushedKey(episode.feedId, episode.id, episode.positionMs, episode.played)
        val shouldPushLayer = pushToLayer && (key != lastPushedKey)
        if (shouldPushLayer) {
            lastPushedKey = key
        }
        return Decision(saveLocal = dueLocal || pushToLayer, pushLayer = shouldPushLayer)
    }

    companion object {
        private const val UNSET = Long.MIN_VALUE
        const val DEFAULT_LOCAL_SAVE_INTERVAL_MS = 45_000L
        const val IDLE_STOP_DELAY_MS = 15 * 60_000L

        /**
         * Local downloaded files only need a CPU wake lock (`WAKE_MODE_LOCAL`), never a
         * `WifiLock`. Remote streams use `WAKE_MODE_NETWORK`.
         */
        fun wakeModeForSource(isLocalFile: Boolean): Int =
            if (isLocalFile) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK
    }
}
