package dev.mandel.layer.pods

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.pods.db.FeedShellInput
import dev.mandel.layer.pods.db.PodsLocalPrefs
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.download.EpisodeDownloader
import dev.mandel.layer.pods.download.PredictiveCacheManager
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeDetailState
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.FeedViewMode
import dev.mandel.layer.pods.model.HomeState
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PlaybackStateUi
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.PredictionsState
import dev.mandel.layer.pods.model.SearchFilter
import dev.mandel.layer.pods.model.SearchResults
import dev.mandel.layer.pods.model.ShowDetailState
import dev.mandel.layer.pods.playback.PlaybackSessionCoordinator
import dev.mandel.layer.pods.playback.PodsPlaybackService
import dev.mandel.layer.pods.refresh.RefreshEngine
import dev.mandel.layer.pods.rss.OpmlParser
import dev.mandel.layer.pods.sync.Keys
import dev.mandel.layer.pods.sync.PodsLayerSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PodsControllerImpl(
    private val context: Context,
    private val repo: PodsRepository,
    private val localPrefs: PodsLocalPrefs,
    private val layerSync: PodsLayerSync,
    private val refreshEngine: RefreshEngine,
    private val downloader: EpisodeDownloader,
    private val predictiveCache: PredictiveCacheManager,
) : PodsController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    private val _homeState = MutableStateFlow(
        HomeState(
            sortMode = localPrefs.feedSortMode,
            viewMode = localPrefs.feedViewMode,
        ),
    )
    override val homeState: StateFlow<HomeState> = _homeState.asStateFlow()

    private val _predictionsState = MutableStateFlow(
        PredictionsState(cacheStatus = predictiveCache.status.value),
    )
    override val predictionsState: StateFlow<PredictionsState> = _predictionsState.asStateFlow()

    internal val playbackCoordinator = PlaybackSessionCoordinator()
    override val playbackState: StateFlow<PlaybackStateUi> = playbackCoordinator.state

    private val _archivedFeeds = MutableStateFlow<List<Feed>>(emptyList())
    override val archivedFeeds: StateFlow<List<Feed>> = _archivedFeeds.asStateFlow()

    private val _episodeDisplayPrefs = MutableStateFlow(localPrefs.episodeDisplayPrefs)
    override val episodeDisplayPrefs: StateFlow<EpisodeDisplayPrefs> = _episodeDisplayPrefs.asStateFlow()

    // Lightweight bounded LRU caches for <1 ms zero-disk optimistic play resolution on the UI thread
    private val cacheLock = Any()
    private val feedCache = object : LinkedHashMap<String, Feed>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Feed>?): Boolean = size > 500
    }
    private val episodeCache = object : LinkedHashMap<String, Episode>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Episode>?): Boolean = size > 2_000
    }

    private fun cacheFeeds(feeds: List<Feed>) = synchronized(cacheLock) {
        for (f in feeds) feedCache[f.id] = f
    }

    private fun cacheFeed(feed: Feed) = synchronized(cacheLock) {
        feedCache[feed.id] = feed
    }

    private fun cacheEpisodes(episodes: List<Episode>) = synchronized(cacheLock) {
        for (ep in episodes) episodeCache[ep.mediaId] = ep
    }

    private fun cacheEpisode(ep: Episode) = synchronized(cacheLock) {
        episodeCache[ep.mediaId] = ep
    }

    private fun lookupCachedEpisode(feedId: String, episodeId: String): Pair<Episode?, Feed?> {
        val mediaId = "$feedId.$episodeId"
        val (cachedEp, cachedFeed) = synchronized(cacheLock) {
            episodeCache[mediaId] to feedCache[feedId]
        }
        val ep = cachedEp ?: repo.getEpisode(feedId, episodeId)?.also(::cacheEpisode)
        val feed = cachedFeed ?: repo.getFeed(feedId)?.also(::cacheFeed)
        return ep to feed
    }

    init {
        scope.launch {
            reloadSnapshots()
            val unfetched = repo.getUnfetchedFeedIds()
            if (unfetched.isNotEmpty() && !refreshEngine.progress.value.active) {
                refreshFeedIds(unfetched)
            }
        }
        scope.launch {
            repo.changes
                .filterNot { tables ->
                    tables.size == 1 && (
                        PodsRepository.TABLE_DOWNLOAD_PROGRESS in tables ||
                            PodsRepository.TABLE_PROGRESS in tables
                        )
                }
                .conflate()
                .collect {
                    reloadSnapshots()
                }
        }
        scope.launch {
            combine(refreshEngine.progress, downloader.progress, layerSync.state) { r, d, s ->
                Triple(r, d, s)
            }.collect { (r, d, s) ->
                _homeState.update { it.copy(refresh = r, download = d, sync = s) }
                _predictionsState.update { it.copy(isRefreshing = r.active) }
            }
        }
        scope.launch {
            predictiveCache.status.collect { cs ->
                _predictionsState.update { it.copy(cacheStatus = cs) }
            }
        }
    }

    private fun reloadSnapshots() {
        val rawActiveFeeds = repo.getAllFeeds(includeArchived = false)
        val archived = repo.getArchivedFeeds()
        val predictions = repo.computePredictions(maxResults = 40)

        cacheFeeds(rawActiveFeeds)
        cacheFeeds(archived)
        cacheEpisodes(predictions.map { it.episode })

        predictiveCache.refreshStatus()

        _archivedFeeds.value = archived
        _homeState.update { cur ->
            val sortMode = localPrefs.feedSortMode
            val viewMode = localPrefs.feedViewMode
            val sortedFeeds = FeedSortMode.sortFeeds(rawActiveFeeds, sortMode)
            cur.copy(
                feeds = sortedFeeds,
                sortMode = sortMode,
                viewMode = viewMode,
                archivedCount = archived.size,
                totalFeedCount = sortedFeeds.size,
            )
        }
        _predictionsState.update { cur ->
            cur.copy(
                predictions = predictions,
                cacheStatus = predictiveCache.status.value,
            )
        }
    }

    internal fun refreshFeedIds(feedIds: List<String>) {
        if (feedIds.isEmpty()) return
        scope.launch {
            refreshEngine.refreshFeeds(feedIds)
        }
    }

    internal fun onEpisodePlayedAsync(feedId: String, episodeId: String, completed: Boolean) {
        scope.launch {
            repo.clearDismissal(feedId, episodeId)
            repo.recordOnlineFeedback(feedId, episodeId, label = if (completed) 1.0 else 0.85)
        }
    }

    override fun observeShow(feedId: String): Flow<ShowDetailState?> =
        combine(
            repo.changes
                .filterNot { tables -> tables.size == 1 && PodsRepository.TABLE_PROGRESS in tables }
                .onStart { emit(emptySet()) }
                .conflate(),
            refreshEngine.feedStates.map { it[feedId] }.distinctUntilChanged(),
            refreshEngine.progress,
        ) { _, feedFetch, rp ->
            withContext(Dispatchers.IO) {
                val feed = repo.getFeed(feedId) ?: return@withContext null
                val prefs = repo.getFeedPrefs(feedId)
                val eps = repo.getEpisodesForFeed(feedId, limit = 1000)
                cacheFeed(feed)
                cacheEpisodes(eps)
                val isRefreshing = feedFetch?.isRefreshing == true ||
                    (rp.active && rp.currentTitle == feed.title)
                val lastFetchError = if (isRefreshing) null else (feedFetch?.lastFetchError ?: feed.lastError)
                ShowDetailState(
                    feed = feed,
                    prefs = prefs,
                    episodes = eps,
                    isRefreshing = isRefreshing,
                    lastFetchError = lastFetchError,
                )
            }
        }.distinctUntilChanged()

    private data class EpisodeDbSnapshot(
        val episode: Episode,
        val feed: Feed,
        val chapters: List<Chapter>,
        val showNotesHtml: String,
    )

    override fun observeEpisode(feedId: String, episodeId: String): Flow<EpisodeDetailState?> =
        combine(
            repo.changes
                .onStart { emit(emptySet()) }
                .conflate()
                .map {
                    withContext(Dispatchers.IO) {
                        val ep = repo.getEpisode(feedId, episodeId) ?: return@withContext null
                        val feed = repo.getFeed(feedId) ?: return@withContext null
                        val chapters = repo.getChapters(feedId, episodeId)
                        val showNotesHtml = repo.getShowNotesHtml(feedId, episodeId)
                        cacheFeed(feed)
                        cacheEpisode(ep)
                        EpisodeDbSnapshot(ep, feed, chapters, showNotesHtml)
                    }
                },
            playbackState,
        ) { snap, pb ->
            if (snap == null) return@combine null
            buildEpisodeDetailState(
                episode = snap.episode,
                feed = snap.feed,
                storedChapters = snap.chapters,
                showNotesHtml = snap.showNotesHtml,
                playback = pb,
            )
        }.distinctUntilChanged()

    override fun getEpisodeChapters(feedId: String, episodeId: String): List<Chapter> =
        repo.getChapters(feedId, episodeId)

    override fun observeSearch(
        query: Flow<String>,
        filters: Flow<Set<SearchFilter>>,
    ): Flow<SearchResults> =
        combine(
            query,
            filters,
            repo.changes
                .filterNot { tables ->
                    tables.size == 1 && (
                        PodsRepository.TABLE_DOWNLOAD_PROGRESS in tables ||
                            PodsRepository.TABLE_PROGRESS in tables
                        )
                }
                .onStart { emit(emptySet()) },
        ) { q, f, _ ->
            withContext(Dispatchers.IO) {
                repo.search(q, f).also { res ->
                    cacheFeeds(res.feeds)
                    cacheEpisodes(res.episodes)
                }
            }
        }

    // -------------------------------------------------------------------------
    // Synchronous snapshots (Widgets & Shortcuts)
    // -------------------------------------------------------------------------

    override fun getFeedSnapshot(feedId: String): Feed? = repo.getFeed(feedId)

    override fun getAllFeedsSnapshot(): List<Feed> =
        FeedSortMode.sortFeeds(repo.getAllFeeds(includeArchived = false), localPrefs.feedSortMode)

    override fun getTopSuggestedSnapshot(limit: Int): List<PredictedEpisode> =
        repo.computePredictions(maxResults = limit)

    override fun getPlaybackSnapshot(): PlaybackStateUi = playbackState.value

    // -------------------------------------------------------------------------
    // Home Feed Sorting & View Mode
    // -------------------------------------------------------------------------

    override fun setFeedSortMode(mode: FeedSortMode) {
        localPrefs.feedSortMode = mode
        _homeState.update { cur ->
            cur.copy(
                sortMode = mode,
                feeds = FeedSortMode.sortFeeds(cur.feeds, mode),
            )
        }
    }

    override fun setFeedViewMode(mode: FeedViewMode) {
        localPrefs.feedViewMode = mode
        _homeState.update { it.copy(viewMode = mode) }
    }

    override fun setEpisodeDisplayPrefs(prefs: EpisodeDisplayPrefs) {
        val normalized = prefs.copy(descriptionLines = prefs.descriptionLines.coerceIn(0, 3))
        localPrefs.episodeDisplayPrefs = normalized
        _episodeDisplayPrefs.value = normalized
    }

    // -------------------------------------------------------------------------
    // Predictions & Smart Predictive Cache
    // -------------------------------------------------------------------------

    override fun setPredictiveCacheEnabled(enabled: Boolean) {
        scope.launch {
            predictiveCache.setEnabled(enabled)
        }
    }

    override fun setPredictiveCacheBudgetBytes(bytes: Long) {
        scope.launch {
            predictiveCache.setBudgetBytes(bytes)
        }
    }

    override fun runPredictiveCacheNow() {
        scope.launch {
            predictiveCache.optimize(respectEnabled = false)
        }
    }

    override fun clearPredictiveCache() {
        scope.launch {
            predictiveCache.clearAutoCache()
        }
    }

    override fun pinDownload(episodeId: String) {
        scope.launch {
            val ep = repo.findEpisodeByIdOrMediaId(episodeId) ?: return@launch
            repo.pinDownload(ep.feedId, ep.id)
            predictiveCache.refreshStatus()
        }
    }

    override fun pinDownload(feedId: String, episodeId: String) {
        scope.launch {
            repo.pinDownload(feedId, episodeId)
            predictiveCache.refreshStatus()
        }
    }

    override fun dismissPrediction(episodeId: String) {
        scope.launch {
            val ep = repo.findEpisodeByIdOrMediaId(episodeId) ?: return@launch
            dismissPredictionInternal(ep.feedId, ep.id)
        }
    }

    override fun dismissPrediction(feedId: String, episodeId: String) {
        scope.launch {
            dismissPredictionInternal(feedId, episodeId)
        }
    }

    private fun dismissPredictionInternal(feedId: String, episodeId: String) {
        repo.recordOnlineFeedback(feedId, episodeId, label = 0.0)
        repo.recordDismissal(feedId, episodeId)
    }

    // -------------------------------------------------------------------------
    // Playback
    // -------------------------------------------------------------------------

    override fun play(target: PlayTarget) {
        play(target, startPositionOverrideMs = null, preferForegroundService = false)
    }

    internal fun play(
        target: PlayTarget,
        startPositionOverrideMs: Long? = null,
        preferForegroundService: Boolean = false,
    ) {
        val (optEp, optFeed) = resolveOptimisticTarget(target)
        val seq = playbackCoordinator.beginPlayRequest(
            episode = optEp,
            feed = optFeed,
            startPositionOverrideMs = startPositionOverrideMs,
            alreadyReady = false,
        )
        dispatchPlayToService(target, seq, startPositionOverrideMs, preferForegroundService)
    }

    override fun playEpisode(feedId: String, episodeId: String) {
        play(PlayTarget.SpecificEpisode(feedId, episodeId))
    }

    override fun playEpisodeAt(feedId: String, episodeId: String, positionMs: Long) {
        val clampedPos = positionMs.coerceAtLeast(0L)
        val cur = playbackState.value
        val sameEp = cur.episode?.feedId == feedId && cur.episode.id == episodeId
        val svc = PodsPlaybackService.instance
        if (sameEp && svc != null && svc.isReadyToResumeImmediately(cur.episode.mediaId)) {
            val seq = playbackCoordinator.beginPlayRequest(
                episode = cur.episode,
                feed = cur.feed,
                startPositionOverrideMs = clampedPos,
                alreadyReady = true,
            )
            svc.resumeImmediately(seq, seekPositionMs = clampedPos)
            return
        }
        play(
            target = PlayTarget.SpecificEpisode(feedId, episodeId),
            startPositionOverrideMs = clampedPos,
            preferForegroundService = false,
        )
    }

    override fun playOrToggleEpisode(feedId: String, episodeId: String) {
        val cur = playbackState.value.episode
        if (cur?.feedId == feedId && cur.id == episodeId) {
            togglePlayPause()
        } else {
            playEpisode(feedId, episodeId)
        }
    }

    override fun pause() {
        val seq = playbackCoordinator.pauseImmediately()
        PodsPlaybackService.instance?.pauseImmediately(seq)
    }

    override fun togglePlayPause() {
        if (playbackCoordinator.shouldToggleToPause()) {
            pause()
            return
        }
        val cur = playbackState.value
        val curEp = cur.episode
        val svc = PodsPlaybackService.instance
        if (curEp != null && svc != null && svc.isReadyToResumeImmediately(curEp.mediaId)) {
            val seq = playbackCoordinator.beginPlayRequest(
                episode = curEp,
                feed = cur.feed,
                alreadyReady = true,
            )
            svc.resumeImmediately(seq)
        } else if (curEp != null) {
            playEpisode(curEp.feedId, curEp.id)
        } else {
            play(PlayTarget.Resume)
        }
    }

    private fun resolveOptimisticTarget(target: PlayTarget): Pair<Episode?, Feed?> = when (target) {
        is PlayTarget.SpecificEpisode -> lookupCachedEpisode(target.feedId, target.episodeId)
        PlayTarget.Resume -> {
            val cur = playbackState.value
            if (cur.episode != null) cur.episode to cur.feed
            else {
                val top = _predictionsState.value.predictions.firstOrNull { it.episode.isInProgress }
                    ?: _predictionsState.value.predictions.firstOrNull()
                top?.episode to top?.feed
            }
        }
        PlayTarget.Suggested -> {
            val top = _predictionsState.value.predictions.firstOrNull()
            top?.episode to top?.feed
        }
        is PlayTarget.Latest, is PlayTarget.NextUnplayed -> {
            val feedId = when (target) {
                is PlayTarget.Latest -> target.feedId
                is PlayTarget.NextUnplayed -> target.feedId
                else -> ""
            }
            val feed = synchronized(cacheLock) { feedCache[feedId] }
            null to feed
        }
    }

    private fun dispatchPlayToService(
        target: PlayTarget,
        seq: Long,
        startPositionOverrideMs: Long?,
        preferForegroundService: Boolean,
    ) {
        val svc = PodsPlaybackService.instance
        if (svc != null) {
            svc.playTarget(target, seq, startPositionOverrideMs)
        } else {
            val intent = Intent(context, PodsPlaybackService::class.java).apply {
                action = PlayTarget.ACTION_PLAY_TARGET
                putExtra(PlayTarget.EXTRA_TARGET, target.encode())
                putExtra(PodsPlaybackService.EXTRA_PLAY_SEQ, seq)
                if (startPositionOverrideMs != null) {
                    putExtra(PodsPlaybackService.EXTRA_START_POSITION_MS, startPositionOverrideMs)
                }
                if (preferForegroundService) {
                    putExtra(PodsPlaybackService.EXTRA_STARTED_FOREGROUND, true)
                }
            }
            startPlaybackService(intent, preferForegroundService)
        }
    }

    private fun startPlaybackService(intent: Intent, preferForegroundService: Boolean = false) {
        if (preferForegroundService) {
            intent.putExtra(PodsPlaybackService.EXTRA_STARTED_FOREGROUND, true)
            ContextCompat.startForegroundService(context, intent)
            return
        }
        try {
            context.startService(intent)
        } catch (_: IllegalStateException) {
            intent.putExtra(PodsPlaybackService.EXTRA_STARTED_FOREGROUND, true)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    override fun seekTo(programmePositionMs: Long) {
        val clamped = programmePositionMs.coerceAtLeast(0L)
        playbackCoordinator.applyOptimisticPosition(clamped)
        PodsPlaybackService.instance?.seekToProgramme(clamped)
    }

    override fun skipForward(deltaMs: Long) {
        val next = playbackState.value.positionMs + deltaMs
        playbackCoordinator.applyOptimisticPosition(next)
        PodsPlaybackService.instance?.skipForward(deltaMs)
    }

    override fun skipBackward(deltaMs: Long) {
        val next = (playbackState.value.positionMs - deltaMs).coerceAtLeast(0L)
        playbackCoordinator.applyOptimisticPosition(next)
        PodsPlaybackService.instance?.skipBackward(deltaMs)
    }

    override fun undoLastAdSkip() {
        PodsPlaybackService.instance?.undoLastAdSkip()
    }

    override fun setPlaybackSpeed(speed: Float) {
        PodsPlaybackService.instance?.setPlaybackSpeed(speed)
    }

    override fun setSleepTimer(minutes: Int?) {
        PodsPlaybackService.instance?.setSleepTimer(minutes)
    }

    // -------------------------------------------------------------------------
    // Episodes & Downloads
    // -------------------------------------------------------------------------

    override fun markPlayed(episodes: List<Pair<String, String>>, played: Boolean) {
        scope.launch {
            repo.markEpisodesPlayed(episodes, played)
            if (played) {
                repo.sweepAutoDeleteDownloads()
            }
            predictiveCache.refreshStatus()
            layerSync.schedulePass()
        }
    }

    override fun enqueueDownloads(episodes: List<Pair<String, String>>) {
        scope.launch {
            downloader.enqueue(episodes)
            predictiveCache.refreshStatus()
        }
    }

    override fun deleteDownloads(episodes: List<Pair<String, String>>) {
        scope.launch {
            downloader.deleteDownloads(episodes)
            predictiveCache.refreshStatus()
        }
    }

    override fun estimateDownloadBytes(episodes: List<Pair<String, String>>): Long =
        repo.estimateDownloadBytes(episodes)

    // -------------------------------------------------------------------------
    // Feeds, Prefs & Import
    // -------------------------------------------------------------------------

    override fun refreshAll(expedited: Boolean) {
        if (expedited) {
            scope.launch { refreshEngine.refreshFeeds(null) }
        } else {
            refreshEngine.enqueueExpeditedManualRefresh(null)
        }
    }

    override fun ensureFeedLoaded(feedId: String) {
        scope.launch { refreshEngine.ensureFeedLoaded(feedId) }
    }

    override fun refreshFeed(feedId: String) {
        scope.launch { refreshEngine.refreshSingleFeed(feedId) }
    }

    override fun updateFeedPrefs(prefs: FeedPrefs) {
        scope.launch {
            repo.upsertFeedPrefs(prefs)
            layerSync.pushFeedPrefs(prefs)
            refreshEngine.scheduleNextWake()
            repo.sweepAutoDeleteDownloads()
        }
    }

    override fun setFeedArchived(feedId: String, archived: Boolean) {
        scope.launch {
            repo.setFeedArchived(feedId, archived)
            layerSync.schedulePass()
            refreshEngine.scheduleNextWake()
        }
    }

    override fun unsubscribeFeed(feedId: String) {
        scope.launch {
            repo.softDeleteFeed(feedId)
            layerSync.schedulePass()
            refreshEngine.scheduleNextWake()
        }
    }

    override fun restoreFeed(feedId: String) {
        scope.launch {
            repo.restoreFeed(feedId)
            layerSync.schedulePass()
            refreshEngine.scheduleNextWake()
        }
    }

    override fun subscribeUrl(url: String, onResult: (Result<Feed>) -> Unit) {
        scope.launch {
            val res = runCatching {
                val normalized = normalizeFeedUrl(url)
                val feed = repo.upsertFeedShell(url = normalized, title = normalized)
                refreshEngine.refreshSingleFeed(feed.id)
                layerSync.schedulePass()
                repo.getFeed(feed.id) ?: feed
            }
            main.post { onResult(res) }
        }
    }

    override fun importOpml(xmlContent: String, onResult: (Result<Int>) -> Unit) {
        scope.launch {
            val res = runCatching {
                val entries = OpmlParser.parseOpml(xmlContent)
                repo.upsertFeedShellsBatch(entries.map { FeedShellInput(it.url, it.title) })
                val ids = entries.map { Keys.feed(it.url) }.distinct()
                layerSync.schedulePass()
                if (ids.isNotEmpty()) refreshFeedIds(ids)
                ids.size
            }
            main.post { onResult(res) }
        }
    }

    override fun importFeedsTsv(tsvContent: String, onResult: (Result<Int>) -> Unit) {
        scope.launch {
            val res = runCatching {
                val entries = OpmlParser.parseTsv(tsvContent)
                repo.upsertFeedShellsBatch(entries.map { FeedShellInput(it.url, it.title) })
                val ids = entries.map { Keys.feed(it.url) }.distinct()
                layerSync.schedulePass()
                if (ids.isNotEmpty()) refreshFeedIds(ids)
                ids.size
            }
            main.post { onResult(res) }
        }
    }

    // -------------------------------------------------------------------------
    // Layer Sync & Trash
    // -------------------------------------------------------------------------

    override fun requestLayerAccess() {
        layerSync.requestAccess()
    }

    override fun triggerLayerSync() {
        layerSync.schedulePass(delayMs = 0L)
    }

    override fun openLayerAccessIntent(): Intent = LayerClient.accessIntent()

    override fun openLayerTrash(activity: Activity) {
        LayerClient.openTrash(activity, listOf(Keys.COLL_FEED, Keys.COLL_FEEDPREF))
    }

    override fun attachSession(activity: Activity): LayerSession =
        LayerSession(
            activity = activity,
            colls = listOf(Keys.COLL_FEED, Keys.COLL_USAGE, Keys.COLL_FEEDPREF),
            onStatus = { _ -> layerSync.schedulePass(delayMs = 300L) },
            onChange = { layerSync.schedulePass(delayMs = 300L) },
        )

    companion object {
        internal fun buildEpisodeDetailState(
            episode: Episode,
            feed: Feed,
            storedChapters: List<Chapter>,
            showNotesHtml: String,
            playback: PlaybackStateUi,
        ): EpisodeDetailState {
            val isCurrent = playback.episode?.feedId == episode.feedId && playback.episode.id == episode.id
            val chapters = if (isCurrent && playback.chapters.isNotEmpty()) playback.chapters else storedChapters
            val duration = if (isCurrent && playback.durationMs > 0L) playback.durationMs else episode.effectiveDurationMs
            val position = if (isCurrent) playback.positionMs else episode.positionMs
            return EpisodeDetailState(
                episode = episode,
                feed = feed,
                chapters = chapters,
                showNotesHtml = showNotesHtml,
                isCurrent = isCurrent,
                isPlaying = isCurrent && playback.isPlaying,
                isLoading = isCurrent && playback.isLoading,
                statusText = if (isCurrent) playback.statusText else null,
                positionMs = position,
                durationMs = duration,
            )
        }

        private fun normalizeFeedUrl(raw: String): String {
            val t = raw.trim()
            return when {
                t.startsWith("podcast://", ignoreCase = true) -> "https://" + t.substring("podcast://".length)
                t.startsWith("pcast://", ignoreCase = true) -> "https://" + t.substring("pcast://".length)
                t.startsWith("itpc://", ignoreCase = true) -> "https://" + t.substring("itpc://".length)
                else -> t
            }
        }
    }
}
