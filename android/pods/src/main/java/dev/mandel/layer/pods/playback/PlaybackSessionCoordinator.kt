package dev.mandel.layer.pods.playback

import androidx.media3.common.Player
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PlaybackStateUi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/**
 * Ordered live loading stages surfaced in [PlaybackStateUi.statusText] between
 * tapping Play and audio reaching `Player.STATE_READY` + `isPlaying`.
 */
enum class PlaybackLoadStage(val statusText: String?) {
    IDLE(null),
    CHECKING_FEED("Checking for new episode…"),
    CONNECTING("Connecting…"),
    FETCHING_STREAM("Fetching stream…"),
    SCANNING_ADS("Scanning for ads…"),
    BUFFERING("Buffering…"),
    SEEKING("Seeking…"),
}

/** Where a parked episode waits: its saved position, or the top once played. */
internal val Episode.parkedStartMs: Long get() = if (played) 0L else positionMs.coerceAtLeast(0L)

/**
 * Pure, thread-safe playback state & request-cancellation coordinator shared between
 * `PodsControllerImpl`, `PodsPlaybackService`, `AdCutPlaybackEngine`, and `PodsForwardingPlayer`.
 *
 * Guarantees:
 * - **Immediate optimistic UI (<16 ms):** [beginPlayRequest] synchronously updates [state] on the
 *   calling thread with `isPlaying = true, isLoading = true, statusText = "Connecting…"` before
 *   any service startup, SQLite query, or HTTP request executes.
 * - **Instantaneous pause (<16 ms):** [pauseImmediately] synchronously increments the monotonic
 *   request sequence and flips [state] to `isPlaying = false, isBuffering = false, isLoading = false,
 *   statusText = null`. Every in-flight service intent, IO load, and ad-cut probe checks
 *   [isRequestActive] so audio can never start after Pause was tapped.
 * - **Truthful live loading progression:** [onLoadStage] advances `statusText` through
 *   `"Connecting…"` → `"Fetching stream…"` → `"Scanning for ads…"` → `"Buffering…"` → `null`.
 */
class PlaybackSessionCoordinator {

    private val _state = MutableStateFlow(PlaybackStateUi())
    val state: StateFlow<PlaybackStateUi> = _state.asStateFlow()

    private val requestSeq = AtomicLong(0L)
    private val lock = Any()

    @Volatile
    private var activeSeq: Long = 0L

    /** The play `seq` for which ExoPlayer has actually adopted `playWhenReady = true`. */
    @Volatile
    private var playerAdoptedPlaySeq: Long = 0L

    @Volatile
    private var desiredPlaying: Boolean = false

    @Volatile
    private var currentStage: PlaybackLoadStage = PlaybackLoadStage.IDLE

    fun currentSeq(): Long = requestSeq.get()

    /** True only if [seq] is still the latest request AND the user still wants playback active. */
    fun isRequestActive(seq: Long): Boolean =
        seq > 0L && seq == requestSeq.get() && desiredPlaying

    fun isDesiredPlaying(): Boolean = desiredPlaying

    /** True whenever tapping Play/Pause should immediately pause/cancel rather than start playback. */
    fun shouldToggleToPause(): Boolean {
        val s = _state.value
        return desiredPlaying || s.isPlaying || s.isLoading || s.isBuffering
    }

