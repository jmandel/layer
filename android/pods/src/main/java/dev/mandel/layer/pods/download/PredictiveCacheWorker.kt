package dev.mandel.layer.pods.download

import android.content.Context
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Battery-conscious predictive cache manager:
 * - Periodic background optimization runs ONLY on Charging + Unmetered Wi-Fi + Battery-Not-Low
 *   via a single `UNIQUE` [PeriodicWorkRequest] (every 6 hours).
 * - Also supports explicit on-demand optimization (`optimize(respectEnabled = false)`) for user
 *   "Optimize now" actions and testing.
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

    fun refreshStatus(
        isRunning: Boolean = _status.value.isRunning,
        currentTitle: String? = _status.value.currentTitle,
        lastError: String? = _status.value.lastError,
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
            val entries = repo.getAutoCachedEntries()
            for (entry in entries) {
                evictSingleAutoEntry(entry)
            }
            refreshStatus(isRunning = false, currentTitle = null, lastError = null)
        } finally {
            runMutex.unlock()
        }
    }

    /**
     * Runs one full predictive cache optimization pass:
     * 1. Ranks candidate episodes via `ListenPredictor`.
     * 2. Computes eviction + download plan via [CachePlanner].
     * 3. Evicts displaced/played/unsubscribed `AUTO_CACHE` files BEFORE downloading.
     * 4. Downloads newly selected episodes + analyzes `.adcut.json` sidecars within budget.
     */
    suspend fun optimize(respectEnabled: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        if (respectEnabled && !prefs.predictiveCacheEnabled) {
            refreshStatus()
            return@withContext false
        }
        if (!runMutex.tryLock()) {
            Log.d(TAG, "Predictive cache optimization already in progress; skipping duplicate trigger")
            return@withContext false
        }
        var lastErr: String? = null
        try {
            refreshStatus(isRunning = true, currentTitle = "Ranking episodes…", lastError = null)

            val budgetBytes = prefs.predictiveCacheBudgetBytes
            val predictions = repo.computePredictions(maxResults = 120, dayAheadTimeSlot = true)
            val existingAuto = repo.getAutoCachedEntries()
            val usage = repo.getCacheUsageSummary()

            val plan = CachePlanner.plan(
                predictions = predictions,
                existingAutoCached = existingAuto,
                manualMediaIds = usage.manualMediaIds,
                budgetBytes = budgetBytes,
            )

            Log.i(
                TAG,
                "CachePlan: evict=${plan.evict.size}, keep=${plan.keep.size}, download=${plan.download.size}, " +
                    "projected=${plan.projectedUsedBytes / (1024 * 1024)}MB / ${budgetBytes / (1024 * 1024)}MB",
            )

            // Phase 1: Evict displaced/played/unsubscribed AUTO_CACHE files FIRST so disk stays within budget
            for (entry in plan.evict) {
                evictSingleAutoEntry(entry)
            }
            refreshStatus(isRunning = true, currentTitle = null, lastError = null)

            // Phase 2: Download newly selected episodes + run :adcut analysis for .adcut.json sidecar
            var currentAutoBytes = repo.getCacheUsageSummary().autoUsedBytes
            for (pred in plan.download) {
                if (respectEnabled && !prefs.predictiveCacheEnabled) break
                val currentBudget = prefs.predictiveCacheBudgetBytes
                if (currentAutoBytes >= currentBudget) break

                // Re-verify episode wasn't manually downloaded/pinned or played concurrently
                val fresh = repo.getEpisode(pred.feed.id, pred.episode.id) ?: continue
                if (fresh.played || fresh.downloadOrigin == DownloadOrigin.MANUAL || fresh.downloadState == DownloadState.DOWNLOADED) {
                    continue
                }

                refreshStatus(isRunning = true, currentTitle = fresh.title, lastError = null)
                val file = downloader.downloadSingleEpisode(fresh, origin = DownloadOrigin.AUTO_CACHE)
                if (file != null) {
                    currentAutoBytes = repo.getCacheUsageSummary().autoUsedBytes
                    refreshStatus(isRunning = true, currentTitle = fresh.title, lastError = null)
                }
            }

            prefs.lastPredictiveCacheRunMs = System.currentTimeMillis()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Predictive cache optimization error: ${t.message}", t)
            lastErr = t.message ?: "Cache optimization failed"
            false
        } finally {
            refreshStatus(isRunning = false, currentTitle = null, lastError = lastErr)
            runMutex.unlock()
        }
    }

    private fun evictSingleAutoEntry(entry: CachePlanner.CachedEntry) {
        // Never evict the episode actively loaded by ExoPlayer (M10)
        if (PodsPlaybackService.instance?.currentLoadedMediaId() == Keys.queueId(entry.feedId, entry.episodeId)) return
        // Double-check origin in SQLite right before deleting so a concurrent pinDownload() is never overwritten
        val fresh = repo.getEpisode(entry.feedId, entry.episodeId)
        if (fresh != null && fresh.downloadOrigin == DownloadOrigin.MANUAL) return
        downloader.deleteFilesFor(entry.feedId, entry.episodeId, entry.localPath)
        repo.updateDownloadState(
            feedId = entry.feedId,
            episodeId = entry.episodeId,
            state = DownloadState.NONE,
            localPath = null,
            progress = 0f,
        )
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
        app.predictiveCache.optimize(respectEnabled = true)
        return Result.success()
    }
}
