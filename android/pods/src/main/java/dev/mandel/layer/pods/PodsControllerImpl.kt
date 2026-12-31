package dev.mandel.layer.pods

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.pods.art.ArtworkCache
import dev.mandel.layer.pods.backup.PodsBackup
import dev.mandel.layer.pods.db.FeedShellInput
import dev.mandel.layer.pods.db.LayerEpisodeStateUpdate
import dev.mandel.layer.pods.db.PodsLocalPrefs
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.db.TasteRepository
import dev.mandel.layer.pods.db.TranscriptRepository
import dev.mandel.layer.pods.download.DownloadQueueTracker
import dev.mandel.layer.pods.download.EpisodeDownloadPatch
import dev.mandel.layer.pods.download.EpisodeDownloader
import dev.mandel.layer.pods.download.PredictiveCacheManager
import dev.mandel.layer.pods.model.AddShowResult
import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.model.DeleteDownloadsResult
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadQueueItem
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.DownloadsActivityState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeAiScore
import dev.mandel.layer.pods.model.EpisodeDetailState
import dev.mandel.layer.pods.model.EpisodeDisplayPrefs
import dev.mandel.layer.pods.model.EpisodeQuote
import dev.mandel.layer.pods.model.EpisodeTranscriptUi
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.FeedSortMode
import dev.mandel.layer.pods.model.FeedViewMode
import dev.mandel.layer.pods.model.HomeState
import dev.mandel.layer.pods.model.LibraryExportFormat
import dev.mandel.layer.pods.model.LibraryExportOptions
import dev.mandel.layer.pods.model.LibraryExportResult
import dev.mandel.layer.pods.model.LibraryExportStats
import dev.mandel.layer.pods.model.LibraryImportResult
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PlaybackStateUi
import dev.mandel.layer.pods.model.PlayedDownloadsStats
import dev.mandel.layer.pods.model.PlayedUndoSnapshot
import dev.mandel.layer.pods.model.PodcastSearchResult
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.model.PodsStateCache
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.PredictionsState
import dev.mandel.layer.pods.model.QueueOrder
import dev.mandel.layer.pods.model.QueuedEpisode
import dev.mandel.layer.pods.model.RecentEpisode
import dev.mandel.layer.pods.model.RecentState
import dev.mandel.layer.pods.model.RefreshErrorClassifier
import dev.mandel.layer.pods.model.SearchFilter
import dev.mandel.layer.pods.model.SearchResults
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.ShowDefaultsSummary
import dev.mandel.layer.pods.model.StarState
import dev.mandel.layer.pods.playback.speedKey
import dev.mandel.layer.pods.model.ShowDetailState
import dev.mandel.layer.pods.model.SleepTimerPresets
import dev.mandel.layer.pods.model.TastePayloadPreview
import dev.mandel.layer.pods.model.TasteProfile
import dev.mandel.layer.pods.model.TasteProfileUi
import dev.mandel.layer.pods.model.TranscriptLayerReadiness
import dev.mandel.layer.pods.model.TranscriptStatus
import dev.mandel.layer.pods.playback.AdCutPlan
import dev.mandel.layer.pods.playback.PlaybackLoadStage
import dev.mandel.layer.pods.playback.PlaybackSessionCoordinator
import dev.mandel.layer.pods.playback.PodsPlaybackService
import dev.mandel.layer.pods.playback.ShortcutPlayResolver
import dev.mandel.layer.pods.refresh.RefreshEngine
import dev.mandel.layer.pods.rss.AddShowBackend
import dev.mandel.layer.pods.rss.AddShowService
import dev.mandel.layer.pods.rss.FeedValidator
import dev.mandel.layer.pods.rss.OpmlParser
import dev.mandel.layer.pods.rss.ParsedFeed
import dev.mandel.layer.pods.rss.PodcastSearchClient
import okhttp3.OkHttpClient
import dev.mandel.layer.pods.sync.Keys
import dev.mandel.layer.pods.sync.PodsLayerSync
import dev.mandel.layer.pods.taste.BatchScoringResult
import dev.mandel.layer.pods.taste.EpisodeDigestBuilder
import dev.mandel.layer.pods.taste.ProfileGenerationResult
import dev.mandel.layer.pods.taste.RecommendationBlend
import dev.mandel.layer.pods.taste.ScoreCandidateInput
import dev.mandel.layer.pods.taste.TasteEvidenceBuilder
import dev.mandel.layer.pods.taste.TasteInference
import dev.mandel.layer.pods.taste.TasteScoringMode
import dev.mandel.layer.pods.transcript.AutoTranscribeScheduler
import dev.mandel.layer.pods.transcript.TranscriptResolver
import dev.mandel.layer.pods.transcript.TranscriptTimeline
import dev.mandel.layer.pods.transcript.TranscriptionCoordinator
import dev.mandel.layer.pods.widget.PodsWidgets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class PodsControllerImpl(
    private val context: Context,
    private val repo: PodsRepository,
    private val localPrefs: PodsLocalPrefs,
    private val layerSync: PodsLayerSync,
    private val refreshEngine: RefreshEngine,
    private val downloader: EpisodeDownloader,
    private val predictiveCache: PredictiveCacheManager,
    private val http: OkHttpClient = OkHttpClient(),
    private val transcriptRepo: TranscriptRepository = TranscriptRepository(repo.dbHelper),
    private val tasteRepo: TasteRepository = TasteRepository(repo.dbHelper),
    private val layerInference: LayerInference = LayerInference(context),
    private val transcriptionCoordinator: TranscriptionCoordinator = TranscriptionCoordinator(
        context = context,
        repo = repo,
        transcriptRepo = transcriptRepo,
        resolver = TranscriptResolver(transcriptRepo, http),
        downloader = downloader,
        layerInference = layerInference,
    ),
    private val tasteInference: TasteInference = TasteInference(layerInference),
) : PodsController {

    private val addShowBackend = object : AddShowBackend {
        override fun getAllSubscribedFeeds(): List<Feed> =
            repo.getAllFeeds(includeArchived = true, includeDeleted = false)

        override fun saveValidatedFeed(
            feedId: String,
            feedUrl: String,
            parsed: ParsedFeed,
            etag: String?,
            lastModified: String?,
        ): Feed {
            repo.applyParsedFeed(
                feedId = feedId,
                feedUrl = feedUrl,
                parsed = parsed,
                etag = etag,
                lastModified = lastModified,
                unarchiveAndRestore = true,
            )
            val savedFeed = repo.getFeed(feedId)!!
            val defaults = repo.getShowDefaults()
            val prefs = repo.getFeedPrefs(feedId)
            val episodes = repo.getEpisodesForFeed(feedId)
            stateCache.putFeeds(listOf(savedFeed))
            stateCache.putShow(
                ShowDetailState(
                    feed = savedFeed,
                    prefs = prefs,
                    episodes = episodes,
                    isRefreshing = false,
                    lastFetchError = null,
                    episodesLoaded = true,
                    defaults = defaults,
                ),
            )
            reloadHomeFeedsFast()
            return savedFeed
        }

        override fun onFeedAdded(feed: Feed, parsed: ParsedFeed) {
            layerSync.schedulePass(delayMs = 0L)
            refreshEngine.scheduleNextWake()
            val artCache = ArtworkCache.get(context)
            val feedArt = listOfNotNull(feed.imageUrl.takeIf { it.isNotBlank() })
            if (feedArt.isNotEmpty()) {
                artCache.prefetch(feedArt, listOf(ArtworkCache.SIZE, ArtworkCache.TILE))
            }
            val epArt = parsed.episodes.asSequence()
                .map { it.imageUrl }
                .filter { it.isNotBlank() && it != feed.imageUrl }
                .distinct()
                .take(12)
                .toList()
            if (epArt.isNotEmpty()) {
                artCache.prefetch(epArt, listOf(ArtworkCache.SIZE))
            }
        }
    }

    /** Executes an OkHttp [Request] and aborts the call immediately if [job] is cancelled. */
    private fun executeCancellable(job: Job?, request: okhttp3.Request): okhttp3.Response {
        val call = http.newCall(request)
        val handle = job?.invokeOnCompletion { if (job.isCancelled) call.cancel() }
        return try {
            call.execute()
        } catch (t: Throwable) {
            if (job?.isCancelled == true) throw CancellationException("Request cancelled", t)
            throw t
        } finally {
            handle?.dispose()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    private val _homeState = MutableStateFlow(
        HomeState(
            sortMode = localPrefs.feedSortMode,
            viewMode = localPrefs.feedViewMode,
            sync = layerSync.state.value,
            layerCardDismissed = localPrefs.layerCardDismissed,
        ),
    )
    override val homeState: StateFlow<HomeState> = _homeState.asStateFlow()

    private val _recentState = MutableStateFlow(RecentState())
    override val recentState: StateFlow<RecentState> = _recentState.asStateFlow()

    private val _predictionsState = MutableStateFlow(
        PredictionsState(cacheStatus = predictiveCache.status.value),
    )
    override val predictionsState: StateFlow<PredictionsState> = _predictionsState.asStateFlow()

    internal val playbackCoordinator = PlaybackSessionCoordinator()
    override val playbackState: StateFlow<PlaybackStateUi> = playbackCoordinator.state

    private val _queueState = MutableStateFlow<List<QueuedEpisode>>(emptyList())
    override val queueState: StateFlow<List<QueuedEpisode>> = _queueState.asStateFlow()
    @Volatile private var queueLoaded = false
    /** Guards queue state changes, so DB writes are issued in the order the UI saw them. */
    private val queueLock = Any()
    private val queueWriter = Dispatchers.IO.limitedParallelism(1)
    private var queueRevision = 0L
    private var queueWritesPending = 0

    internal val downloadTracker = DownloadQueueTracker()
    override fun isOnline() = refreshEngine.isNetworkAvailable()

    private fun refreshDownloadNetwork() {
        downloadTracker.updateNetwork(isOnline(), EpisodeDownloader.isUnmeteredNetworkAvailable(context))
    }

    override val downloadsState: StateFlow<DownloadsActivityState> = downloadTracker.state

    private val _archivedFeeds = MutableStateFlow<List<Feed>>(emptyList())
    override val archivedFeeds: StateFlow<List<Feed>> = _archivedFeeds.asStateFlow()

    private val _episodeDisplayPrefs = MutableStateFlow(localPrefs.episodeDisplayPrefs)
    override val episodeDisplayPrefs: StateFlow<EpisodeDisplayPrefs> = _episodeDisplayPrefs.asStateFlow()

    private val _sleepTimerPresets = MutableStateFlow(localPrefs.sleepTimerPresets)
    override val sleepTimerPresets: StateFlow<List<Int>> = _sleepTimerPresets.asStateFlow()

    private val _showDefaults = MutableStateFlow(
        ShowDefaults(playbackSpeed = localPrefs.playbackSpeed),
    )
    override val showDefaults: StateFlow<ShowDefaults> = _showDefaults.asStateFlow()

    private val _showDefaultsSummary = MutableStateFlow(ShowDefaultsSummary())
    override val showDefaultsSummary: StateFlow<ShowDefaultsSummary> = _showDefaultsSummary.asStateFlow()

    // Bumped on Activity onResume so active transcript/taste observers re-probe Layer AI grants & models.
    private val layerAiRefreshRev = MutableStateFlow(0L)

    private val _tasteProfileState = MutableStateFlow(
        TasteProfileUi(
            cloudEnabled = localPrefs.tasteCloudEnabled,
            includeTranscriptExcerpts = localPrefs.tasteIncludeExcerpts,
            lastRefreshAt = localPrefs.tasteLastRefreshAtMs,
            lastProviderLabel = localPrefs.tasteLastProviderLabel,
            lastCostLabel = localPrefs.tasteLastCostLabel,
        ),
    )
    override val tasteProfileState: StateFlow<TasteProfileUi> = _tasteProfileState.asStateFlow()

    private val _episodeAiScores = MutableStateFlow<Map<String, EpisodeAiScore>>(emptyMap())
    override val episodeAiScores: StateFlow<Map<String, EpisodeAiScore>> = _episodeAiScores.asStateFlow()

    private val _autoTranscribeBlockedReason = MutableStateFlow(localPrefs.autoTranscribeBlockedReason)
    override val autoTranscribeBlockedReason: StateFlow<String?> = _autoTranscribeBlockedReason.asStateFlow()

    @Volatile
    private var lastBaselinePredictions: List<PredictedEpisode> = emptyList()
    @Volatile
    private var freezeForYouRanking: Boolean = false
    @Volatile
    private var tasteGenerateJob: Job? = null
    @Volatile
    private var tasteScoreJob: Job? = null

    // Lock-free synchronous cache for zero-frame push/Back (M12), H4 download patching, and C5 Undo
    internal val stateCache = PodsStateCache()
    private val showCollectorJobs = ConcurrentHashMap<String, Job>()
    @Volatile
    private var predictionsRefreshJob: Job? = null

    // C5: 6-second cancellable hold on auto-delete sweeps after Mark Played
    private val pendingAutoDeleteSweeps = ConcurrentHashMap<String, Job>()

    // H10: Pending sleep timer applied if PodsPlaybackService starts later
    @Volatile
    private var pendingSleepTimerMinutes: Int? = null

    internal val localReady: Deferred<Unit>
    private val background = CompletableDeferred<Unit>()
    internal fun startBackground() { background.complete(Unit) }
    internal suspend fun shutdown() = scope.coroutineContext.job.cancelAndJoin()

    init {
        refreshEngine.onNetworkChanged = ::refreshDownloadNetwork
        refreshDownloadNetwork()
        playbackCoordinator.applyOptimisticSpeed(localPrefs.playbackSpeed)

        // Two-phase cold startup:
        // Local reads can bind without an Activity. Only a normal controller consumer
        // enables widgets, Layer reconciliation, predictions and refresh scheduling.
        localReady = scope.async {
            bootstrapShowDefaultsFromDb()
            val activeFeeds = reloadHomeFeedsFast()
            reloadRecentFast(preloadedFeeds = activeFeeds)
            reloadQueueFast(preloadedFeeds = activeFeeds)
            hydrateParkedEpisodeOnStartup(activeFeeds)
            reloadShowDefaultsSummaryFast()
            hydrateDownloadsFromDb()
        }
        scope.launch {
            background.await()
            PodsWidgets.install(context.applicationContext as PodsApp)
            localReady.await()
            val activeFeeds = homeState.value.feeds
            runCatching { repo.clearTransientFeedErrors() }
            layerSync.start(initialPassDelayMs = if (activeFeeds.isEmpty()) 0L else 300L)

            delay(PHASE2_STARTUP_DELAY_MS)
            yield()
            runCatching { transcriptRepo.recoverInterruptedJobs() }
            runCatching { tasteRepo.hydrate() }
            reloadPredictions(preloadedFeeds = activeFeeds)
            prewarmLikelyShows(activeFeeds)
            runCatching { predictiveCache.refreshStatus() }
            yield()
            runCatching { refreshEngine.scheduleNextWake() }
            runCatching { predictiveCache.syncSchedule() }
            runCatching { scheduleAutoTranscribeIfNeeded() }
            refreshTasteRouteInfo()

            val unfetched = repo.getUnfetchedFeedIds()
            if (unfetched.isNotEmpty() && !refreshEngine.progress.value.active) {
                refreshFeedIds(unfetched)
            }
        }
        scope.launch {
            repo.changes
                .filterNot { tables ->
                    // Queue-only changes reload themselves (updateQueue). Letting them through would also
                    // let conflate() drop an episodes/feeds change they arrived right behind.
                    tables.size == 1 && (
                        PodsRepository.TABLE_DOWNLOAD_PROGRESS in tables ||
                            PodsRepository.TABLE_PROGRESS in tables ||
                            PodsRepository.TABLE_QUEUE in tables
                        )
                }
                .conflate()
                .collect { tables ->
                    if (PodsRepository.TABLE_SHOW_DEFAULTS in tables) {
                        syncShowDefaultsFromDb()
                    }
                    if (PodsRepository.TABLE_SHOW_DEFAULTS in tables ||
                        PodsRepository.TABLE_FEED_PREFS in tables ||
                        PodsRepository.TABLE_FEEDS in tables
                    ) {
                        reloadShowDefaultsSummaryFast()
                    }
                    if (PodsRepository.TABLE_STARS in tables) {
                        playbackState.value.episode?.let { ep ->
                            repo.getEpisode(ep.feedId, ep.id)?.let(playbackCoordinator::patchStar)
                        }
                    }
                    val activeFeeds = reloadHomeFeedsFast()
                    reloadRecentFast(preloadedFeeds = activeFeeds)
                    reloadQueueFast(preloadedFeeds = activeFeeds)
                    schedulePredictionsRefresh(activeFeeds)
                }
        }
        scope.launch {
            combine(refreshEngine.progress, downloader.progress, layerSync.state) { r, d, s ->
                Triple(r, d, s)
            }.collect { (r, d, s) ->
                _homeState.update { it.copy(refresh = r, download = d, sync = s) }
                _recentState.update { it.copy(isRefreshing = r.active) }
                _predictionsState.update { it.copy(isRefreshing = r.active) }
            }
        }
        // Keep Recent in sync when the user pauses/switches playback (never on 5s position ticks while scrolling!)
        scope.launch {
            var prevMediaId: String? = null
            var prevPlaying = false
            playbackState
                .map { Triple(it.episode?.mediaId, it.isPlaying, it.isLoading) }
                .distinctUntilChanged()
                .collect { (mediaId, playing, _) ->
                    val episodeChanged = mediaId != null && mediaId != prevMediaId
                    val pausedAfterPlaying = prevPlaying && !playing
                    prevMediaId = mediaId
                    prevPlaying = playing
                    if (episodeChanged || pausedAfterPlaying) {
                        delay(150L) // let persistCurrentPosition finish committing
                        val feeds = _homeState.value.feeds.takeIf { it.isNotEmpty() }
                        reloadRecentFast(preloadedFeeds = feeds)
                        // Progress ticks skip prediction scans. Reconcile started picks on pause/switch.
                        if (feeds != null) schedulePredictionsRefresh(feeds)
                    }
                }
        }
        scope.launch {
            combine(refreshEngine.feedStates, refreshEngine.progress) { fs, rp -> fs to rp }
                .collect { (fs, rp) ->
                    stateCache.patchRefreshStates(fs, rp)
                }
        }
        // H4: Patch live download progress directly into memory caches, shared showFlows, & downloadsState (zero SQLite re-query!)
        scope.launch {
            downloader.episodePatches.collect { patch ->
                val mediaId = Keys.queueId(patch.feedId, patch.episodeId)
                if ((patch.state == DownloadState.DOWNLOADING || patch.state == DownloadState.QUEUED) &&
                    downloader.cancelRegistry.isCancelled(mediaId)
                ) {
                    return@collect
                }
                stateCache.patchDownload(patch)
                patchRecentDownload(patch)
                patchPredictionsDownload(patch)
                patchQueueDownload(patch)
                downloadTracker.onPatch(patch, ::resolveDownloadQueueMetaIo)
                if (patch.state == DownloadState.FAILED || patch.state == DownloadState.NONE) {
                    transcriptionCoordinator.onDownloadAborted(patch.feedId, patch.episodeId, patch.error)
                }
            }
        }
        scope.launch {
            combine(tasteRepo.profile, tasteRepo.scores) { p, rawScores -> p to rawScores }
                .collect { (profile, rawScores) ->
                    val effectiveScores = filterVisibleAiScores(profile, rawScores)
                    _episodeAiScores.value = effectiveScores
                    _tasteProfileState.update { cur ->
                        cur.copy(
                            profile = profile,
                            scoredCount = effectiveScores.size,
                        )
                    }
                    reapplyTasteBlendToPredictions(annotateOnly = freezeForYouRanking)
                }
        }
        scope.launch {
            predictiveCache.status.collect { cs ->
                _predictionsState.update { it.copy(cacheStatus = cs) }
            }
        }
    }

    /**
     * Loads [ShowDefaults] from SQLite, migrating any pre-existing `PodsLocalPrefs.playbackSpeed`
     * into `show_defaults` once (with timestamp `1L` so a newer Layer remote update still wins
     * while local preference is preserved losslessly).
     */
    private fun bootstrapShowDefaultsFromDb() {
        val rec = runCatching { repo.getShowDefaultsRecord() }.getOrNull() ?: return
        val resolved = if (rec.timestamps.playbackSpeedUpdatedAt == 0L && localPrefs.hasPlaybackSpeed()) {
            val legacySpeed = ShowDefaults.clampSpeed(localPrefs.playbackSpeed)
            val migrated = rec.defaults.copy(playbackSpeed = legacySpeed)
            val ts = rec.timestamps.copy(playbackSpeedUpdatedAt = 1L)
            runCatching { repo.upsertShowDefaults(migrated, timestamps = ts) }
            migrated
        } else {
            localPrefs.playbackSpeed = rec.defaults.playbackSpeed
            rec.defaults
        }
        _showDefaults.value = resolved
        stateCache.putShowDefaults(resolved)
        applyEffectiveSpeedForCurrentPlayback(resolved)
    }

    private fun syncShowDefaultsFromDb() {
        val fresh = runCatching { repo.getShowDefaults() }.getOrNull() ?: return
        _showDefaults.value = fresh
        localPrefs.playbackSpeed = fresh.playbackSpeed
        stateCache.putShowDefaults(fresh)
        applyEffectiveSpeedForCurrentPlayback(fresh)
    }

    private fun reloadShowDefaultsSummaryFast() {
        val summary = runCatching { repo.getShowDefaultsSummary() }.getOrNull() ?: return
        _showDefaultsSummary.value = summary
    }

    private fun applyEffectiveSpeedForCurrentPlayback(defaults: ShowDefaults = _showDefaults.value) {
        val playingFeedId = playbackState.value.episode?.feedId
        if (playingFeedId == null) {
            playbackCoordinator.applyOptimisticSpeed(defaults.playbackSpeed, isCustomForShow = false)
            return
        }
        val prefs = stateCache.getFeedPrefs(playingFeedId) ?: runCatching { repo.getFeedPrefs(playingFeedId) }.getOrNull()
        val effectiveSpeed = ShowDefaults.clampSpeed(prefs?.playbackSpeed ?: defaults.playbackSpeed)
        val isCustom = prefs?.isPlaybackSpeedCustom == true
        playbackCoordinator.applyOptimisticSpeed(effectiveSpeed, isCustomForShow = isCustom)
        PodsPlaybackService.instance?.setPlaybackSpeed(effectiveSpeed, isCustomForShow = isCustom)
    }

    /** Phase 1: fast indexed feeds snapshot only (no predictions scan, no WorkManager). */
    private fun reloadHomeFeedsFast(): List<Feed> {
        val rawActiveFeeds = repo.getAllFeeds(includeArchived = false)
        val archived = repo.getArchivedFeeds()

        stateCache.putFeeds(rawActiveFeeds)
        stateCache.putFeeds(archived)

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
        return rawActiveFeeds
    }

    @Synchronized
    private fun schedulePredictionsRefresh(preloadedFeeds: List<Feed>) {
        predictionsRefreshJob?.cancel()
        predictionsRefreshJob = scope.launch {
            background.await()
            delay(PREDICTIONS_DEBOUNCE_MS)
            reloadPredictions(preloadedFeeds = preloadedFeeds)
            runCatching { predictiveCache.refreshStatus() }
        }
    }

    private fun reloadRecentFast(preloadedFeeds: List<Feed>? = null) {
        val recent = runCatching {
            repo.getRecentlyPlayedWithFeeds(limit = RECENT_LIMIT, preloadedFeeds = preloadedFeeds)
        }.getOrDefault(emptyList())
        stateCache.putEpisodes(recent.map { it.episode })
        _recentState.update { cur ->
            cur.copy(
                episodes = recent,
                loaded = true,
            )
        }
    }

    private fun patchRecentDownload(patch: EpisodeDownloadPatch) {
        val mediaId = Keys.queueId(patch.feedId, patch.episodeId)
        _recentState.update { cur ->
            val idx = cur.episodes.indexOfFirst { it.episode.mediaId == mediaId }
            if (idx < 0) return@update cur
            val updated = cur.episodes.toMutableList()
            val item = updated[idx]
            val patchedEp = stateCache.getEpisode(patch.feedId, patch.episodeId) ?: item.episode
            updated[idx] = item.copy(episode = patchedEp)
            cur.copy(episodes = updated)
        }
    }

    /** Reads the queue from SQLite, unless an optimistic change is (or gets) ahead of what's stored. */
    private fun reloadQueueFast(preloadedFeeds: List<Feed>? = null) {
        val revision = synchronized(queueLock) {
            if (queueWritesPending > 0) return
            queueRevision
        }
        val allFeeds = if (preloadedFeeds != null && _archivedFeeds.value.isNotEmpty()) {
            preloadedFeeds + _archivedFeeds.value
        } else {
            preloadedFeeds
        }
        val items = runCatching { repo.getQueuedEpisodes(preloadedFeeds = allFeeds) }.getOrNull() ?: return
        stateCache.putEpisodes(items.map { it.episode })
        synchronized(queueLock) {
            if (revision != queueRevision) return
            _queueState.value = items
            queueLoaded = true
        }
    }

    /**
     * The one way the queue changes: state now, SQLite in the same order behind it. Once the last
     * write lands the queue is re-read, so memory and disk always agree again.
     */
    private fun updateQueue(change: (List<QueuedEpisode>) -> List<QueuedEpisode>, persist: () -> Unit) {
        synchronized(queueLock) {
            _queueState.value = change(_queueState.value)
            queueRevision++
            queueWritesPending++
            scope.launch(queueWriter) {
                runCatching(persist).onFailure { android.util.Log.w("PodsController", "Queue write failed", it) }
                val settled = synchronized(queueLock) { --queueWritesPending == 0 }
                if (settled) reloadQueueFast(preloadedFeeds = _homeState.value.feeds.takeIf { it.isNotEmpty() })
            }
        }
    }

    private fun hydrateParkedEpisodeOnStartup(activeFeeds: List<Feed>) {
        if (playbackState.value.episode != null || playbackCoordinator.isDesiredPlaying()) return
        val parkedId = localPrefs.parkedEpisodeMediaId ?: return
        val ep = runCatching { repo.getEpisodeByMediaId(parkedId) }.getOrNull()
        if (ep == null || ep.mediaUrl.isBlank()) {
            localPrefs.parkedEpisodeMediaId = null
            return
        }
        val feed = activeFeeds.firstOrNull { it.id == ep.feedId }
            ?: runCatching { repo.getFeed(ep.feedId) }.getOrNull()
        if (feed == null) {
            localPrefs.parkedEpisodeMediaId = null
            return
        }
        val chapters = runCatching { repo.getChapters(ep.feedId, ep.id) }.getOrDefault(emptyList())
        if (playbackState.value.episode == null && !playbackCoordinator.isDesiredPlaying()) {
            playbackCoordinator.parkEpisodePaused(ep, feed, chapters)
            applyEffectiveSpeedForCurrentPlayback()
        }
    }

    private fun patchQueueDownload(patch: EpisodeDownloadPatch) = synchronized(queueLock) {
        val mediaId = Keys.queueId(patch.feedId, patch.episodeId)
        if (_queueState.value.none { it.episode.mediaId == mediaId }) return@synchronized
        val patched = stateCache.getEpisode(patch.feedId, patch.episodeId) ?: return@synchronized
        _queueState.value = _queueState.value.map { if (it.episode.mediaId == mediaId) it.copy(episode = patched) else it }
    }

    internal fun isQueueLoaded(): Boolean = queueLoaded

    /** For a service started without UI, whose episode can end before startup got to the queue. Not on main. */
    internal fun ensureQueueLoaded() {
        if (!queueLoaded) reloadQueueFast()
    }

    /**
     * Moves the first queued episode onto the deck, paused; false when nothing is queued.
     * [leavingMediaId] just ended or was dismissed, so it's dropped from the queue rather than parked again.
     */
    internal fun advanceQueueOntoDeck(leavingMediaId: String? = null): Boolean {
        val next = synchronized(queueLock) {
            val queue = _queueState.value
            val next = queue.firstOrNull { it.episode.mediaId != leavingMediaId }
            val gone = queue.filter { it === next || it.episode.mediaId == leavingMediaId }
            if (gone.isNotEmpty()) {
                updateQueue({ it - gone.toSet() }) { repo.removeFromQueue(gone.map { it.episode.feedId to it.episode.id }) }
            }
            next
        } ?: return false
        parkEpisodeOnDeckPaused(next.episode, next.feed)
        return true
    }

    internal fun onEpisodeStartedRemoveFromQueue(feedId: String, episodeId: String) {
        val mediaId = Keys.queueId(feedId, episodeId)
        if (!queueLoaded || _queueState.value.any { it.episode.mediaId == mediaId }) removeFromQueue(feedId, episodeId)
    }

    private fun patchPredictionsDownload(patch: EpisodeDownloadPatch) {
        val mediaId = Keys.queueId(patch.feedId, patch.episodeId)
        _predictionsState.update { cur ->
            val idx = cur.predictions.indexOfFirst { it.episode.mediaId == mediaId }
            if (idx < 0) return@update cur
            if (patch.state == DownloadState.NONE || patch.state == DownloadState.FAILED) {
                cur.copy(predictions = cur.predictions.filterNot { it.episode.mediaId == mediaId })
            } else {
                val updated = cur.predictions.toMutableList()
                val item = updated[idx]
                val patchedEp = stateCache.getEpisode(patch.feedId, patch.episodeId) ?: item.episode.copy(
                    downloadState = patch.state,
                    downloadProgress = patch.progress,
                    localPath = patch.localPath ?: item.episode.localPath,
                    downloadOrigin = patch.origin ?: item.episode.downloadOrigin,
                )
                updated[idx] = item.copy(episode = patchedEp, downloadOrigin = patchedEp.downloadOrigin)
                cur.copy(predictions = updated)
            }
        }
    }

    private suspend fun reloadPredictions(preloadedFeeds: List<Feed>? = null) {
        val predictions = repo.computeUnstartedPredictions(maxResults = 80, preloadedFeeds = preloadedFeeds)
        currentCoroutineContext().ensureActive()
        val filtered = predictions.filterNot {
            !it.episode.isReadyOffline && downloader.cancelRegistry.isCancelled(it.episode.mediaId)
        }
        lastBaselinePredictions = filtered
        val visibleScores = _episodeAiScores.value
        val blended = RecommendationBlend.blend(
            baseline = filtered,
            scoresByMediaId = visibleScores,
            enabled = visibleScores.isNotEmpty(),
            annotateOnly = false,
        )
        freezeForYouRanking = false
        _tasteProfileState.update { it.copy(hasPendingRankingUpdate = false) }
        stateCache.putEpisodes(blended.map { it.episode })
        _predictionsState.update { cur ->
            cur.copy(predictions = blended)
        }
    }

    private fun filterVisibleAiScores(
        profile: TasteProfile,
        rawScores: Map<String, EpisodeAiScore>,
    ): Map<String, EpisodeAiScore> {
        if (profile.isEmpty || rawScores.isEmpty()) return emptyMap()
        val allowCloud = localPrefs.tasteCloudEnabled
        val now = System.currentTimeMillis()
        return rawScores.filterValues { score ->
            score.expiresAt > now &&
                score.profileRevision == profile.revision &&
                (score.source == EpisodeAiScore.SOURCE_LOCAL || allowCloud)
        }
    }

    private fun reapplyTasteBlendToPredictions(annotateOnly: Boolean) {
        val baseline = lastBaselinePredictions
        if (baseline.isEmpty()) return
        val visibleScores = _episodeAiScores.value
        val blended = RecommendationBlend.blend(
            baseline = baseline,
            scoresByMediaId = visibleScores,
            enabled = visibleScores.isNotEmpty(),
            annotateOnly = annotateOnly,
        )
        _predictionsState.update { cur -> cur.copy(predictions = blended) }
    }

    /**
     * Phase 2 startup pre-warm: hydrates the top likely-opened shows (playing, predicted,
     * recently listened, first screen of sorted Home feeds) off-main via non-blocking WAL reads
     * so tapping any frequent show hits RAM in 0 ms with the complete episode list on Frame 0.
     */
    private suspend fun prewarmLikelyShows(activeFeeds: List<Feed>) {
        val candidateIds = selectPrewarmFeedIds(
            playingFeedId = playbackState.value.episode?.feedId,
            predictions = _predictionsState.value.predictions,
            activeFeeds = activeFeeds,
            sortedHomeFeeds = _homeState.value.feeds,
            limit = PREWARM_SHOW_LIMIT,
        )
        if (candidateIds.isEmpty()) return
        val feedsById = activeFeeds.associateBy { it.id }
        val defaults = _showDefaults.value
        val allPrefs = runCatching { repo.getAllFeedPrefs() }.getOrDefault(emptyMap())
        for (feedId in candidateIds) {
            yield()
            if (stateCache.hasLoadedShow(feedId)) continue
            val feed = feedsById[feedId] ?: continue
            val prefs = allPrefs[feedId] ?: FeedPrefs(feedId = feedId)
            val effective = prefs.resolve(defaults)
            val eps = runCatching { repo.getEpisodesForFeed(feedId) }.getOrNull() ?: continue
            if (eps.isEmpty() && feed.lastRefreshAt <= 0L && feed.lastError.isNullOrBlank()) continue
            val feedFetch = refreshEngine.feedStates.value[feedId]
            val rp = refreshEngine.progress.value
            val isRefreshing = feedFetch?.isRefreshing == true ||
                (rp.active && rp.currentTitle == feed.title)
            val lastFetchError = if (isRefreshing || !effective.autoRefresh) null else (feedFetch?.lastFetchError ?: feed.lastError)
            stateCache.putShowIfAbsent(
                ShowDetailState(
                    feed = feed,
                    prefs = prefs,
                    episodes = eps,
                    isRefreshing = isRefreshing,
                    lastFetchError = lastFetchError,
                    episodesLoaded = true,
                    defaults = defaults,
                ),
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

    /** Optimistically marks a just-finished episode played in memory on Frame 0 (ShowPage, EpisodePage, Recent). */
    internal fun onEpisodeCompletedOptimistic(feedId: String, episodeId: String, now: Long) {
        val targets = listOf(feedId to episodeId)
        stateCache.patchPlayed(targets, played = true, now = now, resetPosition = true)
        patchRecentPlayed(targets, played = true, now = now, resetPosition = true)
    }

    private fun patchRecentPlayed(
        targets: List<Pair<String, String>>,
        played: Boolean,
        now: Long,
        resetPosition: Boolean = false,
    ) {
        val mediaIds = targets.mapTo(HashSet(targets.size)) { (fid, eid) -> Keys.queueId(fid, eid) }
        _recentState.update { cur ->
            // Marked unplayed leaves Recent (as in the DB query) instead of flashing under "In progress"; Undo reloads it.
            if (!played) return@update cur.copy(episodes = cur.episodes.filterNot { it.episode.mediaId in mediaIds })
            var changed = false
            val updated = cur.episodes.map { item ->
                if (item.episode.mediaId in mediaIds) {
                    changed = true
                    item.copy(
                        episode = item.episode.copy(
                            played = true,
                            playedAt = now,
                            completedAt = now,
                            positionMs = if (resetPosition) 0L else item.episode.positionMs,
                        ),
                    )
                } else item
            }
            if (!changed) cur else cur.copy(episodes = updated)
        }
    }

    private fun restoreRecentPlayed(snapshots: List<PlayedUndoSnapshot>) {
        val byMediaId = snapshots.associateBy { Keys.queueId(it.feedId, it.episodeId) }
        _recentState.update { cur ->
            var changed = false
            val updated = cur.episodes.map { item ->
                val s = byMediaId[item.episode.mediaId]
                if (s != null) {
                    changed = true
                    item.copy(
                        episode = item.episode.copy(
                            played = s.played,
                            positionMs = s.positionMs.coerceAtLeast(0L),
                            playedAt = s.playedAt,
                            completedAt = s.completedAt,
                        ),
                    )
                } else item
            }
            if (!changed) cur else cur.copy(episodes = updated)
        }
    }

    internal fun consumePendingSleepTimer(): Int? {
        val v = pendingSleepTimerMinutes
        pendingSleepTimerMinutes = null
        return v
    }

    /** Media IDs currently protected from auto-delete sweeps (6 s Undo window, playing local file, parked or queued). */
    internal fun protectedAutoDeleteMediaIds(): Set<String> {
        val out = HashSet<String>(pendingAutoDeleteSweeps.keys)
        PodsPlaybackService.instance?.currentLoadedMediaId()?.let { mediaId ->
            if (PodsPlaybackService.instance?.isUsingLocalFile(mediaId) == true) {
                out.add(mediaId)
            }
        }
        localPrefs.parkedEpisodeMediaId?.let(out::add)
        for (item in _queueState.value) {
            out.add(item.episode.mediaId)
        }
        runCatching { out.addAll(repo.getQueuedMediaIds()) }
        return out
    }

    /**
     * Applies newer remote Layer progress to paused UI state AND ExoPlayer when another device
     * advances the episode currently parked in the player (P2).
     */
    internal fun onRemoteEpisodeProgressApplied(
        feedId: String,
        updates: List<LayerEpisodeStateUpdate>,
    ) {
        if (updates.isEmpty()) return
        val loadedMediaId = PodsPlaybackService.instance?.currentLoadedMediaId()
            ?: playbackState.value.episode?.mediaId
            ?: return
        val match = updates.firstOrNull { Keys.queueId(feedId, it.episodeId) == loadedMediaId } ?: return
        playbackCoordinator.applyRemoteProgressIfPaused(
            mediaId = loadedMediaId,
            positionMs = match.positionMs,
            played = match.played,
            playedAt = match.playedAt,
            programmeDurationMs = match.programmeDurationMs,
        )
        PodsPlaybackService.instance?.applyRemoteProgressIfPaused(
            mediaId = loadedMediaId,
            positionMs = match.positionMs,
            played = match.played,
            playedAt = match.playedAt,
            programmeDurationMs = match.programmeDurationMs,
        )
    }

    // -------------------------------------------------------------------------
    // Zero-Frame Synchronous Peeks & Shared Live Observation (M12 + H4)
    // -------------------------------------------------------------------------

    override fun peekShow(feedId: String): ShowDetailState? =
        stateCache.peekShow(
            feedId = feedId,
            homeFeeds = _homeState.value.feeds,
            archivedFeeds = _archivedFeeds.value,
            feedFetch = refreshEngine.feedStates.value[feedId],
            refreshProgress = refreshEngine.progress.value,
        )

    override fun peekEpisode(feedId: String, episodeId: String): EpisodeDetailState? =
        stateCache.peekEpisode(
            feedId = feedId,
            episodeId = episodeId,
            predictions = _predictionsState.value.predictions,
            playback = playbackState.value,
            homeFeeds = _homeState.value.feeds,
            archivedFeeds = _archivedFeeds.value,
            recentEpisodes = _recentState.value.episodes,
            feedFetch = refreshEngine.feedStates.value[feedId],
            refreshProgress = refreshEngine.progress.value,
            builder = ::buildEpisodeDetailState,
        )

    override fun observeShow(feedId: String): Flow<ShowDetailState?> {
        val shared = stateCache.getOrCreateShowFlow(feedId) { peekShow(feedId) }
        return shared.onSubscription {
            ensureShowCollectorStarted(feedId, shared)
        }
    }

    private fun ensureShowCollectorStarted(feedId: String, flow: MutableStateFlow<ShowDetailState?>) {
        var startedNew = false
        showCollectorJobs.compute(feedId) { _, existing ->
            if (existing != null && existing.isActive) return@compute existing
            startedNew = true
            scope.launch {
                try {
                    refreshShowFromDb(feedId)
                    val watcher = launch {
                        repo.changes
                            .filterNot { tables ->
                                tables.size == 1 && (
                                    PodsRepository.TABLE_PROGRESS in tables ||
                                        PodsRepository.TABLE_DOWNLOAD_PROGRESS in tables
                                    )
                            }
                            .conflate()
                            .collect { refreshShowFromDb(feedId) }
                    }
                    try {
                        flow.subscriptionCount
                            .map { it == 0 }
                            .distinctUntilChanged()
                            .collectLatest { idle ->
                                if (idle) {
                                    delay(SHOW_COLLECTOR_IDLE_TIMEOUT_MS)
                                    if (flow.subscriptionCount.value == 0) {
                                        throw CancellationException("Idle show collector for $feedId")
                                    }
                                }
                            }
                    } finally {
                        watcher.cancel()
                    }
                } catch (_: CancellationException) {
                    // Normal idle teardown; showCache stays hot for instant re-entry
                } finally {
                    showCollectorJobs.remove(feedId, coroutineContext[Job])
                }
            }
        }
        if (!startedNew && !stateCache.hasLoadedShow(feedId)) {
            scope.launch { refreshShowFromDb(feedId) }
        }
    }

    private suspend fun refreshShowFromDb(feedId: String) = withContext(Dispatchers.IO) {
        val feed = repo.getFeed(feedId) ?: return@withContext
        val defaults = repo.getShowDefaults()
        val prefs = repo.getFeedPrefs(feedId)
        val effective = prefs.resolve(defaults)
        val eps = repo.getEpisodesForFeed(feedId)
        val feedFetch = refreshEngine.feedStates.value[feedId]
        val rp = refreshEngine.progress.value
        var isRefreshing = feedFetch?.isRefreshing == true ||
            (rp.active && rp.currentTitle == feed.title)
        val shouldAutoRefresh = effective.autoRefresh && eps.isEmpty() && !isRefreshing &&
            feed.lastError.isNullOrBlank() &&
            ((feed.lastRefreshAt <= 0L && feed.consecutiveMisses == 0) || refreshEngine.canAutoRefreshEmpty(feedId))
        if (shouldAutoRefresh) {
            refreshEngine.markRefreshingPending(feedId)
            isRefreshing = true
        }
        val lastFetchError = if (isRefreshing || !effective.autoRefresh) null else (feedFetch?.lastFetchError ?: feed.lastError)
        stateCache.putShow(
            ShowDetailState(
                feed = feed,
                prefs = prefs,
                episodes = eps,
                isRefreshing = isRefreshing,
                lastFetchError = lastFetchError,
                episodesLoaded = true,
                defaults = defaults,
            ),
        )
        if (shouldAutoRefresh) {
            scope.launch { refreshEngine.ensureFeedLoaded(feedId) }
        }
    }

    private data class EpisodeDbSnapshot(
        val episode: Episode,
        val feed: Feed,
        val chapters: List<Chapter>,
        val showNotesHtml: String,
        val autoRefresh: Boolean,
        val adCutPlan: AdCutPlan = AdCutPlan.EMPTY,
    )

    override fun observeEpisode(feedId: String, episodeId: String): Flow<EpisodeDetailState?> =
        combine(
            repo.changes
                .filterNot { tables ->
                    tables.size == 1 && (
                        PodsRepository.TABLE_DOWNLOAD_PROGRESS in tables ||
                            PodsRepository.TABLE_PROGRESS in tables
                        )
                }
                .onStart { emit(emptySet()) }
                .conflate()
                .map {
                    withContext(Dispatchers.IO) {
                        val row = repo.getEpisodeDetail(feedId, episodeId) ?: return@withContext null
                        val mergedFeed = stateCache.getFeed(feedId)?.copy(
                            title = row.feed.title,
                            imageUrl = row.feed.imageUrl,
                            lastRefreshAt = row.feed.lastRefreshAt,
                            lastError = row.feed.lastError,
                            author = row.feed.author,
                            description = row.feed.description,
                        ) ?: row.feed
                        stateCache.putEpisodeDetails(row.episode, mergedFeed, row.chapters, row.showNotesHtml)
                        if (row.showNotesHtml.isBlank() && row.episode.summary.isBlank() &&
                            row.autoRefresh &&
                            (row.feed.lastRefreshAt <= 0L || row.episode.mediaUrl.isBlank()) &&
                            refreshEngine.feedStates.value[feedId]?.isRefreshing != true
                        ) {
                            scope.launch { refreshEngine.ensureFeedLoaded(feedId) }
                        }
                        val adCutPlan = AdCutPlan.fromEditMapJson(
                            repo.getEditMapJson(feedId, episodeId),
                            row.episode.durationMs,
                        )
                        EpisodeDbSnapshot(row.episode, mergedFeed, row.chapters, row.showNotesHtml, row.autoRefresh, adCutPlan)
                    }
                },
            downloader.episodePatches
                .filter { it.feedId == feedId && it.episodeId == episodeId }
                .map<EpisodeDownloadPatch, EpisodeDownloadPatch?> { it }
                .onStart { emit(null) },
            refreshEngine.feedStates
                .map { it[feedId] }
                .distinctUntilChanged(),
            refreshEngine.progress
                .map { it.active to it.currentTitle }
                .distinctUntilChanged(),
            playbackState,
        ) { snap, _, feedFetch, rp, pb ->
            if (snap == null) return@combine null
            val liveEp = stateCache.getEpisode(feedId, episodeId) ?: snap.episode
            val isFeedRefreshing = feedFetch?.isRefreshing == true ||
                (rp.first && rp.second == snap.feed.title)
            val canAutoRefresh = snap.autoRefresh &&
                snap.feed.lastError.isNullOrBlank() &&
                snap.feed.consecutiveMisses == 0
            buildEpisodeDetailState(
                episode = liveEp,
                feed = snap.feed,
                storedChapters = snap.chapters,
                showNotesHtml = snap.showNotesHtml,
                playback = pb,
                showNotesLoaded = true,
                isFeedRefreshing = isFeedRefreshing,
                canAutoRefresh = canAutoRefresh,
                adCutPlan = snap.adCutPlan,
            )
        }.distinctUntilChanged()

    override fun getEpisodeChapters(feedId: String, episodeId: String): List<Chapter> {
        val cached = stateCache.getChapters(feedId, episodeId)
        return if (cached.isNotEmpty()) cached else repo.getChapters(feedId, episodeId)
    }

    private data class TranscriptBaseSnapshot(
        val meta: dev.mandel.layer.pods.model.EpisodeTranscriptMeta?,
        val sources: List<dev.mandel.layer.pods.model.TranscriptSource>,
        val quotes: List<EpisodeQuote>,
        val rawDur: Long?,
        val timeline: dev.mandel.layer.pods.transcript.TranscriptTimelineResult,
        val asrReadiness: dev.mandel.layer.pods.transcript.LayerAsrReadiness,
        val episodeDownloadProgress: Float?,
        val episodeFileSizeBytes: Long,
    )

    override fun observeEpisodeTranscript(feedId: String, episodeId: String): Flow<EpisodeTranscriptUi> {
        var lastProbedStatus: TranscriptStatus? = null
        var lastProbedRev = -1L
        var cachedReadiness: dev.mandel.layer.pods.transcript.LayerAsrReadiness? = null

        val baseFlow = combine(
            transcriptRepo.observeEpisodeUpdates(feedId, episodeId).onStart { emit(Unit) }.conflate(),
            playbackState
                .map { pb ->
                    if (pb.episode?.feedId == feedId && pb.episode.id == episodeId) pb.adCutSegments else null
                }
                .distinctUntilChanged(),
            layerAiRefreshRev,
        ) { _, liveAdCuts, aiRev ->
            withContext(Dispatchers.IO) {
                val sources = transcriptRepo.getTranscriptSources(feedId, episodeId)
                val (meta, cues) = transcriptRepo.getTranscriptSnapshot(feedId, episodeId)
                val quotes = transcriptRepo.getQuotes(feedId, episodeId)
                val ep = stateCache.getEpisode(feedId, episodeId) ?: repo.getEpisode(feedId, episodeId)
                val rawDur = meta?.durationMs ?: ep?.durationMs?.takeIf { it > 0L }
                val adCutPlan = when {
                    liveAdCuts != null && liveAdCuts.isNotEmpty() ->
                        AdCutPlan(cuts = liveAdCuts, rawDurationMs = rawDur ?: 0L)
                    else -> AdCutPlan.fromEditMapJson(repo.getEditMapJson(feedId, episodeId), rawDur ?: 0L)
                }
                val timeline = TranscriptTimeline.build(
                    cues = cues,
                    coverage = meta?.coverage.orEmpty(),
                    timed = meta?.timed ?: true,
                    adCutPlan = adCutPlan,
                    rawDurationMs = rawDur,
                    provenance = meta?.source ?: dev.mandel.layer.pods.model.TranscriptProvenance.ON_DEVICE,
                )
                val dbStatus = meta?.status ?: TranscriptStatus.NONE
                val asrReadiness = if (cachedReadiness == null || dbStatus != lastProbedStatus || aiRev != lastProbedRev) {
                    transcriptionCoordinator.probeLayerReadiness().also {
                        cachedReadiness = it
                        lastProbedStatus = dbStatus
                        lastProbedRev = aiRev
                    }
                } else {
                    cachedReadiness!!
                }
                TranscriptBaseSnapshot(
                    meta = meta,
                    sources = sources,
                    quotes = quotes,
                    rawDur = rawDur,
                    timeline = timeline,
                    asrReadiness = asrReadiness,
                    episodeDownloadProgress = ep?.downloadProgress,
                    episodeFileSizeBytes = ep?.fileSizeBytes ?: 0L,
                )
            }
        }

        return combine(
            baseFlow,
            transcriptionCoordinator.observeTransient(feedId, episodeId).distinctUntilChanged(),
            downloader.episodePatches
                .filter { it.feedId == feedId && it.episodeId == episodeId }
                .map<EpisodeDownloadPatch, EpisodeDownloadPatch?> { it }
                .onStart { emit(null) },
        ) { base, transient, dlPatch ->
            val meta = base.meta
            val effectiveStatus = when {
                transient.waitingForDownload -> TranscriptStatus.WAITING_AUDIO
                else -> meta?.status ?: TranscriptStatus.NONE
            }
            EpisodeTranscriptUi(
                feedId = feedId,
                epId = episodeId,
                status = effectiveStatus,
                provenance = meta?.source,
                sourceKey = meta?.sourceKey,
                language = meta?.language,
                modelId = meta?.modelId,
                timed = meta?.timed ?: true,
                timingReliable = base.timeline.timingReliable,
                durationMs = base.rawDur,
                coveredMs = meta?.coveredMs ?: 0L,
                progressFraction = meta?.progressFraction,
                coverage = meta?.coverage.orEmpty(),
                sources = base.sources,
                items = base.timeline.items,
                previewCues = transient.previewCues,
                quotes = base.quotes,
                layerReadiness = base.asrReadiness.readiness,
                modelDownloadBytes = base.asrReadiness.estimatedDownloadBytes,
                thermal = transient.thermal,
                queuedAhead = transient.queuedAhead,
                downloadProgress = if (effectiveStatus == TranscriptStatus.WAITING_AUDIO) {
                    dlPatch?.progress ?: base.episodeDownloadProgress
                } else null,
                downloadedBytes = dlPatch?.bytesDownloaded ?: 0L,
                totalDownloadBytes = dlPatch?.totalBytes ?: base.episodeFileSizeBytes,
                lastError = meta?.lastError,
                autoBlocked = meta?.autoBlocked ?: false,
                estimatedRemainingMs = if (effectiveStatus == TranscriptStatus.RUNNING) {
                    transient.estimatedRemainingMs
                } else null,
                realtimeFactor = if (effectiveStatus == TranscriptStatus.RUNNING) {
                    transient.realtimeFactor
                } else null,
            )
        }.distinctUntilChanged()
    }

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
                    stateCache.putFeeds(res.feeds)
                    stateCache.putEpisodes(res.episodes)
                }
            }
        }

    // -------------------------------------------------------------------------
    // Synchronous snapshots (Widgets & Shortcuts)
    // -------------------------------------------------------------------------

    override fun getFeedSnapshot(feedId: String): Feed? = repo.getFeed(feedId)

    override fun getAllFeedsSnapshot(): List<Feed> =
        FeedSortMode.sortFeeds(repo.getAllFeeds(includeArchived = false), localPrefs.feedSortMode)

    override fun getRecentSnapshot(limit: Int): List<RecentEpisode> {
        val cached = _recentState.value
        if (cached.loaded) return cached.episodes.take(limit)
        return repo.getRecentlyPlayedWithFeeds(limit = limit)
    }

    override fun getTopSuggestedSnapshot(limit: Int): List<PredictedEpisode> {
        val cached = _predictionsState.value.predictions
        if (cached.isNotEmpty()) return cached.take(limit)
        return repo.computeUnstartedPredictions(maxResults = limit)
    }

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
            predictiveCache.optimize()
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

    private val starWrites = Dispatchers.IO.limitedParallelism(1)
    private val speedWrites = Dispatchers.IO.limitedParallelism(1)

    override fun toggleStar(feedId: String, episodeId: String) = changeStar(feedId, episodeId, null)

    override fun setStarred(feedId: String, episodeId: String, starred: Boolean) =
        changeStar(feedId, episodeId, starred)

    internal suspend fun setStarred(episodes: List<Episode>, starred: Boolean) {
        for (ep in episodes) setStarred(ep.feedId, ep.id, starred)
        // Wait for optimistic writes before acknowledging a batch to an external caller.
        withContext(starWrites) {
            check(episodes.all { repo.getEpisode(it.feedId, it.id)?.starred == starred })
        }
    }

    private fun changeStar(feedId: String, episodeId: String, desired: Boolean?) {
        val cached = stateCache.getEpisode(feedId, episodeId)
            ?: playbackState.value.episode?.takeIf { it.mediaId == Keys.queueId(feedId, episodeId) }
        val at = maxOf(System.currentTimeMillis(), (cached?.starredAt ?: 0L) + 1)
        if (cached != null && desired != cached.starred) {
            val updated = cached.copy(starred = desired ?: !cached.starred, starredAt = at)
            stateCache.putEpisode(updated)
            stateCache.patchStar(feedId, episodeId, updated.starred, at)
            playbackCoordinator.patchStar(updated)
        }
        scope.launch(starWrites) {
            val ep = repo.getEpisode(feedId, episodeId) ?: return@launch
            val value = desired ?: !(cached ?: ep).starred
            if (ep.starred == value) return@launch
            val time = maxOf(at, ep.starredAt + 1)
            if (repo.setEpisodeStarred(feedId, episodeId, value, time)) {
                layerSync.pushStar(feedId, episodeId, StarState(value, time))
            }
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
        play(target, startPositionOverrideMs = null, preferForegroundService = defaultPreferForegroundForPlayback())
    }

    internal fun play(
        target: PlayTarget,
        startPositionOverrideMs: Long? = null,
        preferForegroundService: Boolean = defaultPreferForegroundForPlayback(),
    ) {
        if (target is PlayTarget.SpecificEpisode) onEpisodeStartedRemoveFromQueue(target.feedId, target.episodeId)
        val (optEp, optFeed) = resolveOptimisticTarget(target)
        val optChapters = optEp?.let { stateCache.getChapters(it.feedId, it.id) }?.takeIf { it.isNotEmpty() }
        val initialStage = if (shouldOptimisticallyCheckFeed(target, optFeed)) {
            PlaybackLoadStage.CHECKING_FEED
        } else {
            PlaybackLoadStage.CONNECTING
        }
        val seq = playbackCoordinator.beginPlayRequest(
            episode = optEp,
            feed = optFeed,
            chapters = optChapters,
            startPositionOverrideMs = startPositionOverrideMs,
            alreadyReady = false,
            initialStage = initialStage,
        )
        dispatchPlayToService(target, seq, startPositionOverrideMs, preferForegroundService)
    }

    private fun shouldOptimisticallyCheckFeed(target: PlayTarget, optFeed: Feed?): Boolean {
        val feedId = ShortcutPlayResolver.feedIdForRefreshCheck(target) ?: return false
        val feed = optFeed ?: return false
        val prefs = (stateCache.getFeedPrefs(feedId) ?: FeedPrefs(feedId)).resolve(_showDefaults.value)
        return ShortcutPlayResolver.shouldCheckFeed(
            feed = feed,
            prefs = prefs,
            isOnline = refreshEngine.isNetworkAvailable(),
            nowMs = System.currentTimeMillis(),
        )
    }

    /** Explicit Play/Resume (H9): starts or resumes playback; never pauses if already playing. */
    internal fun resumeOrPlay(preferForegroundService: Boolean = defaultPreferForegroundForPlayback()) {
        if (playbackCoordinator.shouldToggleToPause()) return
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
            play(
                target = PlayTarget.SpecificEpisode(curEp.feedId, curEp.id),
                // A finished episode (ended, or stopped in its last 30 s) replays from the top, never from its stale tail,
                // even once it's been marked unplayed.
                startPositionOverrideMs = if (curEp.played || (cur.durationMs > 0L && cur.positionMs >= cur.durationMs)) 0L else cur.positionMs.takeIf { it > 0L },
                preferForegroundService = preferForegroundService,
            )
        } else {
            play(PlayTarget.Resume, preferForegroundService = preferForegroundService)
        }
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
            preferForegroundService = defaultPreferForegroundForPlayback(),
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
        resumeOrPlay(preferForegroundService = defaultPreferForegroundForPlayback())
    }

    private fun resolveOptimisticTarget(target: PlayTarget): Pair<Episode?, Feed?> = when (target) {
        is PlayTarget.SpecificEpisode -> {
            val ep = stateCache.getEpisode(target.feedId, target.episodeId)
                ?: _predictionsState.value.predictions.firstOrNull {
                    it.episode.feedId == target.feedId && it.episode.id == target.episodeId
                }?.episode
            val feed = stateCache.getFeed(target.feedId)
                ?: _homeState.value.feeds.firstOrNull { it.id == target.feedId }
                ?: _archivedFeeds.value.firstOrNull { it.id == target.feedId }
            ep to feed
        }
        PlayTarget.Resume -> {
            val cur = playbackState.value
            if (cur.episode != null) cur.episode to cur.feed
            else {
                val recentInProg = _recentState.value.episodes.firstOrNull { it.episode.isInProgress }
                if (recentInProg != null) recentInProg.episode to recentInProg.feed
                else {
                    val top = _predictionsState.value.predictions.firstOrNull()
                    top?.episode to top?.feed
                }
            }
        }
        PlayTarget.Suggested -> {
            val top = _predictionsState.value.predictions.firstOrNull()
            top?.episode to top?.feed
        }
        is PlayTarget.Search -> null to null
        is PlayTarget.Latest, is PlayTarget.NextUnplayed -> {
            val feedId = when (target) {
                is PlayTarget.Latest -> target.feedId
                is PlayTarget.NextUnplayed -> target.feedId
                else -> ""
            }
            val feed = stateCache.getFeed(feedId)
                ?: _homeState.value.feeds.firstOrNull { it.id == feedId }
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

    private fun startPlaybackService(intent: Intent, preferForegroundService: Boolean = defaultPreferForegroundForPlayback()) {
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
        val svc = PodsPlaybackService.instance
        if (svc != null) {
            svc.seekToProgramme(clamped)
        } else {
            persistPositionWhenServiceDead(clamped)
        }
        reprioritizeActiveTranscriptionForProgrammePosition(clamped)
    }

    override fun skipForward(deltaMs: Long) {
        val cur = playbackState.value
        val dur = cur.durationMs
        val rawNext = cur.positionMs + deltaMs
        val next = if (dur > 0L) rawNext.coerceAtMost(dur) else rawNext
        playbackCoordinator.applyOptimisticPosition(next)
        val svc = PodsPlaybackService.instance
        if (svc != null) {
            svc.skipForward(deltaMs)
        } else {
            persistPositionWhenServiceDead(next)
        }
        reprioritizeActiveTranscriptionForProgrammePosition(next)
    }

    override fun skipBackward(deltaMs: Long) {
        val next = (playbackState.value.positionMs - deltaMs).coerceAtLeast(0L)
        playbackCoordinator.applyOptimisticPosition(next)
        val svc = PodsPlaybackService.instance
        if (svc != null) {
            svc.skipBackward(deltaMs)
        } else {
            persistPositionWhenServiceDead(next)
        }
        reprioritizeActiveTranscriptionForProgrammePosition(next)
    }

    private fun reprioritizeActiveTranscriptionForProgrammePosition(programmePositionMs: Long) {
        val cur = playbackState.value
        val curEp = cur.episode
        if (curEp != null && transcriptionCoordinator.isActive(curEp.feedId, curEp.id)) {
            val plan = AdCutPlan(cuts = cur.adCutSegments, rawDurationMs = curEp.durationMs)
            transcriptionCoordinator.reprioritize(curEp.feedId, curEp.id, plan.programmeToRawMs(programmePositionMs))
        }
    }

    private fun persistPositionWhenServiceDead(positionMs: Long) {
        val ep = playbackState.value.episode ?: return
        scope.launch {
            repo.updateEpisodeProgress(
                feedId = ep.feedId,
                episodeId = ep.id,
                positionMs = positionMs,
                programmeDurationMs = ep.effectiveDurationMs,
            )
            layerSync.schedulePass(delayMs = 2_000L)
        }
    }

    override fun undoLastAdSkip() {
        PodsPlaybackService.instance?.undoLastAdSkip()
    }

    override fun setPlaybackSpeed(speed: Float) {
        val cur = playbackState.value
        val feedId = cur.episode?.feedId ?: return
        val clamped = speedKey(speed) / 100f
        if (clamped == 1f && cur.speed != 1f) localPrefs.rememberSpeed(cur.speed, feedId)
        localPrefs.rememberSpeed(clamped, feedId)
        setShowPlaybackSpeed(feedId, clamped)
    }

    override val suggestedSpeeds: List<Float>
        get() {
            val cur = playbackState.value
            return localPrefs.suggestedSpeeds(cur.speed, longPressTargetSpeed(cur.episode?.feedId, 1f))
        }

    override fun longPressTargetSpeed(feedId: String?, currentSpeed: Float) =
        localPrefs.targetSpeed(feedId, currentSpeed, _showDefaults.value.playbackSpeed)

    override fun toggleOneXSpeed() {
        val cur = playbackState.value
        setPlaybackSpeed(longPressTargetSpeed(cur.episode?.feedId, cur.speed))
    }

    override fun setGlobalPlaybackSpeed(speed: Float) {
        val clamped = ShowDefaults.clampSpeed(speed)
        val current = _showDefaults.value
        updateShowDefaults(current.copy(playbackSpeed = clamped))
    }

    override fun setShowPlaybackSpeed(feedId: String, speed: Float?) {
        val clamped = speed?.let(ShowDefaults::clampSpeed)
        val existing = stateCache.getFeedPrefs(feedId) ?: FeedPrefs(feedId = feedId)
        stateCache.putFeedPrefs(existing.copy(playbackSpeed = clamped))
        if (playbackState.value.episode?.feedId == feedId) {
            val effective = clamped ?: _showDefaults.value.playbackSpeed
            val isCustom = clamped != null
            playbackCoordinator.applyOptimisticSpeed(effective, isCustomForShow = isCustom)
            PodsPlaybackService.instance?.setPlaybackSpeed(effective, isCustomForShow = isCustom)
        }
        scope.launch(speedWrites) {
            persistShowPrefs(feedId) { it.copy(playbackSpeed = clamped) }
        }
    }

    internal suspend fun configureShow(feedId: String, change: (FeedPrefs) -> FeedPrefs): FeedPrefs =
        withContext(speedWrites) {
            persistShowPrefs(feedId, change).also {
                if (playbackState.value.episode?.feedId == feedId) applyEffectiveSpeedForCurrentPlayback()
            }
        }

    private fun persistShowPrefs(feedId: String, change: (FeedPrefs) -> FeedPrefs): FeedPrefs {
        val previous = repo.getFeedPrefs(feedId)
        val next = change(previous)
        stateCache.putFeedPrefs(next)
        val now = System.currentTimeMillis()
        repo.upsertFeedPrefs(next, now = now)
        layerSync.pushFeedPrefs(previous, next, updatedAt = now)
        reloadShowDefaultsSummaryFast()
        return next
    }

    override fun setSleepTimer(minutes: Int?) {
        val normalized = when {
            minutes == null || minutes <= 0 -> null
            SleepTimerPresets.isValidDuration(minutes) -> minutes
            else -> return
        }
        if (normalized != null) {
            localPrefs.lastSleepTimerMinutes = normalized
        }
        playbackCoordinator.applyOptimisticSleepTimer(normalized)
        val svc = PodsPlaybackService.instance
        if (svc != null) {
            pendingSleepTimerMinutes = null
            svc.setSleepTimer(normalized)
        } else {
            pendingSleepTimerMinutes = normalized
        }
    }

    override fun setCustomSleepTimer(minutes: Int) {
        if (!SleepTimerPresets.isValidDuration(minutes)) return
        val next = SleepTimerPresets.rememberPreset(_sleepTimerPresets.value, minutes)
        localPrefs.sleepTimerPresets = next
        _sleepTimerPresets.value = next
        setSleepTimer(minutes)
    }

    override fun removeSleepTimerPreset(minutes: Int) {
        val next = SleepTimerPresets.removePreset(_sleepTimerPresets.value, minutes)
        localPrefs.sleepTimerPresets = next
        _sleepTimerPresets.value = next
    }

    override fun dismissMiniPlayer() {
        pendingSleepTimerMinutes = null
        if (advanceQueueOntoDeck(leavingMediaId = playbackState.value.episode?.mediaId)) return
        localPrefs.parkedEpisodeMediaId = null
        val seq = playbackCoordinator.clearSession()
        val svc = PodsPlaybackService.instance
        if (svc != null) {
            svc.clearSession(seq)
        } else {
            runCatching {
                context.sendBroadcast(Intent(PlayTarget.ACTION_WIDGETS_CHANGED).setPackage(context.packageName))
            }
        }
    }

    override fun enqueueEpisode(feedId: String, episodeId: String) {
        val resolved = resolveEpisodeAndFeedFast(feedId, episodeId)
        if (resolved != null) {
            enqueueResolved(resolved.first, resolved.second)
        } else {
            scope.launch {
                val ep = repo.getEpisode(feedId, episodeId) ?: return@launch
                val feed = repo.getFeed(feedId) ?: return@launch
                enqueueResolved(ep, feed)
            }
        }
    }

    internal suspend fun editQueue(episodes: List<QueuedEpisode>, add: Boolean) {
        for ((episode, feed) in episodes) {
            if (add) enqueueResolved(episode, feed) else removeFromQueue(episode.feedId, episode.id)
        }
        // Drain the same serial writer used by UI edits, including promotion to the deck.
        withContext(queueWriter) { }
    }

    /** Appends [ep]. With nothing on the deck, or only a finished episode, the head of the queue goes straight onto it. */
    private fun enqueueResolved(ep: Episode, feed: Feed) {
        val cur = playbackState.value
        // A play still connecting (even a show without an episode yet) owns the deck.
        val deckIdle = !playbackCoordinator.shouldToggleToPause() &&
            (cur.episode == null || (cur.durationMs > 0L && cur.positionMs >= cur.durationMs))
        if (!deckIdle && cur.episode?.mediaId == ep.mediaId) return
        updateQueue({ list -> if (list.any { it.episode.mediaId == ep.mediaId }) list else list + QueuedEpisode(ep, feed) }) {
            repo.enqueueEpisode(ep.feedId, ep.id)
        }
        if (deckIdle) advanceQueueOntoDeck()
    }

    override fun removeFromQueue(feedId: String, episodeId: String) {
        val mediaId = Keys.queueId(feedId, episodeId)
        updateQueue({ list -> list.filterNot { it.episode.mediaId == mediaId } }) {
            repo.removeFromQueue(listOf(feedId to episodeId))
        }
    }

    override fun reorderQueue(orderedMediaIds: List<String>) {
        if (orderedMediaIds.isEmpty()) return
        updateQueue({ list -> QueueOrder.reorder(list, orderedMediaIds) { it.episode.mediaId } }) {
            repo.reorderQueue(orderedMediaIds.mapNotNull(Keys::parseQueueId))
        }
    }

    override fun clearQueue(): List<QueuedEpisode> = synchronized(queueLock) {
        val snapshot = _queueState.value
        if (snapshot.isNotEmpty()) updateQueue({ emptyList() }) { repo.replaceQueue(emptyList()) }
        snapshot
    }

    override fun restoreQueue(items: List<QueuedEpisode>) {
        val loadedId = playbackState.value.episode?.mediaId
        synchronized(queueLock) {
            // Anything queued since the clear stays, after what comes back.
            val restored = (items + _queueState.value).distinctBy { it.episode.mediaId }.filter { it.episode.mediaId != loadedId }
            if (restored.isEmpty()) return
            updateQueue({ restored }) { repo.replaceQueue(restored.map { it.episode.feedId to it.episode.id }) }
        }
    }

    private fun parkEpisodeOnDeckPaused(ep: Episode, feed: Feed) {
        localPrefs.parkedEpisodeMediaId = ep.mediaId
        val cachedChapters = stateCache.getChapters(ep.feedId, ep.id)
        val seq = playbackCoordinator.parkEpisodePaused(ep, feed, cachedChapters)
        val svc = PodsPlaybackService.instance
        if (svc != null) {
            svc.parkEpisodePaused(ep, feed, cachedChapters, seq)
        } else {
            runCatching {
                context.sendBroadcast(Intent(PlayTarget.ACTION_WIDGETS_CHANGED).setPackage(context.packageName))
            }
        }
        // Speed belongs to the show: never leave the previous one's (or its "only this show" flag) on the deck.
        val speedCached = stateCache.getFeedPrefs(ep.feedId) != null
        if (speedCached) applyEffectiveSpeedForCurrentPlayback()
        scope.launch {
            if (!speedCached) applyEffectiveSpeedForCurrentPlayback()
            // Queue rows can lag behind progress saved here or synced from another device.
            val fresh = repo.getEpisode(ep.feedId, ep.id) ?: return@launch
            val chapters = repo.getChapters(ep.feedId, ep.id)
            if (playbackCoordinator.refreshParked(seq, ep, fresh, chapters)) {
                PodsPlaybackService.instance?.refreshParked(seq, ep, fresh, chapters)
            }
        }
    }

    private fun resolveEpisodeAndFeedFast(feedId: String, episodeId: String): Pair<Episode, Feed>? {
        val mediaId = Keys.queueId(feedId, episodeId)
        val ep = stateCache.getEpisode(feedId, episodeId)
            ?: _recentState.value.episodes.firstOrNull { it.episode.mediaId == mediaId }?.episode
            ?: _predictionsState.value.predictions.firstOrNull { it.episode.mediaId == mediaId }?.episode
            ?: _queueState.value.firstOrNull { it.episode.mediaId == mediaId }?.episode
            ?: playbackState.value.episode?.takeIf { it.mediaId == mediaId }
            ?: return null
        val feed = stateCache.getFeed(feedId)
            ?: _homeState.value.feeds.firstOrNull { it.id == feedId }
            ?: _archivedFeeds.value.firstOrNull { it.id == feedId }
            ?: _recentState.value.episodes.firstOrNull { it.feed.id == feedId }?.feed
            ?: _predictionsState.value.predictions.firstOrNull { it.feed.id == feedId }?.feed
            ?: Feed(id = feedId, url = "", title = ep.showTitle, imageUrl = ep.imageUrl)
        return ep to feed
    }

    // -------------------------------------------------------------------------
    // Episodes & Downloads (C4 + C5 + M10 + M11)
    // -------------------------------------------------------------------------

    override fun markPlayed(episodes: List<Pair<String, String>>, played: Boolean) {
        markPlayedWithSnapshots(episodes, played)
    }

    override fun markPlayedWithSnapshot(
        feedId: String,
        episodeId: String,
        played: Boolean,
    ): PlayedUndoSnapshot? =
        markPlayedWithSnapshots(listOf(feedId to episodeId), played).firstOrNull()

    override fun markPlayedWithSnapshots(
        episodes: List<Pair<String, String>>,
        played: Boolean,
    ): List<PlayedUndoSnapshot> {
        if (episodes.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        // Lock-free synchronous snapshot from memory cache (<1 ms, zero main-thread DB I/O!)
        val queueIndexByMediaId = if (played) {
            _queueState.value.withIndex().associate { (idx, item) -> item.episode.mediaId to idx }
        } else {
            emptyMap()
        }
        val snapshots = episodes.map { (feedId, epId) ->
            val cached = stateCache.getEpisode(feedId, epId)
                ?: playbackState.value.episode?.takeIf { it.feedId == feedId && it.id == epId }
            PlayedUndoSnapshot(
                feedId = feedId,
                episodeId = epId,
                played = cached?.played ?: !played,
                positionMs = cached?.positionMs ?: 0L,
                playedAt = cached?.playedAt ?: 0L,
                completedAt = cached?.completedAt ?: 0L,
                queueIndex = queueIndexByMediaId[Keys.queueId(feedId, epId)],
            )
        }

        // Optimistically patch in-memory caches immediately on Frame 0
        stateCache.patchPlayed(episodes, played, now)
        patchRecentPlayed(episodes, played, now)
        val queuedToRemove = if (played) {
            episodes.filter { (fid, eid) -> Keys.queueId(fid, eid) in queueIndexByMediaId }
        } else {
            emptyList()
        }
        if (queuedToRemove.isNotEmpty()) {
            val removeIds = queuedToRemove.mapTo(HashSet()) { (fid, eid) -> Keys.queueId(fid, eid) }
            updateQueue({ list -> list.filterNot { it.episode.mediaId in removeIds } }) { repo.removeFromQueue(queuedToRemove) }
        }
        val loadedMediaId = PodsPlaybackService.instance?.currentLoadedMediaId()
            ?: playbackState.value.episode?.mediaId
        if (loadedMediaId != null && episodes.any { (fid, eid) -> Keys.queueId(fid, eid) == loadedMediaId }) {
            val completedAt = if (played) now else 0L
            playbackCoordinator.syncPausedPlayedState(loadedMediaId, played, now, completedAt)
            PodsPlaybackService.instance?.syncPausedPlayedState(loadedMediaId, played, now, completedAt)
        }

        // Hold auto-delete sweep for 6 seconds (cancellable on restorePlayedState — C5)
        if (played) {
            for ((feedId, epId) in episodes) {
                val mediaId = Keys.queueId(feedId, epId)
                pendingAutoDeleteSweeps.remove(mediaId)?.cancel()
                pendingAutoDeleteSweeps[mediaId] = scope.launch {
                    try {
                        delay(UNDO_AUTO_DELETE_HOLD_MS)
                    } finally {
                        pendingAutoDeleteSweeps.remove(mediaId)
                    }
                    repo.sweepAutoDeleteDownloads(
                        excludeMediaIds = protectedAutoDeleteMediaIds(),
                        globalImmediateSinceMs = localPrefs.globalImmediateDeleteSinceMs,
                    )
                    predictiveCache.refreshStatus()
                }
            }
        } else {
            for ((feedId, epId) in episodes) {
                pendingAutoDeleteSweeps.remove(Keys.queueId(feedId, epId))?.cancel()
            }
        }

        scope.launch {
            repo.markEpisodesPlayed(episodes, played, now = now)
            predictiveCache.refreshStatus()
            layerSync.schedulePass()
        }
        return snapshots
    }

    override fun restorePlayedState(snapshot: PlayedUndoSnapshot) {
        restorePlayedStates(listOf(snapshot))
    }

    override fun restorePlayedStates(snapshots: List<PlayedUndoSnapshot>) {
        if (snapshots.isEmpty()) return
        // Cancel pending 6-second auto-delete sweeps immediately so Undo NEVER loses a file!
        for (s in snapshots) {
            pendingAutoDeleteSweeps.remove(Keys.queueId(s.feedId, s.episodeId))?.cancel()
        }
        // Optimistically restore exact played/position state in memory on Frame 0
        stateCache.restorePlayed(snapshots)
        restoreRecentPlayed(snapshots)
        val queueToRestore = snapshots.mapNotNull { snap ->
            snap.queueIndex?.let { IndexedValue(it, snap.feedId to snap.episodeId) }
        }.filter { (_, pair) -> Keys.queueId(pair.first, pair.second) != playbackState.value.episode?.mediaId }
        if (queueToRestore.isNotEmpty()) synchronized(queueLock) {
            val byKey = _queueState.value.associateBy { it.episode.feedId to it.episode.id }
            val keys = QueueOrder.restoreAt(byKey.keys.toList(), queueToRestore) { (fid, eid) -> Keys.queueId(fid, eid) }
            // Anything no longer in memory comes back when updateQueue re-reads the stored order.
            val restored = keys.mapNotNull { key ->
                byKey[key] ?: resolveEpisodeAndFeedFast(key.first, key.second)?.let { (ep, feed) -> QueuedEpisode(ep, feed) }
            }
            updateQueue({ restored }) { repo.replaceQueue(keys) }
        }
        val loadedMediaId = PodsPlaybackService.instance?.currentLoadedMediaId()
            ?: playbackState.value.episode?.mediaId
        val restoredCurrent = loadedMediaId?.let { mid ->
            snapshots.firstOrNull { Keys.queueId(it.feedId, it.episodeId) == mid }
        }
        if (restoredCurrent != null) {
            playbackCoordinator.syncPausedPlayedState(
                mediaId = loadedMediaId,
                played = restoredCurrent.played,
                playedAt = restoredCurrent.playedAt,
                completedAt = restoredCurrent.completedAt,
            )
            PodsPlaybackService.instance?.syncPausedPlayedState(
                mediaId = loadedMediaId,
                played = restoredCurrent.played,
                playedAt = restoredCurrent.playedAt,
                completedAt = restoredCurrent.completedAt,
            )
        }

        scope.launch {
            repo.restorePlayedStates(snapshots)
            predictiveCache.refreshStatus()
            layerSync.schedulePass()
        }
    }

    private fun hydrateDownloadsFromDb() {
        val activeRows = repo.getEpisodesByDownloadStates(
            states = listOf(DownloadState.DOWNLOADING, DownloadState.QUEUED, DownloadState.FAILED),
        )
        if (activeRows.isEmpty()) return
        downloadTracker.hydrateFromDb(
            episodes = activeRows,
            feedTitleLookup = { fid -> resolveFeedTitleFast(fid) },
            feedImageLookup = { fid -> resolveFeedImageFast(fid) },
        )
    }

    private fun resolveFeedTitleFast(feedId: String): String =
        stateCache.getFeed(feedId)?.title
            ?: _homeState.value.feeds.firstOrNull { it.id == feedId }?.title
            ?: _archivedFeeds.value.firstOrNull { it.id == feedId }?.title
            ?: ""

    private fun resolveFeedImageFast(feedId: String): String =
        stateCache.getFeed(feedId)?.imageUrl
            ?: _homeState.value.feeds.firstOrNull { it.id == feedId }?.imageUrl
            ?: _archivedFeeds.value.firstOrNull { it.id == feedId }?.imageUrl
            ?: ""

    private fun resolveDownloadQueueMetaFast(feedId: String, episodeId: String): DownloadQueueItem? {
        val ep = stateCache.getEpisode(feedId, episodeId)
            ?: _predictionsState.value.predictions.firstOrNull {
                it.episode.feedId == feedId && it.episode.id == episodeId
            }?.episode
            ?: playbackState.value.episode?.takeIf { it.feedId == feedId && it.id == episodeId }
            ?: return null
        return DownloadQueueTracker.fromEpisode(
            ep = ep,
            feedTitle = resolveFeedTitleFast(feedId),
            feedImageUrl = resolveFeedImageFast(feedId),
        )
    }

    private fun resolveDownloadQueueMetaIo(feedId: String, episodeId: String): DownloadQueueItem? {
        resolveDownloadQueueMetaFast(feedId, episodeId)?.let { return it }
        val ep = repo.getEpisode(feedId, episodeId) ?: return null
        val feed = stateCache.getFeed(feedId) ?: repo.getFeed(feedId)
        return DownloadQueueTracker.fromEpisode(
            ep = ep,
            feedTitle = feed?.title.orEmpty(),
            feedImageUrl = feed?.imageUrl.orEmpty(),
        )
    }

    override fun enqueueDownloads(episodes: List<Pair<String, String>>) {
        if (episodes.isEmpty()) return
        val optimisticItems = mutableListOf<DownloadQueueItem>()
        for ((feedId, epId) in episodes) {
            downloader.cancelRegistry.clearCancelled(Keys.queueId(feedId, epId))
            val cur = stateCache.getEpisode(feedId, epId)
            if (cur == null || cur.downloadState != DownloadState.DOWNLOADED) {
                stateCache.patchDownload(
                    EpisodeDownloadPatch(
                        feedId = feedId,
                        episodeId = epId,
                        state = DownloadState.QUEUED,
                        progress = 0f,
                        origin = DownloadOrigin.MANUAL,
                    ),
                )
                val item = resolveDownloadQueueMetaFast(feedId, epId)
                    ?: DownloadQueueItem(
                        feedId = feedId,
                        episodeId = epId,
                        mediaId = Keys.queueId(feedId, epId),
                        episodeTitle = "",
                        feedTitle = resolveFeedTitleFast(feedId),
                        imageUrl = resolveFeedImageFast(feedId),
                        state = DownloadState.QUEUED,
                        origin = DownloadOrigin.MANUAL,
                        progress = 0f,
                    )
                optimisticItems += item.copy(state = DownloadState.QUEUED, origin = DownloadOrigin.MANUAL, progress = 0f)
            }
        }
        downloadTracker.onEnqueued(optimisticItems)
        scope.launch {
            downloader.enqueue(episodes)
            predictiveCache.refreshStatus()
        }
    }

    override fun cancelDownload(feedId: String, episodeId: String) {
        // C4: Synchronous lock-free OkHttp Call.cancel() + immediate memory state reset (<1 ms)
        downloader.cancelImmediate(feedId, episodeId)
        downloadTracker.cancelItem(feedId, episodeId)
        stateCache.patchDownload(
            EpisodeDownloadPatch(
                feedId = feedId,
                episodeId = episodeId,
                state = DownloadState.NONE,
                progress = 0f,
                localPath = null,
                origin = DownloadOrigin.NONE,
            ),
        )
        scope.launch {
            downloader.cancelDownload(feedId, episodeId)
            predictiveCache.refreshStatus()
        }
    }

    override fun cancelAllDownloads() {
        val cancelled = downloadTracker.cancelAllActiveAndQueued()
        val watermark = downloader.cancelAllImmediate(cancelled)
        for ((feedId, epId) in cancelled) {
            stateCache.patchDownload(
                EpisodeDownloadPatch(
                    feedId = feedId,
                    episodeId = epId,
                    state = DownloadState.NONE,
                    progress = 0f,
                    localPath = null,
                    origin = DownloadOrigin.NONE,
                ),
            )
        }
        scope.launch {
            downloader.cancelAllDownloads(cancelled, watermark)
            predictiveCache.refreshStatus()
        }
    }

    override fun retryDownload(feedId: String, episodeId: String) {
        downloader.cancelRegistry.clearCancelled(Keys.queueId(feedId, episodeId))
        downloadTracker.retryItem(feedId, episodeId, ::resolveDownloadQueueMetaFast)
        stateCache.patchDownload(
            EpisodeDownloadPatch(
                feedId = feedId,
                episodeId = episodeId,
                state = DownloadState.QUEUED,
                progress = 0f,
                origin = DownloadOrigin.MANUAL,
            ),
        )
        scope.launch {
            downloader.enqueue(listOf(feedId to episodeId))
            predictiveCache.refreshStatus()
        }
    }

    override fun retryAllFailedDownloads() {
        val retried = downloadTracker.retryAllFailed()
        for ((feedId, epId) in retried) {
            downloader.cancelRegistry.clearCancelled(Keys.queueId(feedId, epId))
            stateCache.patchDownload(
                EpisodeDownloadPatch(
                    feedId = feedId,
                    episodeId = epId,
                    state = DownloadState.QUEUED,
                    progress = 0f,
                    origin = DownloadOrigin.MANUAL,
                ),
            )
        }
        scope.launch {
            val dbFailed = repo.getEpisodesByDownloadStates(listOf(DownloadState.FAILED))
                .map { it.feedId to it.id }
            val allToRetry = (retried + dbFailed).distinct()
            if (allToRetry.isNotEmpty()) {
                downloader.enqueue(allToRetry)
                predictiveCache.refreshStatus()
            }
        }
    }

    override fun dismissFailedDownload(feedId: String, episodeId: String) {
        downloadTracker.dismissFailed(feedId, episodeId)
        stateCache.patchDownload(
            EpisodeDownloadPatch(
                feedId = feedId,
                episodeId = episodeId,
                state = DownloadState.NONE,
                progress = 0f,
                localPath = null,
                origin = DownloadOrigin.NONE,
            ),
        )
        scope.launch {
            downloader.dismissFailedDownloads(listOf(feedId to episodeId))
        }
    }

    override fun dismissAllFailedDownloads() {
        val dismissed = downloadTracker.dismissAllFailed()
        for ((feedId, epId) in dismissed) {
            stateCache.patchDownload(
                EpisodeDownloadPatch(
                    feedId = feedId,
                    episodeId = epId,
                    state = DownloadState.NONE,
                    progress = 0f,
                    localPath = null,
                    origin = DownloadOrigin.NONE,
                ),
            )
        }
        scope.launch {
            val dbFailed = repo.getEpisodesByDownloadStates(listOf(DownloadState.FAILED))
                .map { it.feedId to it.id }
            val allToDismiss = (dismissed + dbFailed).distinct()
            if (allToDismiss.isNotEmpty()) {
                downloader.dismissFailedDownloads(allToDismiss)
            }
        }
    }

    override fun deleteDownloads(episodes: List<Pair<String, String>>): DeleteDownloadsResult {
        if (episodes.isEmpty()) return DeleteDownloadsResult(deletedCount = 0)
        val svc = PodsPlaybackService.instance
        val pb = playbackState.value
        val deletable = mutableListOf<Pair<String, String>>()
        var skippedPlaying = 0

        for ((feedId, epId) in episodes) {
            val mediaId = Keys.queueId(feedId, epId)
            val activelyPlaying = pb.isPlaying || pb.isLoading
            // M10: Refuse deleting a local file actively being read by ExoPlayer while playing;
            // if paused, cleanly release the local file handle so Resume falls back to streaming.
            val isPlayingLocal = activelyPlaying && (
                svc?.isUsingLocalFile(mediaId) == true ||
                    (pb.episode?.mediaId == mediaId && !pb.episode.localPath.isNullOrBlank())
                )
            if (isPlayingLocal) {
                skippedPlaying++
            } else {
                if (svc?.isUsingLocalFile(mediaId) == true) {
                    svc.releaseLocalFileHandleIfPaused(mediaId)
                }
                deletable += feedId to epId
                // C4: Immediately cancel any active OkHttp Call and reset memory state on Frame 0
                downloader.cancelImmediate(feedId, epId)
                downloadTracker.cancelItem(feedId, epId)
                stateCache.patchDownload(
                    EpisodeDownloadPatch(
                        feedId = feedId,
                        episodeId = epId,
                        state = DownloadState.NONE,
                        progress = 0f,
                        localPath = null,
                        origin = DownloadOrigin.NONE,
                    ),
                )
            }
        }

        if (deletable.isNotEmpty()) {
            scope.launch {
                downloader.deleteDownloads(deletable)
                predictiveCache.refreshStatus()
            }
        }

        val message = when {
            skippedPlaying > 0 && deletable.isEmpty() ->
                "Pause before deleting the currently playing download"
            skippedPlaying > 0 ->
                "Deleted ${deletable.size}; kept currently playing download"
            else -> null
        }
        return DeleteDownloadsResult(
            deletedCount = deletable.size,
            skippedPlayingCount = skippedPlaying,
            message = message,
        )
    }

    override fun countPlayedDownloads(feedId: String): Int =
        stateCache.countPlayedDownloadsIfCached(feedId) ?: repo.countPlayedDownloads(feedId)

    override fun getGlobalDefaultPlayedDownloadsStats(): PlayedDownloadsStats =
        repo.getGlobalDefaultPlayedDownloadsStats()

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

    override fun refreshLikelyUpdated(onNothingDue: () -> Unit) {
        scope.launch {
            val ids = refreshEngine.getLikelyUpdatedFeedIds()
            if (ids.isEmpty()) {
                main.post(onNothingDue)
            } else {
                refreshEngine.refreshFeeds(ids)
            }
        }
    }

    override fun ensureFeedLoaded(feedId: String) {
        val peeked = peekShow(feedId)
        if (peeked != null && !peeked.effectivePrefs.autoRefresh) return
        val persistentFeedError = peeked?.feed?.lastError
            ?.takeUnless { RefreshErrorClassifier.isTransientConnectivityError(it) }
        if (peeked != null && (!persistentFeedError.isNullOrBlank() || peeked.feed.consecutiveMisses > 0) && peeked.episodes.isEmpty()) {
            return
        }
        val hasEphemeralTransient = RefreshErrorClassifier.isTransientConnectivityError(peeked?.lastFetchError)
        val shouldMarkPending = peeked != null &&
            !peeked.isRefreshing && (
                (hasEphemeralTransient && refreshEngine.isNetworkAvailable()) ||
                    (peeked.episodes.isEmpty() &&
                        ((peeked.feed.lastRefreshAt <= 0L && peeked.feed.consecutiveMisses == 0) ||
                            (peeked.episodesLoaded && refreshEngine.canAutoRefreshEmpty(feedId))))
                )
        if (shouldMarkPending) {
            refreshEngine.markRefreshingPending(feedId)
            stateCache.markRefreshing(feedId)
        }
        scope.launch { refreshEngine.ensureFeedLoaded(feedId) }
    }

    override fun refreshFeed(feedId: String, onError: ((String) -> Unit)?) {
        refreshEngine.markRefreshingPending(feedId)
        stateCache.markRefreshing(feedId)
        scope.launch {
            val res = refreshEngine.refreshSingleFeed(feedId, forceUnconditional = true)
            if (res.error != null && onError != null) {
                main.post { onError(res.error) }
            }
        }
    }

    override fun updateFeedPrefs(prefs: FeedPrefs, refreshAfter: Boolean) {
        val defaults = _showDefaults.value
        val effective = prefs.resolve(defaults)
        val cachedPrev = stateCache.getFeedPrefs(prefs.feedId)
        stateCache.putFeedPrefs(prefs)
        if (playbackState.value.episode?.feedId == prefs.feedId) {
            playbackCoordinator.applyOptimisticSpeed(effective.playbackSpeed, isCustomForShow = prefs.isPlaybackSpeedCustom)
            PodsPlaybackService.instance?.setPlaybackSpeed(effective.playbackSpeed, isCustomForShow = prefs.isPlaybackSpeedCustom)
        }
        if (!effective.autoRefresh) {
            refreshEngine.clearFeedError(prefs.feedId, refreshBulkError = false)
        } else if (refreshAfter) {
            refreshEngine.markRefreshingPending(prefs.feedId)
            stateCache.markRefreshing(prefs.feedId)
        }
        scope.launch {
            val prev = cachedPrev ?: repo.getFeedPrefs(prefs.feedId)
            val now = System.currentTimeMillis()
            repo.upsertFeedPrefs(prefs, now = now)
            reloadShowDefaultsSummaryFast()
            if (!effective.autoRefresh) {
                refreshEngine.clearFeedError(prefs.feedId, refreshBulkError = true)
            }
            layerSync.pushFeedPrefs(prev, prefs, updatedAt = now)
            refreshEngine.scheduleNextWake()
            scheduleAutoTranscribeIfNeeded()
            repo.sweepAutoDeleteDownloads(
                excludeMediaIds = protectedAutoDeleteMediaIds(),
                globalImmediateSinceMs = localPrefs.globalImmediateDeleteSinceMs,
            )
            if (refreshAfter && effective.autoRefresh) {
                refreshEngine.refreshSingleFeed(prefs.feedId, forceUnconditional = true)
            }
        }
    }

    override fun updateShowDefaults(defaults: ShowDefaults, deletePlayedDownloadsNow: Boolean) {
        val previous = _showDefaults.value
        val clamped = defaults.copy(
            autoDownloadKeep = defaults.autoDownloadKeep.coerceIn(1, 50),
            playbackSpeed = ShowDefaults.clampSpeed(defaults.playbackSpeed),
        )
        _showDefaults.value = clamped
        localPrefs.playbackSpeed = clamped.playbackSpeed
        stateCache.putShowDefaults(clamped)

        if (clamped.autoDeletePolicy == AutoDeletePolicy.IMMEDIATE && previous.autoDeletePolicy != AutoDeletePolicy.IMMEDIATE) {
            localPrefs.globalImmediateDeleteSinceMs = if (deletePlayedDownloadsNow) 0L else System.currentTimeMillis()
        } else if (clamped.autoDeletePolicy != AutoDeletePolicy.IMMEDIATE) {
            localPrefs.globalImmediateDeleteSinceMs = 0L
        }

        if (kotlin.math.abs(clamped.playbackSpeed - previous.playbackSpeed) >= 0.005f) {
            val playingFeedId = playbackState.value.episode?.feedId
            val customForCurrent = playingFeedId != null && playbackState.value.isSpeedCustomForShow
            if (!customForCurrent) {
                playbackCoordinator.applyOptimisticSpeed(clamped.playbackSpeed, isCustomForShow = false)
                PodsPlaybackService.instance?.setPlaybackSpeed(clamped.playbackSpeed, isCustomForShow = false)
            }
        }

        scope.launch {
            val dbBefore = repo.getShowDefaults()
            val saved = repo.upsertShowDefaults(clamped)
            layerSync.pushShowDefaults(dbBefore, saved.defaults, saved.timestamps)
            refreshEngine.scheduleNextWake()
            scheduleAutoTranscribeIfNeeded()
            if (!clamped.autoRefresh) {
                val customPrefs = repo.getAllFeedPrefs()
                for (fid in repo.getAllFeedIds(includeArchived = false)) {
                    if (customPrefs[fid]?.autoRefresh != true) {
                        refreshEngine.clearFeedError(fid, refreshBulkError = false)
                    }
                }
            }
            if (clamped.autoDeletePolicy != AutoDeletePolicy.NEVER &&
                (clamped.autoDeletePolicy != AutoDeletePolicy.IMMEDIATE || deletePlayedDownloadsNow)
            ) {
                repo.sweepAutoDeleteDownloads(
                    excludeMediaIds = protectedAutoDeleteMediaIds(),
                    globalImmediateSinceMs = localPrefs.globalImmediateDeleteSinceMs,
                )
                predictiveCache.refreshStatus()
            }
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

    override suspend fun searchPodcasts(query: String): Result<List<PodcastSearchResult>> =
        searchPodcasts(query, PodcastSearchClient.DEFAULT_LIMIT)

    internal suspend fun searchPodcasts(query: String, limit: Int): Result<List<PodcastSearchResult>> =
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()[Job]
            val client = PodcastSearchClient { req -> executeCancellable(job, req) }
            client.search(query, limit)
        }

    override suspend fun addShowByUrl(
        rawUrl: String,
        fallbackTitle: String?,
        fallbackArtworkUrl: String?,
    ): AddShowResult = withContext(Dispatchers.IO) {
        val ctx = currentCoroutineContext()
        val job = ctx[Job]
        val service = AddShowService(
            validator = FeedValidator { req -> executeCancellable(job, req) },
            backend = addShowBackend,
        )
        service.addShow(
            rawUrl = rawUrl,
            fallbackTitle = fallbackTitle,
            fallbackArtworkUrl = fallbackArtworkUrl,
            beforePersist = { ctx.ensureActive() },
        )
    }

    override fun importOpml(xmlContent: String, onResult: (Result<Int>) -> Unit) {
        importLibrary(xmlContent) { r -> onResult(r.map { it.totalFeedsInFile }) }
    }

    override fun importFeedsTsv(tsvContent: String, onResult: (Result<Int>) -> Unit) {
        importLibrary(tsvContent) { r -> onResult(r.map { it.totalFeedsInFile }) }
    }

    override fun getLibraryExportStats(): LibraryExportStats = repo.getLibraryExportStats()

    override fun exportLibrary(
        options: LibraryExportOptions,
        onResult: (Result<LibraryExportResult>) -> Unit,
    ) {
        scope.launch {
            val res = runCatching {
                val now = System.currentTimeMillis()
                val allFeeds = repo.getAllFeeds(includeArchived = true, includeDeleted = false)
                when (options.format) {
                    LibraryExportFormat.OPML -> {
                        val activeFeeds = allFeeds.filter { !it.archived && it.url.isNotBlank() }
                        val xml = PodsBackup.exportOpml(allFeeds, nowMs = now)
                        LibraryExportResult(
                            format = LibraryExportFormat.OPML,
                            feedCount = activeFeeds.size,
                            episodeCount = 0,
                            customPrefsCount = 0,
                            includePlaybackHistory = false,
                            content = xml,
                            suggestedFileName = PodsBackup.suggestedFileName(LibraryExportFormat.OPML, nowMs = now),
                            mimeType = PodsBackup.mimeType(LibraryExportFormat.OPML),
                        )
                    }
                    LibraryExportFormat.PODS_JSON -> {
                        val defaults = repo.getShowDefaults()
                        val displayPrefs = localPrefs.episodeDisplayPrefs
                        val feedPrefs = repo.getAllFeedPrefs()
                        val touchedByFeed = repo.getAllTouchedEpisodesByFeed(options.includePlaybackHistory)
                        val validFeedIds = allFeeds.asSequence().filter { it.url.isNotBlank() }.map { it.id }.toHashSet()
                        val exportedPrefsCount = feedPrefs.count { (fid, p) ->
                            fid in validFeedIds && PodsBackup.hasNonDefaultPrefs(p)
                        }
                        val exportedEpCount = touchedByFeed.entries
                            .filter { it.key in validFeedIds }
                            .sumOf { it.value.size }
                        val savedQuotes = transcriptRepo.getAllQuotes(includeDeleted = false)
                        val json = PodsBackup.exportJson(
                            feeds = allFeeds,
                            showDefaults = defaults,
                            episodeDisplayPrefs = displayPrefs,
                            feedPrefsByFeedId = feedPrefs,
                            touchedEpisodesByFeedId = touchedByFeed,
                            includePlaybackHistory = options.includePlaybackHistory,
                            nowMs = now,
                            quotes = savedQuotes,
                        )
                        LibraryExportResult(
                            format = LibraryExportFormat.PODS_JSON,
                            feedCount = validFeedIds.size,
                            episodeCount = exportedEpCount,
                            customPrefsCount = exportedPrefsCount,
                            includePlaybackHistory = options.includePlaybackHistory,
                            content = json,
                            suggestedFileName = PodsBackup.suggestedFileName(LibraryExportFormat.PODS_JSON, nowMs = now),
                            mimeType = PodsBackup.mimeType(LibraryExportFormat.PODS_JSON),
                        )
                    }
                }
            }
            main.post { onResult(res) }
        }
    }

    override fun importLibrary(
        rawContent: String,
        onResult: (Result<LibraryImportResult>) -> Unit,
    ) {
        scope.launch {
            val res = runCatching {
                val parsed = PodsBackup.parseAny(rawContent)
                val now = System.currentTimeMillis()

                // 1. Feeds (lossless: never removes existing feeds or clobbers active archived state)
                val newlyAddedIds = if (parsed.feeds.isNotEmpty()) {
                    repo.upsertImportedFeedShellsBatch(
                        parsed.feeds.map { FeedShellInput(url = it.url, title = it.title, archived = it.archived) },
                        now = now,
                    )
                } else {
                    emptyList()
                }

                // 2. Global ShowDefaults + EpisodeDisplayPrefs
                var defaultsUpdated = false
                if (parsed.showDefaults != null) {
                    val before = repo.getShowDefaults()
                    val merged = PodsBackup.mergeShowDefaults(before, parsed.showDefaults)
                    if (merged != before) {
                        val saved = repo.upsertShowDefaults(merged, now = now)
                        _showDefaults.value = saved.defaults
                        localPrefs.playbackSpeed = saved.defaults.playbackSpeed
                        stateCache.putShowDefaults(saved.defaults)
                        applyEffectiveSpeedForCurrentPlayback(saved.defaults)
                        layerSync.pushShowDefaults(before, saved.defaults, saved.timestamps)
                        defaultsUpdated = true
                    }
                }
                if (parsed.episodeDisplay != null) {
                    val beforeDisplay = localPrefs.episodeDisplayPrefs
                    val mergedDisplay = PodsBackup.mergeEpisodeDisplayPrefs(beforeDisplay, parsed.episodeDisplay)
                    if (mergedDisplay != beforeDisplay) {
                        setEpisodeDisplayPrefs(mergedDisplay)
                        defaultsUpdated = true
                    }
                }

                // 3. Sparse per-show FeedPrefs (lossless: never wipes local overrides when backup inherits)
                var feedPrefsUpdated = 0
                if (parsed.feedPrefsByFeedId.isNotEmpty()) {
                    val existingMap = repo.getAllFeedPrefs()
                    for ((feedId, importedPrefs) in parsed.feedPrefsByFeedId) {
                        val prev = existingMap[feedId] ?: FeedPrefs(feedId = feedId)
                        val merged = PodsBackup.mergeFeedPrefs(prev, importedPrefs)
                        if (merged != prev) {
                            repo.upsertFeedPrefs(merged, now = now)
                            stateCache.putFeedPrefs(merged)
                            layerSync.pushFeedPrefs(prev, merged, updatedAt = now)
                            feedPrefsUpdated++
                        }
                    }
                }

                // 4. Episode playback history (lossless LWW / max-progress merge)
                val episodesUpdated = if (parsed.episodesByFeedId.isNotEmpty()) {
                    repo.mergeImportedEpisodesBatch(parsed.episodesByFeedId)
                } else {
                    0
                }

                // 4b. Saved episode quotes (lossless LWW import, P10)
                val quotesImported = if (parsed.quotes.isNotEmpty()) {
                    transcriptRepo.importQuotesBatch(parsed.quotes.map { it.toEpisodeQuote() })
                } else {
                    0
                }

                // 5. Refresh UI summaries, Layer sync (no-op if Layer isn't installed), and background RSS
                reloadShowDefaultsSummaryFast()
                layerSync.schedulePass(delayMs = 0L)
                refreshEngine.scheduleNextWake()

                val unfetched = repo.getUnfetchedFeedIds(now = now).toHashSet()
                val toRefresh = LinkedHashSet<String>()
                for (id in newlyAddedIds) {
                    if (id in unfetched) toRefresh += id
                }
                for (f in parsed.feeds) {
                    val id = Keys.feed(f.url)
                    if (id in unfetched) toRefresh += id
                }
                if (toRefresh.isNotEmpty()) {
                    refreshFeedIds(toRefresh.toList())
                }

                LibraryImportResult(
                    format = parsed.format,
                    totalFeedsInFile = parsed.feeds.size,
                    feedsAdded = newlyAddedIds.size,
                    episodesUpdated = episodesUpdated,
                    feedPrefsUpdated = feedPrefsUpdated,
                    defaultsUpdated = defaultsUpdated,
                    quotesImported = quotesImported,
                )
            }
            main.post { onResult(res) }
        }
    }

    // -------------------------------------------------------------------------
    // Transcripts, Quotes & Overnight Auto-Transcribe (Phase 2)
    // -------------------------------------------------------------------------

    override fun startTranscription(
        feedId: String,
        episodeId: String,
        preferredSourceUrl: String?,
        forceOnDevice: Boolean,
    ) {
        val pb = playbackState.value
        val isCurrent = pb.episode?.feedId == feedId && pb.episode.id == episodeId
        val rawAnchorMs = selectTranscriptionAnchorMs(
            isCurrent = isCurrent,
            isPlaying = pb.isPlaying,
            rawPositionMs = pb.rawPositionMs,
        )
        transcriptionCoordinator.startOrResume(
            feedId = feedId,
            epId = episodeId,
            rawAnchorMs = rawAnchorMs,
            preferredSourceUrl = preferredSourceUrl,
            forceOnDevice = forceOnDevice,
        )
    }

    override fun pauseTranscription(feedId: String, episodeId: String) {
        transcriptionCoordinator.pause(feedId, episodeId)
    }

    override fun cancelTranscription(feedId: String, episodeId: String) {
        transcriptionCoordinator.cancel(feedId, episodeId)
    }

    override fun deleteTranscript(feedId: String, episodeId: String) {
        transcriptionCoordinator.pause(feedId, episodeId)
        scope.launch {
            transcriptRepo.deleteTranscript(feedId, episodeId)
        }
    }

    override fun reprioritizeTranscription(feedId: String, episodeId: String, rawAnchorMs: Long) {
        transcriptionCoordinator.reprioritize(feedId, episodeId, rawAnchorMs)
    }

    override fun saveQuote(
        feedId: String,
        episodeId: String,
        body: String,
        startMs: Long?,
        endMs: Long?,
        displayMs: Long?,
    ): EpisodeQuote? {
        val cleaned = body.trim()
        if (cleaned.isEmpty()) return null
        val ep = stateCache.getEpisode(feedId, episodeId) ?: repo.getEpisode(feedId, episodeId)
        val feed = stateCache.getFeed(feedId) ?: repo.getFeed(feedId)
        val meta = transcriptRepo.getTranscriptMeta(feedId, episodeId)
        return transcriptRepo.saveQuote(
            feedId = feedId,
            epId = episodeId,
            body = cleaned,
            episodeTitle = ep?.title.orEmpty(),
            showTitle = feed?.title ?: ep?.showTitle.orEmpty(),
            startMs = startMs,
            endMs = endMs,
            displayMs = displayMs,
            sourceKey = meta?.sourceKey,
        )
    }

    override fun deleteQuote(quoteId: String) {
        scope.launch { transcriptRepo.deleteQuote(quoteId) }
    }

    override fun restoreQuote(quoteId: String) {
        scope.launch { transcriptRepo.restoreQuote(quoteId) }
    }

    override fun recordQuoteCopy(feedId: String, episodeId: String) {
        scope.launch { transcriptRepo.recordQuoteCopy(feedId, episodeId) }
    }

    override fun setGlobalAutoTranscribe(enabled: Boolean) {
        updateShowDefaults(_showDefaults.value.copy(autoTranscribe = enabled))
    }

    override fun setFeedAutoTranscribe(feedId: String, enabled: Boolean?) {
        val current = stateCache.getFeedPrefs(feedId) ?: repo.getFeedPrefs(feedId)
        updateFeedPrefs(current.copy(autoTranscribe = enabled))
    }

    override fun openLayerAiSettingsIntent(): Intent = layerInference.settingsIntent()

    override fun openLayerAiAccessIntent(): Intent = layerInference.requestAccessIntent()

    internal fun scheduleAutoTranscribeIfNeeded() {
        scope.launch {
            val defaults = repo.getShowDefaults()
            val feeds = repo.getAllFeeds(includeArchived = false)
            val allPrefs = repo.getAllFeedPrefs()
            val anyEnabled = feeds.any { f ->
                (allPrefs[f.id] ?: FeedPrefs(f.id)).resolve(defaults).autoTranscribe
            }
            AutoTranscribeScheduler.syncSchedule(context, anyFeedEnabled = anyEnabled)
            _autoTranscribeBlockedReason.value = localPrefs.autoTranscribeBlockedReason
        }
    }

    // -------------------------------------------------------------------------
    // Inspectable Taste Memory & Optional Batched Recommendations (Phase 2)
    // -------------------------------------------------------------------------

    override fun saveTasteProfile(manualText: String, learnedText: String) {
        scope.launch {
            val saved = tasteRepo.saveProfile(manualText, learnedText)
            _tasteProfileState.update { it.copy(profile = saved, lastError = null) }
            layerSync.pushTasteProfile(saved)
        }
    }

    override fun acceptTasteProposal(editedLearnedText: String?) {
        val prop = _tasteProfileState.value.proposal ?: return
        val text = (editedLearnedText ?: prop.proposedLearnedText).trim()
        scope.launch {
            val applied = tasteRepo.applyLearnedProposal(text, expectedBaseRevision = prop.baseRevision)
            if (applied != null) {
                _tasteProfileState.update { it.copy(profile = applied, proposal = null, lastError = null) }
                layerSync.pushTasteProfile(applied)
            } else {
                _tasteProfileState.update {
                    it.copy(
                        proposal = null,
                        lastError = "Your taste profile changed while generating updates. Please try again.",
                    )
                }
            }
        }
    }

    override fun discardTasteProposal() {
        _tasteProfileState.update { it.copy(proposal = null) }
    }

    override fun resetLearnedTaste() {
        scope.launch {
            val saved = tasteRepo.resetLearned()
            _tasteProfileState.update { it.copy(profile = saved, proposal = null, lastError = null) }
            layerSync.pushTasteProfile(saved)
        }
    }

    override fun resetAllTaste(): TasteProfile {
        val snapshot = tasteRepo.getProfile()
        val cleared = tasteRepo.resetAll()
        _tasteProfileState.update { it.copy(profile = cleared, proposal = null, lastError = null) }
        layerSync.pushTasteProfile(cleared)
        return snapshot
    }

    override fun restoreTasteProfile(snapshot: TasteProfile) {
        scope.launch {
            val now = System.currentTimeMillis()
            val restored = tasteRepo.upsertSyncedProfile(
                snapshot.copy(
                    updatedAt = now,
                    manualUpdatedAt = now,
                    learnedUpdatedAt = now,
                ),
            )
            _tasteProfileState.update { it.copy(profile = restored, lastError = null) }
            layerSync.pushTasteProfile(restored)
        }
    }

    override fun setCloudRecommendationsEnabled(enabled: Boolean) {
        localPrefs.tasteCloudEnabled = enabled
        _tasteProfileState.update { it.copy(cloudEnabled = enabled, lastError = null) }
        val filtered = filterVisibleAiScores(tasteRepo.profile.value, tasteRepo.scores.value)
        _episodeAiScores.value = filtered
        reapplyTasteBlendToPredictions(annotateOnly = false)
        if (enabled) refreshTasteRouteInfo()
    }

    override fun setIncludeTranscriptExcerpts(enabled: Boolean) {
        localPrefs.tasteIncludeExcerpts = enabled
        _tasteProfileState.update { it.copy(includeTranscriptExcerpts = enabled) }
    }

    override fun approveCloudRoute(routeKey: String) {
        localPrefs.tasteApprovedRouteKey = routeKey
    }

    override fun isCurrentCloudRouteApproved(): Boolean {
        val r = _tasteProfileState.value.route
        val key = "${r.providerLabel.orEmpty()}:${r.modelId.orEmpty()}"
        return key.length > 1 && localPrefs.tasteApprovedRouteKey == key
    }

    override fun refreshTasteRouteInfo() {
        scope.launch {
            val route = tasteInference.probeRouteInfo()
            _tasteProfileState.update { it.copy(route = route) }
        }
    }

    override suspend fun previewTasteProfileUpdate(useLocalOnly: Boolean): TastePayloadPreview? =
        withContext(Dispatchers.IO) {
            val profile = tasteRepo.getProfile()
            val evidence = buildEvidenceDigests(includeExcerpts = localPrefs.tasteIncludeExcerpts)
            if (evidence.isEmpty()) return@withContext null
            val route = tasteInference.probeRouteInfo()
            _tasteProfileState.update { it.copy(route = route) }
            tasteInference.buildProfileUpdatePreview(
                profile = profile,
                evidenceItems = evidence,
                route = route,
                includeExcerpts = localPrefs.tasteIncludeExcerpts,
                isLocal = useLocalOnly,
            )
        }

    override suspend fun previewTasteRecommendations(useLocalOnly: Boolean): TastePayloadPreview? =
        withContext(Dispatchers.IO) {
            val profile = tasteRepo.getProfile()
            if (profile.isEmpty) return@withContext null
            val candidates = buildTop20ScoreCandidates(includeExcerpts = localPrefs.tasteIncludeExcerpts)
            if (candidates.isEmpty()) return@withContext null
            val route = tasteInference.probeRouteInfo()
            _tasteProfileState.update { it.copy(route = route) }
            tasteInference.buildScoreBatchPreview(
                profile = profile,
                candidates = candidates,
                route = route,
                includeExcerpts = localPrefs.tasteIncludeExcerpts,
                isLocal = useLocalOnly,
            )
        }

    private suspend fun verifyCloudTasteApproved(): String? {
        if (!localPrefs.tasteCloudEnabled) {
            return "Enable cloud AI recommendations before sending listening digests."
        }
        val probedRoute = tasteInference.probeRouteInfo()
        _tasteProfileState.update { it.copy(route = probedRoute) }
        val routeKey = "${probedRoute.providerLabel.orEmpty()}:${probedRoute.modelId.orEmpty()}"
        if (routeKey.length <= 1 || localPrefs.tasteApprovedRouteKey != routeKey) {
            return "Review and approve the active cloud model route before sending listening digests."
        }
        return null
    }

    override fun generateTasteUpdate(useLocalOnly: Boolean) {
        if (tasteGenerateJob?.isActive == true) return
        tasteGenerateJob = scope.launch {
            _tasteProfileState.update { it.copy(isGeneratingProfile = true, lastError = null) }
            try {
                if (!useLocalOnly) {
                    val deniedReason = verifyCloudTasteApproved()
                    if (deniedReason != null) {
                        _tasteProfileState.update { it.copy(isGeneratingProfile = false, lastError = deniedReason) }
                        return@launch
                    }
                }
                val profile = tasteRepo.getProfile()
                val evidence = buildEvidenceDigests(includeExcerpts = localPrefs.tasteIncludeExcerpts)
                when (
                    val res = tasteInference.generateProfileProposal(
                        profile = profile,
                        evidenceItems = evidence,
                        useLocalOnly = useLocalOnly,
                    )
                ) {
                    is ProfileGenerationResult.Success -> {
                        _tasteProfileState.update {
                            it.copy(
                                isGeneratingProfile = false,
                                proposal = res.proposal,
                                lastProviderLabel = res.proposal.providerLabel,
                                lastCostLabel = res.proposal.costDescription,
                                lastError = null,
                            )
                        }
                    }
                    is ProfileGenerationResult.Failure -> {
                        _tasteProfileState.update {
                            it.copy(isGeneratingProfile = false, lastError = res.message)
                        }
                    }
                }
            } finally {
                _tasteProfileState.update { it.copy(isGeneratingProfile = false) }
            }
        }
    }

    override fun refreshTasteRecommendations(useLocalOnly: Boolean) {
        if (tasteScoreJob?.isActive == true) return
        tasteScoreJob = scope.launch {
            _tasteProfileState.update { it.copy(isRefreshingScores = true, lastError = null) }
            try {
                if (!useLocalOnly) {
                    val deniedReason = verifyCloudTasteApproved()
                    if (deniedReason != null) {
                        _tasteProfileState.update { it.copy(isRefreshingScores = false, lastError = deniedReason) }
                        return@launch
                    }
                }
                val profile = tasteRepo.getProfile()
                if (profile.isEmpty) {
                    _tasteProfileState.update {
                        it.copy(
                            isRefreshingScores = false,
                            lastError = "Add a rule or update preferences before refreshing recommendations.",
                        )
                    }
                    return@launch
                }
                val candidates = buildTop20ScoreCandidates(includeExcerpts = localPrefs.tasteIncludeExcerpts)
                val mode = if (useLocalOnly) TasteScoringMode.LOCAL_OVERNIGHT else TasteScoringMode.CLOUD_BATCH
                when (val res = tasteInference.scoreEpisodes(profile = profile, candidates = candidates, mode = mode)) {
                    is BatchScoringResult.Success -> {
                        val now = System.currentTimeMillis()
                        val providerLabel = res.route?.displayName?.ifBlank { res.route.provider.label }
                            ?: if (useLocalOnly) "On device" else "Cloud"
                        localPrefs.tasteLastRefreshAtMs = now
                        localPrefs.tasteLastProviderLabel = providerLabel
                        localPrefs.tasteLastCostLabel = res.costLabel
                        // Freeze visible For You ordering during active reading session (§3); update rationales in place!
                        freezeForYouRanking = true
                        tasteRepo.upsertScores(res.scores, now = now)
                        _tasteProfileState.update {
                            it.copy(
                                isRefreshingScores = false,
                                lastRefreshAt = now,
                                lastProviderLabel = providerLabel,
                                lastCostLabel = res.costLabel,
                                lastError = null,
                                hasPendingRankingUpdate = true,
                            )
                        }
                    }
                    is BatchScoringResult.Failure -> {
                        _tasteProfileState.update {
                            it.copy(isRefreshingScores = false, lastError = res.message)
                        }
                    }
                }
            } finally {
                _tasteProfileState.update { it.copy(isRefreshingScores = false) }
            }
        }
    }

    override fun applyPendingTasteRanking() {
        freezeForYouRanking = false
        _tasteProfileState.update { it.copy(hasPendingRankingUpdate = false) }
        reapplyTasteBlendToPredictions(annotateOnly = false)
    }

    private fun buildEvidenceDigests(
        includeExcerpts: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Pair<dev.mandel.layer.pods.taste.TasteEvidenceItem, dev.mandel.layer.pods.taste.EpisodeDigest>> {
        val windowStart = nowMs - TasteEvidenceBuilder.OBSERVATION_WINDOW_DAYS * 86_400_000L
        val feeds = repo.getAllFeeds(includeArchived = false)
        val episodesByFeed = repo.getEpisodesForTasteEvidence(windowStart)
        val addedAtByFeed = repo.getActiveFeedAddedAtMap()
        val quoteSignals = transcriptRepo.getQuoteSignals(windowStart)
        val activeMediaId = playbackState.value.episode?.mediaId

        val items = TasteEvidenceBuilder.build(
            feeds = feeds,
            episodesByFeed = episodesByFeed,
            feedAddedAtByFeedId = addedAtByFeed,
            quoteSignalsByMediaId = quoteSignals,
            activeSessionMediaId = activeMediaId,
            nowMs = nowMs,
        )
        return items.mapIndexed { idx, item ->
            val ep = item.episode
            val excerpt = if (includeExcerpts && item.signal != dev.mandel.layer.pods.taste.TasteSignal.PASSED_OVER) {
                extractOptionalExcerpt(ep, item.signal)
            } else null
            val digest = EpisodeDigestBuilder.build(
                ephemeralId = "e%02d".format(idx + 1),
                showTitle = item.feed.title,
                episode = ep,
                rawShowNotesHtml = repo.getShowNotesHtml(ep.feedId, ep.id),
                excerpt = excerpt,
            )
            item to digest
        }
    }

    private fun buildTop20ScoreCandidates(includeExcerpts: Boolean): List<ScoreCandidateInput> {
        val baseline = lastBaselinePredictions.ifEmpty {
            repo.computeUnstartedPredictions(maxResults = RecommendationBlend.TOP_N)
        }
        return baseline.take(RecommendationBlend.TOP_N).mapIndexed { idx, pred ->
            val ep = pred.episode
            val excerpt = if (includeExcerpts) extractOptionalExcerpt(ep, signal = null) else null
            val digest = EpisodeDigestBuilder.build(
                ephemeralId = "e%02d".format(idx + 1),
                showTitle = pred.feed.title,
                episode = ep,
                rawShowNotesHtml = repo.getShowNotesHtml(ep.feedId, ep.id),
                notesMaxChars = EpisodeDigestBuilder.SCORING_TARGET_NOTES_CHARS,
                excerpt = excerpt,
            )
            ScoreCandidateInput(
                episode = ep,
                feed = pred.feed,
                digest = digest,
                digestHash = EpisodeDigestBuilder.computeDigestHash(digest),
            )
        }
    }

    private fun extractOptionalExcerpt(
        ep: Episode,
        signal: dev.mandel.layer.pods.taste.TasteSignal?,
    ): String? {
        val (meta, cues) = transcriptRepo.getTranscriptSnapshot(ep.feedId, ep.id)
        if (meta == null || cues.isEmpty()) return null
        val plan = AdCutPlan.fromEditMapJson(repo.getEditMapJson(ep.feedId, ep.id), ep.durationMs)
        val timeline = TranscriptTimeline.build(
            cues = cues,
            coverage = meta.coverage,
            timed = meta.timed,
            adCutPlan = plan,
            rawDurationMs = meta.durationMs ?: ep.durationMs.takeIf { it > 0L },
            provenance = meta.source,
        )
        val stopRaw = if (ep.positionMs > 0L) plan.programmeToRawMs(ep.positionMs) else null
        return EpisodeDigestBuilder.selectTranscriptExcerpt(
            paragraphs = timeline.paragraphs,
            signal = signal,
            stoppingRawMs = stopRaw,
        )
    }

    // -------------------------------------------------------------------------
    // Layer Sync & Trash
    // -------------------------------------------------------------------------

    override fun requestLayerAccess() {
        layerSync.requestAccess()
    }

    override fun hasLayerAccessNow(): Boolean = layerSync.hasGrantNow()

    override fun refreshLayerAvailability() {
        layerSync.refreshAvailability()
        layerAiRefreshRev.update { it + 1L }
        refreshTasteRouteInfo()
    }

    override fun dismissLayerCard() {
        localPrefs.layerCardDismissed = true
        _homeState.update { it.copy(layerCardDismissed = true) }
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
            colls = listOf(Keys.COLL_FEED, Keys.COLL_USAGE, Keys.COLL_FEEDPREF, Keys.COLL_DEFAULTS, Keys.COLL_TASTE),
            onStatus = { _ -> layerSync.schedulePass(delayMs = 300L) },
            onChange = { layerSync.schedulePass(delayMs = 300L) },
        )

    companion object {
        private const val UNDO_AUTO_DELETE_HOLD_MS = 6_000L
        private const val SHOW_COLLECTOR_IDLE_TIMEOUT_MS = 5_000L
        private const val PHASE2_STARTUP_DELAY_MS = 600L
        private const val PREDICTIONS_DEBOUNCE_MS = 350L
        private const val RECENT_LIMIT = 200
        internal const val PREWARM_SHOW_LIMIT = 20

        internal fun selectPrewarmFeedIds(
            playingFeedId: String?,
            predictions: List<PredictedEpisode>,
            activeFeeds: List<Feed>,
            sortedHomeFeeds: List<Feed>,
            limit: Int = PREWARM_SHOW_LIMIT,
        ): List<String> {
            if (limit <= 0) return emptyList()
            val activeIds = activeFeeds.asSequence().map { it.id }.toHashSet()
            val out = LinkedHashSet<String>(limit * 2)
            fun offer(id: String?) {
                if (out.size < limit && !id.isNullOrBlank() && id in activeIds) {
                    out.add(id)
                }
            }
            offer(playingFeedId)
            for (p in predictions) {
                if (out.size >= limit) break
                offer(p.feed.id)
            }
            if (out.size < limit) {
                activeFeeds.asSequence()
                    .filter { it.lastListenAt > 0L }
                    .sortedByDescending { it.lastListenAt }
                    .forEach { offer(it.id) }
            }
            if (out.size < limit) {
                for (f in sortedHomeFeeds) {
                    if (out.size >= limit) break
                    offer(f.id)
                }
            }
            return out.toList()
        }

        internal fun buildEpisodeDetailState(
            episode: Episode,
            feed: Feed,
            storedChapters: List<Chapter>,
            showNotesHtml: String,
            playback: PlaybackStateUi,
            showNotesLoaded: Boolean = true,
            isFeedRefreshing: Boolean = false,
            canAutoRefresh: Boolean = true,
            adCutPlan: AdCutPlan = AdCutPlan.EMPTY,
        ): EpisodeDetailState {
            val isCurrent = playback.episode?.feedId == episode.feedId && playback.episode.id == episode.id
            val chapters = if (isCurrent && playback.chapters.isNotEmpty()) playback.chapters else storedChapters
            val duration = if (isCurrent && playback.durationMs > 0L) playback.durationMs else episode.effectiveDurationMs
            val position = if (isCurrent) playback.positionMs else episode.positionMs
            val rawPos = if (isCurrent) playback.rawPositionMs else adCutPlan.programmeToRawMs(position)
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
                rawPositionMs = rawPos,
                durationMs = duration,
                showNotesLoaded = showNotesLoaded,
                isFeedRefreshing = isFeedRefreshing,
                canAutoRefresh = canAutoRefresh,
            )
        }

        /** Always promote PodsPlaybackService to foreground on play/resume so screen-off audio is never muted or stopped. */
        internal fun defaultPreferForegroundForPlayback(): Boolean = true

        /** Minimum raw playhead position (45s) required before anchoring transcription mid-episode. */
        internal const val MIN_MID_EPISODE_ANCHOR_MS = 45_000L

        /**
         * Only anchors mid-episode when this episode is actively playing right now and meaningfully
         * past the intro (`>= 45s`). Paused, non-current, or near-start episodes transcribe from
         * `0:00` so no confusing `0:00–0:14` gap appears at the top of the transcript.
         */
        internal fun selectTranscriptionAnchorMs(
            isCurrent: Boolean,
            isPlaying: Boolean,
            rawPositionMs: Long,
        ): Long = if (isCurrent && isPlaying && rawPositionMs >= MIN_MID_EPISODE_ANCHOR_MS) {
            rawPositionMs
        } else {
            0L
        }
    }
}
