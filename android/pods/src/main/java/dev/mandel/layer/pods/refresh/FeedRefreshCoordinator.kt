package dev.mandel.layer.pods.refresh

import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedFetchState
import dev.mandel.layer.pods.model.RefreshErrorClassifier
import dev.mandel.layer.pods.model.RefreshErrorKind
import dev.mandel.layer.pods.model.RefreshProgress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class SingleFeedRefreshResult(
    val newEpisodeIds: List<String> = emptyList(),
    val feedImageUrls: List<String> = emptyList(),
    val episodeImageUrls: List<String> = emptyList(),
    val error: String? = null,
    val errorKind: RefreshErrorKind? = error?.let { RefreshErrorClassifier.classify(it) },
) {
    val isTransientError: Boolean
        get() = error != null && (errorKind ?: RefreshErrorClassifier.classify(error)) == RefreshErrorKind.TRANSIENT_CONNECTIVITY
}

/**
 * Pure backend boundary for [FeedRefreshCoordinator], decoupling concurrency, per-feed
 * deduplication, priority bypass, and progress/error tracking from Android/OkHttp/WorkManager.
 */
interface FeedRefreshBackend {
    fun getAllActiveFeeds(): List<Feed>
    fun getFeed(feedId: String): Feed?
    fun hasPlayableEpisodes(feedId: String): Boolean
    fun getFeedPrefs(feedId: String): EffectiveFeedPrefs
    fun fetchAndApply(feed: Feed, forceUnconditional: Boolean = false): SingleFeedRefreshResult
    fun sweepAfterBulkRefresh()
    fun scheduleNextWake()
    fun firstFeedError(): String?
    /** True when the device currently has an active validated internet connection. */
    fun isNetworkAvailable(): Boolean = true
}

/**
 * Coordinates both bulk feed refreshes (bounded concurrency, live [progress]) and
 * high-priority on-demand single-feed refreshes ([refreshSingleFeed], [ensureFeedLoaded])
 * that bypass the bulk queue and deduplicate per `feedId`.
 */
