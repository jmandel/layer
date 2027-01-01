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
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListeningExecutorService
import com.google.common.util.concurrent.MoreExecutors
import dev.mandel.adcut.media3.AdSkipController
import dev.mandel.adcut.media3.CrossfadeAudioProcessor
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.R
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.art.PodsArtworkProvider
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.model.AdCutSegment
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PlaybackStateUi
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.refresh.RefreshEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.launch
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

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
    private var sessionActivityIntent: PendingIntent? = null
    private var inForeground: Boolean = false
    @Volatile private var destroyed: Boolean = false

    private val main = Handler(Looper.getMainLooper())
    private val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "pods-playback-io") }
    private val libraryExec: ListeningExecutorService = MoreExecutors.listeningDecorator(
        Executors.newFixedThreadPool(2) { r -> Thread(r, "pods-media-library") },
    )
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val coordinator: PlaybackSessionCoordinator get() = app.controllerImpl.playbackCoordinator
    @Volatile private var activeResolveJob: Job? = null

    private val shortcutPlayBackend = object : ShortcutPlayResolver.Backend {
        override fun getFeed(feedId: String): Feed? = app.repo.getFeed(feedId)
        override fun getEffectiveFeedPrefs(feedId: String): EffectiveFeedPrefs = app.repo.getEffectiveFeedPrefs(feedId)
        override fun isNetworkAvailable(): Boolean = app.refreshEngine.isNetworkAvailable()
        override suspend fun refreshFeedConditional(feedId: String) {
            app.refreshEngine.refreshSingleFeed(feedId, forceUnconditional = false)
        }
        override fun resolveLocalEpisode(target: PlayTarget): Episode? = resolveTargetEpisode(target)
    }

    @Volatile private var currentEpisode: Episode? = null
    @Volatile private var currentFeed: Feed? = null
    @Volatile private var currentSpeedCustomForShow: Boolean = false
    private var currentChapters: List<Chapter> = emptyList()
    private var currentPlan: AdCutPlan = AdCutPlan.EMPTY
    private var activePlaySeq: Long = 0L
    /** Load-scoped cancel token: flipped only when the installed MediaSource is discarded/replaced/aborted, NEVER on ordinary pause/resume. */
    @Volatile private var activeLoadCancelled: AtomicBoolean = AtomicBoolean(false)
    private var loadStage: PlaybackLoadStage = PlaybackLoadStage.IDLE
    private var episodeReachedReady: Boolean = false
    /** [parkEpisodePaused] put [currentEpisode] here and nothing has prepared it since. */
    private var parkedUnprepared: Boolean = false
    private var undoBypassCut: AdCutSegment? = null
    private var lastSkippedCut: AdCutSegment? = null
    private var lastSkippedAtMs: Long = 0L
    private var sleepEndAtMs: Long? = null
    private val listening = ListeningClock(android.os.SystemClock::elapsedRealtime) { speed, seconds ->
        app.localPrefs.recordSpeed(speed, seconds)
    }

    private val taps = MediaTapRecognizer(
        clock = android.os.SystemClock::uptimeMillis,
        schedule = { delay, action ->
            val task = Runnable { action() }
            main.postDelayed(task, delay)
            val cancel: () -> Unit = { main.removeCallbacks(task) }
            cancel
        },
        generation = { coordinator.currentSeq() to currentEpisode?.mediaId },
        toggle = { togglePlayPause() },
        forward = { skipForward() },
        backward = { skipBackward() },
    )

    private val persistenceTracker = PlaybackPersistenceTracker()

    private val idleStopRunnable = Runnable {
        if (::exoPlayer.isInitialized && !exoPlayer.isPlaying && !coordinator.isDesiredPlaying() && sleepEndAtMs == null) {
            persistCurrentPosition(force = true)
            exitForeground()
            stopSelf()
        }
    }

    private fun scheduleIdleStop() {
        main.removeCallbacks(idleStopRunnable)
        main.postDelayed(idleStopRunnable, PlaybackPersistenceTracker.IDLE_STOP_DELAY_MS)
    }

    private fun cancelIdleStop() {
        main.removeCallbacks(idleStopRunnable)
    }

    // Pending MediaSession external selection (separates prepare-only vs play requests safely)
    private var externalSelectionToken: Long = 0L
    @Volatile private var pendingExternalSelectionToken: Long = 0L
    private var pendingExternalMediaId: String? = null
    private var pendingExternalStartPosMs: Long? = null
    private var pendingExternalWantsPlay: Boolean = false
    private var pendingExternalPlaySeq: Long = 0L

    private fun cancelActiveLoad() {
        activeLoadCancelled.set(true)
    }

    private fun clearPendingExternalSelection() {
        pendingExternalSelectionToken = 0L
        pendingExternalMediaId = null
        pendingExternalStartPosMs = null
        pendingExternalWantsPlay = false
    }

    private fun needsRebuildForExternalPlay(): Boolean {
        if (!::exoPlayer.isInitialized) return true
        return exoPlayer.mediaItemCount == 0 ||
            parkedUnprepared ||
            exoPlayer.playerError != null ||
            exoPlayer.playbackState == Player.STATE_IDLE ||
            exoPlayer.playbackState == Player.STATE_ENDED
    }

    // Cached button-bar state to avoid redundant Binder updates on 500ms playback ticks
    private var lastButtonSpeed: Float = Float.NaN
    private var lastButtonUndoActive: Boolean = false

    private val expireUndoRunnable = Runnable {
        if (lastSkippedCut != null && System.currentTimeMillis() - lastSkippedAtMs > UNDO_WINDOW_MS) {
            lastSkippedCut = null
            updateMediaButtonPreferencesIfChanged()
            publishUiState()
        }
    }

    private fun recordAdSkipForUndo(cut: AdCutSegment, nowMs: Long = System.currentTimeMillis()) {
        lastSkippedCut = cut
        lastSkippedAtMs = nowMs
        main.removeCallbacks(expireUndoRunnable)
        main.postDelayed(expireUndoRunnable, UNDO_WINDOW_MS + 50L)
        updateMediaButtonPreferencesIfChanged()
    }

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
            .setSeekForwardIncrementMs(30_000L)
            .setSeekBackIncrementMs(10_000L)
            .setAudioAttributes(audioAttrs, /* handleAudioFocus= */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        exoPlayer.playbackParameters = PlaybackParameters(app.localPrefs.playbackSpeed)
        app.controllerImpl.consumePendingSleepTimer()?.let { pendingMinutes ->
            if (pendingMinutes > 0) {
                sleepEndAtMs = System.currentTimeMillis() + pendingMinutes * 60_000L
            }
        }

        val skipCtrl = AdSkipController(exoPlayer, adProcessor as? CrossfadeAudioProcessor).apply {
            setSkipListener { span ->
                main.post {
                    recordAdSkipForUndo(
                        AdCutSegment(span.startMs(), span.endMs(), span.rule ?: "Ad", if (span.provisional) 0.7f else 1f),
                    )
                    publishUiState()
                }
            }
            setEditMapChangeListener { editMap ->
                // The map belongs to what's loaded now, not to whatever is by the time this runs.
                val ep = currentEpisode ?: return@setEditMapChangeListener
                main.post {
                    if (destroyed || currentEpisode?.mediaId != ep.mediaId) return@post
                    val rawDur = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: ep.durationMs
                    applyAdCutPlan(ep, AdCutPlaybackEngine.editMapToPlan(editMap, rawDur))
                }
            }
        }
        adSkipController = skipCtrl
        (app.adCutEngine as? AdCutPlaybackEngine)?.attachSkipController(skipCtrl) { urlOrPath, plan ->
            val ep = currentEpisode ?: return@attachSkipController
            val matchesLocal = playingLocalPathSnapshot?.let { Uri.fromFile(File(it)).toString() == urlOrPath } == true
            if (urlOrPath == ep.mediaUrl || matchesLocal) {
                applyAdCutPlan(ep, plan)
            }
        }

        forwardingPlayer = PodsForwardingPlayer(
            player = exoPlayer,
            adSkipController = skipCtrl,
            onExternalMediaItemSelected = { mediaId, startPositionMs, playWhenReady ->
                val overridePos = if (startPositionMs != C.TIME_UNSET && startPositionMs >= 0L) startPositionMs else null
                val token = ++externalSelectionToken
                pendingExternalSelectionToken = token
                pendingExternalMediaId = mediaId
                pendingExternalStartPosMs = overridePos
                pendingExternalWantsPlay = playWhenReady
                val seq = if (playWhenReady) {
                    coordinator.beginPlayRequest(episode = null, feed = null, startPositionOverrideMs = overridePos)
                } else {
                    coordinator.currentSeq()
                }
                pendingExternalPlaySeq = seq
                if (playWhenReady) activePlaySeq = seq
                prepareMediaIdAsync(mediaId, seq, overridePos, autoPlay = playWhenReady, externalToken = token)
                true
            },
            onExternalPlay = {
                handleExternalPlayRequest()
            },
            onExternalPrepare = { needsRebuildForExternalPlay() },
            onExternalSeek = { _ ->
                undoBypassCut = null
                publishUiState()
                val isPlaying = ::exoPlayer.isInitialized && exoPlayer.isPlaying
                if (currentEpisode?.played == false) persistenceTracker.releasePlayedState()
                persistCurrentPosition(force = !isPlaying, pushToLayer = !isPlaying, finishNearEnd = false)
            },
            onExternalPause = {
                activeResolveJob?.cancel()
                activeResolveJob = null
                clearPendingExternalSelection()
                if (coordinator.isDesiredPlaying() || exoPlayer.playWhenReady || exoPlayer.isPlaying) {
                    activePlaySeq = coordinator.onExternalPause()
                    loadStage = PlaybackLoadStage.IDLE
                    playingMediaIdSnapshot = null
                    activelyPlayingMediaIdSnapshot = null
                    forwardingPlayer.probingPreRoll = false
                    if (!episodeReachedReady) {
                        cancelActiveLoad()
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
        sessionActivityIntent = sessionActivity

        val initialButtons = buildMediaButtonPreferences()
        mediaLibrarySession = MediaLibrarySession.Builder(this, forwardingPlayer, libraryCallback)
            .setSessionActivity(sessionActivity)
            .setMediaButtonPreferences(initialButtons)
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader.Builder(this).build()))
            .build()

        observeRepoChangesForBrowseTree()
    }

    private fun observeRepoChangesForBrowseTree() {
        serviceScope.launch {
            app.repo.changes
                .filterNot { tables ->
                    tables.size == 1 && (
                        PodsRepository.TABLE_DOWNLOAD_PROGRESS in tables ||
                            PodsRepository.TABLE_PROGRESS in tables ||
                            PodsRepository.TABLE_QUEUE in tables
                        )
                }
                .conflate()
                .collect { tables ->
                    delay(BROWSE_NOTIFY_DEBOUNCE_MS)
                    notifyBrowseTreeChanged(
                        feedId = currentEpisode?.feedId,
                        includeDownloads = PodsRepository.TABLE_EPISODES in tables,
                        includeShows = PodsRepository.TABLE_FEEDS in tables,
                        includeRecent = PodsRepository.TABLE_EPISODES in tables || PodsRepository.TABLE_FEEDS in tables,
                    )
                }
        }
    }

    private fun handleExternalPlayRequest(): Boolean {
        val pendingId = pendingExternalMediaId
        if (pendingId != null) {
            val posOverride = pendingExternalStartPosMs
            pendingExternalWantsPlay = true
            val ep = currentEpisode
            if (ep != null && ep.mediaId == pendingId && !needsRebuildForExternalPlay()) {
                clearPendingExternalSelection()
                val seq = coordinator.beginPlayRequest(
                    episode = ep,
                    feed = currentFeed,
                    chapters = currentChapters,
                    startPositionOverrideMs = posOverride,
                    alreadyReady = episodeReachedReady && exoPlayer.playbackState == Player.STATE_READY,
                )
                activePlaySeq = seq
                ensureForegroundForPlayback()
                exoPlayer.playWhenReady = true
                exoPlayer.play()
                recordListenUsageAsync(ep)
                publishUiState()
                scheduleTick()
                return true
            }
            val seq = coordinator.beginPlayRequest(episode = null, feed = null, startPositionOverrideMs = posOverride)
            pendingExternalPlaySeq = seq
            activePlaySeq = seq
            return true
        }
        val ep = currentEpisode
        if (ep != null && needsRebuildForExternalPlay()) {
            val startPos = when {
                exoPlayer.playbackState == Player.STATE_ENDED -> 0L
                parkedUnprepared -> forwardingPlayer.currentPosition.takeIf { it > 0L }
                exoPlayer.mediaItemCount > 0 -> forwardingPlayer.currentPosition.takeIf { it > 0L } ?: ep.positionMs.takeIf { it > 0L }
                else -> ep.positionMs.takeIf { it > 0L }
            }
            val seq = coordinator.beginPlayRequest(ep, currentFeed, chapters = currentChapters, startPositionOverrideMs = startPos)
            playTarget(PlayTarget.SpecificEpisode(ep.feedId, ep.id), seq, startPos)
            return true
        }
        if (!coordinator.isDesiredPlaying()) {
            activePlaySeq = coordinator.onExternalPlay()
        }
        ensureForegroundForPlayback()
        return false
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaLibrarySession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedFg = intent?.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false) == true
        if (startedFg) {
            ensureForegroundForPlayback(force = true)
        }
        when (intent?.action) {
            PlayTarget.ACTION_PLAY_TARGET -> {
                val target = PlayTarget.decode(intent.getStringExtra(PlayTarget.EXTRA_TARGET))
                val seqExtra = intent.getLongExtra(EXTRA_PLAY_SEQ, 0L)
                val startPos = intent.getLongExtra(EXTRA_START_POSITION_MS, -1L).takeIf { it >= 0L }
                if (seqExtra > 0L && !coordinator.isRequestActive(seqExtra)) {
                    // User tapped Pause before this service intent even arrived: never start audio!
                    if (startedFg) {
                        exitForeground()
                    }
                    if (!::exoPlayer.isInitialized || !exoPlayer.isPlaying) {
                        stopSelf(startId)
                    }
                    return START_NOT_STICKY
                }
                if (target != null) {
                    ensureForegroundForPlayback()
                    val effectiveSeq = if (seqExtra > 0L) seqExtra else coordinator.beginPlayRequest(null, null, startPositionOverrideMs = startPos)
                    playTarget(target, effectiveSeq, startPos)
                }
            }
            PlayTarget.ACTION_PLAY -> {
                ensureForegroundForPlayback()
                app.controllerImpl.resumeOrPlay(preferForegroundService = true)
            }
            PlayTarget.ACTION_PAUSE -> {
                if (startedFg) {
                    exitForeground()
                }
                pauseImmediately()
            }
            PlayTarget.ACTION_TOGGLE_PLAY -> {
                if (coordinator.shouldToggleToPause()) {
                    if (startedFg) {
                        exitForeground()
                    }
                } else {
                    ensureForegroundForPlayback()
                }
                app.controllerImpl.togglePlayPause()
            }
            PlayTarget.ACTION_SKIP_FORWARD -> skipForward(30_000L)
            PlayTarget.ACTION_SKIP_BACKWARD -> skipBackward(10_000L)
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun ensureForegroundForPlayback(force: Boolean = false) {
        if (destroyed) return
        if (!force && inForeground) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(BOOTSTRAP_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(BOOTSTRAP_CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val title = currentEpisode?.title?.takeIf { it.isNotBlank() } ?: "Pods"
        val subtitle = currentFeed?.title?.takeIf { it.isNotBlank() }
            ?: currentEpisode?.showTitle?.takeIf { it.isNotBlank() }
            ?: "Playing"
        val builder = NotificationCompat.Builder(this, BOOTSTRAP_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pods_notification)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSilent(true)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        sessionActivityIntent?.let { builder.setContentIntent(it) }
        mediaLibrarySession?.let { session ->
            builder.setStyle(MediaStyleNotificationHelper.MediaStyle(session))
        }
        val notif = builder.build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(BOOTSTRAP_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(BOOTSTRAP_NOTIF_ID, notif)
            }
            inForeground = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enter mediaPlayback foreground", e)
        }
    }

    private fun exitForeground() {
        inForeground = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun runOnIo(task: () -> Unit): Boolean = executeIfActive(ioExec, task)

    override fun onTaskRemoved(rootIntent: Intent?) {
        val isPlaying = ::exoPlayer.isInitialized && exoPlayer.isPlaying
        persistCurrentPosition(force = true, pushToLayer = !isPlaying)
        if (!isPlaying && !coordinator.isDesiredPlaying()) {
            exitForeground()
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        taps.reset()
        listening.boundary(false, 1f)
        destroyed = true
        cancelActiveLoad()
        inForeground = false
        persistCurrentPosition(force = true)
        main.removeCallbacksAndMessages(null)
        playingMediaIdSnapshot = null
        activelyPlayingMediaIdSnapshot = null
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
        activeResolveJob?.cancel()
        activeResolveJob = null
        serviceScope.cancel()
        ioExec.shutdown()
        libraryExec.shutdown()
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
        activeResolveJob?.cancel()
        activeResolveJob = null
        activePlaySeq = seq
        clearPendingExternalSelection()
        loadStage = PlaybackLoadStage.IDLE
        playingMediaIdSnapshot = null
        activelyPlayingMediaIdSnapshot = null
        if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.probingPreRoll = false
        }
        if (::exoPlayer.isInitialized) {
            exoPlayer.playWhenReady = false
            exoPlayer.pause()
            if (!episodeReachedReady) {
                cancelActiveLoad()
                exoPlayer.stop()
                app.adCutEngine.cancelActiveProbe(currentEpisode?.mediaUrl)
            }
        }
        inForeground = false
        persistCurrentPosition(force = true)
        scheduleIdleStop()
        publishUiState()
    }

    /** Synchronously resumes a ready episode on the main thread (or restarts if stopped). */
    fun resumeImmediately(seq: Long, seekPositionMs: Long? = null) = runOnMainImmediate {
        if (!coordinator.isRequestActive(seq)) return@runOnMainImmediate
        cancelIdleStop()
        activePlaySeq = seq
        if (!::exoPlayer.isInitialized) return@runOnMainImmediate
        val ep = currentEpisode
        if (episodeReachedReady && exoPlayer.mediaItemCount > 0 && exoPlayer.playbackState == Player.STATE_READY) {
            loadStage = PlaybackLoadStage.IDLE
            if (seekPositionMs != null && seekPositionMs >= 0L) {
                undoBypassCut = null
                forwardingPlayer.seekTo(seekPositionMs)
            }
            ensureForegroundForPlayback()
            activelyPlayingMediaIdSnapshot = currentEpisode?.mediaId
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
            loadStage = if (coordinator.state.value.statusText == PlaybackLoadStage.CHECKING_FEED.statusText) {
                PlaybackLoadStage.CHECKING_FEED
            } else {
                PlaybackLoadStage.CONNECTING
            }
            if (::exoPlayer.isInitialized && exoPlayer.playbackState != Player.STATE_IDLE) {
                if (!episodeReachedReady) {
                    cancelActiveLoad()
                    exoPlayer.playWhenReady = false
                    exoPlayer.stop()
                    app.adCutEngine.cancelActiveProbe(currentEpisode?.mediaUrl)
                } else if (target is PlayTarget.SpecificEpisode &&
                    currentEpisode != null &&
                    (currentEpisode?.feedId != target.feedId || currentEpisode?.id != target.episodeId)
                ) {
                    app.adCutEngine.cancelActiveProbe(currentEpisode?.mediaUrl)
                }
            }
        }
        activeResolveJob?.cancel()
        activeResolveJob = serviceScope.launch(Dispatchers.IO) {
            if (!coordinator.isRequestActive(seq)) return@launch
            val ep = ShortcutPlayResolver.resolve(
                target = target,
                backend = shortcutPlayBackend,
                isRequestActive = { coordinator.isRequestActive(seq) },
                onCheckingFeed = { feed ->
                    coordinator.onCheckingFeed(seq, feed)
                    main.post {
                        if (activePlaySeq == seq && coordinator.isRequestActive(seq)) {
                            loadStage = PlaybackLoadStage.CHECKING_FEED
                        }
                    }
                },
            )
            if (!coordinator.isRequestActive(seq)) return@launch
            if (ep == null) {
                Log.w(TAG, "No playable episode resolved for target $target")
                main.post {
                    if (activePlaySeq == seq && coordinator.isRequestActive(seq)) {
                        coordinator.pauseImmediately()
                    }
                }
                return@launch
            }
            coordinator.onLoadStage(seq, PlaybackLoadStage.CONNECTING)
            main.post {
                if (activePlaySeq == seq && coordinator.isRequestActive(seq)) {
                    loadStage = PlaybackLoadStage.CONNECTING
                }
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

    private fun prepareMediaIdAsync(
        mediaId: String,
        seq: Long,
        startPositionOverrideMs: Long?,
        autoPlay: Boolean,
        externalToken: Long,
    ) {
        runOnIo {
            if (pendingExternalSelectionToken != externalToken) return@runOnIo
            val ep = app.repo.getEpisodeByMediaId(mediaId) ?: run {
                main.post {
                    if (pendingExternalSelectionToken == externalToken) clearPendingExternalSelection()
                }
                return@runOnIo
            }
            prepareResolvedEpisodeAsync(
                ep = ep,
                seq = seq,
                startPositionOverrideMs = startPositionOverrideMs,
                autoPlay = autoPlay,
                fromExternalMediaSelection = true,
                externalToken = externalToken,
            )
        }
    }

    private fun prepareResolvedEpisodeAsync(
        ep: Episode,
        seq: Long,
        startPositionOverrideMs: Long?,
        autoPlay: Boolean = true,
        fromExternalMediaSelection: Boolean = false,
        externalToken: Long = 0L,
    ) {
        if (fromExternalMediaSelection) {
            if (pendingExternalSelectionToken != externalToken) return
        } else if (autoPlay && !coordinator.isRequestActive(seq)) {
            return
        }
        val feed = app.repo.getFeed(ep.feedId)
        val defaults = app.repo.getShowDefaults()
        val rawPrefs = app.repo.getFeedPrefs(ep.feedId)
        val prefs = rawPrefs.resolve(defaults)
        val isSpeedCustom = rawPrefs.isPlaybackSpeedCustom
        val cachedEditMap = app.repo.getEditMapJson(ep.feedId, ep.id)
        val chapters = app.repo.getChapters(ep.feedId, ep.id)
        if (fromExternalMediaSelection) {
            if (pendingExternalSelectionToken != externalToken) return
        } else if (autoPlay && !coordinator.isRequestActive(seq)) {
            return
        }
        if (!fromExternalMediaSelection && autoPlay) {
            coordinator.onEpisodeResolved(seq, ep, feed, chapters, startPositionOverrideMs)
        }
        main.post {
            val effectiveAutoPlay: Boolean
            val effectiveSeq: Long
            if (fromExternalMediaSelection) {
                if (pendingExternalSelectionToken != externalToken || pendingExternalMediaId != ep.mediaId) return@post
                effectiveAutoPlay = pendingExternalWantsPlay
                effectiveSeq = if (effectiveAutoPlay) pendingExternalPlaySeq else seq
                clearPendingExternalSelection()
                if (effectiveAutoPlay) {
                    if (!coordinator.isRequestActive(effectiveSeq)) return@post
                    coordinator.onEpisodeResolved(effectiveSeq, ep, feed, chapters, startPositionOverrideMs)
                }
            } else {
                effectiveAutoPlay = autoPlay
                effectiveSeq = seq
                if (effectiveAutoPlay && !coordinator.isRequestActive(effectiveSeq)) return@post
            }
            startEpisodePlaybackOnMain(
                seq = effectiveSeq,
                ep = ep,
                feed = feed,
                prefs = prefs,
                isSpeedCustomForShow = isSpeedCustom,
                cachedEditMap = cachedEditMap,
                chapters = chapters,
                startPositionOverrideMs = startPositionOverrideMs,
                autoPlay = effectiveAutoPlay,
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
        if (parkedUnprepared) {
            seekParked(positionMs)
            return@runOnMainImmediate
        }
        forwardingPlayer.seekTo(positionMs.coerceAtLeast(0L))
        publishUiState()
        val isPlaying = ::exoPlayer.isInitialized && exoPlayer.isPlaying
        if (currentEpisode?.played == false) persistenceTracker.releasePlayedState()
        // Scrubbing while paused only moves the playhead; it never finishes the episode.
        persistCurrentPosition(force = true, pushToLayer = !isPlaying, finishNearEnd = false)
    }

    /** Nothing is prepared to clamp or save the playhead of a parked episode, so do both here. */
    private fun seekParked(positionMs: Long) {
        val ep = currentEpisode ?: return
        val dur = ep.effectiveDurationMs
        val pos = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        forwardingPlayer.seekTo(pos)
        currentEpisode = ep.copy(positionMs = pos)
        publishUiState()
        runOnIo {
            app.repo.updateEpisodeProgress(feedId = ep.feedId, episodeId = ep.id, positionMs = pos, programmeDurationMs = dur)
            app.layerSync.schedulePass(delayMs = 2_000L)
        }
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
            ensureForegroundForPlayback()
            activelyPlayingMediaIdSnapshot = currentEpisode?.mediaId
            exoPlayer.playWhenReady = true
            exoPlayer.play()
            updateMediaButtonPreferencesIfChanged()
            publishUiState()
            return@runOnMainImmediate
        }
        val cut = lastSkippedCut ?: return@runOnMainImmediate
        undoBypassCut = cut
        lastSkippedCut = null
        forwardingPlayer.seekToRaw(cut.startMs)
        activePlaySeq = coordinator.onExternalPlay()
        ensureForegroundForPlayback()
        exoPlayer.playWhenReady = true
        exoPlayer.play()
        updateMediaButtonPreferencesIfChanged()
        publishUiState()
    }

    fun setPlaybackSpeed(speed: Float, isCustomForShow: Boolean? = null) = runOnMainImmediate {
        val clamped = ShowDefaults.clampSpeed(speed)
        if (isCustomForShow != null) {
            currentSpeedCustomForShow = isCustomForShow
        }
        if (::exoPlayer.isInitialized) {
            exoPlayer.playbackParameters = PlaybackParameters(clamped)
        }
        (app.adCutEngine as? AdCutPlaybackEngine)?.setStreamPlaybackSpeed(currentEpisode?.mediaUrl, clamped)
        updateMediaButtonPreferencesIfChanged()
        publishUiState()
    }

    fun cyclePlaybackSpeed() = runOnMainImmediate {
        val current = if (::exoPlayer.isInitialized) exoPlayer.playbackParameters.speed else app.localPrefs.playbackSpeed
        val next = AndroidAutoLibrary.nextCycleSpeed(current)
        app.controllerImpl.setPlaybackSpeed(next)
    }

    fun setSleepTimer(minutes: Int?) = runOnMainImmediate {
        if (minutes == null || minutes <= 0) {
            sleepEndAtMs = null
        } else {
            sleepEndAtMs = System.currentTimeMillis() + minutes * 60_000L
            scheduleTick()
        }
        publishUiState()
    }

    /**
     * Media id of the episode playing right now, or null. Safe from any thread.
     */
    fun currentPlayingMediaId(): String? = playingMediaIdSnapshot

    /**
     * Media id of the episode actively playing (`playWhenReady` or `isPlaying`), or null when paused.
     * Used by `PodsLayerSync` so newer remote progress can update a paused episode (P2).
     */
    fun currentActivelyPlayingMediaId(): String? = activelyPlayingMediaIdSnapshot

    /**
     * Media id of the episode currently loaded in the player (even while paused!), or null.
     * Used by download-delete and trim guards.
     */
    fun currentLoadedMediaId(): String? = loadedMediaIdSnapshot

    /**
     * Applies newer remote Layer progress to the paused episode (updating `currentEpisode`,
     * seeking ExoPlayer when loaded, and publishing UI state). No-op if actively playing (P2).
     */
    fun applyRemoteProgressIfPaused(
        mediaId: String,
        positionMs: Long,
        played: Boolean,
        playedAt: Long,
        programmeDurationMs: Long = 0L,
    ) {
        main.post {
            if (destroyed) return@post
            val ep = currentEpisode ?: return@post
            if (ep.mediaId != mediaId) return@post
            if (coordinator.isDesiredPlaying()) return@post
            if (::exoPlayer.isInitialized && (exoPlayer.isPlaying || exoPlayer.playWhenReady)) return@post
            if (playedAt > 0L && ep.playedAt > playedAt) return@post

            val targetPos = if (played) 0L else positionMs.coerceAtLeast(0L)
            val updatedEp = ep.copy(
                positionMs = targetPos,
                played = played,
                playedAt = maxOf(ep.playedAt, playedAt),
                completedAt = if (played) maxOf(ep.completedAt, playedAt) else 0L,
                programmeDurationMs = if (programmeDurationMs > 0L) programmeDurationMs else ep.programmeDurationMs,
            )
            currentEpisode = updatedEp
            persistenceTracker.recordSyncedState(updatedEp)

            val playerLoaded = ::exoPlayer.isInitialized &&
                ::forwardingPlayer.isInitialized &&
                PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(
                    updatedEp,
                    exoPlayer.currentMediaItem?.mediaId,
                    exoPlayer.mediaItemCount,
                )
            if (playerLoaded) {
                undoBypassCut = null
                forwardingPlayer.seekTo(targetPos)
            }
            publishUiState()
        }
    }

    /**
     * Syncs local Mark Played / Mark Unplayed / Undo onto the paused `currentEpisode` without
     * seeking ExoPlayer, and keeps the parked playhead from being persisted over it until playback moves on.
     */
    fun syncPausedPlayedState(
        mediaId: String,
        played: Boolean,
        playedAt: Long,
        completedAt: Long,
    ) {
        runOnMainImmediate {
            if (destroyed) return@runOnMainImmediate
            val ep = currentEpisode ?: return@runOnMainImmediate
            if (ep.mediaId != mediaId) return@runOnMainImmediate
            if (coordinator.isDesiredPlaying()) return@runOnMainImmediate
            if (::exoPlayer.isInitialized && (exoPlayer.isPlaying || exoPlayer.playWhenReady)) return@runOnMainImmediate
            currentEpisode = ep.copy(
                played = played,
                playedAt = playedAt,
                completedAt = completedAt,
            )
            persistenceTracker.holdPlayedState(mediaId)
            publishUiState()
        }
    }

    /** True when ExoPlayer currently has a local downloaded file open for [mediaId] (M10). */
    fun isUsingLocalFile(mediaId: String): Boolean =
        loadedMediaIdSnapshot == mediaId && playingLocalPathSnapshot != null

    /**
     * Releases ExoPlayer's open local file handle when paused so deleting a paused episode's
     * download succeeds cleanly and subsequent Resume seamlessly falls back to streaming.
     */
    fun releaseLocalFileHandleIfPaused(mediaId: String) = runOnMainImmediate {
        if (loadedMediaIdSnapshot == mediaId && playingLocalPathSnapshot != null && !coordinator.isDesiredPlaying()) {
            cancelActiveLoad()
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
        activeResolveJob?.cancel()
        activeResolveJob = null
        activePlaySeq = seq
        clearPendingExternalSelection()
        cancelActiveLoad()
        loadStage = PlaybackLoadStage.IDLE
        playingMediaIdSnapshot = null
        activelyPlayingMediaIdSnapshot = null
        loadedMediaIdSnapshot = null
        playingLocalPathSnapshot = null
        currentEpisode = null
        currentFeed = null
        currentChapters = emptyList()
        currentPlan = AdCutPlan.EMPTY
        episodeReachedReady = false
        parkedUnprepared = false
        undoBypassCut = null
        lastSkippedCut = null
        sleepEndAtMs = null
        if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.probingPreRoll = false
        }
        if (::exoPlayer.isInitialized) {
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        app.localPrefs.parkedEpisodeMediaId = null
        app.adCutEngine.cancelActiveProbe(null)
        updateMediaButtonPreferencesIfChanged()
        exitForeground()
        runCatching {
            sendBroadcast(Intent(PlayTarget.ACTION_WIDGETS_CHANGED).setPackage(packageName))
        }
    }

    /**
     * Parks [ep] on the deck in a paused, unprepared (`STATE_IDLE`) state with full MediaSession
     * metadata — zero network requests, zero audio playback, zero ad-probe until the user hits Play.
     */
    fun parkEpisodePaused(
        ep: Episode,
        feed: Feed?,
        chapters: List<Chapter> = emptyList(),
        seq: Long = coordinator.parkEpisodePaused(ep, feed, chapters),
    ) = runOnMainImmediate {
        if (destroyed || seq != coordinator.currentSeq()) return@runOnMainImmediate
        activeResolveJob?.cancel()
        activeResolveJob = null
        activePlaySeq = seq
        clearPendingExternalSelection()
        cancelActiveLoad()
        loadStage = PlaybackLoadStage.IDLE
        playingMediaIdSnapshot = null
        activelyPlayingMediaIdSnapshot = null
        playingLocalPathSnapshot = null
        // While the previous episode is still current, so its cuts can't project onto (or be saved for) this one.
        adSkipController?.clear()
        currentPlan = AdCutPlan.EMPTY
        episodeReachedReady = false
        parkedUnprepared = true
        undoBypassCut = null
        lastSkippedCut = null
        sleepEndAtMs = null
        currentEpisode = ep
        currentFeed = feed
        currentChapters = chapters
        loadedMediaIdSnapshot = ep.mediaId
        app.localPrefs.parkedEpisodeMediaId = ep.mediaId
        if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.probingPreRoll = false
            forwardingPlayer.adCutPlan = AdCutPlan.EMPTY
            forwardingPlayer.fallbackDurationMs = if (ep.effectiveDurationMs > 0L) ep.effectiveDurationMs else C.TIME_UNSET
        }
        if (::exoPlayer.isInitialized) {
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.setMediaItem(buildPlayableMediaItem(ep, feed, resolveEpisodeUri(ep)), ep.parkedStartMs)
        }
        app.adCutEngine.cancelActiveProbe(null)
        updateMediaButtonPreferencesIfChanged()
        exitForeground()
        scheduleIdleStop()
        notifyBrowseTreeChanged(feedId = ep.feedId)
        runCatching {
            sendBroadcast(Intent(PlayTarget.ACTION_WIDGETS_CHANGED).setPackage(packageName))
        }
    }

    /** The service half of [PlaybackSessionCoordinator.refreshParked]. */
    fun refreshParked(seq: Long, parked: Episode, fresh: Episode, chapters: List<Chapter>) = runOnMainImmediate {
        if (destroyed || !parkedUnprepared || activePlaySeq != seq || coordinator.isDesiredPlaying()) return@runOnMainImmediate
        if (currentEpisode?.mediaId != fresh.mediaId) return@runOnMainImmediate
        currentChapters = chapters
        val untouched = forwardingPlayer.currentPosition == parked.parkedStartMs
        currentEpisode = if (untouched) fresh else fresh.copy(positionMs = forwardingPlayer.currentPosition)
        if (untouched && fresh.parkedStartMs != parked.parkedStartMs) forwardingPlayer.seekTo(fresh.parkedStartMs)
        if (fresh.effectiveDurationMs > 0L) forwardingPlayer.fallbackDurationMs = fresh.effectiveDurationMs
        publishUiState()
    }

    @Volatile private var playingMediaIdSnapshot: String? = null
    @Volatile private var activelyPlayingMediaIdSnapshot: String? = null
    @Volatile private var loadedMediaIdSnapshot: String? = null
    @Volatile private var playingLocalPathSnapshot: String? = null

    // -------------------------------------------------------------------------
    // Core Playback Setup
    // -------------------------------------------------------------------------

    private fun startEpisodePlaybackOnMain(
        seq: Long,
        ep: Episode,
        feed: Feed?,
        prefs: EffectiveFeedPrefs,
        isSpeedCustomForShow: Boolean,
        cachedEditMap: String?,
        chapters: List<Chapter>,
        startPositionOverrideMs: Long? = null,
        autoPlay: Boolean = true,
    ) {
        if (autoPlay && !coordinator.isRequestActive(seq)) return
        persistCurrentPosition(force = true)
        if (autoPlay) cancelIdleStop()

        val localFile = ep.localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        val uri = when {
            localFile != null -> Uri.fromFile(localFile)
            ep.mediaUrl.isNotBlank() -> Uri.parse(ep.mediaUrl)
            else -> {
                Log.w(TAG, "Episode ${ep.mediaId} has no local file or mediaUrl")
                if (autoPlay) coordinator.pauseImmediately()
                return
            }
        }
        exoPlayer.setWakeMode(PlaybackPersistenceTracker.wakeModeForSource(localFile != null))
        listening.boundary(exoPlayer.isPlaying, exoPlayer.playbackParameters.speed)
        persistenceTracker.onEpisodeStarted(System.currentTimeMillis())

        val previousMediaUrl = currentEpisode?.mediaUrl
        if (shouldCancelPreviousStream(previousMediaUrl, ep.mediaUrl)) {
            app.adCutEngine.cancelActiveProbe(previousMediaUrl)
        }

        if (autoPlay) {
            activePlaySeq = seq
            app.controllerImpl.onEpisodeStartedRemoveFromQueue(ep.feedId, ep.id)
        }
        // Started, or replaced on the deck by a prepare-only selection: either way it no longer waits there.
        if (autoPlay || app.localPrefs.parkedEpisodeMediaId != ep.mediaId) app.localPrefs.parkedEpisodeMediaId = null
        parkedUnprepared = false
        episodeReachedReady = false
        currentEpisode = ep
        currentFeed = feed
        currentSpeedCustomForShow = isSpeedCustomForShow
        currentChapters = chapters
        val resolvedSpeed = ShowDefaults.clampSpeed(prefs.playbackSpeed)
        exoPlayer.playbackParameters = PlaybackParameters(resolvedSpeed)
        coordinator.applyOptimisticSpeed(resolvedSpeed, isCustomForShow = isSpeedCustomForShow)
        (app.adCutEngine as? AdCutPlaybackEngine)?.setStreamPlaybackSpeed(ep.mediaUrl, resolvedSpeed)
        loadedMediaIdSnapshot = ep.mediaId
        playingLocalPathSnapshot = localFile?.absolutePath
        currentPlan = AdCutPlan.EMPTY
        undoBypassCut = null
        lastSkippedCut = null
        loadStage = if (!autoPlay) {
            PlaybackLoadStage.IDLE
        } else if (localFile != null) {
            PlaybackLoadStage.BUFFERING
        } else {
            PlaybackLoadStage.FETCHING_STREAM
        }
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

        // Scope MediaSource cancellation to THIS load's lifetime, not the coordinator play-request seq!
        // Ordinary pause/resume increments requestSeq while keeping the same MediaSource installed;
        // tying DataSource.open() to requestSeq caused any subsequent seek outside the buffer to throw
        // InterruptedIOException("Playback cancelled") and strand playback in an unrecoverable error.
        cancelActiveLoad()
        val loadCancelled = AtomicBoolean(false)
        activeLoadCancelled = loadCancelled
        val isCancelled = { destroyed || loadCancelled.get() }
        val onStageChanged: (PlaybackLoadStage) -> Unit = { stage ->
            main.post {
                if (destroyed || loadCancelled.get() || currentEpisode?.mediaId != ep.mediaId) return@post
                val curSeq = activePlaySeq
                val allowSeeking = stage == PlaybackLoadStage.SEEKING ||
                    (stage == PlaybackLoadStage.IDLE && loadStage == PlaybackLoadStage.SEEKING)
                if (coordinator.isRequestActive(curSeq) || allowSeeking) {
                    loadStage = stage
                    coordinator.onLoadStage(curSeq, stage)
                }
            }
        }

        val customSource = if (prefs.removeAds) {
            app.adCutEngine.createMediaSource(
                context = this,
                episode = ep,
                feed = feed,
                prefs = prefs,
                cachedEditMapJson = cachedEditMap,
                dataSourceFactory = dataSourceFactory,
                onProbingChanged = { probing ->
                    main.post {
                        if (destroyed || loadCancelled.get() || currentEpisode?.mediaId != ep.mediaId) return@post
                        forwardingPlayer.probingPreRoll = probing
                        publishUiState()
                    }
                },
                onPlanUpdated = { plan ->
                    main.post {
                        if (destroyed || loadCancelled.get()) return@post
                        if (currentEpisode?.mediaId != ep.mediaId) return@post
                        applyAdCutPlan(ep, plan)
                    }
                },
                onStageChanged = onStageChanged,
                isCancelled = isCancelled,
                mediaItem = mediaItem,
            )
        } else null

        // Re-check cancellation right before touching ExoPlayer so audio NEVER starts after Pause!
        if (autoPlay && !coordinator.isRequestActive(seq)) {
            loadCancelled.set(true)
            return
        }

        adSkipController?.clear()
        if (startProgrammeMs > 0L) {
            adSkipController?.setPendingResumePositionMs(uri.toString(), startProgrammeMs)
        }

        if (customSource != null) {
            exoPlayer.setMediaSource(customSource, startProgrammeMs)
        } else {
            if (autoPlay) coordinator.onLoadStage(seq, loadStage)
            val defaultFactory = DefaultMediaSourceFactory(dataSourceFactory)
            exoPlayer.setMediaSource(defaultFactory.createMediaSource(mediaItem), startProgrammeMs)
        }

        if (autoPlay) {
            ensureForegroundForPlayback()
            activelyPlayingMediaIdSnapshot = ep.mediaId
            // Set playWhenReady = true BEFORE prepare() so synchronous STATE_BUFFERING callbacks
            // during cold-start prepare() already see playWhenReady == true and never cancel startup.
            exoPlayer.playWhenReady = true
            exoPlayer.prepare()
            recordListenUsageAsync(ep)
            updateMediaButtonPreferencesIfChanged()
            notifyBrowseTreeChanged(feedId = ep.feedId)
            publishUiState()
            scheduleTick()
        } else {
            // Prepare-only hydration (e.g. prepareFromMediaId): NEVER start audio automatically.
            activelyPlayingMediaIdSnapshot = null
            exoPlayer.playWhenReady = false
            exoPlayer.prepare()
            coordinator.onMetadataHydrated(ep, feed, chapters, startPositionOverrideMs)
            updateMediaButtonPreferencesIfChanged()
        }
    }

    private fun recordListenUsageAsync(ep: Episode) {
        runOnIo {
            val usageRec = app.repo.recordListenUsage(ep.feedId, app.layerSync.deviceTag)
            app.layerSync.pushUsageRecord(usageRec)
            app.controllerImpl.onEpisodePlayedAsync(ep.feedId, ep.id, completed = false)
        }
    }

    private fun applyAdCutPlan(ep: Episode, plan: AdCutPlan) {
        if (destroyed || currentEpisode?.mediaId != ep.mediaId) return
        val localFile = playingLocalPathSnapshot?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        val effectivePlan = if (localFile != null && plan.editMapJson != null && !AdCutPlan.isLocalBoundEditMapJson(plan.editMapJson)) {
            plan.copy(editMapJson = AdCutPlan.bindEditMapJsonToFile(plan.editMapJson, localFile))
        } else {
            plan
        }
        currentPlan = effectivePlan
        forwardingPlayer.adCutPlan = effectivePlan
        if (effectivePlan.programmeDurationMs > 0L) {
            forwardingPlayer.fallbackDurationMs = effectivePlan.programmeDurationMs
        }
        runOnIo {
            // Never let an untied stream map overwrite an existing local-file-bound map in SQLite (P7).
            val jsonToPersist = if (localFile == null &&
                AdCutPlan.isLocalBoundEditMapJson(app.repo.getEditMapJson(ep.feedId, ep.id))
            ) {
                null
            } else {
                effectivePlan.editMapJson
            }
            app.repo.updateAdCutInfo(
                feedId = ep.feedId,
                episodeId = ep.id,
                adCutCount = effectivePlan.cuts.size,
                adCutTotalMs = effectivePlan.totalCutMs,
                programmeDurationMs = effectivePlan.programmeDurationMs,
                editMapJson = jsonToPersist,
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
        is PlayTarget.Search -> resolveVoiceSearchEpisode(target.query)
        PlayTarget.Resume -> currentEpisode
            ?: app.localPrefs.parkedEpisodeMediaId?.let { app.repo.getEpisodeByMediaId(it) }?.takeIf { it.mediaUrl.isNotBlank() }
            ?: app.repo.getInProgressEpisodes(limit = 1).firstOrNull()
            ?: app.repo.computeUnstartedPredictions(maxResults = 1).firstOrNull()?.episode
            ?: app.repo.computePredictions(maxResults = 1).firstOrNull()?.episode
            ?: app.repo.getRecentEpisodes(limit = 1).firstOrNull()
        PlayTarget.Suggested -> app.repo.computeUnstartedPredictions(maxResults = 1).firstOrNull()?.episode
            ?: app.repo.computePredictions(maxResults = 1).firstOrNull()?.episode
            ?: app.repo.getRecentEpisodes(limit = 1).firstOrNull()
    }

    private fun resolveVoiceSearchEpisode(query: String): Episode? {
        val searchResults = app.repo.search(query, emptySet())
        return when (
            val match = AndroidAutoLibrary.resolveVoiceQuery(
                rawQuery = query,
                searchResults = searchResults,
                episodesForFeed = { feedId -> app.repo.getEpisodesForFeed(feedId, limit = 50) },
            )
        ) {
            AndroidAutoLibrary.VoiceSearchResult.Resume -> resolveTargetEpisode(PlayTarget.Resume)
            is AndroidAutoLibrary.VoiceSearchResult.MatchedEpisode -> match.episode
            AndroidAutoLibrary.VoiceSearchResult.NoMatch -> null
        }
    }

    // -------------------------------------------------------------------------
    // Player Listener & Tick Loop (Ad-skip enforcement, persistence, sleep timer)
    // -------------------------------------------------------------------------

    private val playerListener = object : Player.Listener {
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            listening.boundary(exoPlayer.isPlaying && !destroyed, playbackParameters.speed)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            listening.boundary(isPlaying && !destroyed, exoPlayer.playbackParameters.speed)
            if (isPlaying) {
                persistenceTracker.releasePlayedState()
                cancelIdleStop()
                ensureForegroundForPlayback()
                if (exoPlayer.playbackState == Player.STATE_READY && !forwardingPlayer.probingPreRoll) {
                    episodeReachedReady = true
                    loadStage = PlaybackLoadStage.IDLE
                }
                scheduleTick()
            } else {
                inForeground = false
                persistCurrentPosition(force = true)
                scheduleIdleStop()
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
                    runOnIo {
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
            episodeReachedReady = false
            val isCancelled = !coordinator.isDesiredPlaying() ||
                !coordinator.isRequestActive(activePlaySeq) ||
                hasCause(error, InterruptedIOException::class.java)
            if (isCancelled && !coordinator.isDesiredPlaying()) {
                Log.i(TAG, "Suppressed player error after pause/cancel: ${error.errorCodeName}")
                exoPlayer.playWhenReady = false
                loadStage = PlaybackLoadStage.IDLE
                publishUiState()
                return
            }
            Log.w(TAG, "Player error: ${error.errorCodeName} ${error.message}")
            cancelActiveLoad()
            exoPlayer.playWhenReady = false
            loadStage = PlaybackLoadStage.IDLE
            publishUiState(errorMsg = error.localizedMessage ?: "Playback error")
        }
    }

    private fun onEpisodeEnded() {
        val ep = currentEpisode ?: return
        val dur = forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: ep.effectiveDurationMs
        // Keep playWhenReady=false so MediaSession reports STATE_STOPPED with metadata preserved (Nightstand contract!).
        // Zero autoplay: Up Next only ever moves its next episode onto the deck, paused.
        exoPlayer.playWhenReady = false
        exoPlayer.pause()
        loadStage = PlaybackLoadStage.IDLE
        playingMediaIdSnapshot = null
        activelyPlayingMediaIdSnapshot = null
        playingLocalPathSnapshot = null
        val now = System.currentTimeMillis()
        val completedEp = ep.copy(
            positionMs = 0L,
            programmeDurationMs = dur,
            played = true,
            playedAt = now,
            completedAt = now,
        )
        currentEpisode = completedEp
        app.controllerImpl.onEpisodeCompletedOptimistic(ep.feedId, ep.id, now)
        val decision = persistenceTracker.evaluate(completedEp, nowMs = now, force = true)
        runOnIo {
            app.repo.updateEpisodeProgress(
                feedId = ep.feedId,
                episodeId = ep.id,
                positionMs = 0L,
                programmeDurationMs = dur,
                played = true,
                now = now,
            )
            app.controllerImpl.onEpisodePlayedAsync(ep.feedId, ep.id, completed = true)
            if (decision.pushLayer) {
                app.layerSync.pushEpisodeProgress(completedEp)
            }
            app.repo.sweepAutoDeleteDownloads(
                excludeMediaIds = app.controllerImpl.protectedAutoDeleteMediaIds(),
                globalImmediateSinceMs = app.localPrefs.globalImmediateDeleteSinceMs,
            )
            notifyBrowseTreeChanged(feedId = ep.feedId, includeDownloads = true)
        }

        if (app.controllerImpl.advanceQueueOntoDeck(leavingMediaId = ep.mediaId)) return

        scheduleIdleStop()
        updateMediaButtonPreferencesIfChanged()
        publishUiState()

        // Started headless (Android Auto, a widget) and done before startup got to the queue.
        if (!app.controllerImpl.isQueueLoaded()) runOnIo {
            app.controllerImpl.ensureQueueLoaded()
            main.post {
                if (!destroyed && !coordinator.isDesiredPlaying() && currentEpisode?.mediaId == ep.mediaId) {
                    app.controllerImpl.advanceQueueOntoDeck(leavingMediaId = ep.mediaId)
                }
            }
        }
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
                recordAdSkipForUndo(hit, now)
                exoPlayer.seekTo(hit.endMs)
            } else if (undoBypassCut != null && rawPos >= undoBypassCut!!.endMs) {
                undoBypassCut = null
            }
        }

        if (lastSkippedCut != null && now - lastSkippedAtMs > UNDO_WINDOW_MS) {
            lastSkippedCut = null
            updateMediaButtonPreferencesIfChanged()
        }

        // Persist programme-time progress to local SQLite every 20 s while playing (zero Layer IPC during playback).
        // When replaying a finished episode, immediately clear `played` once playback passes 5 s (P6).
        if (exoPlayer.isPlaying) {
            val ep = currentEpisode
            val pos = forwardingPlayer.currentPosition.coerceAtLeast(0L)
            val dur = forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: (ep?.effectiveDurationMs ?: 0L)
            val crossedReplayThreshold = ep != null &&
                PlaybackPersistenceTracker.shouldClearPlayedOnReplay(ep, pos, dur)
            persistCurrentPosition(force = crossedReplayThreshold, pushToLayer = false)
        }

        publishUiState()
    }

    /**
     * Same bookkeeping as [onEpisodeEnded] (played, position 0, Layer push, auto-delete sweep), minus
     * stopping the player: it stays where it was paused, so Resume still finishes the last seconds,
     * while every list, the episode page and other devices see it played right away.
     */
    private fun markNearEndPlayed(ep: Episode, dur: Long, now: Long) {
        val completedEp = ep.copy(
            positionMs = 0L,
            programmeDurationMs = dur,
            played = true,
            playedAt = now,
            completedAt = now,
        )
        currentEpisode = completedEp
        app.controllerImpl.onEpisodeCompletedOptimistic(ep.feedId, ep.id, now)
        val decision = persistenceTracker.evaluate(completedEp, nowMs = now, force = true)
        runOnIo {
            app.repo.updateEpisodeProgress(
                feedId = ep.feedId,
                episodeId = ep.id,
                positionMs = 0L,
                programmeDurationMs = dur,
                played = true,
                now = now,
            )
            app.controllerImpl.onEpisodePlayedAsync(ep.feedId, ep.id, completed = true)
            if (decision.pushLayer) {
                app.layerSync.pushEpisodeProgress(completedEp)
            }
            app.repo.sweepAutoDeleteDownloads(
                excludeMediaIds = app.controllerImpl.protectedAutoDeleteMediaIds(),
                globalImmediateSinceMs = app.localPrefs.globalImmediateDeleteSinceMs,
            )
            notifyBrowseTreeChanged(feedId = ep.feedId, includeDownloads = true)
        }
        if (!destroyed) {
            updateMediaButtonPreferencesIfChanged()
            publishUiState()
        }
    }

    /**
     * [finishNearEnd]: a deliberate stop in the last 30 s marks the episode played (see [Episode.isNearEnd]).
     * Off for scrubbing while paused, which only moves the playhead.
     */
    private fun persistCurrentPosition(force: Boolean, pushToLayer: Boolean = force, finishNearEnd: Boolean = true) {
        val ep = currentEpisode ?: return
        if (!::forwardingPlayer.isInitialized || !::exoPlayer.isInitialized) return
        // P1: Never save position unless ExoPlayer actually holds this episode's MediaItem
        // (guards against metadata-only onPlaybackResumption(isForPlayback=false) cards saving pos=0 on onDestroy).
        if (!PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(
                currentEpisode = ep,
                playerMediaId = exoPlayer.currentMediaItem?.mediaId,
                playerMediaItemCount = exoPlayer.mediaItemCount,
            )
        ) {
            return
        }
        // Waiting on the deck isn't listening: don't bump it into Recent. Real scrubs save in [seekParked].
        if (parkedUnprepared) return
        // Post-STATE_ENDED callbacks (e.g. onIsPlayingChanged(false)) must never overwrite the
        // completed `played = true, positionMs = 0` record with the terminal player position.
        if (exoPlayer.playbackState == Player.STATE_ENDED && ep.played) {
            return
        }
        if (persistenceTracker.isPlayedStateHeld(ep.mediaId)) return
        val now = System.currentTimeMillis()
        val pos = forwardingPlayer.currentPosition.coerceAtLeast(0L)
        val dur = forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: ep.effectiveDurationMs
        if (pos <= 0L && dur <= 0L) return

        // P6: Replaying a finished episode past 5 s (outside tail) clears `played` so progress resumes cleanly.
        val clearPlayed = PlaybackPersistenceTracker.shouldClearPlayedOnReplay(ep, pos, dur)
        val candidateEp = ep.copy(
            positionMs = pos,
            programmeDurationMs = dur,
            played = if (clearPlayed) false else ep.played,
            completedAt = if (clearPlayed) 0L else ep.completedAt,
            playedAt = now,
        )
        // Paused/stopped in the last 30 s (credits, outro): finish it rather than strand it between
        // "in progress" and "played". Only on deliberate stops (force, not ticking), never while it wants to play.
        if (force && !exoPlayer.playWhenReady) {
            if (finishNearEnd && candidateEp.isNearEnd) {
                markNearEndPlayed(ep, dur, now)
                return
            }
            // Already finished and parked in its tail (the onIsPlayingChanged that follows a near-end pause):
            // keep the stored 0 rather than writing the tail position back over it.
            if (ep.played && candidateEp.copy(played = false).isNearEnd) return
        }
        val updatedEp = candidateEp
        val decision = persistenceTracker.evaluate(updatedEp, nowMs = now, force = force || clearPlayed, pushToLayer = pushToLayer)
        if (!decision.saveLocal) return
        listening.boundary(exoPlayer.isPlaying && !destroyed, exoPlayer.playbackParameters.speed)

        val crossedIntoInProgress = ep.positionMs <= 10_000L && pos > 10_000L
        currentEpisode = updatedEp
        runOnIo {
            app.repo.updateEpisodeProgress(
                feedId = ep.feedId,
                episodeId = ep.id,
                positionMs = pos,
                programmeDurationMs = dur,
                played = if (clearPlayed) false else null,
                now = now,
            )
            if (decision.pushLayer) {
                app.layerSync.pushEpisodeProgress(updatedEp)
            }
            if (force || crossedIntoInProgress || clearPlayed) {
                notifyBrowseTreeChanged(feedId = ep.feedId)
            }
        }
    }

    private fun publishUiState(errorMsg: String? = null) {
        val ep = currentEpisode
        val feed = currentFeed
        val playerHasEpisode = ::exoPlayer.isInitialized && PlaybackPersistenceTracker.hasLoadedEpisodeInPlayer(
            currentEpisode = ep,
            playerMediaId = exoPlayer.currentMediaItem?.mediaId,
            playerMediaItemCount = exoPlayer.mediaItemCount,
        )
        val dur = if (playerHasEpisode && ::forwardingPlayer.isInitialized) {
            forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: (ep?.effectiveDurationMs ?: 0L)
        } else ep?.effectiveDurationMs ?: 0L
        val pos = if (playerHasEpisode && ::forwardingPlayer.isInitialized) {
            forwardingPlayer.currentPosition.coerceAtLeast(0L)
        } else ep?.positionMs ?: 0L
        val rawPos = if (playerHasEpisode && ::exoPlayer.isInitialized) {
            exoPlayer.currentPosition.coerceAtLeast(0L)
        } else {
            currentPlan.programmeToRawMs(pos)
        }
        val sleepRem = sleepEndAtMs?.let { (it - System.currentTimeMillis()).coerceAtLeast(0L) }

        val playerPlayWhenReady = ::exoPlayer.isInitialized && exoPlayer.playWhenReady
        val playerIsPlaying = ::exoPlayer.isInitialized && exoPlayer.isPlaying
        val playerPlaybackState = if (::exoPlayer.isInitialized) exoPlayer.playbackState else Player.STATE_IDLE
        val probing = ::forwardingPlayer.isInitialized && forwardingPlayer.probingPreRoll

        playingMediaIdSnapshot = if (playerIsPlaying) ep?.mediaId else null
        activelyPlayingMediaIdSnapshot = if (playerPlayWhenReady || playerIsPlaying) ep?.mediaId else null

        val undoActive = isRecentAdSkipActive()
        if (!undoActive && lastSkippedCut != null) {
            lastSkippedCut = null
            updateMediaButtonPreferencesIfChanged()
        }

        val ui = PlaybackStateUi(
            episode = ep?.withLatestStar(coordinator.state.value.episode)?.copy(positionMs = pos, programmeDurationMs = dur),
            feed = feed,
            isPlaying = playerIsPlaying,
            isBuffering = ::forwardingPlayer.isInitialized && forwardingPlayer.playbackState == Player.STATE_BUFFERING,
            isLoading = loadStage != PlaybackLoadStage.IDLE,
            statusText = loadStage.statusText,
            positionMs = pos,
            rawPositionMs = rawPos,
            durationMs = dur,
            speed = if (::exoPlayer.isInitialized) exoPlayer.playbackParameters.speed else app.localPrefs.playbackSpeed,
            isSpeedCustomForShow = currentSpeedCustomForShow,
            sleepTimerRemainingMs = sleepRem,
            chapters = currentChapters,
            adCutCount = currentPlan.cuts.size,
            adCutTotalMs = currentPlan.totalCutMs,
            adCutSegments = currentPlan.cuts,
            canUndoAdSkip = undoActive,
            lastSkippedAdLabel = if (undoActive) lastSkippedCut?.label else null,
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

    private fun isRecentAdSkipActive(): Boolean =
        lastSkippedCut != null && System.currentTimeMillis() - lastSkippedAtMs <= UNDO_WINDOW_MS

    private fun buildMediaButtonPreferences(): ImmutableList<CommandButton> {
        val speed = if (::exoPlayer.isInitialized) exoPlayer.playbackParameters.speed else app.localPrefs.playbackSpeed
        val undoActive = isRecentAdSkipActive()
        lastButtonSpeed = speed
        lastButtonUndoActive = undoActive

        val buttons = ImmutableList.builder<CommandButton>()
        buttons.add(
            CommandButton.Builder(CommandButton.ICON_SKIP_BACK_10)
                .setCustomIconResId(R.drawable.ic_aa_replay_10)
                .setPlayerCommand(Player.COMMAND_SEEK_BACK)
                .setSlots(CommandButton.SLOT_BACK)
                .setDisplayName("Back 10s")
                .build(),
        )
        buttons.add(
            CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_30)
                .setCustomIconResId(R.drawable.ic_aa_forward_30)
                .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
                .setSlots(CommandButton.SLOT_FORWARD)
                .setDisplayName("Forward 30s")
                .build(),
        )
        val speedIcon = AndroidAutoLibrary.speedIconConstant(speed)
        val speedBuilder = CommandButton.Builder(speedIcon)
            .setSessionCommand(SESSION_COMMAND_CYCLE_SPEED)
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
            .setDisplayName(AndroidAutoLibrary.formatSpeedLabel(speed))
        if (speedIcon == CommandButton.ICON_PLAYBACK_SPEED) {
            speedBuilder.setCustomIconResId(R.drawable.ic_aa_speed)
        }
        buttons.add(speedBuilder.build())

        if (undoActive) {
            buttons.add(
                CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                    .setCustomIconResId(R.drawable.ic_aa_play_ad)
                    .setSessionCommand(SESSION_COMMAND_UNDO_AD_SKIP)
                    .setSlots(CommandButton.SLOT_BACK_SECONDARY, CommandButton.SLOT_OVERFLOW)
                    .setDisplayName("Play skipped ad")
                    .build(),
            )
        }
        return buttons.build()
    }

    private fun updateMediaButtonPreferencesIfChanged() {
        val session = mediaLibrarySession ?: return
        val speed = if (::exoPlayer.isInitialized) exoPlayer.playbackParameters.speed else app.localPrefs.playbackSpeed
        val undoActive = isRecentAdSkipActive()
        if (speed == lastButtonSpeed && undoActive == lastButtonUndoActive) return
        val updated = buildMediaButtonPreferences()
        runOnMainImmediate {
            session.setMediaButtonPreferences(updated)
        }
    }

    /** Notifies connected Android Auto / Nightstand browsers when dynamic tree nodes change. */
    fun notifyBrowseTreeChanged(
        feedId: String? = null,
        includeDownloads: Boolean = false,
        includeShows: Boolean = false,
        includeRecent: Boolean = false,
    ) {
        val session = mediaLibrarySession ?: return
        main.post {
            session.notifyChildrenChanged(NODE_IN_PROGRESS, Int.MAX_VALUE, null)
            session.notifyChildrenChanged(NODE_FOR_YOU, Int.MAX_VALUE, null)
            if (includeDownloads) {
                session.notifyChildrenChanged(NODE_DOWNLOADED, Int.MAX_VALUE, null)
            }
            if (includeShows) {
                session.notifyChildrenChanged(NODE_SUBSCRIPTIONS, Int.MAX_VALUE, null)
            }
            if (includeRecent) {
                session.notifyChildrenChanged(NODE_RECENT, Int.MAX_VALUE, null)
            }
            if (!feedId.isNullOrBlank()) {
                session.notifyChildrenChanged("$FEED_PREFIX$feedId", Int.MAX_VALUE, null)
            }
        }
    }

    // -------------------------------------------------------------------------
    // MediaLibrarySession.Callback — First-Class Android Auto & Nightstand Contract
    // -------------------------------------------------------------------------

    private val browseDataSource = object : AndroidAutoLibrary.BrowseDataSource {
        override fun getPredictions(maxResults: Int): List<PredictedEpisode> =
            app.repo.computeUnstartedPredictions(maxResults = maxResults)

        override fun getParkedEpisode(): Episode? =
            app.localPrefs.parkedEpisodeMediaId?.let { app.repo.getEpisodeByMediaId(it) }?.takeIf { it.mediaUrl.isNotBlank() }

        override fun getAllActiveFeeds(): List<Feed> =
            app.repo.getAllFeeds(includeArchived = false)

        override fun getFeedSortMode(): FeedSortMode =
            app.localPrefs.feedSortMode

        override fun getInProgressEpisodes(limit: Int): List<Episode> =
            app.repo.getInProgressEpisodes(limit = limit)

        override fun getDownloadedEpisodes(): List<Episode> =
            app.repo.getEpisodesByDownloadStates(listOf(DownloadState.DOWNLOADED))

        override fun getRecentEpisodes(limit: Int, offset: Int): List<Episode> =
            app.repo.getRecentEpisodes(limit = limit, offset = offset)

        override fun getEpisodesForFeed(feedId: String, limit: Int, offset: Int): List<Episode> =
            app.repo.getEpisodesForFeed(feedId, limit = limit, offset = offset)

        override fun getFeed(feedId: String): Feed? =
            app.repo.getFeed(feedId)
    }

    private val libraryCallback = object : MediaLibrarySession.Callback {

        @Suppress("DEPRECATION")
        override fun onMediaButtonEvent(
            session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent,
        ): Boolean {
            val key = intent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
            Log.d(TAG, "keyCode=${key.keyCode} action=${key.action} repeatCount=${key.repeatCount} " +
                "downTime=${key.downTime} eventTime=${key.eventTime} deviceId=${key.deviceId} source=${key.source} " +
                "controllerPackage=${controllerInfo.packageName} controllerVersion=${controllerInfo.controllerVersion}")
            return taps.handle(key.keyCode, key.action, key.repeatCount, key.eventTime, key.deviceId, controllerInfo.packageName)
        }

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(SESSION_COMMAND_CYCLE_SPEED)
                .add(SESSION_COMMAND_UNDO_AD_SKIP)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setMediaButtonPreferences(buildMediaButtonPreferences())
                .build()
        }

        override fun onPostConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ) {
            session.setMediaButtonPreferences(buildMediaButtonPreferences())
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> = when (customCommand.customAction) {
            AndroidAutoLibrary.ACTION_CYCLE_SPEED -> {
                cyclePlaybackSpeed()
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            AndroidAutoLibrary.ACTION_UNDO_AD_SKIP -> {
                undoLastAdSkip()
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            else -> super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootExtras = Bundle().apply {
                putBoolean(AndroidAutoLibrary.EXTRA_CONTENT_STYLE_SUPPORTED, true)
                putBoolean(AndroidAutoLibrary.EXTRA_SEARCH_SUPPORTED, true)
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                )
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
                )
            }
            val rootParams = LibraryParams.Builder()
                .setRecent(params?.isRecent == true)
                .setOffline(params?.isOffline == true)
                .setSuggested(params?.isSuggested == true)
                .setExtras(rootExtras)
                .build()
            val rootId = AndroidAutoLibrary.resolveRootId(
                browserPackage = browser.packageName,
                isSuggested = params?.isSuggested == true,
                isRecent = params?.isRecent == true,
            )
            return Futures.immediateFuture(LibraryResult.ofItem(browsableNodeForId(rootId), rootParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = libraryExec.submit(
            Callable {
                val children = AndroidAutoLibrary.resolveChildren(parentId, page, pageSize, browseDataSource)
                val items = children.map { browseChildToMediaItem(it) }
                LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
            },
        )

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = libraryExec.submit(
            Callable {
                val item: MediaItem? = when {
                    mediaId == ROOT_ID ||
                        mediaId == NODE_FOR_YOU ||
                        mediaId == NODE_SUBSCRIPTIONS ||
                        mediaId == NODE_IN_PROGRESS ||
                        mediaId == NODE_DOWNLOADED ||
                        mediaId == NODE_RECENT -> browsableNodeForId(mediaId)
                    mediaId.startsWith(FEED_PREFIX) ->
                        app.repo.getFeed(mediaId.removePrefix(FEED_PREFIX))?.let(::feedToBrowseItem)
                    else -> app.repo.getEpisodeByMediaId(mediaId)?.let { ep ->
                        episodeToBrowseItem(ep, app.repo.getFeed(ep.feedId))
                    }
                }
                if (item != null) {
                    LibraryResult.ofItem(item, null)
                } else {
                    LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
                }
            },
        )

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = libraryExec.submit(
            Callable {
                val trimmed = query.trim()
                val count = if (trimmed.isEmpty()) {
                    0
                } else {
                    AndroidAutoLibrary.buildBrowseSearchResults(app.repo.search(trimmed, emptySet())).size
                }
                session.notifySearchResultChanged(browser, query, count, params)
                LibraryResult.ofVoid()
            },
        )

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = libraryExec.submit(
            Callable {
                val trimmed = query.trim()
                if (trimmed.isEmpty()) {
                    return@Callable LibraryResult.ofItemList(ImmutableList.of(), params)
                }
                val safePage = page.coerceAtLeast(0)
                val safeSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
                val offset = safePage * safeSize
                val all = AndroidAutoLibrary.buildBrowseSearchResults(app.repo.search(trimmed, emptySet()))
                val items = all.drop(offset).take(safeSize).map { browseChildToMediaItem(it) }
                LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
            },
        )

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = libraryExec.submit(
            Callable {
                mediaItems.map { resolveIncomingMediaItem(it) }.toMutableList()
            },
        )

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = libraryExec.submit(
            Callable {
                val safeIdx = if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceAtLeast(0)
                val first = mediaItems.getOrNull(safeIdx)
                val searchQuery = first?.requestMetadata?.searchQuery
                if (searchQuery != null) {
                    val ep = if (searchQuery.isBlank()) {
                        resolveTargetEpisode(PlayTarget.Resume)
                    } else {
                        resolveVoiceSearchEpisode(searchQuery)
                    }
                    if (ep != null) {
                        val feed = app.repo.getFeed(ep.feedId)
                        val built = buildPlayableMediaItem(ep, feed, resolveEpisodeUri(ep))
                        val pos = if (ep.played) 0L else ep.positionMs.coerceAtLeast(0L)
                        return@Callable MediaSession.MediaItemsWithStartPosition(listOf(built), 0, pos)
                    }
                    return@Callable MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)
                }

                val firstId = first?.mediaId
                val ep = when {
                    firstId == null -> null
                    firstId.startsWith(FEED_PREFIX) ->
                        resolveTargetEpisode(PlayTarget.NextUnplayed(firstId.removePrefix(FEED_PREFIX)))
                    else -> app.repo.getEpisodeByMediaId(firstId)
                }
                if (ep != null) {
                    val feed = app.repo.getFeed(ep.feedId)
                    val built = buildPlayableMediaItem(ep, feed, resolveEpisodeUri(ep))
                    val pos = if (startPositionMs != C.TIME_UNSET && startPositionMs > 0L) startPositionMs
                    else if (ep.played) 0L else ep.positionMs
                    return@Callable MediaSession.MediaItemsWithStartPosition(listOf(built), 0, pos)
                }
                val resolved = mediaItems.map { resolveIncomingMediaItem(it) }
                MediaSession.MediaItemsWithStartPosition(resolved, safeIdx, startPositionMs)
            },
        )

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = libraryExec.submit(
            Callable {
                val plan = AndroidAutoLibrary.resolveResumptionPlan(
                    isForPlayback = isForPlayback,
                    currentEpisode = currentEpisode,
                    currentFeed = currentFeed,
                    source = browseDataSource,
                ) ?: return@Callable MediaSession.MediaItemsWithStartPosition(
                    emptyList(),
                    C.INDEX_UNSET,
                    C.TIME_UNSET,
                )

                val built = buildPlayableMediaItem(plan.episode, plan.feed, resolveEpisodeUri(plan.episode))
                if (!isForPlayback) {
                    // Metadata-only hydration (SystemUI / Android Auto resume card): NEVER start audio!
                    val chapters = app.repo.getChapters(plan.episode.feedId, plan.episode.id)
                    main.post {
                        if (currentEpisode == null && !coordinator.isDesiredPlaying()) {
                            currentEpisode = plan.episode
                            currentFeed = plan.feed
                            currentChapters = chapters
                            loadedMediaIdSnapshot = plan.episode.mediaId
                            if (::forwardingPlayer.isInitialized && plan.episode.effectiveDurationMs > 0L) {
                                forwardingPlayer.fallbackDurationMs = plan.episode.effectiveDurationMs
                            }
                            coordinator.onMetadataHydrated(
                                episode = plan.episode,
                                feed = plan.feed,
                                chapters = chapters,
                                startPositionOverrideMs = plan.startPositionMs,
                            )
                        }
                    }
                }
                MediaSession.MediaItemsWithStartPosition(listOf(built), 0, plan.startPositionMs)
            },
        )
    }

    private fun browsableNodeForId(id: String): MediaItem {
        val tab = AndroidAutoLibrary.TOP_LEVEL_TABS.firstOrNull { it.id == id }
        if (tab != null) {
            return browsableNode(
                id = tab.id,
                title = tab.title,
                iconUri = resourceDrawableUri(tab.iconResName),
                browsableStyle = tab.browsableStyle,
                playableStyle = tab.playableStyle,
            )
        }
        return when (id) {
            NODE_RECENT -> browsableNode(
                id = NODE_RECENT,
                title = "Recent",
                browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
                playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
            else -> browsableNode(
                id = ROOT_ID,
                title = "Pods",
                iconUri = resourceDrawableUri("ic_pods_notification"),
                browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                playableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
        }
    }

    private fun browseChildToMediaItem(child: AndroidAutoLibrary.BrowseChild): MediaItem = when (child) {
        is AndroidAutoLibrary.BrowseChild.Tab -> browsableNode(
            id = child.spec.id,
            title = child.spec.title,
            iconUri = resourceDrawableUri(child.spec.iconResName),
            browsableStyle = child.spec.browsableStyle,
            playableStyle = child.spec.playableStyle,
        )
        is AndroidAutoLibrary.BrowseChild.Show -> feedToBrowseItem(child.feed)
        is AndroidAutoLibrary.BrowseChild.EpisodeEntry -> episodeToBrowseItem(child.episode, child.feed)
    }

    private fun resourceDrawableUri(drawableName: String): Uri =
        Uri.parse("android.resource://$packageName/drawable/$drawableName")

    private fun resolveIncomingMediaItem(item: MediaItem): MediaItem {
        val query = item.requestMetadata.searchQuery
        val ep = when {
            query != null -> if (query.isBlank()) resolveTargetEpisode(PlayTarget.Resume) else resolveVoiceSearchEpisode(query)
            item.mediaId.startsWith(FEED_PREFIX) ->
                resolveTargetEpisode(PlayTarget.NextUnplayed(item.mediaId.removePrefix(FEED_PREFIX)))
            else -> app.repo.getEpisodeByMediaId(item.mediaId)
        } ?: return item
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
        private const val UNDO_WINDOW_MS = 15_000L
        private const val BROWSE_NOTIFY_DEBOUNCE_MS = 400L
        const val EXTRA_STARTED_FOREGROUND = "started_foreground"
        const val EXTRA_PLAY_SEQ = "play_seq"
        const val EXTRA_START_POSITION_MS = "start_position_ms"
        private const val BOOTSTRAP_CHANNEL_ID = "default_channel_id"
        private const val BOOTSTRAP_NOTIF_ID = 1001

        const val ROOT_ID = AndroidAutoLibrary.ROOT_ID
        const val NODE_FOR_YOU = AndroidAutoLibrary.NODE_FOR_YOU
        const val NODE_SUBSCRIPTIONS = AndroidAutoLibrary.NODE_SUBSCRIPTIONS
        const val NODE_IN_PROGRESS = AndroidAutoLibrary.NODE_IN_PROGRESS
        const val NODE_DOWNLOADED = AndroidAutoLibrary.NODE_DOWNLOADED
        const val NODE_RECENT = AndroidAutoLibrary.NODE_RECENT
        const val FEED_PREFIX = AndroidAutoLibrary.FEED_PREFIX
        const val MAX_PAGE_SIZE = AndroidAutoLibrary.MAX_PAGE_SIZE

        val SESSION_COMMAND_CYCLE_SPEED: SessionCommand by lazy {
            SessionCommand(AndroidAutoLibrary.ACTION_CYCLE_SPEED, Bundle())
        }
        val SESSION_COMMAND_UNDO_AD_SKIP: SessionCommand by lazy {
            SessionCommand(AndroidAutoLibrary.ACTION_UNDO_AD_SKIP, Bundle())
        }

        private fun hasCause(t: Throwable?, target: Class<out Throwable>): Boolean {
            var cur = t
            while (cur != null) {
                if (target.isInstance(cur)) return true
                cur = cur.cause
            }
            return false
        }

        // Nightstand & AntennaPod L browse extras
        const val EXTRA_PLAYED = AndroidAutoLibrary.EXTRA_PLAYED
        const val EXTRA_POSITION_MS = AndroidAutoLibrary.EXTRA_POSITION_MS
        const val EXTRA_DURATION_MS = AndroidAutoLibrary.EXTRA_DURATION_MS
        // Verified Media3 1.10.0 Android Auto completion & download extras
        const val EXTRA_COMPLETION_STATUS = AndroidAutoLibrary.EXTRA_COMPLETION_STATUS
        const val EXTRA_COMPLETION_PERCENTAGE = AndroidAutoLibrary.EXTRA_COMPLETION_PERCENTAGE
        const val EXTRA_DOWNLOAD_STATUS = AndroidAutoLibrary.EXTRA_DOWNLOAD_STATUS

        @Volatile
        var instance: PodsPlaybackService? = null
            private set

        fun browsableNode(
            id: String,
            title: String,
            iconUri: Uri? = null,
            browsableStyle: Int? = null,
            playableStyle: Int? = null,
        ): MediaItem {
            val extras = if (browsableStyle != null || playableStyle != null) {
                Bundle().apply {
                    if (browsableStyle != null) {
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, browsableStyle)
                    }
                    if (playableStyle != null) {
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, playableStyle)
                    }
                }
            } else null
            return MediaItem.Builder()
                .setMediaId(id)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title)
                        .setArtworkUri(iconUri)
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setExtras(extras)
                        .build(),
                )
                .build()
        }

        fun feedToBrowseItem(feed: Feed): MediaItem {
            val extras = Bundle().apply {
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
                )
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
                )
            }
            return MediaItem.Builder()
                .setMediaId("$FEED_PREFIX${feed.id}")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(feed.title)
                        .setSubtitle(feed.cadenceSummary.ifBlank { feed.author })
                        .setAlbumTitle(feed.title)
                        .setArtist(feed.title)
                        .setArtworkUri(PodsArtworkProvider.uriFor(feed.imageUrl, ArtworkCache.TILE))
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setExtras(extras)
                        .build(),
                )
                .build()
        }

        fun buildEpisodeExtras(ep: Episode): Bundle = Bundle().apply {
            val computed = AndroidAutoLibrary.computeEpisodeExtras(ep)
            putInt(EXTRA_COMPLETION_STATUS, computed.completionStatus)
            computed.completionPercentage?.let { putDouble(EXTRA_COMPLETION_PERCENTAGE, it) }
            putLong(EXTRA_DOWNLOAD_STATUS, computed.downloadStatus)
            putBoolean(EXTRA_PLAYED, computed.played)
            putLong(EXTRA_POSITION_MS, computed.positionMs)
            putLong(EXTRA_DURATION_MS, computed.durationMs)
        }

        fun episodeToBrowseItem(ep: Episode, feed: Feed? = null): MediaItem {
            val showTitle = feed?.title?.takeIf { it.isNotBlank() } ?: ep.showTitle
            val artUri = PodsArtworkProvider.uriFor(
                AndroidAutoLibrary.resolveArtworkUrl(ep, feed),
                ArtworkCache.TILE,
            )
            return MediaItem.Builder()
                .setMediaId(ep.mediaId)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(ep.title)
                        .setSubtitle(showTitle)
                        .setAlbumTitle(showTitle)
                        .setArtist(showTitle)
                        .setArtworkUri(artUri)
                        .setDurationMs(ep.effectiveDurationMs.takeIf { it > 0L })
                        .setIsBrowsable(false)
                        .setIsPlayable(ep.mediaUrl.isNotBlank() || !ep.localPath.isNullOrBlank())
                        .setExtras(buildEpisodeExtras(ep))
                        .build(),
                )
                .build()
        }

        fun buildPlayableMediaItem(ep: Episode, feed: Feed?, uri: Uri?): MediaItem {
            val showTitle = feed?.title?.takeIf { it.isNotBlank() } ?: ep.showTitle
            val artUri = PodsArtworkProvider.uriFor(
                AndroidAutoLibrary.resolveArtworkUrl(ep, feed),
                ArtworkCache.LARGE,
            )
            return MediaItem.Builder()
                .setMediaId(ep.mediaId)
                .setUri(uri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(ep.title)
                        .setSubtitle(showTitle)
                        .setAlbumTitle(showTitle) // Exact METADATA_KEY_ALBUM for Nightstand.currentIsPodcast()
                        .setArtist(showTitle)
                        .setArtworkUri(artUri)
                        .setDurationMs(ep.effectiveDurationMs.takeIf { it > 0L })
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .setExtras(buildEpisodeExtras(ep))
                        .build(),
                )
                .build()
        }

        /** True whenever switching playback to a different media URL so any previous stream stops downloading immediately. */
        internal fun shouldCancelPreviousStream(previousMediaUrl: String?, nextMediaUrl: String?): Boolean =
            !previousMediaUrl.isNullOrBlank() && previousMediaUrl != nextMediaUrl

        /** Executes [task] on [executor] only while it is active; returns false safely after shutdown. */
        internal fun executeIfActive(executor: ExecutorService, task: () -> Unit): Boolean {
            if (executor.isShutdown || executor.isTerminated) return false
            return try {
                executor.execute(task)
                true
            } catch (_: RejectedExecutionException) {
                false
            }
        }
    }
}