    /**
     * Begins a new play request synchronously on the calling thread, returning its monotonic token.
     */
    fun beginPlayRequest(
        episode: Episode?,
        feed: Feed?,
        chapters: List<Chapter>? = null,
        startPositionOverrideMs: Long? = null,
        alreadyReady: Boolean = false,
        initialStage: PlaybackLoadStage = PlaybackLoadStage.CONNECTING,
    ): Long = synchronized(lock) {
        val seq = requestSeq.incrementAndGet()
        activeSeq = seq
        playerAdoptedPlaySeq = if (alreadyReady) seq else 0L
        desiredPlaying = true
        val stage = if (alreadyReady) PlaybackLoadStage.IDLE else initialStage
        currentStage = stage

        _state.update { cur ->
            if (episode != null) {
                val sameEp = cur.episode?.mediaId == episode.mediaId
                val startPos = startPositionOverrideMs?.coerceAtLeast(0L)
                    ?: if (sameEp && cur.positionMs > 0L) cur.positionMs
                    else if (episode.played) 0L
                    else episode.positionMs.coerceAtLeast(0L)
                val dur = episode.effectiveDurationMs.takeIf { it > 0L }
                    ?: if (sameEp) cur.durationMs else 0L
                val resolvedFeed = feed ?: if (sameEp) cur.feed else null
                cur.copy(
                    episode = episode.copy(positionMs = startPos, programmeDurationMs = dur),
                    feed = resolvedFeed,
                    isPlaying = true,
                    isBuffering = !alreadyReady,
                    isLoading = !alreadyReady,
                    statusText = stage.statusText,
                    positionMs = startPos,
                    durationMs = dur,
                    chapters = chapters ?: if (sameEp) cur.chapters else emptyList(),
                    adCutCount = if (sameEp) maxOf(cur.adCutCount, episode.adCutCount) else episode.adCutCount,
                    adCutTotalMs = if (sameEp) maxOf(cur.adCutTotalMs, episode.adCutTotalMs) else episode.adCutTotalMs,
                    adCutSegments = if (sameEp) cur.adCutSegments else emptyList(),
                    canUndoAdSkip = false,
                    lastSkippedAdLabel = null,
                    error = null,
                )
            } else {
                val showChanged = feed != null && cur.feed?.id != feed.id && cur.episode?.feedId != feed.id
                cur.copy(
                    episode = if (showChanged) null else cur.episode,
                    feed = feed ?: cur.feed,
                    isPlaying = true,
                    isBuffering = !alreadyReady,
                    isLoading = !alreadyReady,
                    statusText = stage.statusText,
                    positionMs = if (showChanged) 0L else cur.positionMs,
                    durationMs = if (showChanged) 0L else cur.durationMs,
                    chapters = if (showChanged) emptyList() else cur.chapters,
                    error = null,
                )
            }
        }
        seq
    }

    /**
     * Publishes `"Checking for new episode…"` for [feed] while a bounded shortcut/widget refresh
     * is in flight, keeping the show's artwork and title visible immediately in the Player Deck.
     */
    fun onCheckingFeed(seq: Long, feed: Feed) = synchronized(lock) {
        if (!isRequestActive(seq)) return
        currentStage = PlaybackLoadStage.CHECKING_FEED
        _state.update { cur ->
            val showChanged = cur.feed?.id != feed.id && cur.episode?.feedId != feed.id
            cur.copy(
                episode = if (showChanged) null else cur.episode,
                feed = feed,
                isPlaying = true,
                isBuffering = true,
                isLoading = true,
                statusText = PlaybackLoadStage.CHECKING_FEED.statusText,
                positionMs = if (showChanged) 0L else cur.positionMs,
                durationMs = if (showChanged) 0L else cur.durationMs,
                chapters = if (showChanged) emptyList() else cur.chapters,
                error = null,
            )
        }
    }

    /**
     * Synchronously cancels any active play/connect/probe request and flips UI state to paused.
     */
    fun pauseImmediately(): Long = synchronized(lock) {
        val seq = requestSeq.incrementAndGet()
        activeSeq = seq
        playerAdoptedPlaySeq = 0L
        desiredPlaying = false
        currentStage = PlaybackLoadStage.IDLE
        _state.update { cur ->
            cur.copy(
                isPlaying = false,
                isBuffering = false,
                isLoading = false,
                statusText = null,
            )
        }
        seq
    }

    /** Called when an external MediaSession client (Bluetooth/notification/Auto) resumes playback. */
    fun onExternalPlay(): Long = synchronized(lock) {
        val seq = requestSeq.incrementAndGet()
        activeSeq = seq
        playerAdoptedPlaySeq = seq
        desiredPlaying = true
        val s = _state.value
        if (s.episode != null && !s.isPlaying) {
            _state.update { it.copy(isPlaying = true, error = null) }
        }
        seq
    }