class FeedRefreshCoordinator(
    private val backend: FeedRefreshBackend,
    private val onAutoDownloadCandidates: (List<Pair<String, String>>) -> Unit,
    var onArtworkUrlsDiscovered: ((feedImageUrls: List<String>, episodeImageUrls: List<String>) -> Unit)? = null,
    private val concurrency: Int = DEFAULT_CONCURRENCY,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val emptyAutoRefreshCooldownMs: Long = EMPTY_AUTO_REFRESH_COOLDOWN_MS,
) {
    private val workScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val inFlightLock = Any()
    private val inFlight = HashMap<String, Deferred<SingleFeedRefreshResult>>()
    private val bulkLock = Any()
    private var activeFullRefresh: Deferred<Int>? = null
    private val lastSuccessAt = ConcurrentHashMap<String, Long>()
    private val autoRefreshedEmpty = ConcurrentHashMap<String, Long>()
    private val activeBulkRuns = AtomicInteger(0)
    private val bulkRunSeq = AtomicLong(0L)

    private val _progress = MutableStateFlow(RefreshProgress())
    val progress: StateFlow<RefreshProgress> = _progress.asStateFlow()

    private val _feedStates = MutableStateFlow<Map<String, FeedFetchState>>(emptyMap())
    val feedStates: StateFlow<Map<String, FeedFetchState>> = _feedStates.asStateFlow()

    /** True when an empty feed is allowed to auto-refresh (outside its per-session cooldown). */
    fun canAutoRefreshEmpty(feedId: String): Boolean {
        val last = autoRefreshedEmpty[feedId] ?: return true
        return (clockMs() - last) >= emptyAutoRefreshCooldownMs
    }

    /**
     * Synchronously marks [feedId] as refreshing before dispatching async IO so the UI
     * renders a progress indicator on Frame 0 (never flashing "No episodes found").
     */
    fun markRefreshingPending(feedId: String) {
        _feedStates.update { cur ->
            val existing = cur[feedId]
            if (existing?.isRefreshing == true && existing.lastFetchError == null) cur
            else cur + (feedId to FeedFetchState(isRefreshing = true, lastFetchError = null))
        }
    }

    /** Clears any stored fetch error for [feedId] (e.g. when pausing auto-refresh) and refreshes bulk lastError. */
    fun clearFeedError(feedId: String, refreshBulkError: Boolean = true) {
        _feedStates.update { cur ->
            val existing = cur[feedId]
            if (existing?.lastFetchError != null) cur + (feedId to existing.copy(lastFetchError = null))
            else cur
        }
        if (refreshBulkError && _progress.value.lastError != null) {
            _progress.update { cur ->
                if (cur.lastError != null) cur.copy(lastError = backend.firstFeedError()) else cur
            }
        }
    }

    /**
     * Clears ephemeral session-only transient connectivity errors (e.g. when network returns).
     * Genuine persistent feed errors (HTTP 4xx/5xx, HTML/XML parse, cleartext, TLS) remain intact.
     */
    fun clearTransientErrors() {
        val clearedIds = mutableListOf<String>()
        _feedStates.update { cur ->
            var changed = false
            val next = HashMap<String, FeedFetchState>(cur.size)
            for ((id, st) in cur) {
                if (RefreshErrorClassifier.isTransientConnectivityError(st.lastFetchError)) {
                    next[id] = st.copy(lastFetchError = null)
                    clearedIds += id
                    changed = true
                } else {
                    next[id] = st
                }
            }
            if (changed) next else cur
        }
        for (id in clearedIds) {
            autoRefreshedEmpty.remove(id)
        }
        _progress.update { cur ->
            if (!cur.active && RefreshErrorClassifier.isTransientConnectivityError(cur.lastError)) {
                cur.copy(lastError = null)
            } else {
                cur
            }
        }
    }

    private fun clearPendingRefreshing(feedId: String) {
        val stillInFlight = synchronized(inFlightLock) { feedId in inFlight }
        if (!stillInFlight) {
            _feedStates.update { cur ->
                val existing = cur[feedId]
                if (existing?.isRefreshing == true) cur + (feedId to existing.copy(isRefreshing = false))
                else cur
            }
        }
    }

    /**
     * High-priority single-feed fetch that bypasses the bulk concurrency semaphore and
     * deduplicates concurrent requests for the same [feedId].
     *
     * Transient connectivity errors are kept strictly ephemeral in [feedStates] for this
     * session (never persisted to SQLite by the backend) and automatically cleared on retry
     * or when network connectivity returns.
     */
    suspend fun refreshSingleFeed(
        feedId: String,
        forceUnconditional: Boolean = false,
    ): SingleFeedRefreshResult = withContext(dispatcher) {
        val feed = backend.getFeed(feedId) ?: run {
            clearPendingRefreshing(feedId)
            return@withContext SingleFeedRefreshResult(
                error = "Show not found",
                errorKind = RefreshErrorKind.PERSISTENT_FEED_ERROR,
            )
        }
        val result = fetchDeduplicated(
            feed = feed,
            forceUnconditional = forceUnconditional,
            recordTransientErrorInMemory = true,
        )
        // If we joined an in-flight bulk fetch that suppressed its transient error from feedStates,
        // surface the ephemeral error for this explicit single-feed request.
        if (result.isTransientError && backend.getFeedPrefs(feed.id).autoRefresh) {
            _feedStates.update { cur ->
                val existing = cur[feed.id]
                if (existing?.isRefreshing == true) cur
                else cur + (feed.id to FeedFetchState(isRefreshing = false, lastFetchError = result.error))
            }
        }
        backend.scheduleNextWake()
        result
    }

    /**
     * Auto-triggers a high-priority unconditional single-feed fetch when the feed has never
     * been refreshed (`lastRefreshAt == 0L`) or has no playable episodes yet (even if
     * `lastRefreshAt > 0L`), guarded by a per-session cooldown so genuinely empty/broken URLs
     * never infinite-loop.
     *
     * Also silently clears and retries an ephemeral session transient error once the device
     * is back online.
     *
     * @return true if a fetch was triggered, false if skipped.
     */
    suspend fun ensureFeedLoaded(feedId: String): Boolean = withContext(dispatcher) {
        val alreadyFetching = synchronized(inFlightLock) { feedId in inFlight }
        if (alreadyFetching) {
            return@withContext false
        }
        val feed = backend.getFeed(feedId) ?: run {
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        if (!backend.getFeedPrefs(feedId).autoRefresh) {
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        val hasPlayable = backend.hasPlayableEpisodes(feedId)
        val ephemeralErr = _feedStates.value[feedId]?.lastFetchError
        if (RefreshErrorClassifier.isTransientConnectivityError(ephemeralErr)) {
            if (backend.isNetworkAvailable()) {
                autoRefreshedEmpty.remove(feedId)
                // Atomically clear the transient error AND mark refreshing=true so an empty show
                // transitions ERROR -> LOADING without flashing EMPTY.
                markRefreshingPending(feedId)
                val retryRes = refreshSingleFeed(feedId, forceUnconditional = !hasPlayable)
                if (retryRes.isTransientError) {
                    autoRefreshedEmpty.remove(feedId)
                }
                return@withContext true
            }
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        val neverFetched = feed.lastRefreshAt <= 0L
        if (!neverFetched && hasPlayable) {
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        // Respect prior persistent failure / backoff: don't auto-hammer dead feeds on every open.
        // The user can still pull-to-refresh or tap Retry explicitly.
        val persistentLastError = feed.lastError?.takeUnless { RefreshErrorClassifier.isTransientConnectivityError(it) }
        if (!hasPlayable && (!persistentLastError.isNullOrBlank() || feed.consecutiveMisses > 0)) {
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        if (!neverFetched && !hasPlayable && !canAutoRefreshEmpty(feedId)) {
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        autoRefreshedEmpty[feedId] = clockMs()
        val res = refreshSingleFeed(feedId, forceUnconditional = true)
        if (res.isTransientError) {
            // Do not lock out auto-retry once connectivity returns after an offline open.
            autoRefreshedEmpty.remove(feedId)
        }
        true
    }

    /**
     * Bulk refresh of [feedIds] (or all active non-archived feeds when null).
     * Calling `refreshFeeds(null)` while a full refresh is already active joins the in-flight pass
     * instead of starting a second overlapping pass (M4).
     * Feeds already fetched on-demand after this bulk pass started are skipped without double-fetching.
     */
    suspend fun refreshFeeds(feedIds: List<String>? = null): Int = withContext(dispatcher) {
        if (feedIds == null) {
            val shared = synchronized(bulkLock) {
                val existing = activeFullRefresh
                if (existing != null && existing.isActive) {
                    existing
                } else {
                    workScope.async(start = CoroutineStart.LAZY) {
                        runBulkRefresh(feedIds = null)
                    }.also { d ->
                        activeFullRefresh = d
                        d.invokeOnCompletion {
                            synchronized(bulkLock) {
                                if (activeFullRefresh === d) activeFullRefresh = null
                            }
                        }
                    }
                }
            }
            shared.start()
            return@withContext shared.await()
        }
        runBulkRefresh(feedIds)
    }

    private suspend fun runBulkRefresh(feedIds: List<String>?): Int {
        val all = backend.getAllActiveFeeds().filter { backend.getFeedPrefs(it.id).autoRefresh }
        val targets = if (feedIds == null) {
            all
        } else {
            val wanted = feedIds.toSet()
            all.filter { it.id in wanted }
        }
        if (targets.isEmpty()) {
            backend.scheduleNextWake()
            return 0
        }
        // Pre-flight connectivity check: if the device is offline or on an unvalidated captive
        // network, skip the bulk pass cleanly without touching SQLite feeds.last_error or
        // consecutive_misses on any feed.
        if (!backend.isNetworkAvailable()) {
            if (activeBulkRuns.get() == 0) {
                _progress.value = RefreshProgress(
                    active = false,
                    completed = 0,
                    total = targets.size,
                    currentTitle = null,
                    lastError = OFFLINE_ERROR,
                    succeededCount = 0,
                    failedCount = targets.size,
                    runSeq = bulkRunSeq.incrementAndGet(),
                )
            }
            backend.scheduleNextWake()
            return 0
        }

        val bulkStartMs = clockMs()
        val completed = AtomicInteger(0)
        val totalNew = AtomicInteger(0)
        val succeededCount = AtomicInteger(0)
        val failedCount = AtomicInteger(0)
        val firstRunError = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val sem = Semaphore(concurrency)
        val bulkDepth = activeBulkRuns.incrementAndGet()

        if (bulkDepth == 1) {
            _progress.value = RefreshProgress(
                active = true,
                completed = 0,
                total = targets.size,
                currentTitle = targets.first().title,
                runSeq = bulkRunSeq.get(),
            )
        } else {
            _progress.update { cur ->
                cur.copy(
                    active = true,
                    total = maxOf(cur.total, targets.size),
                    currentTitle = cur.currentTitle ?: targets.first().title,
                )
            }
        }

        try {
            coroutineScope {
                targets.map { feed ->
                    async {
                        sem.withPermit {
                            _progress.update { it.copy(active = true, currentTitle = feed.title) }
                            val alreadyFresh = (lastSuccessAt[feed.id] ?: 0L) >= bulkStartMs
                            if (!alreadyFresh) {
                                if (!backend.isNetworkAvailable()) {
                                    failedCount.incrementAndGet()
                                    firstRunError.compareAndSet(null, OFFLINE_ERROR)
                                } else {
                                    val result = fetchDeduplicated(
                                        feed = feed,
                                        forceUnconditional = false,
                                        recordTransientErrorInMemory = false,
                                    )
                                    if (result.error == null) {
                                        succeededCount.incrementAndGet()
                                    } else {
                                        failedCount.incrementAndGet()
                                        firstRunError.compareAndSet(null, result.error)
                                    }
                                    if (result.newEpisodeIds.isNotEmpty()) {
                                        totalNew.addAndGet(result.newEpisodeIds.size)
                                    }
                                }
                            } else {
                                succeededCount.incrementAndGet()
                            }
                            val done = completed.incrementAndGet()
                            _progress.update { cur ->
                                val nextCompleted = maxOf(cur.completed, done)
                                cur.copy(completed = nextCompleted.coerceAtMost(cur.total.coerceAtLeast(nextCompleted)))
                            }
                        }
                    }
                }.awaitAll()
            }
        } finally {
            if (activeBulkRuns.decrementAndGet() == 0) {
                val ok = succeededCount.get()
                val fail = failedCount.get()
                _progress.value = RefreshProgress(
                    active = false,
                    completed = targets.size,
                    total = targets.size,
                    currentTitle = null,
                    lastError = if (ok == 0 && fail > 0) firstRunError.get() else null,
                    succeededCount = ok,
                    failedCount = fail,
                    runSeq = bulkRunSeq.incrementAndGet(),
                )
            }
        }

        backend.sweepAfterBulkRefresh()
        backend.scheduleNextWake()
        return totalNew.get()
    }

    private suspend fun fetchDeduplicated(
        feed: Feed,
        forceUnconditional: Boolean = false,
        recordTransientErrorInMemory: Boolean = true,
    ): SingleFeedRefreshResult {
        val deferred = synchronized(inFlightLock) {
            inFlight[feed.id] ?: workScope.async(start = CoroutineStart.LAZY) {
                _feedStates.update { it + (feed.id to FeedFetchState(isRefreshing = true, lastFetchError = null)) }
                val result = try {
                    backend.fetchAndApply(feed, forceUnconditional = forceUnconditional)
                } catch (t: Throwable) {
                    val msg = t.message?.takeIf { it.isNotBlank() } ?: "Network error"
                    SingleFeedRefreshResult(
                        error = msg,
                        errorKind = RefreshErrorClassifier.classify(t),
                    )
                }
                val prefs = backend.getFeedPrefs(feed.id)
                val visibleError = when {
                    !prefs.autoRefresh -> null
                    result.isTransientError && !recordTransientErrorInMemory -> null
                    else -> result.error
                }
                _feedStates.update { cur ->
                    val nextErr = if (result.error == null) {
                        null
                    } else if (result.isTransientError && !recordTransientErrorInMemory) {
                        // Never stamp transient bulk-refresh failures into per-show state.
                        cur[feed.id]?.lastFetchError?.takeUnless { RefreshErrorClassifier.isTransientConnectivityError(it) }
                    } else {
                        visibleError
                    }
                    cur + (feed.id to FeedFetchState(isRefreshing = false, lastFetchError = nextErr))
                }
                if (result.error == null) {
                    lastSuccessAt[feed.id] = clockMs()
                }
                if (result.newEpisodeIds.isNotEmpty()) {
                    autoRefreshedEmpty.remove(feed.id)
                }
                if (result.feedImageUrls.isNotEmpty() || result.episodeImageUrls.isNotEmpty()) {
                    runCatching { onArtworkUrlsDiscovered?.invoke(result.feedImageUrls, result.episodeImageUrls) }
                }
                if (result.newEpisodeIds.isNotEmpty()) {
                    if (prefs.autoDownload) {
                        val candidates = result.newEpisodeIds.take(prefs.keepCount).map { feed.id to it }
                        if (candidates.isNotEmpty()) onAutoDownloadCandidates(candidates)
                    }
                }
                result
            }.also { d ->
                inFlight[feed.id] = d
                d.invokeOnCompletion {
                    synchronized(inFlightLock) {
                        if (inFlight[feed.id] === d) inFlight.remove(feed.id)
                    }
                }
            }
        }
        deferred.start()
        return deferred.await()
    }

    companion object {
        const val DEFAULT_CONCURRENCY = 6
        const val EMPTY_AUTO_REFRESH_COOLDOWN_MS = 60_000L
        internal const val OFFLINE_ERROR = "No internet connection"
    }
}
