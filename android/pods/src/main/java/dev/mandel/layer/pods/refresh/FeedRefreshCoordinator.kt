package dev.mandel.layer.pods.refresh

import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedFetchState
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

data class SingleFeedRefreshResult(
    val newEpisodeIds: List<String> = emptyList(),
    val feedImageUrls: List<String> = emptyList(),
    val episodeImageUrls: List<String> = emptyList(),
    val error: String? = null,
)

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
     */
    suspend fun refreshSingleFeed(
        feedId: String,
        forceUnconditional: Boolean = false,
    ): SingleFeedRefreshResult = withContext(dispatcher) {
        val feed = backend.getFeed(feedId) ?: run {
            clearPendingRefreshing(feedId)
            return@withContext SingleFeedRefreshResult(error = "Show not found")
        }
        val result = fetchDeduplicated(feed, forceUnconditional = forceUnconditional)
        backend.scheduleNextWake()
        result
    }

    /**
     * Auto-triggers a high-priority unconditional single-feed fetch when the feed has never
     * been refreshed (`lastRefreshAt == 0L`) or has no playable episodes yet (even if
     * `lastRefreshAt > 0L`), guarded by a per-session cooldown so genuinely empty/broken URLs
     * never infinite-loop.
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
        val neverFetched = feed.lastRefreshAt <= 0L
        val hasPlayable = backend.hasPlayableEpisodes(feedId)
        if (!neverFetched && hasPlayable) {
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        // Respect prior failure / backoff: don't auto-hammer dead feeds on every open.
        // The user can still pull-to-refresh or tap Retry explicitly.
        if (!hasPlayable && (!feed.lastError.isNullOrBlank() || feed.consecutiveMisses > 0)) {
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        if (!neverFetched && !hasPlayable && !canAutoRefreshEmpty(feedId)) {
            clearPendingRefreshing(feedId)
            return@withContext false
        }
        autoRefreshedEmpty[feedId] = clockMs()
        refreshSingleFeed(feedId, forceUnconditional = true)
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
                                val result = fetchDeduplicated(feed)
                                if (result.error == null) {
                                    succeededCount.incrementAndGet()
                                } else {
                                    failedCount.incrementAndGet()
                                    firstRunError.compareAndSet(null, result.error)
                                }
                                if (result.newEpisodeIds.isNotEmpty()) {
                                    totalNew.addAndGet(result.newEpisodeIds.size)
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
    ): SingleFeedRefreshResult {
        val deferred = synchronized(inFlightLock) {
            inFlight[feed.id] ?: workScope.async(start = CoroutineStart.LAZY) {
                _feedStates.update { it + (feed.id to FeedFetchState(isRefreshing = true, lastFetchError = null)) }
                val result = try {
                    backend.fetchAndApply(feed, forceUnconditional = forceUnconditional)
                } catch (t: Throwable) {
                    SingleFeedRefreshResult(error = t.message ?: "Network error")
                }
                val prefs = backend.getFeedPrefs(feed.id)
                val visibleError = if (prefs.autoRefresh) result.error else null
                _feedStates.update { it + (feed.id to FeedFetchState(isRefreshing = false, lastFetchError = visibleError)) }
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
    }
}