    /** Called when an external MediaSession client (Bluetooth/notification/Auto) pauses playback. */
    fun onExternalPause(): Long = pauseImmediately()

    /**
     * Hydrates paused episode metadata (e.g. `onPlaybackResumption(isForPlayback = false)` or
     * `prepareFromMediaId`) WITHOUT marking playback as desired/playing.
     */
    fun onMetadataHydrated(
        episode: Episode,
        feed: Feed?,
        chapters: List<Chapter> = emptyList(),
        startPositionOverrideMs: Long? = null,
    ) = synchronized(lock) {
        if (desiredPlaying) return
        val pos = startPositionOverrideMs?.coerceAtLeast(0L)
            ?: if (episode.played) 0L else episode.positionMs.coerceAtLeast(0L)
        val dur = episode.effectiveDurationMs
        _state.update { cur ->
            cur.copy(
                episode = episode.copy(positionMs = pos, programmeDurationMs = dur),
                feed = feed ?: cur.feed,
                isPlaying = false,
                isBuffering = false,
                isLoading = false,
                statusText = null,
                positionMs = pos,
                durationMs = dur,
                chapters = chapters,
                adCutCount = episode.adCutCount,
                adCutTotalMs = episode.adCutTotalMs,
                error = null,
            )
        }
    }

    /**
     * Applies newer remote Layer progress to the paused UI state when this device is NOT actively
     * playing [mediaId] (P2). Never moves the playhead while playback is active or requested.
     */
    fun applyRemoteProgressIfPaused(
        mediaId: String,
        positionMs: Long,
        played: Boolean,
        playedAt: Long,
        programmeDurationMs: Long = 0L,
    ): Boolean = synchronized(lock) {
        if (desiredPlaying) return false
        val cur = _state.value
        val ep = cur.episode ?: return false
        if (ep.mediaId != mediaId || cur.isPlaying) return false
        if (playedAt > 0L && ep.playedAt > playedAt) return false
        val effectivePos = if (played) 0L else positionMs.coerceAtLeast(0L)
        val effectiveDur = if (programmeDurationMs > 0L) programmeDurationMs else cur.durationMs
        _state.value = cur.copy(
            episode = ep.copy(
                positionMs = effectivePos,
                played = played,
                playedAt = maxOf(ep.playedAt, playedAt),
                completedAt = if (played) maxOf(ep.completedAt, playedAt) else 0L,
                programmeDurationMs = if (programmeDurationMs > 0L) programmeDurationMs else ep.programmeDurationMs,
            ),
            positionMs = effectivePos,
            rawPositionMs = effectivePos,
            durationMs = effectiveDur,
        )
        true
    }

    /**
     * Syncs local Mark Played / Mark Unplayed / Undo onto the currently loaded episode while paused
     * without disturbing the playhead or active playback.
     */
    fun syncPausedPlayedState(
        mediaId: String,
        played: Boolean,
        playedAt: Long,
        completedAt: Long,
    ): Boolean = synchronized(lock) {
        if (desiredPlaying) return false
        val cur = _state.value
        val ep = cur.episode ?: return false
        if (ep.mediaId != mediaId || cur.isPlaying) return false
        _state.value = cur.copy(
            episode = ep.copy(
                played = played,
                playedAt = playedAt,
                completedAt = completedAt,
            ),
        )
        true
    }

