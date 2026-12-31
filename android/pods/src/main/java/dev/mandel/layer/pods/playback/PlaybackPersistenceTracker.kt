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
    private var heldMediaId: String? = null

    /** Resets local save cadence when a new episode starts playing. */
    fun onEpisodeStarted(nowMs: Long) {
        lastLocalSaveAtMs = nowMs
        heldMediaId = null
    }

    /**
     * The user marked the paused [mediaId] played or unplayed (or undid it): that record stands, so the
     * parked playhead must not be persisted over it (idle stop, teardown, episode switch) and flip it back.
     */
    fun holdPlayedState(mediaId: String) {
        heldMediaId = mediaId
    }

    /** Playback moved on (resumed, or scrubbed while unplayed): the playhead is worth saving again. */
    fun releasePlayedState() {
        heldMediaId = null
    }

    fun isPlayedStateHeld(mediaId: String): Boolean = heldMediaId == mediaId

    /** Records remotely synced state so a later idle/teardown persist does not echo it back to Layer. */
    fun recordSyncedState(episode: Episode) {
        lastPushedKey = PushedKey(episode.feedId, episode.id, episode.positionMs, episode.played)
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
        const val REPLAY_CLEAR_PLAYED_THRESHOLD_MS = 5_000L

        /**
         * True only when ExoPlayer currently holds a loaded `MediaItem` matching [currentEpisode].
         * Prevents metadata-only resumption cards (`onPlaybackResumption(isForPlayback = false)`)
         * from overwriting saved progress with `0` on service teardown (P1).
         */
        fun hasLoadedEpisodeInPlayer(
            currentEpisode: Episode?,
            playerMediaId: String?,
            playerMediaItemCount: Int,
        ): Boolean {
            val ep = currentEpisode ?: return false
            if (playerMediaItemCount <= 0 || playerMediaId.isNullOrBlank()) return false
            return playerMediaId == ep.mediaId || playerMediaId == ep.id
        }

        /**
         * True when replaying a previously finished episode has advanced past
         * [REPLAY_CLEAR_PLAYED_THRESHOLD_MS] and is not parked in the tail (`isNearEnd`),
         * so `played` should be cleared to `false` and replay progress persisted/resumed (P6).
         */
        fun shouldClearPlayedOnReplay(
            episode: Episode,
            positionMs: Long,
            durationMs: Long,
        ): Boolean {
            if (!episode.played) return false
            if (positionMs < REPLAY_CLEAR_PLAYED_THRESHOLD_MS) return false
            if (durationMs > 0L && positionMs >= durationMs) return false
            val probe = episode.copy(
                played = false,
                positionMs = positionMs,
                programmeDurationMs = if (durationMs > 0L) durationMs else episode.programmeDurationMs,
            )
            return !probe.isNearEnd
        }

        /**
         * Local downloaded files only need a CPU wake lock (`WAKE_MODE_LOCAL`), never a
         * `WifiLock`. Remote streams use `WAKE_MODE_NETWORK`.
         */
        fun wakeModeForSource(isLocalFile: Boolean): Int =
            if (isLocalFile) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK
    }
}
