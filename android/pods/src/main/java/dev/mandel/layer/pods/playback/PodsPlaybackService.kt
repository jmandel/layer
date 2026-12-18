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
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PlaybackStateUi
import dev.mandel.layer.pods.refresh.RefreshEngine
import dev.mandel.layer.pods.sync.Keys
import java.io.File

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
    private var currentEpisode: Episode? = null
    private var currentFeed: Feed? = null
    private var currentPlan: AdCutPlan = AdCutPlan.EMPTY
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

        forwardingPlayer = PodsForwardingPlayer(exoPlayer, skipCtrl) { mediaId, startPositionMs ->
            val ep = app.repo.getEpisodeByMediaId(mediaId) ?: return@PodsForwardingPlayer false
            val feed = app.repo.getFeed(ep.feedId)
            val overridePos = if (startPositionMs != C.TIME_UNSET && startPositionMs >= 0L) startPositionMs else null
            startEpisodePlayback(ep, feed, startPositionOverrideMs = overridePos)
            true
        }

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
        if (intent?.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false) == true) {
            enterForegroundImmediately()
        }
        when (intent?.action) {
            PlayTarget.ACTION_PLAY_TARGET -> {
                val target = PlayTarget.decode(intent.getStringExtra(PlayTarget.EXTRA_TARGET))
                if (target != null) {
                    main.post { playTarget(target) }
                }
            }
            PlayTarget.ACTION_TOGGLE_PLAY -> main.post { togglePlayPause() }
            PlayTarget.ACTION_SKIP_FORWARD -> main.post { skipForward(30_000L) }
            PlayTarget.ACTION_SKIP_BACKWARD -> main.post { skipBackward(10_000L) }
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
        (app.adCutEngine as? AdCutPlaybackEngine)?.attachSkipController(null, null)
        adSkipController?.clear()
        adSkipController = null
        mediaLibrarySession?.release()
        mediaLibrarySession = null
        exoPlayer.removeListener(playerListener)
        exoPlayer.release()
        if (instance === this) instance = null
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // Public commands invoked by PodsControllerImpl & PlayTargetReceiver
    // -------------------------------------------------------------------------

    fun playTarget(target: PlayTarget) {
        val ep = resolveTargetEpisode(target)
        if (ep == null) {
            Log.w(TAG, "No playable episode resolved for target $target")
            return
        }
        playEpisode(ep.feedId, ep.id)
    }

    fun playEpisode(feedId: String, episodeId: String) {
        val ep = app.repo.getEpisode(feedId, episodeId) ?: return
        val feed = app.repo.getFeed(feedId)
        startEpisodePlayback(ep, feed)
    }

    fun togglePlayPause() {
        if (!::exoPlayer.isInitialized) return
        if (exoPlayer.isPlaying) {
            exoPlayer.pause()
        } else if (exoPlayer.mediaItemCount > 0) {
            if (exoPlayer.playbackState == Player.STATE_ENDED) {
                exoPlayer.seekTo(0L)
            }
            exoPlayer.play()
        } else {
            playTarget(PlayTarget.Resume)
        }
    }

    fun seekToProgramme(positionMs: Long) {
        if (!::forwardingPlayer.isInitialized) return
        undoBypassCut = null
        forwardingPlayer.seekTo(positionMs.coerceAtLeast(0L))
        publishUiState()
        persistCurrentPosition(force = true)
    }

    fun skipForward(deltaMs: Long = 30_000L) {
        if (!::forwardingPlayer.isInitialized) return
        seekToProgramme(forwardingPlayer.currentPosition + deltaMs)
    }

    fun skipBackward(deltaMs: Long = 10_000L) {
        if (!::forwardingPlayer.isInitialized) return
        seekToProgramme((forwardingPlayer.currentPosition - deltaMs).coerceAtLeast(0L))
    }

    fun undoLastAdSkip() {
        val ctrl = adSkipController
        if (ctrl != null && ctrl.undoLastSkip()) {
            lastSkippedCut = null
            exoPlayer.play()
            publishUiState()
            return
        }
        val cut = lastSkippedCut ?: return
        undoBypassCut = cut
        lastSkippedCut = null
        forwardingPlayer.seekToRaw(cut.startMs)
        exoPlayer.play()
        publishUiState()
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        exoPlayer.playbackParameters = PlaybackParameters(clamped)
        (app.adCutEngine as? AdCutPlaybackEngine)?.setStreamPlaybackSpeed(currentEpisode?.mediaUrl, clamped)
        publishUiState()
    }

    fun setSleepTimer(minutes: Int?) {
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
     * Media id of the episode playing right now, or null. Safe from any thread
     * (PodsLayerSync calls it on its own executor): ExoPlayer may only be touched
     * on the main thread, so this reads a snapshot refreshed by [publishUiState].
     */
    fun currentPlayingMediaId(): String? = playingMediaIdSnapshot

    @Volatile private var playingMediaIdSnapshot: String? = null

    // -------------------------------------------------------------------------
    // Core Playback Setup
    // -------------------------------------------------------------------------

    private fun startEpisodePlayback(ep: Episode, feed: Feed?, startPositionOverrideMs: Long? = null) {
        persistCurrentPosition(force = true)

        val localFile = ep.localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        val uri = when {
            localFile != null -> Uri.fromFile(localFile)
            ep.mediaUrl.isNotBlank() -> Uri.parse(ep.mediaUrl)
            else -> {
                Log.w(TAG, "Episode ${ep.mediaId} has no local file or mediaUrl")
                return
            }
        }

        currentEpisode = ep
        currentFeed = feed
        currentPlan = AdCutPlan.EMPTY
        undoBypassCut = null
        lastSkippedCut = null
        forwardingPlayer.adCutPlan = AdCutPlan.EMPTY
        forwardingPlayer.probingPreRoll = false
        forwardingPlayer.fallbackDurationMs = if (ep.effectiveDurationMs > 0L) ep.effectiveDurationMs else C.TIME_UNSET

        val prefs = app.repo.getFeedPrefs(ep.feedId)
        val cachedEditMap = app.repo.getEditMapJson(ep.feedId, ep.id)
        val ua = RefreshEngine.resolveUserAgent(prefs.userAgent)
        val okHttpFactory = OkHttpDataSource.Factory(app.httpClient).apply {
            if (ua != null) setUserAgent(ua)
        }
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)

        val mediaItem = buildPlayableMediaItem(ep, feed, uri)
        val startProgrammeMs = startPositionOverrideMs ?: if (ep.played) 0L else ep.positionMs.coerceAtLeast(0L)

        val customSource = if (prefs.removeAds) {
            app.adCutEngine.createMediaSource(
                context = this,
                episode = ep,
                prefs = prefs,
                cachedEditMapJson = cachedEditMap,
                dataSourceFactory = dataSourceFactory,
                onProbingChanged = { probing ->
                    main.post {
                        forwardingPlayer.probingPreRoll = probing
                        publishUiState()
                    }
                },
                onPlanUpdated = { plan ->
                    main.post {
                        applyAdCutPlan(ep, plan)
                    }
                },
            )
        } else null

        adSkipController?.clear()
        if (startProgrammeMs > 0L) {
            adSkipController?.setPendingResumePositionMs(uri.toString(), startProgrammeMs)
        }

        if (customSource != null) {
            exoPlayer.setMediaSource(customSource, startProgrammeMs)
        } else {
            val defaultFactory = DefaultMediaSourceFactory(dataSourceFactory)
            exoPlayer.setMediaSource(defaultFactory.createMediaSource(mediaItem), startProgrammeMs)
        }

        exoPlayer.prepare()
        exoPlayer.playWhenReady = true

        // Record usage histogram for hour-of-week affinity & positive online ML feedback
        val usageRec = app.repo.recordListenUsage(ep.feedId, app.layerSync.deviceTag)
        app.layerSync.pushUsageRecord(usageRec)
        app.controllerImpl.onEpisodePlayedAsync(ep.feedId, ep.id, completed = false)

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
        app.repo.updateAdCutInfo(
            feedId = ep.feedId,
            episodeId = ep.id,
            adCutCount = plan.cuts.size,
            adCutTotalMs = plan.totalCutMs,
            programmeDurationMs = plan.programmeDurationMs,
            editMapJson = plan.editMapJson,
        )
        publishUiState()
    }

    private fun resolveTargetEpisode(target: PlayTarget): Episode? = when (target) {
        is PlayTarget.SpecificEpisode -> app.repo.getEpisode(target.feedId, target.episodeId)
        is PlayTarget.Latest -> app.repo.getEpisodesForFeed(target.feedId, limit = 1).firstOrNull()
        is PlayTarget.NextUnplayed -> app.repo.getEpisodesForFeed(target.feedId, limit = 100)
            .firstOrNull { !it.played && it.mediaUrl.isNotBlank() }
            ?: app.repo.getEpisodesForFeed(target.feedId, limit = 1).firstOrNull()
        PlayTarget.Queue -> app.repo.getQueue().firstOrNull { !it.played && it.mediaUrl.isNotBlank() }
            ?: app.repo.getQueue().firstOrNull { it.mediaUrl.isNotBlank() }
        PlayTarget.Resume -> currentEpisode
            ?: app.repo.getInProgressEpisodes(limit = 1).firstOrNull()
            ?: app.repo.getQueue().firstOrNull { !it.played && it.mediaUrl.isNotBlank() }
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
                // Only persist programme duration when ad-skip is settled & not bypassed (Win 5 guard!)
                val ep = currentEpisode
                val ctrl = adSkipController
                val settled = ctrl == null || (ctrl.isDurationSettled && ctrl.editMap.bypassedSpans.isEmpty())
                val dur = forwardingPlayer.duration
                if (ep != null && settled && dur != C.TIME_UNSET && dur > 0L && ep.programmeDurationMs != dur) {
                    app.repo.updateEpisodeProgress(
                        feedId = ep.feedId,
                        episodeId = ep.id,
                        positionMs = forwardingPlayer.currentPosition,
                        programmeDurationMs = dur,
                    )
                }
            }
            publishUiState()
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Player error: ${error.errorCodeName} ${error.message}")
            publishUiState(errorMsg = error.localizedMessage ?: "Playback error")
        }
    }

    private fun onEpisodeEnded() {
        val ep = currentEpisode ?: return
        val dur = forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: ep.effectiveDurationMs
        // Keep playWhenReady=false so MediaSession reports STATE_STOPPED with metadata preserved (Nightstand contract!)
        exoPlayer.playWhenReady = false
        app.repo.updateEpisodeProgress(
            feedId = ep.feedId,
            episodeId = ep.id,
            positionMs = dur,
            programmeDurationMs = dur,
            played = true,
        )
        app.repo.removeFromQueue(ep.feedId, ep.id)
        app.controllerImpl.onEpisodePlayedAsync(ep.feedId, ep.id, completed = true)
        app.layerSync.schedulePass(delayMs = 500L)
        app.repo.sweepAutoDeleteDownloads()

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
            exoPlayer.pause()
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
            app.repo.updateEpisodeProgress(
                feedId = ep.feedId,
                episodeId = ep.id,
                positionMs = pos,
                programmeDurationMs = dur,
            )
            currentEpisode = ep.copy(positionMs = pos, programmeDurationMs = dur)
            app.layerSync.schedulePass(delayMs = 2_000L)
        }
    }

    private fun publishUiState(errorMsg: String? = null) {
        val ep = currentEpisode
        val feed = currentFeed ?: ep?.let { app.repo.getFeed(it.feedId) }
        val dur = if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: (ep?.effectiveDurationMs ?: 0L)
        } else ep?.effectiveDurationMs ?: 0L
        val pos = if (::forwardingPlayer.isInitialized) {
            forwardingPlayer.currentPosition.coerceAtLeast(0L)
        } else ep?.positionMs ?: 0L
        val sleepRem = sleepEndAtMs?.let { (it - System.currentTimeMillis()).coerceAtLeast(0L) }
        val chapters = if (ep != null) app.repo.getChapters(ep.feedId, ep.id) else emptyList()

        val playing = ::exoPlayer.isInitialized && exoPlayer.isPlaying
        playingMediaIdSnapshot = if (playing) ep?.mediaId else null

        val ui = PlaybackStateUi(
            episode = ep?.copy(positionMs = pos, programmeDurationMs = dur),
            feed = feed,
            isPlaying = playing,
            isBuffering = ::forwardingPlayer.isInitialized && forwardingPlayer.playbackState == Player.STATE_BUFFERING,
            positionMs = pos,
            durationMs = dur,
            speed = if (::exoPlayer.isInitialized) exoPlayer.playbackParameters.speed else 1f,
            sleepTimerRemainingMs = sleepRem,
            sleepAtEndOfEpisode = sleepAtEndOfEpisode,
            chapters = chapters,
            adCutCount = currentPlan.cuts.size,
            adCutTotalMs = currentPlan.totalCutMs,
            adCutSegments = currentPlan.cuts,
            canUndoAdSkip = lastSkippedCut != null,
            lastSkippedAdLabel = lastSkippedCut?.label,
            error = errorMsg,
        )
        app.controllerImpl.updatePlaybackState(ui)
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
                    browsableNode(NODE_QUEUE, "Queue"),
                )
                parentId == NODE_SUBSCRIPTIONS -> {
                    val feeds = app.repo.getAllFeeds(includeArchived = false)
                    feeds.drop(offset).take(safeSize).map { feedToBrowseItem(it) }
                }
                parentId == NODE_RECENT -> {
                    app.repo.getRecentEpisodes(limit = safeSize, offset = offset)
                        .map { episodeToBrowseItem(it) }
                }
                parentId == NODE_QUEUE -> {
                    app.repo.getQueue().drop(offset).take(safeSize)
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
        private const val BOOTSTRAP_CHANNEL_ID = "default_channel_id"
        private const val BOOTSTRAP_NOTIF_ID = 1001

        const val ROOT_ID = "root"
        const val NODE_SUBSCRIPTIONS = "subscriptions"
        const val NODE_RECENT = "recent"
        const val NODE_QUEUE = "queue"
        const val FEED_PREFIX = "feed:"
        const val MAX_PAGE_SIZE = 100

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