    /** Advances live loading status text if [seq] is still active (or updates SEEKING even when paused). */
    fun onLoadStage(seq: Long, stage: PlaybackLoadStage) = synchronized(lock) {
        if (stage == PlaybackLoadStage.SEEKING) {
            if (seq != activeSeq) return
            currentStage = stage
            _state.update { cur ->
                cur.copy(
                    isBuffering = true,
                    isLoading = true,
                    statusText = stage.statusText,
                    error = null,
                )
            }
            return
        }
        if (stage == PlaybackLoadStage.IDLE && currentStage == PlaybackLoadStage.SEEKING) {
            if (seq != activeSeq) return
            currentStage = PlaybackLoadStage.IDLE
            _state.update { cur ->
                cur.copy(
                    isBuffering = false,
                    isLoading = false,
                    statusText = null,
                )
            }
            return
        }
        if (!isRequestActive(seq)) return
        currentStage = stage
        val loading = stage != PlaybackLoadStage.IDLE
        _state.update { cur ->
            cur.copy(
                isPlaying = true,
                isBuffering = loading,
                isLoading = loading,
                statusText = stage.statusText,
                error = null,
            )
        }
    }

    /** Publishes a cleanly paused state when [PodsPlaybackService] is destroyed (H9/H10). */
    fun onServiceDestroyed() = synchronized(lock) {
        requestSeq.incrementAndGet()
        activeSeq = requestSeq.get()
        playerAdoptedPlaySeq = 0L
        desiredPlaying = false
        currentStage = PlaybackLoadStage.IDLE
        _state.update { cur ->
            cur.copy(
                isPlaying = false,
                isBuffering = false,
                isLoading = false,
                statusText = null,
            )
        }
    }

    /** Dismisses the mini-player and clears the current episode while keeping preferred playback speed (P9). */
    fun clearSession(): Long = synchronized(lock) {
        val seq = requestSeq.incrementAndGet()
        activeSeq = seq
        playerAdoptedPlaySeq = 0L
        desiredPlaying = false
        currentStage = PlaybackLoadStage.IDLE
        val speed = _state.value.speed
        _state.value = PlaybackStateUi(speed = speed)
        seq
    }

    /**
     * Parks [episode] on the deck in a cleanly paused state (no autoplay, no loading spinner).
     * Atomically clears [desiredPlaying] and bumps [activeSeq] so stale in-flight callbacks from a
     * finished or dismissed episode can never overwrite the parked episode.
     */
    fun parkEpisodePaused(
        episode: Episode,
        feed: Feed?,
        chapters: List<Chapter> = emptyList(),
        startPositionOverrideMs: Long? = null,
    ): Long = synchronized(lock) {
        val seq = requestSeq.incrementAndGet()
        activeSeq = seq
        playerAdoptedPlaySeq = 0L
        desiredPlaying = false
        currentStage = PlaybackLoadStage.IDLE
        val pos = startPositionOverrideMs?.coerceAtLeast(0L) ?: episode.parkedStartMs
        val dur = episode.effectiveDurationMs
        val cur = _state.value
        _state.value = PlaybackStateUi(
            episode = episode.copy(positionMs = pos, programmeDurationMs = dur),
            feed = feed,
            isPlaying = false,
            isBuffering = false,
            isLoading = false,
            statusText = null,
            positionMs = pos,
            rawPositionMs = pos,
            durationMs = dur,
            speed = cur.speed,
            isSpeedCustomForShow = cur.isSpeedCustomForShow,
            sleepTimerRemainingMs = null,
            chapters = chapters,
            adCutCount = episode.adCutCount,
            adCutTotalMs = episode.adCutTotalMs,
            error = null,
        )
        seq
    }

    /**
     * Fills in what SQLite knows about an episode just parked by [parkEpisodePaused] as [parked]:
     * chapters, and newer progress unless the user already moved the playhead. False once anything
     * else (play, pause, another episode) has superseded [seq].
     */
    fun refreshParked(seq: Long, parked: Episode, fresh: Episode, chapters: List<Chapter>): Boolean = synchronized(lock) {
        val cur = _state.value
        if (desiredPlaying || seq != activeSeq || cur.episode?.mediaId != fresh.mediaId) return false
        val pos = if (cur.positionMs == parked.parkedStartMs) fresh.parkedStartMs else cur.positionMs
        val dur = fresh.effectiveDurationMs
        _state.value = cur.copy(
            episode = fresh.copy(positionMs = pos, programmeDurationMs = dur),
            positionMs = pos,
            rawPositionMs = pos,
            durationMs = dur,
            chapters = chapters,
            adCutCount = fresh.adCutCount,
            adCutTotalMs = fresh.adCutTotalMs,
        )
        true
    }

