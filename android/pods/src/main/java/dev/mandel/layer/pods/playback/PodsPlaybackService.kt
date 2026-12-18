package dev.mandel.layer.pods.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.mandel.adcut.media3.AdSkipController
import dev.mandel.adcut.media3.CrossfadeAudioProcessor
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.model.AdCutSegment
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PlaybackStateUi
import dev.mandel.layer.pods.refresh.RefreshEngine
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.Executors

/**
 * First-class Media3 `MediaLibraryService` implementing:
 * - Full Nightstand & Android Auto browse tree (`"subscriptions"`, `"recent"`, `"queue"`, `"feed:<id>"`)
 *   with `pageSize=100`, `dev.mandel.antennapod.{PLAYED,POSITION_MS,DURATION_MS}`, and Android Auto
 *   `COMPLETION_STATUS` / `COMPLETION_PERCENTAGE` extras.
 * - Exact `METADATA_KEY_ALBUM` = show title (`albumTitle` + `artist`), settled programme `DURATION_MS`,
 *   `STATE_BUFFERING` during pre-roll probe, projecting `ForwardingPlayer` (`-10s` triple-tap safe),
 *   and `STATE_STOPPED` with metadata preserved on `STATE_ENDED`.
 * - Unified non-destructive ad-unsplicing for both streams and downloaded files via [AdCutEngine].
 */
@OptIn(UnstableApi::class)
class PodsPlaybackService : MediaLibraryService() {

    private lateinit var app: PodsApp
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var forwardingPlayer: PodsForwardingPlayer
    private var adSkipController: AdSkipController? = null
    private var mediaLibrarySession: MediaLibrarySession? = null

