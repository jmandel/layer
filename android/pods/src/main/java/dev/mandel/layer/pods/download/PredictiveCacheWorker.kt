package dev.mandel.layer.pods.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.db.PodsLocalPrefs
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.PredictiveCacheStatus
import dev.mandel.layer.pods.playback.PodsPlaybackService
import dev.mandel.layer.pods.sync.Keys
import dev.mandel.layer.pods.predict.ListenPredictor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

internal fun smartCacheNetworkError(validated: Boolean, unmetered: Boolean): String? = when {
    !validated -> "Connect to the internet and try again."
    !unmetered -> "Connect to unmetered Wi-Fi to fill Smart Cache."
    else -> null
}

/**
 * Battery-conscious predictive cache manager:
 * - Periodic background optimization runs ONLY on Charging + Unmetered Wi-Fi + Battery-Not-Low
 *   via a single `UNIQUE` [PeriodicWorkRequest] (every 6 hours).
 * - On-demand runs waive charging constraints but still require unmetered internet.
 * - Strictly honors the [CachePlanner] contract: NEVER evicts or counts `MANUAL` downloads,
 *   evicts displaced `AUTO_CACHE` files (audio + `.adcut.json`) BEFORE downloading new picks,
 *   and runs `:adcut` analysis on every auto-cached episode so offline playback starts ad-free in <5 ms.
 */