    fun patchStar(episode: Episode) = synchronized(lock) {
        _state.update { cur ->
            val current = cur.episode ?: return@update cur
            val merged = current.withLatestStar(episode)
            if (merged === current) cur else cur.copy(episode = merged)
        }
    }

    /** Optimistically updates playback speed synchronously (works even when service is dead — H10). */
    fun applyOptimisticSpeed(speed: Float, isCustomForShow: Boolean? = null) = synchronized(lock) {
        val clamped = dev.mandel.layer.pods.model.ShowDefaults.clampSpeed(speed)
        _state.update { cur ->
            cur.copy(
                speed = clamped,
                isSpeedCustomForShow = isCustomForShow ?: cur.isSpeedCustomForShow,
            )
        }
    }

    /** Optimistically updates sleep timer synchronously (works even when service is dead — H10). */
    fun applyOptimisticSleepTimer(minutes: Int?) = synchronized(lock) {
        _state.update { cur ->
            when {
                minutes == null || minutes <= 0 -> cur.copy(sleepTimerRemainingMs = null)
                else -> cur.copy(sleepTimerRemainingMs = minutes * 60_000L)
            }
        }
    }

    /** Fills in episode/feed/chapters resolved off-thread if [seq] is still active. */
    fun onEpisodeResolved(
        seq: Long,
        episode: Episode,
        feed: Feed?,
        chapters: List<Chapter>,
        startPositionOverrideMs: Long? = null,
    ) = synchronized(lock) {
        if (!isRequestActive(seq)) return
        _state.update { cur ->
            val sameEp = cur.episode?.mediaId == episode.mediaId
            val pos = startPositionOverrideMs?.coerceAtLeast(0L)
                ?: if (sameEp && cur.positionMs > 0L) cur.positionMs
                else if (episode.played) 0L
                else episode.positionMs.coerceAtLeast(0L)
            val dur = episode.effectiveDurationMs.takeIf { it > 0L }
                ?: if (sameEp) cur.durationMs else 0L
            val loading = currentStage != PlaybackLoadStage.IDLE
            cur.copy(
                episode = episode.copy(positionMs = pos, programmeDurationMs = dur),
                feed = feed ?: cur.feed,
                isPlaying = true,
                isBuffering = loading,
                isLoading = loading,
                statusText = currentStage.statusText,
                positionMs = pos,
                durationMs = dur,
                chapters = chapters,
                adCutCount = maxOf(cur.adCutCount, episode.adCutCount),
                adCutTotalMs = maxOf(cur.adCutTotalMs, episode.adCutTotalMs),
                error = null,
            )
        }
    }

    /** Optimistically reflects a user seek/skip immediately on the calling thread. */
    fun applyOptimisticPosition(positionMs: Long) = synchronized(lock) {
        val clamped = positionMs.coerceAtLeast(0L)
        _state.update { cur ->
            val dur = cur.durationMs
            val target = if (dur > 0L) clamped.coerceAtMost(dur) else clamped
            val rawTarget = if (cur.adCutSegments.isNotEmpty()) {
                AdCutPlan(cuts = cur.adCutSegments, rawDurationMs = cur.episode?.durationMs ?: 0L)
                    .programmeToRawMs(target)
            } else {
                target
            }
            cur.copy(
                positionMs = target,
                rawPositionMs = rawTarget,
                episode = cur.episode?.copy(positionMs = target),
            )
        }
    }