    private val main = Handler(Looper.getMainLooper())
    private val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "pods-playback-io") }
    private val coordinator: PlaybackSessionCoordinator get() = app.controllerImpl.playbackCoordinator

    private var currentEpisode: Episode? = null
    private var currentFeed: Feed? = null
    private var currentChapters: List<Chapter> = emptyList()
    private var currentPlan: AdCutPlan = AdCutPlan.EMPTY
    private var activePlaySeq: Long = 0L
    private var loadStage: PlaybackLoadStage = PlaybackLoadStage.IDLE
    private var episodeReachedReady: Boolean = false
    private var undoBypassCut: AdCutSegment? = null
    private var lastSkippedCut: AdCutSegment? = null
    private var lastSkippedAtMs: Long = 0L
    private var sleepEndAtMs: Long? = null
    private var sleepAtEndOfEpisode: Boolean = false
    private var lastSavedAtMs: Long = 0L

    private val tickRunnable = object : Runnable {
        override fun run() {
            onPlaybackTick()
            if (::exoPlayer.isInitialized && (exoPlayer.isPlaying || sleepEndAtMs != null)) {
                main.postDelayed(this, TICK_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = applicationContext as PodsApp
        instance = this

        val adProcessor = app.adCutEngine.createAudioProcessor()
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                val builder = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                if (adProcessor != null) {
                    builder.setAudioProcessors(arrayOf(adProcessor))
                }
                return builder.build()
            }
        }

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(audioAttrs, /* handleAudioFocus= */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        exoPlayer.playbackParameters = PlaybackParameters(app.localPrefs.playbackSpeed)
        app.controllerImpl.consumePendingSleepTimer()?.let { pendingMinutes ->
            when {
                pendingMinutes < 0 -> {
                    sleepEndAtMs = null
                    sleepAtEndOfEpisode = true
                }
                pendingMinutes > 0 -> {
                    sleepAtEndOfEpisode = false
                    sleepEndAtMs = System.currentTimeMillis() + pendingMinutes * 60_000L
                }
            }
        }

        val skipCtrl = AdSkipController(exoPlayer, adProcessor as? CrossfadeAudioProcessor).apply {
            setSkipListener { span ->
                main.post {
                    lastSkippedCut = AdCutSegment(span.startMs(), span.endMs(), span.rule ?: "Ad", if (span.provisional) 0.7f else 1f)
                    lastSkippedAtMs = System.currentTimeMillis()
                    publishUiState()
                }
            }
            setEditMapChangeListener { editMap ->
                main.post {
                    val ep = currentEpisode ?: return@post
                    val rawDur = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: ep.durationMs
                    applyAdCutPlan(ep, AdCutPlaybackEngine.editMapToPlan(editMap, rawDur))
                }
            }
        }
        adSkipController = skipCtrl
        (app.adCutEngine as? AdCutPlaybackEngine)?.attachSkipController(skipCtrl) { _, plan ->
            currentEpisode?.let { ep -> applyAdCutPlan(ep, plan) }
        }

        forwardingPlayer = PodsForwardingPlayer(
            player = exoPlayer,
            adSkipController = skipCtrl,
            onExternalMediaItemSelected = { mediaId, startPositionMs ->
                val overridePos = if (startPositionMs != C.TIME_UNSET && startPositionMs >= 0L) startPositionMs else null
                val seq = coordinator.beginPlayRequest(episode = null, feed = null, startPositionOverrideMs = overridePos)
                playMediaIdAsync(mediaId, seq, overridePos)
                true
            },
            onExternalPlay = {
                if (!coordinator.isDesiredPlaying()) {
                    activePlaySeq = coordinator.onExternalPlay()
                }
            },
            onExternalPause = {
                if (coordinator.isDesiredPlaying() || exoPlayer.playWhenReady || exoPlayer.isPlaying) {
                    activePlaySeq = coordinator.onExternalPause()
                    loadStage = PlaybackLoadStage.IDLE
                    playingMediaIdSnapshot = null
                    forwardingPlayer.probingPreRoll = false
                    if (!episodeReachedReady) {
                        exoPlayer.stop()
                        app.adCutEngine.cancelActiveProbe(currentEpisode?.mediaUrl)
                    }
                }
            },
        )

        exoPlayer.addListener(playerListener)

        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            Intent().setClassName(this, "dev.mandel.layer.pods.ui.MainActivity"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, forwardingPlayer, libraryCallback)
            .setSessionActivity(sessionActivity)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaLibrarySession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedFg = intent?.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false) == true
        if (startedFg) {
            enterForegroundImmediately()
        }
        when (intent?.action) {
            PlayTarget.ACTION_PLAY_TARGET -> {
                val target = PlayTarget.decode(intent.getStringExtra(PlayTarget.EXTRA_TARGET))
                val seqExtra = intent.getLongExtra(EXTRA_PLAY_SEQ, 0L)
                val startPos = intent.getLongExtra(EXTRA_START_POSITION_MS, -1L).takeIf { it >= 0L }
                if (seqExtra > 0L && !coordinator.isRequestActive(seqExtra)) {
                    // User tapped Pause before this service intent even arrived: never start audio!
                    if (startedFg) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                    if (!::exoPlayer.isInitialized || !exoPlayer.isPlaying) {
                        stopSelf(startId)
                    }
                    return START_NOT_STICKY
                }
                if (target != null) {
                    val effectiveSeq = if (seqExtra > 0L) seqExtra else coordinator.beginPlayRequest(null, null, startPositionOverrideMs = startPos)
                    playTarget(target, effectiveSeq, startPos)
                }
            }
            PlayTarget.ACTION_PLAY -> {
                app.controllerImpl.resumeOrPlay(preferForegroundService = startedFg)
            }
            PlayTarget.ACTION_PAUSE -> {
                if (startedFg) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                pauseImmediately()
            }
            PlayTarget.ACTION_TOGGLE_PLAY -> {
                if (startedFg && coordinator.shouldToggleToPause()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                app.controllerImpl.togglePlayPause()
            }
            PlayTarget.ACTION_SKIP_FORWARD -> skipForward(30_000L)
            PlayTarget.ACTION_SKIP_BACKWARD -> skipBackward(10_000L)
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun enterForegroundImmediately() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(BOOTSTRAP_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(BOOTSTRAP_CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notif = NotificationCompat.Builder(this, BOOTSTRAP_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Pods")
            .setContentText("Starting playback…")
            .setSilent(true)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(BOOTSTRAP_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(BOOTSTRAP_NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        persistCurrentPosition(force = true)
        main.removeCallbacksAndMessages(null)
        playingMediaIdSnapshot = null
        loadedMediaIdSnapshot = null
        playingLocalPathSnapshot = null
        app.adCutEngine.cancelActiveProbe(null)
        (app.adCutEngine as? AdCutPlaybackEngine)?.attachSkipController(null, null)
        adSkipController?.clear()
        adSkipController = null
        mediaLibrarySession?.release()
        mediaLibrarySession = null
        exoPlayer.removeListener(playerListener)
        exoPlayer.release()
        ioExec.shutdown()
        if (instance === this) instance = null
        coordinator.onServiceDestroyed()
        runCatching {
            sendBroadcast(Intent(PlayTarget.ACTION_WIDGETS_CHANGED).setPackage(packageName))
        }
        super.onDestroy()
    }

    private inline fun runOnMainImmediate(crossinline action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.postAtFrontOfQueue { action() }
    }

    // -------------------------------------------------------------------------
    // Public commands invoked by PodsControllerImpl & PlayTargetReceiver
    // -------------------------------------------------------------------------

    fun isReadyToResumeImmediately(mediaId: String?): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        if (!::exoPlayer.isInitialized || !::forwardingPlayer.isInitialized) return false
        val ep = currentEpisode ?: return false
        if (mediaId != null && ep.mediaId != mediaId) return false
        return episodeReachedReady &&
            exoPlayer.mediaItemCount > 0 &&
            exoPlayer.playbackState == Player.STATE_READY &&
            !forwardingPlayer.probingPreRoll
    }

    /**
     * Synchronously pauses ExoPlayer on the main thread (zero Intent/coroutine hop) and
     * cancels any in-flight connect/ad-cut probe if the episode hasn't reached STATE_READY yet.
     */
    fun pauseImmediately(seq: Long = coordinator.pauseImmediately()) = runOnMainImmediate {
        activePlaySeq = seq
        loadStage = PlaybackLoadStage.IDLE
        playingMediaIdSnapshot = null
        if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.probingPreRoll = false
        }
        if (::exoPlayer.isInitialized) {
            exoPlayer.playWhenReady = false
            exoPlayer.pause()
            if (!episodeReachedReady) {
                exoPlayer.stop()
                app.adCutEngine.cancelActiveProbe(currentEpisode?.mediaUrl)
            }
        }
        persistCurrentPosition(force = true)
        publishUiState()
    }

    /** Synchronously resumes a ready episode on the main thread (or restarts if stopped). */
    fun resumeImmediately(seq: Long, seekPositionMs: Long? = null) = runOnMainImmediate {
        if (!coordinator.isRequestActive(seq)) return@runOnMainImmediate
        activePlaySeq = seq
        if (!::exoPlayer.isInitialized) return@runOnMainImmediate
        val ep = currentEpisode
        if (episodeReachedReady && exoPlayer.mediaItemCount > 0 && exoPlayer.playbackState == Player.STATE_READY) {
            loadStage = PlaybackLoadStage.IDLE
            if (seekPositionMs != null && seekPositionMs >= 0L) {
                undoBypassCut = null
                forwardingPlayer.seekTo(seekPositionMs)
            }
            exoPlayer.playWhenReady = true
            exoPlayer.play()
            publishUiState()
            scheduleTick()
        } else if (ep != null) {
            playTarget(PlayTarget.SpecificEpisode(ep.feedId, ep.id), seq, seekPositionMs)
        } else {
            playTarget(PlayTarget.Resume, seq, seekPositionMs)
        }
    }

    fun playTarget(target: PlayTarget, seq: Long = coordinator.beginPlayRequest(null, null), startPositionOverrideMs: Long? = null) {
        if (!coordinator.isRequestActive(seq)) return
        // Immediately stop any previous probe/audio so switching episodes mid-probe feels instantaneous
        runOnMainImmediate {
            if (!coordinator.isRequestActive(seq)) return@runOnMainImmediate
            activePlaySeq = seq
            loadStage = PlaybackLoadStage.CONNECTING
            if (::exoPlayer.isInitialized && !episodeReachedReady && exoPlayer.playbackState != Player.STATE_IDLE) {
                exoPlayer.playWhenReady = false
                exoPlayer.stop()
                app.adCutEngine.cancelActiveProbe(currentEpisode?.mediaUrl)
            }
        }
        ioExec.execute {
            if (!coordinator.isRequestActive(seq)) return@execute
            val ep = resolveTargetEpisode(target)
            if (ep == null) {
                Log.w(TAG, "No playable episode resolved for target $target")
                main.post {
                    if (activePlaySeq == seq && coordinator.isRequestActive(seq)) {
                        coordinator.pauseImmediately()
                    }
                }
                return@execute
            }
            prepareResolvedEpisodeAsync(ep, seq, startPositionOverrideMs)
        }
    }

    fun playEpisode(
        feedId: String,
        episodeId: String,
        seq: Long = coordinator.beginPlayRequest(null, null),
        startPositionOverrideMs: Long? = null,
    ) {
        playTarget(PlayTarget.SpecificEpisode(feedId, episodeId), seq, startPositionOverrideMs)
    }

    private fun playMediaIdAsync(mediaId: String, seq: Long, startPositionOverrideMs: Long?) {
        ioExec.execute {
            if (!coordinator.isRequestActive(seq)) return@execute
            val ep = app.repo.getEpisodeByMediaId(mediaId) ?: return@execute
            prepareResolvedEpisodeAsync(ep, seq, startPositionOverrideMs)
        }
    }

    private fun prepareResolvedEpisodeAsync(ep: Episode, seq: Long, startPositionOverrideMs: Long?) {
        if (!coordinator.isRequestActive(seq)) return
        val feed = app.repo.getFeed(ep.feedId)
        val prefs = app.repo.getFeedPrefs(ep.feedId)
        val cachedEditMap = app.repo.getEditMapJson(ep.feedId, ep.id)
        val chapters = app.repo.getChapters(ep.feedId, ep.id)
        if (!coordinator.isRequestActive(seq)) return
        coordinator.onEpisodeResolved(seq, ep, feed, chapters, startPositionOverrideMs)
        main.post {
            if (!coordinator.isRequestActive(seq)) return@post
            startEpisodePlaybackOnMain(
                seq = seq,
                ep = ep,
                feed = feed,
                prefs = prefs,
                cachedEditMap = cachedEditMap,
                chapters = chapters,
                startPositionOverrideMs = startPositionOverrideMs,
            )
        }
    }

    fun togglePlayPause() = runOnMainImmediate {
        if (coordinator.shouldToggleToPause()) {
            pauseImmediately()
            return@runOnMainImmediate
        }
        val ep = currentEpisode
        val ready = isReadyToResumeImmediately(ep?.mediaId)
        val seq = coordinator.beginPlayRequest(ep, currentFeed, alreadyReady = ready)
        resumeImmediately(seq)
    }

    fun seekToProgramme(positionMs: Long) = runOnMainImmediate {
        if (!::forwardingPlayer.isInitialized) return@runOnMainImmediate
        undoBypassCut = null
        forwardingPlayer.seekTo(positionMs.coerceAtLeast(0L))
        publishUiState()
        persistCurrentPosition(force = true)
    }

    fun skipForward(deltaMs: Long = 30_000L) = runOnMainImmediate {
        if (!::forwardingPlayer.isInitialized) return@runOnMainImmediate
        seekToProgramme(forwardingPlayer.currentPosition + deltaMs)
    }

    fun skipBackward(deltaMs: Long = 10_000L) = runOnMainImmediate {
        if (!::forwardingPlayer.isInitialized) return@runOnMainImmediate
        seekToProgramme((forwardingPlayer.currentPosition - deltaMs).coerceAtLeast(0L))
    }

    fun undoLastAdSkip() = runOnMainImmediate {
        val ctrl = adSkipController
        if (ctrl != null && ctrl.undoLastSkip()) {
            lastSkippedCut = null
            activePlaySeq = coordinator.onExternalPlay()
            exoPlayer.playWhenReady = true
            exoPlayer.play()
            publishUiState()
            return@runOnMainImmediate
        }
        val cut = lastSkippedCut ?: return@runOnMainImmediate
        undoBypassCut = cut
        lastSkippedCut = null
        forwardingPlayer.seekToRaw(cut.startMs)
        activePlaySeq = coordinator.onExternalPlay()
        exoPlayer.playWhenReady = true
        exoPlayer.play()
        publishUiState()
    }

    fun setPlaybackSpeed(speed: Float) = runOnMainImmediate {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        exoPlayer.playbackParameters = PlaybackParameters(clamped)
        (app.adCutEngine as? AdCutPlaybackEngine)?.setStreamPlaybackSpeed(currentEpisode?.mediaUrl, clamped)
        publishUiState()
    }

    fun setSleepTimer(minutes: Int?) = runOnMainImmediate {
        when {
            minutes == null -> {
                sleepEndAtMs = null
                sleepAtEndOfEpisode = false
            }
            minutes < 0 -> {
                sleepEndAtMs = null
                sleepAtEndOfEpisode = true
            }
            else -> {
                sleepAtEndOfEpisode = false
                sleepEndAtMs = System.currentTimeMillis() + minutes * 60_000L
                scheduleTick()
            }
        }
        publishUiState()
    }

    /**
     * Media id of the episode playing right now, or null. Safe from any thread.
     */
    fun currentPlayingMediaId(): String? = playingMediaIdSnapshot

    /**
     * Media id of the episode currently loaded in the player (even while paused!), or null.
     * Used by `PodsLayerSync` (M15) and download-delete guard (M10).
     */
    fun currentLoadedMediaId(): String? = loadedMediaIdSnapshot

    /** True when ExoPlayer currently has a local downloaded file open for [mediaId] (M10). */
    fun isUsingLocalFile(mediaId: String): Boolean =
        loadedMediaIdSnapshot == mediaId && playingLocalPathSnapshot != null

    /**
     * Releases ExoPlayer's open local file handle when paused so deleting a paused episode's
     * download succeeds cleanly and subsequent Resume seamlessly falls back to streaming.
     */
    fun releaseLocalFileHandleIfPaused(mediaId: String) = runOnMainImmediate {
        if (loadedMediaIdSnapshot == mediaId && playingLocalPathSnapshot != null && !coordinator.isDesiredPlaying()) {
            playingLocalPathSnapshot = null
            episodeReachedReady = false
            if (::exoPlayer.isInitialized) {
                exoPlayer.playWhenReady = false
                exoPlayer.stop()
                exoPlayer.clearMediaItems()
            }
            currentEpisode = currentEpisode?.copy(
                downloadState = dev.mandel.layer.pods.model.DownloadState.NONE,
                localPath = null,
                downloadProgress = 0f,
            )
            publishUiState()
        }
    }

    /** Dismisses the current playback session & clears mini-player state (P9). */
    fun clearSession(seq: Long = coordinator.clearSession()) = runOnMainImmediate {
        activePlaySeq = seq
        loadStage = PlaybackLoadStage.IDLE
        playingMediaIdSnapshot = null
        loadedMediaIdSnapshot = null
        playingLocalPathSnapshot = null
        currentEpisode = null
        currentFeed = null
        currentChapters = emptyList()
        currentPlan = AdCutPlan.EMPTY
        episodeReachedReady = false
        undoBypassCut = null
        lastSkippedCut = null
        sleepEndAtMs = null
        sleepAtEndOfEpisode = false
        if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.probingPreRoll = false
        }
        if (::exoPlayer.isInitialized) {
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        app.adCutEngine.cancelActiveProbe(null)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching {
            sendBroadcast(Intent(PlayTarget.ACTION_WIDGETS_CHANGED).setPackage(packageName))
        }
    }

    @Volatile private var playingMediaIdSnapshot: String? = null
    @Volatile private var loadedMediaIdSnapshot: String? = null
    @Volatile private var playingLocalPathSnapshot: String? = null

    // -------------------------------------------------------------------------
    // Core Playback Setup
    // -------------------------------------------------------------------------

    private fun startEpisodePlaybackOnMain(
        seq: Long,
        ep: Episode,
        feed: Feed?,
        prefs: FeedPrefs,
        cachedEditMap: String?,
        chapters: List<Chapter>,
        startPositionOverrideMs: Long? = null,
    ) {
        if (!coordinator.isRequestActive(seq)) return
        persistCurrentPosition(force = true)

        val localFile = ep.localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        val uri = when {
            localFile != null -> Uri.fromFile(localFile)
            ep.mediaUrl.isNotBlank() -> Uri.parse(ep.mediaUrl)
            else -> {
                Log.w(TAG, "Episode ${ep.mediaId} has no local file or mediaUrl")
                coordinator.pauseImmediately()
                return
            }
        }

        activePlaySeq = seq
        episodeReachedReady = false
        currentEpisode = ep
        currentFeed = feed
        currentChapters = chapters
        loadedMediaIdSnapshot = ep.mediaId
        playingLocalPathSnapshot = localFile?.absolutePath
        currentPlan = AdCutPlan.EMPTY
        undoBypassCut = null
        lastSkippedCut = null
        loadStage = if (localFile != null) PlaybackLoadStage.BUFFERING else PlaybackLoadStage.FETCHING_STREAM
        forwardingPlayer.adCutPlan = AdCutPlan.EMPTY
        forwardingPlayer.probingPreRoll = false
        forwardingPlayer.fallbackDurationMs = if (ep.effectiveDurationMs > 0L) ep.effectiveDurationMs else C.TIME_UNSET

        val ua = RefreshEngine.resolveUserAgent(prefs.userAgent)
        val okHttpFactory = OkHttpDataSource.Factory(app.httpClient).apply {
            if (ua != null) setUserAgent(ua)
        }
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)

        val mediaItem = buildPlayableMediaItem(ep, feed, uri)
        val startProgrammeMs = startPositionOverrideMs ?: if (ep.played) 0L else ep.positionMs.coerceAtLeast(0L)

        val isCancelled = { !coordinator.isRequestActive(seq) }
        val onStageChanged: (PlaybackLoadStage) -> Unit = { stage ->
            main.post {
                val allowSeeking = stage == PlaybackLoadStage.SEEKING ||
                    (stage == PlaybackLoadStage.IDLE && loadStage == PlaybackLoadStage.SEEKING)
                if (activePlaySeq == seq && (coordinator.isRequestActive(seq) || allowSeeking)) {
                    loadStage = stage
                    coordinator.onLoadStage(seq, stage)
                }
            }
        }

        val customSource = if (prefs.removeAds) {
            app.adCutEngine.createMediaSource(
                context = this,
                episode = ep,
                prefs = prefs,
                cachedEditMapJson = cachedEditMap,
                dataSourceFactory = dataSourceFactory,
                onProbingChanged = { probing ->
                    main.post {
                        if (activePlaySeq != seq || !coordinator.isRequestActive(seq)) return@post
                        forwardingPlayer.probingPreRoll = probing
                        publishUiState()
                    }
                },
                onPlanUpdated = { plan ->
                    main.post {
                        if (activePlaySeq != seq) return@post
                        applyAdCutPlan(ep, plan)
                    }
                },
                onStageChanged = onStageChanged,
                isCancelled = isCancelled,
            )
        } else null

        // Re-check cancellation right before touching ExoPlayer so audio NEVER starts after Pause!
        if (!coordinator.isRequestActive(seq)) return

        adSkipController?.clear()
        if (startProgrammeMs > 0L) {
            adSkipController?.setPendingResumePositionMs(uri.toString(), startProgrammeMs)
        }

        if (customSource != null) {
            exoPlayer.setMediaSource(customSource, startProgrammeMs)
        } else {
            coordinator.onLoadStage(seq, loadStage)
            val defaultFactory = DefaultMediaSourceFactory(dataSourceFactory)
            exoPlayer.setMediaSource(defaultFactory.createMediaSource(mediaItem), startProgrammeMs)
        }

        // Set playWhenReady = true BEFORE prepare() so synchronous STATE_BUFFERING callbacks
        // during cold-start prepare() already see playWhenReady == true and never cancel startup.
        exoPlayer.playWhenReady = true
        exoPlayer.prepare()

        // Record usage histogram for hour-of-week affinity & positive online ML feedback off-main
        ioExec.execute {
            val usageRec = app.repo.recordListenUsage(ep.feedId, app.layerSync.deviceTag)
            app.layerSync.pushUsageRecord(usageRec)
            app.controllerImpl.onEpisodePlayedAsync(ep.feedId, ep.id, completed = false)
        }

        publishUiState()
        scheduleTick()
    }

    private fun applyAdCutPlan(ep: Episode, plan: AdCutPlan) {
        if (currentEpisode?.mediaId != ep.mediaId) return
        currentPlan = plan
        forwardingPlayer.adCutPlan = plan
        if (plan.programmeDurationMs > 0L) {
            forwardingPlayer.fallbackDurationMs = plan.programmeDurationMs
        }
        ioExec.execute {
            app.repo.updateAdCutInfo(
                feedId = ep.feedId,
                episodeId = ep.id,
                adCutCount = plan.cuts.size,
                adCutTotalMs = plan.totalCutMs,
                programmeDurationMs = plan.programmeDurationMs,
                editMapJson = plan.editMapJson,
            )
        }
        publishUiState()
    }

    private fun resolveTargetEpisode(target: PlayTarget): Episode? = when (target) {
        is PlayTarget.SpecificEpisode -> app.repo.getEpisode(target.feedId, target.episodeId)
        is PlayTarget.Latest -> app.repo.getEpisodesForFeed(target.feedId, limit = 1).firstOrNull()
        is PlayTarget.NextUnplayed -> app.repo.getEpisodesForFeed(target.feedId, limit = 100)
            .firstOrNull { !it.played && it.mediaUrl.isNotBlank() }
            ?: app.repo.getEpisodesForFeed(target.feedId, limit = 1).firstOrNull()
        PlayTarget.Resume -> currentEpisode
            ?: app.repo.getInProgressEpisodes(limit = 1).firstOrNull()
            ?: app.repo.computePredictions(maxResults = 1).firstOrNull()?.episode
        PlayTarget.Suggested -> app.repo.computePredictions(maxResults = 1).firstOrNull()?.episode
            ?: app.repo.getRecentEpisodes(limit = 1).firstOrNull()
    }

    // -------------------------------------------------------------------------
    // Player Listener & Tick Loop (Ad-skip enforcement, persistence, sleep timer)
    // -------------------------------------------------------------------------

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                if (exoPlayer.playbackState == Player.STATE_READY && !forwardingPlayer.probingPreRoll) {
                    episodeReachedReady = true
                    loadStage = PlaybackLoadStage.IDLE
                }
                scheduleTick()
            } else {
                persistCurrentPosition(force = true)
            }
            publishUiState()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            adSkipController?.onPlayerPositionOrStateChanged()
            publishUiState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            adSkipController?.onPlayerPositionOrStateChanged()
            if (playbackState == Player.STATE_ENDED) {
                onEpisodeEnded()
            } else if (playbackState == Player.STATE_READY) {
                episodeReachedReady = true
                if (!forwardingPlayer.probingPreRoll && exoPlayer.playWhenReady) {
                    loadStage = PlaybackLoadStage.IDLE
                }
                // Only persist programme duration when ad-skip is settled & not bypassed (Win 5 guard!)
                val ep = currentEpisode
                val ctrl = adSkipController
                val settled = ctrl == null || (ctrl.isDurationSettled && ctrl.editMap.bypassedSpans.isEmpty())
                val dur = forwardingPlayer.duration
                val pos = forwardingPlayer.currentPosition.coerceAtLeast(0L)
                if (ep != null && settled && dur != C.TIME_UNSET && dur > 0L && ep.programmeDurationMs != dur) {
                    currentEpisode = ep.copy(programmeDurationMs = dur)
                    ioExec.execute {
                        app.repo.updateEpisodeProgress(
                            feedId = ep.feedId,
                            episodeId = ep.id,
                            positionMs = pos,
                            programmeDurationMs = dur,
                        )
                    }
                }
            } else if (playbackState == Player.STATE_BUFFERING && exoPlayer.playWhenReady && !forwardingPlayer.probingPreRoll) {
                if (loadStage == PlaybackLoadStage.IDLE) {
                    loadStage = PlaybackLoadStage.BUFFERING
                }
            }
            publishUiState()
        }

        override fun onPlayerError(error: PlaybackException) {
            val isCancelled = !coordinator.isDesiredPlaying() ||
                !coordinator.isRequestActive(activePlaySeq) ||
                hasCause(error, InterruptedIOException::class.java)
            if (isCancelled && !coordinator.isDesiredPlaying()) {
                Log.i(TAG, "Suppressed player error after pause/cancel: ${error.errorCodeName}")
                loadStage = PlaybackLoadStage.IDLE
                publishUiState()
                return
            }
            Log.w(TAG, "Player error: ${error.errorCodeName} ${error.message}")
            loadStage = PlaybackLoadStage.IDLE
            publishUiState(errorMsg = error.localizedMessage ?: "Playback error")
        }
    }

    private fun onEpisodeEnded() {
        val ep = currentEpisode ?: return
        val dur = forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: ep.effectiveDurationMs
        // Keep playWhenReady=false so MediaSession reports STATE_STOPPED with metadata preserved (Nightstand contract!).
        // Zero autoplay: never advance to any queue or next episode.
        exoPlayer.playWhenReady = false
        exoPlayer.pause()
        loadStage = PlaybackLoadStage.IDLE
        playingMediaIdSnapshot = null
        playingLocalPathSnapshot = null
        currentEpisode = ep.copy(positionMs = 0L, programmeDurationMs = dur, played = true)
        val now = System.currentTimeMillis()
        ioExec.execute {
            app.repo.updateEpisodeProgress(
                feedId = ep.feedId,
                episodeId = ep.id,
                positionMs = 0L,
                programmeDurationMs = dur,
                played = true,
                now = now,
            )
            app.controllerImpl.onEpisodePlayedAsync(ep.feedId, ep.id, completed = true)
            app.layerSync.schedulePass(delayMs = 500L)
            app.repo.sweepAutoDeleteDownloads(excludeMediaIds = app.controllerImpl.protectedAutoDeleteMediaIds())
        }

        if (sleepAtEndOfEpisode) {
            sleepAtEndOfEpisode = false
            sleepEndAtMs = null
        }
        publishUiState()
    }

    private fun scheduleTick() {
        main.removeCallbacks(tickRunnable)
        main.postDelayed(tickRunnable, TICK_MS)
    }

    private fun onPlaybackTick() {
        val now = System.currentTimeMillis()

        // Sleep timer expiry
        val sleepEnd = sleepEndAtMs
        if (sleepEnd != null && now >= sleepEnd) {
            sleepEndAtMs = null
            pauseImmediately()
            return
        }

        // Fallback ad-skip enforcement only when AdSkipController is not active on this episode
        val ctrlActive = adSkipController?.let { !it.editMap.isEmpty } == true
        if (!ctrlActive && exoPlayer.isPlaying && currentPlan.cuts.isNotEmpty()) {
            val rawPos = exoPlayer.currentPosition
            val hit = currentPlan.cutAtRaw(rawPos)
            if (hit != null && hit != undoBypassCut) {
                lastSkippedCut = hit
                lastSkippedAtMs = now
                exoPlayer.seekTo(hit.endMs)
            } else if (undoBypassCut != null && rawPos >= undoBypassCut!!.endMs) {
                undoBypassCut = null
            }
        }

        if (lastSkippedCut != null && now - lastSkippedAtMs > UNDO_WINDOW_MS) {
            lastSkippedCut = null
        }

        // Persist programme-time progress every 5 s while playing
        if (exoPlayer.isPlaying && now - lastSavedAtMs >= SAVE_INTERVAL_MS) {
            persistCurrentPosition(force = false)
        }

        publishUiState()
    }

    private fun persistCurrentPosition(force: Boolean) {
        val ep = currentEpisode ?: return
        if (!::forwardingPlayer.isInitialized) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSavedAtMs < SAVE_INTERVAL_MS) return
        lastSavedAtMs = now
        val pos = forwardingPlayer.currentPosition.coerceAtLeast(0L)
        val dur = forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: ep.effectiveDurationMs
        if (pos > 0L || dur > 0L) {
            currentEpisode = ep.copy(positionMs = pos, programmeDurationMs = dur)
            ioExec.execute {
                app.repo.updateEpisodeProgress(
                    feedId = ep.feedId,
                    episodeId = ep.id,
                    positionMs = pos,
                    programmeDurationMs = dur,
                    now = now,
                )
                app.layerSync.schedulePass(delayMs = 2_000L)
            }
        }
    }

    private fun publishUiState(errorMsg: String? = null) {
        val ep = currentEpisode
        val feed = currentFeed
        val dur = if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: (ep?.effectiveDurationMs ?: 0L)
        } else ep?.effectiveDurationMs ?: 0L
        val pos = if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.currentPosition.coerceAtLeast(0L)
        } else ep?.positionMs ?: 0L
        val sleepRem = sleepEndAtMs?.let { (it - System.currentTimeMillis()).coerceAtLeast(0L) }

        val playerPlayWhenReady = ::exoPlayer.isInitialized && exoPlayer.playWhenReady
        val playerIsPlaying = ::exoPlayer.isInitialized && exoPlayer.isPlaying
        val playerPlaybackState = if (::exoPlayer.isInitialized) exoPlayer.playbackState else Player.STATE_IDLE
        val probing = ::forwardingPlayer.isInitialized && forwardingPlayer.probingPreRoll

        playingMediaIdSnapshot = if (playerIsPlaying) ep?.mediaId else null

        val ui = PlaybackStateUi(
            episode = ep?.copy(positionMs = pos, programmeDurationMs = dur),
            feed = feed,
            isPlaying = playerIsPlaying,
            isBuffering = ::forwardingPlayer.isInitialized && forwardingPlayer.playbackState == Player.STATE_BUFFERING,
            isLoading = loadStage != PlaybackLoadStage.IDLE,
            statusText = loadStage.statusText,
            positionMs = pos,
            durationMs = dur,
            speed = if (::exoPlayer.isInitialized) exoPlayer.playbackParameters.speed else 1f,
            sleepTimerRemainingMs = sleepRem,
            sleepAtEndOfEpisode = sleepAtEndOfEpisode,
            chapters = currentChapters,
            adCutCount = currentPlan.cuts.size,
            adCutTotalMs = currentPlan.totalCutMs,
            adCutSegments = currentPlan.cuts,
            canUndoAdSkip = lastSkippedCut != null,
            lastSkippedAdLabel = lastSkippedCut?.label,
            error = errorMsg,
        )
        coordinator.updateFromService(
            seq = activePlaySeq,
            snapshot = ui,
            playerPlayWhenReady = playerPlayWhenReady,
            playerIsPlaying = playerIsPlaying,
            playerPlaybackState = playerPlaybackState,
            probingPreRoll = probing,
            loadStage = loadStage,
        )
    }

    // -------------------------------------------------------------------------
    // MediaLibrarySession.Callback — First-Class Nightstand & Android Auto Contract
    // -------------------------------------------------------------------------

    private val libraryCallback = object : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val root = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Pods")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build(),
                )
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val safePage = page.coerceAtLeast(0)
            val safeSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
            val offset = safePage * safeSize

            val items: List<MediaItem> = when {
                parentId == ROOT_ID -> listOf(
                    browsableNode(NODE_SUBSCRIPTIONS, "Subscriptions"),
                    browsableNode(NODE_RECENT, "Recent"),
                )
                parentId == NODE_SUBSCRIPTIONS -> {
                    val feeds = app.repo.getAllFeeds(includeArchived = false)
                    feeds.drop(offset).take(safeSize).map { feedToBrowseItem(it) }
                }
                parentId == NODE_RECENT -> {
                    app.repo.getRecentEpisodes(limit = safeSize, offset = offset)
                        .map { episodeToBrowseItem(it) }
                }
                parentId.startsWith(FEED_PREFIX) -> {
                    val feedId = parentId.removePrefix(FEED_PREFIX)
                    app.repo.getEpisodesForFeed(feedId, limit = safeSize, offset = offset)
                        .map { episodeToBrowseItem(it) }
                }
                else -> emptyList()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = when {
                mediaId.startsWith(FEED_PREFIX) ->
                    app.repo.getFeed(mediaId.removePrefix(FEED_PREFIX))?.let(::feedToBrowseItem)
                else -> app.repo.getEpisodeByMediaId(mediaId)?.let(::episodeToBrowseItem)
            }
            return if (item != null) {
                Futures.immediateFuture(LibraryResult.ofItem(item, null))
            } else {
                Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            }
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.map { resolveIncomingMediaItem(it) }.toMutableList()
            return Futures.immediateFuture(resolved)
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val firstId = mediaItems.getOrNull(startIndex.coerceAtLeast(0))?.mediaId
            val ep = firstId?.let { app.repo.getEpisodeByMediaId(it) }
            if (ep != null) {
                val feed = app.repo.getFeed(ep.feedId)
                val uri = resolveEpisodeUri(ep)
                val built = buildPlayableMediaItem(ep, feed, uri)
                val pos = if (startPositionMs != C.TIME_UNSET && startPositionMs > 0L) startPositionMs
                else if (ep.played) 0L else ep.positionMs
                // PodsForwardingPlayer.setMediaItems intercepts this cleanly into startEpisodePlayback()
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(listOf(built), 0, pos),
                )
            }
            val resolved = mediaItems.map { resolveIncomingMediaItem(it) }
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(resolved, startIndex, startPositionMs),
            )
        }
    }

    private fun resolveIncomingMediaItem(item: MediaItem): MediaItem {
        val ep = app.repo.getEpisodeByMediaId(item.mediaId) ?: return item
        val feed = app.repo.getFeed(ep.feedId)
        return buildPlayableMediaItem(ep, feed, resolveEpisodeUri(ep))
    }

    private fun resolveEpisodeUri(ep: Episode): Uri {
        val local = ep.localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        return if (local != null) Uri.fromFile(local) else Uri.parse(ep.mediaUrl)
    }

    companion object {
        private const val TAG = "PodsPlaybackService"
        private const val TICK_MS = 500L
        private const val SAVE_INTERVAL_MS = 5_000L
        private const val UNDO_WINDOW_MS = 15_000L
        const val EXTRA_STARTED_FOREGROUND = "started_foreground"
        const val EXTRA_PLAY_SEQ = "play_seq"
        const val EXTRA_START_POSITION_MS = "start_position_ms"
        private const val BOOTSTRAP_CHANNEL_ID = "default_channel_id"
        private const val BOOTSTRAP_NOTIF_ID = 1001

        const val ROOT_ID = "root"
        const val NODE_SUBSCRIPTIONS = "subscriptions"
        const val NODE_RECENT = "recent"
        const val FEED_PREFIX = "feed:"
        const val MAX_PAGE_SIZE = 100

        private fun hasCause(t: Throwable?, target: Class<out Throwable>): Boolean {
            var cur = t
            while (cur != null) {
                if (target.isInstance(cur)) return true
                cur = cur.cause
            }
            return false
        }

        // Nightstand & AntennaPod L browse extras
        const val EXTRA_PLAYED = "dev.mandel.antennapod.PLAYED"
        const val EXTRA_POSITION_MS = "dev.mandel.antennapod.POSITION_MS"
        const val EXTRA_DURATION_MS = "dev.mandel.antennapod.DURATION_MS"
        // Android Auto completion extras
        const val EXTRA_COMPLETION_STATUS = "androidx.media.MediaItem.Extras.COMPLETION_STATUS"
        const val EXTRA_COMPLETION_PERCENTAGE = "androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE"

        @Volatile
        var instance: PodsPlaybackService? = null
            private set

        fun browsableNode(id: String, title: String): MediaItem = MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build(),
            )
            .build()

        fun feedToBrowseItem(feed: Feed): MediaItem = MediaItem.Builder()
            .setMediaId("$FEED_PREFIX${feed.id}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(feed.title)
                    .setSubtitle(feed.cadenceSummary.ifBlank { feed.author })
                    .setAlbumTitle(feed.title)
                    .setArtist(feed.title)
                    .setArtworkUri(feed.imageUrl.takeIf { it.isNotBlank() }?.let(Uri::parse))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build(),
            )
            .build()

        fun buildEpisodeExtras(ep: Episode): Bundle = Bundle().apply {
            val dur = ep.effectiveDurationMs
            val status = when {
                ep.played -> 2
                ep.positionMs > 0L -> 1
                else -> 0
            }
            putInt(EXTRA_COMPLETION_STATUS, status)
            if (ep.played) {
                putDouble(EXTRA_COMPLETION_PERCENTAGE, 1.0)
            } else if (dur > 0L) {
                putDouble(EXTRA_COMPLETION_PERCENTAGE, (ep.positionMs.toDouble() / dur.toDouble()).coerceIn(0.0, 1.0))
            }
            putBoolean(EXTRA_PLAYED, ep.played)
            putLong(EXTRA_POSITION_MS, ep.positionMs)
            putLong(EXTRA_DURATION_MS, dur)
        }

        fun episodeToBrowseItem(ep: Episode): MediaItem = MediaItem.Builder()
            .setMediaId(ep.mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(ep.title)
                    .setSubtitle(ep.showTitle)
                    .setAlbumTitle(ep.showTitle)
                    .setArtist(ep.showTitle)
                    .setArtworkUri(ep.imageUrl.takeIf { it.isNotBlank() }?.let(Uri::parse))
                    .setDurationMs(ep.effectiveDurationMs.takeIf { it > 0L })
                    .setIsBrowsable(false)
                    .setIsPlayable(ep.mediaUrl.isNotBlank() || !ep.localPath.isNullOrBlank())
                    .setExtras(buildEpisodeExtras(ep))
                    .build(),
            )
            .build()

        fun buildPlayableMediaItem(ep: Episode, feed: Feed?, uri: Uri): MediaItem {
            val showTitle = feed?.title?.takeIf { it.isNotBlank() } ?: ep.showTitle
            val art = ep.imageUrl.ifBlank { feed?.imageUrl.orEmpty() }
            return MediaItem.Builder()
                .setMediaId(ep.mediaId)
                .setUri(uri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(ep.title)
                        .setSubtitle(showTitle)
                        .setAlbumTitle(showTitle) // Exact METADATA_KEY_ALBUM for Nightstand.currentIsPodcast()
                        .setArtist(showTitle)
                        .setArtworkUri(art.takeIf { it.isNotBlank() }?.let(Uri::parse))
                        .setDurationMs(ep.effectiveDurationMs.takeIf { it > 0L })
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .setExtras(buildEpisodeExtras(ep))
                        .build(),
                )
                .build()
        }
    }
}