class PredictiveCacheManager(
    private val context: Context,
    private val repo: PodsRepository,
    private val downloader: EpisodeDownloader,
    private val prefs: PodsLocalPrefs,
) {
    private val runMutex = Mutex()

    // Initialize from lightweight prefs only (zero SQLite I/O on main thread during Application.onCreate).
    private val _status = MutableStateFlow(
        PredictiveCacheStatus(
            enabled = prefs.predictiveCacheEnabled,
            budgetBytes = prefs.predictiveCacheBudgetBytes,
            lastRunAt = prefs.lastPredictiveCacheRunMs,
        ),
    )
    val status: StateFlow<PredictiveCacheStatus> = _status.asStateFlow()

    @Synchronized
    fun refreshStatus() {
        val current = _status.value
        refreshStatus(current.isRunning, current.currentTitle, current.lastError)
    }

    @Synchronized
    private fun refreshStatus(
        isRunning: Boolean,
        currentTitle: String?,
        lastError: String?,
    ) {
        _status.value = buildStatusSnapshot(
            isRunning = isRunning,
            currentTitle = currentTitle,
            lastError = lastError,
        )
    }

    private fun buildStatusSnapshot(
        isRunning: Boolean = false,
        currentTitle: String? = null,
        lastError: String? = null,
    ): PredictiveCacheStatus {
        val usage = repo.getCacheUsageSummary()
        return PredictiveCacheStatus(
            enabled = prefs.predictiveCacheEnabled,
            budgetBytes = prefs.predictiveCacheBudgetBytes,
            usedBytes = usage.autoUsedBytes,
            cachedCount = usage.autoCount,
            manualUsedBytes = usage.manualUsedBytes,
            manualCount = usage.manualCount,
            isRunning = isRunning,
            currentTitle = currentTitle,
            lastRunAt = prefs.lastPredictiveCacheRunMs,
            lastError = lastError,
        )
    }

    /**
     * Synchronizes the periodic WorkManager job with [PodsLocalPrefs.predictiveCacheEnabled].
     * Strictly gated on Charging + Unmetered (Wi-Fi) + Battery-Not-Low.
     */
    fun syncSchedule() {
        val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        if (!prefs.predictiveCacheEnabled) {
            wm.cancelUniqueWork(PERIODIC_WORK_NAME)
            refreshStatus()
            return
        }
        val constraints = Constraints.Builder()
            .setRequiresCharging(true)
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresBatteryNotLow(true)
            .build()
        val req = PeriodicWorkRequestBuilder<PredictiveCacheWorker>(6, TimeUnit.HOURS, 1, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        wm.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            req,
        )
        refreshStatus()
    }

    fun setEnabled(enabled: Boolean) {
        prefs.predictiveCacheEnabled = enabled
        syncSchedule()
    }

    fun setBudgetBytes(bytes: Long) {
        prefs.predictiveCacheBudgetBytes = bytes
        refreshStatus()
    }

    /**
     * Clears ONLY `AUTO_CACHE` files (audio + `.adcut.json` sidecar). Never touches `MANUAL` pins.
     */
    suspend fun clearAutoCache() = withContext(Dispatchers.IO) {
        if (!runMutex.tryLock()) return@withContext
        try {
            refreshStatus(isRunning = true, currentTitle = "Clearing cache…", lastError = null)
            downloader.discardStaleCacheRequests(emptySet())
            val entries = repo.getAutoCachedEntries()
            for (entry in entries) {
                evictSingleAutoEntry(entry)
            }
            refreshStatus(isRunning = false, currentTitle = null, lastError = null)
        } finally {
            runMutex.unlock()
        }
    }

    private fun networkError(): String? {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager?.getNetworkCapabilities(manager.activeNetwork)
        return smartCacheNetworkError(
            validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            unmetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true,
        )
    }

    /**
     * Runs one full predictive cache optimization pass:
     * 1. Ranks candidate episodes via `ListenPredictor`.
     * 2. Computes eviction + download plan via [CachePlanner].
     * 3. Evicts displaced/played/unsubscribed `AUTO_CACHE` files BEFORE downloading.
     * 4. Downloads newly selected episodes + analyzes `.adcut.json` sidecars within budget.
     */
    suspend fun optimize(): Boolean = withContext(Dispatchers.IO) {
        if (!prefs.predictiveCacheEnabled) {
            refreshStatus()
            return@withContext false
        }
        if (!runMutex.tryLock()) {
            Log.d(TAG, "Predictive cache optimization already in progress; skipping duplicate trigger")
            return@withContext false
        }
        var lastErr: String? = null
        try {
            lastErr = networkError()
            if (lastErr != null) return@withContext false
            refreshStatus(isRunning = true, currentTitle = "Ranking episodes…", lastError = null)

            val budgetBytes = prefs.predictiveCacheBudgetBytes
            val feeds = repo.getAllFeeds()
            val predictions = ListenPredictor.cacheCandidates(
                repo.computePredictions(maxResults = 120, dayAheadTimeSlot = true, preloadedFeeds = feeds),
                repo.getCachePriorityEpisodes(), feeds.associateBy { it.id },
            )
            val existingAuto = repo.getAutoCachedEntries()
            val usage = repo.getCacheUsageSummary()
            // Never evict what's queued or waiting on the deck. Only copies that exist are protected: the
            // planner skips protected ids as downloads too, and a queued pick is still worth caching.
            val upNextIds = repo.getQueuedMediaIds() + setOfNotNull(prefs.parkedEpisodeMediaId)
            val protectedIds = usage.manualMediaIds + setOfNotNull(PodsPlaybackService.instance?.currentLoadedMediaId()) +
                existingAuto.map { it.mediaId }.filter { it in upNextIds }

            val plan = CachePlanner.plan(
                predictions = predictions,
                existingAutoCached = existingAuto,
                manualMediaIds = protectedIds,
                budgetBytes = budgetBytes,
            )

            Log.i(
                TAG,
                "CachePlan: evict=${plan.evict.size}, keep=${plan.keep.size}, download=${plan.download.size}, " +
                    "projected=${plan.projectedUsedBytes / (1024 * 1024)}MB / ${budgetBytes / (1024 * 1024)}MB",
            )

            // Phase 1: Evict displaced/played/unsubscribed AUTO_CACHE files FIRST so disk stays within budget
            lastErr = networkError()
            if (lastErr != null || !prefs.predictiveCacheEnabled) return@withContext false
            downloader.discardStaleCacheRequests(plan.download.mapTo(hashSetOf()) { it.episode.mediaId })
            for (entry in plan.evict) {
                evictSingleAutoEntry(entry)
            }
            refreshStatus(isRunning = true, currentTitle = null, lastError = null)

            // Phase 2: Download newly selected episodes + run :adcut analysis for .adcut.json sidecar
            var currentAutoBytes = repo.getCacheUsageSummary().autoUsedBytes
            var starBytes = repo.getAutoCachedEntries().filter {
                it.starred && !it.played && !it.inProgress && it.mediaId !in protectedIds
            }.sumOf { it.sizeBytes }
            for (pred in plan.download) {
                if (!prefs.predictiveCacheEnabled) return@withContext false
                val currentBudget = prefs.predictiveCacheBudgetBytes
                if (currentAutoBytes >= currentBudget) break

                // Re-verify episode wasn't manually/auto downloaded or played concurrently
                val fresh = repo.getEpisode(pred.feed.id, pred.episode.id) ?: continue
                val star = fresh.starred && !fresh.isInProgress
                val estimate = ListenPredictor.estimateEpisodeBytes(fresh)
                if (estimate > currentBudget - currentAutoBytes || (star && estimate > currentBudget / 2 - starBytes)) continue
                if (fresh.starredAt != pred.episode.starredAt || fresh.isInProgress != pred.episode.isInProgress) continue
                if (fresh.played ||
                    fresh.downloadOrigin == DownloadOrigin.MANUAL ||
                    fresh.downloadOrigin == DownloadOrigin.AUTO ||
                    fresh.downloadState == DownloadState.DOWNLOADED ||
                    fresh.downloadState == DownloadState.DOWNLOADING ||
                    (fresh.downloadState == DownloadState.QUEUED && fresh.downloadOrigin != DownloadOrigin.AUTO_CACHE)
                ) {
                    continue
                }

                val blocked = networkError()
                if (blocked != null) {
                    lastErr = blocked
                    return@withContext false
                }
                refreshStatus(isRunning = true, currentTitle = fresh.title, lastError = null)
                val remaining = currentBudget - currentAutoBytes
                val maxBytes = if (star) minOf(remaining, currentBudget / 2 - starBytes) else remaining
                val file = downloader.downloadSingleEpisode(fresh, origin = DownloadOrigin.AUTO_CACHE, cacheLimit = maxBytes)
                if (file != null) {
                    if (star) starBytes += file.length()
                    currentAutoBytes = repo.getCacheUsageSummary().autoUsedBytes
                    refreshStatus(isRunning = true, currentTitle = fresh.title, lastError = null)
                } else if (!downloader.cancelRegistry.isCancelled(fresh.mediaId)) {
                    lastErr = networkError() ?: "Some episodes couldn’t download. Try again."
                }
            }

            if (lastErr != null) return@withContext false
            prefs.lastPredictiveCacheRunMs = System.currentTimeMillis()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Predictive cache optimization error: ${t.message}", t)
            lastErr = "Couldn’t fill Smart Cache. Try again."
            false
        } finally {
            try {
                refreshStatus(isRunning = false, currentTitle = null, lastError = lastErr)
            } finally {
                runMutex.unlock()
            }
        }
    }

    private fun evictSingleAutoEntry(entry: CachePlanner.CachedEntry) {
        // Never evict the episode actively loaded by ExoPlayer (M10)
        if (PodsPlaybackService.instance?.currentLoadedMediaId() == Keys.queueId(entry.feedId, entry.episodeId)) return
        if (entry.mediaId == prefs.parkedEpisodeMediaId) return
        repo.evictAutoCacheIfUnchanged(entry) {
            downloader.deleteFilesFor(entry.feedId, entry.episodeId, entry.localPath)
        }
    }

    companion object {
        private const val TAG = "PredictiveCache"
        const val PERIODIC_WORK_NAME = "pods_predictive_cache_periodic"
    }
}

class PredictiveCacheWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PodsApp ?: return Result.failure()
        app.predictiveCache.optimize()
        return Result.success()
    }
}