    /**
     * Reconciles a service-side ExoPlayer snapshot with the coordinator's monotonic [activeSeq]
     * and [desiredPlaying] intent. Stale callbacks from superseded/cancelled requests are dropped
     * so UI never flickers back to Playing or Connecting after an instant Pause or episode switch.
     */
    fun updateFromService(
        seq: Long,
        snapshot: PlaybackStateUi,
        playerPlayWhenReady: Boolean,
        playerIsPlaying: Boolean,
        playerPlaybackState: Int,
        probingPreRoll: Boolean,
        loadStage: PlaybackLoadStage,
    ) = synchronized(lock) {
        if (seq != activeSeq) {
            // A newer user action (pause or another play) superseded this callback.
            if (!desiredPlaying) {
                // Keep UI strictly paused; only refresh position/metadata if same episode.
                val cur = _state.value
                if (cur.episode != null && snapshot.episode?.mediaId == cur.episode.mediaId) {
                    _state.value = snapshot.copy(
                        isPlaying = false,
                        isBuffering = false,
                        isLoading = false,
                        statusText = null,
                        error = null,
                    )
                }
            }
            return
        }

        if (snapshot.error != null) {
            desiredPlaying = false
            currentStage = PlaybackLoadStage.IDLE
            _state.value = snapshot.copy(
                isPlaying = false,
                isBuffering = false,
                isLoading = false,
                statusText = null,
            )
            return
        }

        if (playerPlaybackState == Player.STATE_ENDED) {
            desiredPlaying = false
            currentStage = PlaybackLoadStage.IDLE
            _state.value = snapshot.copy(
                isPlaying = false,
                isBuffering = false,
                isLoading = false,
                statusText = null,
            )
            return
        }

        if (playerPlayWhenReady) {
            playerAdoptedPlaySeq = seq
        }

        if (!desiredPlaying || !playerPlayWhenReady) {
            if (desiredPlaying && !playerPlayWhenReady && playerAdoptedPlaySeq != seq) {
                // Cold-start / prepare startup window: ExoPlayer has NOT yet adopted
                // playWhenReady=true for this request (e.g., onCreate/STATE_IDLE/prepare()
                // callback fired before playWhenReady=true). NEVER cancel desiredPlaying or
                // wipe the optimistic connecting/loading UI!
                _state.update { cur ->
                    val mergedEp = snapshot.episode ?: cur.episode
                    val mergedFeed = snapshot.feed ?: cur.feed
                    cur.copy(
                        episode = mergedEp,
                        feed = mergedFeed,
                        speed = snapshot.speed,
                        sleepTimerRemainingMs = snapshot.sleepTimerRemainingMs ?: cur.sleepTimerRemainingMs,
                    )
                }
                return
            }
            if (!playerPlayWhenReady) {
                desiredPlaying = false
            }
            currentStage = PlaybackLoadStage.IDLE
            val cur = _state.value
            _state.value = snapshot.copy(
                episode = snapshot.episode ?: cur.episode,
                feed = snapshot.feed ?: cur.feed,
                isPlaying = false,
                isBuffering = false,
                isLoading = false,
                statusText = null,
            )
            return
        }

        if (playerIsPlaying && playerPlaybackState == Player.STATE_READY && !probingPreRoll) {
            currentStage = PlaybackLoadStage.IDLE
            _state.value = snapshot.copy(
                isPlaying = true,
                isBuffering = false,
                isLoading = false,
                statusText = null,
            )
            return
        }

        // User wants playback and player is still connecting, fetching, scanning ads, or buffering.
        val effectiveStage = when {
            loadStage != PlaybackLoadStage.IDLE -> loadStage
            probingPreRoll -> PlaybackLoadStage.SCANNING_ADS
            playerPlaybackState == Player.STATE_BUFFERING -> PlaybackLoadStage.BUFFERING
            currentStage != PlaybackLoadStage.IDLE -> currentStage
            else -> PlaybackLoadStage.CONNECTING
        }
        currentStage = effectiveStage
        val cur = _state.value
        _state.value = snapshot.copy(
            episode = snapshot.episode ?: cur.episode,
            feed = snapshot.feed ?: cur.feed,
            isPlaying = true,
            isBuffering = true,
            isLoading = true,
            statusText = effectiveStage.statusText,
        )
    }
}
