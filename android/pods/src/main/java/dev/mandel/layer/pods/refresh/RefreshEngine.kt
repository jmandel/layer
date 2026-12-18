package dev.mandel.layer.pods.refresh

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.RefreshProgress
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.rss.RssParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fetches RSS feeds with conditional `ETag` / `If-Modified-Since`, per-show User-Agent,
 * concurrency 6, cadence-aware next-check scheduling, daily charging+unmetered full sweep,
 * and optional exact-alarm wake for pinned daily shows.
 */
class RefreshEngine(
    private val context: Context,
    private val repo: PodsRepository,
    private val http: OkHttpClient,
    private val onAutoDownloadCandidates: (List<Pair<String, String>>) -> Unit,
) {
    private val _progress = MutableStateFlow(RefreshProgress())
    val progress: StateFlow<RefreshProgress> = _progress.asStateFlow()

    /** Refresh a specific list of feeds (or all non-archived feeds when [feedIds] is null). */
    suspend fun refreshFeeds(feedIds: List<String>? = null): Int = withContext(Dispatchers.IO) {
        val all = repo.getAllFeeds(includeArchived = false)
        val targets = if (feedIds == null) all else {
            val wanted = feedIds.toSet()
            all.filter { it.id in wanted }
        }
        if (targets.isEmpty()) {
            scheduleNextWake()
            return@withContext 0
        }

        val completed = AtomicInteger(0)
        val totalNew = AtomicInteger(0)
        val autoDownloadQueue = mutableListOf<Pair<String, String>>()
        val queueLock = Any()

        _progress.value = RefreshProgress(active = true, completed = 0, total = targets.size)
        val sem = Semaphore(CONCURRENCY)

        try {
            coroutineScope {
                targets.map { feed ->
                    async {
                        sem.withPermit {
                            _progress.value = _progress.value.copy(currentTitle = feed.title)
                            val newEps = refreshOne(feed)
                            if (newEps.isNotEmpty()) {
                                totalNew.addAndGet(newEps.size)
                                val prefs = repo.getFeedPrefs(feed.id)
                                if (prefs.autoDownload) {
                                    synchronized(queueLock) {
                                        for (epId in newEps.take(prefs.keepCount)) {
                                            autoDownloadQueue += feed.id to epId
                                        }
                                    }
                                }
                            }
                            val done = completed.incrementAndGet()
                            _progress.value = _progress.value.copy(completed = done)
                        }
                    }
                }.awaitAll()
            }
        } finally {
            _progress.value = RefreshProgress(
                active = false,
                completed = targets.size,
                total = targets.size,
                lastError = repo.getAllFeeds(includeArchived = false).firstOrNull { !it.lastError.isNullOrBlank() }?.lastError,
            )
        }

        if (autoDownloadQueue.isNotEmpty()) {
            onAutoDownloadCandidates(autoDownloadQueue)
        }
        repo.sweepAutoDeleteDownloads()
        scheduleNextWake()
        totalNew.get()
    }

    /** Refresh only feeds due now (within 20-min coalescing window). */
    suspend fun refreshDue(): Int {
        val now = System.currentTimeMillis()
        val due = RefreshPlanner.dueFeeds(repo.getFeedScheduleInputs(), now)
        if (due.isEmpty()) {
            scheduleNextWake()
            return 0
        }
        return refreshFeeds(due.map { it.feedId })
    }

    private fun refreshOne(feed: Feed): List<String> {
        val prefs = repo.getFeedPrefs(feed.id)
        val reqBuilder = Request.Builder()
            .url(feed.url)
            .tag(UserAgentMode::class.java, prefs.userAgent)
        feed.etag?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-None-Match", it) }
        feed.lastModified?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-Modified-Since", it) }

        return try {
            http.newCall(reqBuilder.build()).execute().use { resp ->
                when (resp.code) {
                    304 -> {
                        repo.recordFeedRefreshMiss(feed.id, error = null)
                        emptyList()
                    }
                    in 200..299 -> {
                        val body = resp.body ?: run {
                            repo.recordFeedRefreshMiss(feed.id, error = "Empty response")
                            return emptyList()
                        }
                        val parsed = body.byteStream().use { RssParser.parse(it) }
                        repo.applyParsedFeed(
                            feedId = feed.id,
                            feedUrl = feed.url,
                            parsed = parsed,
                            etag = resp.header("ETag") ?: feed.etag,
                            lastModified = resp.header("Last-Modified") ?: feed.lastModified,
                        )
                    }
                    else -> {
                        repo.recordFeedRefreshMiss(feed.id, error = "HTTP ${resp.code}")
                        emptyList()
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "refresh failed for ${feed.title}: ${t.message}")
            repo.recordFeedRefreshMiss(feed.id, error = t.message ?: "Network error")
            emptyList()
        }
    }

    /**
     * Schedules:
     * 1. Single unique `OneTimeWork(REPLACE)` waking at `min(nextCheckAt)`.
     * 2. Daily full sweep (`requiresCharging + UNMETERED`).
     * 3. Optional exact alarm for pinned daily shows (`pinnedExactWake == true`).
     */
    fun scheduleNextWake() {
        val wm = WorkManager.getInstance(context)
        val now = System.currentTimeMillis()
        val inputs = repo.getFeedScheduleInputs()

        val nextWake = RefreshPlanner.nextWakeAt(inputs, now)
        if (nextWake != null) {
            val delayMs = (nextWake - now).coerceAtLeast(60_000L)
            val req = OneTimeWorkRequestBuilder<RefreshWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(RefreshWorker.KEY_MODE to RefreshWorker.MODE_DUE))
                .build()
            wm.enqueueUniqueWork(WORK_NEXT_WAKE, ExistingWorkPolicy.REPLACE, req)
        } else {
            wm.cancelUniqueWork(WORK_NEXT_WAKE)
        }

        // Daily full sweep while charging & unmetered
        val dailySweep = PeriodicWorkRequestBuilder<RefreshWorker>(24, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(true)
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .build(),
            )
            .setInputData(workDataOf(RefreshWorker.KEY_MODE to RefreshWorker.MODE_ALL))
            .build()
        wm.enqueueUniquePeriodicWork(WORK_DAILY_SWEEP, ExistingPeriodicWorkPolicy.KEEP, dailySweep)

        // Optional exact alarm for pinned daily shows (e.g. Up First)
        schedulePinnedExactAlarm(inputs, now)
    }

    fun enqueueExpeditedManualRefresh(feedId: String? = null) {
        val wm = WorkManager.getInstance(context)
        val data = if (feedId != null) {
            workDataOf(RefreshWorker.KEY_MODE to RefreshWorker.MODE_SINGLE, RefreshWorker.KEY_FEED_ID to feedId)
        } else {
            workDataOf(RefreshWorker.KEY_MODE to RefreshWorker.MODE_ALL)
        }
        val req = OneTimeWorkRequestBuilder<RefreshWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(data)
            .build()
        wm.enqueueUniqueWork(WORK_MANUAL, ExistingWorkPolicy.REPLACE, req)
    }

    private fun schedulePinnedExactAlarm(inputs: List<RefreshPlanner.FeedScheduleInput>, now: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            context,
            EXACT_WAKE_REQ_CODE,
            Intent(context, ExactWakeReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val wakeAt = RefreshPlanner.nextPinnedExactWakeAt(inputs, now)
        if (wakeAt == null) {
            am.cancel(pi)
            return
        }
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
            return
        }
        runCatching { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wakeAt, pi) }
    }

    companion object {
        private const val TAG = "RefreshEngine"
        private const val CONCURRENCY = 6
        private const val WORK_NEXT_WAKE = "pods_refresh_next_wake"
        private const val WORK_DAILY_SWEEP = "pods_refresh_daily_sweep"
        private const val WORK_MANUAL = "pods_refresh_manual"
        private const val EXACT_WAKE_REQ_CODE = 4201

        const val UA_ANTENNAPOD = "AntennaPod/3.13.0"
        const val UA_CHROME =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun resolveUserAgent(mode: UserAgentMode): String? = when (mode) {
            UserAgentMode.AUTO -> UA_ANTENNAPOD
            UserAgentMode.ANTENNAPOD -> UA_ANTENNAPOD
            UserAgentMode.CHROME -> UA_CHROME
            UserAgentMode.NONE -> null
        }
    }
}

class RefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? PodsApp ?: return Result.failure()
        val mode = inputData.getString(KEY_MODE) ?: MODE_DUE
        val feedId = inputData.getString(KEY_FEED_ID)
        return try {
            when (mode) {
                MODE_SINGLE -> if (feedId != null) app.refreshEngine.refreshFeeds(listOf(feedId))
                MODE_ALL -> app.refreshEngine.refreshFeeds(null)
                else -> app.refreshEngine.refreshDue()
            }
            Result.success()
        } catch (t: Throwable) {
            Log.w("RefreshWorker", "worker failed", t)
            Result.retry()
        }
    }

    companion object {
        const val KEY_MODE = "mode"
        const val KEY_FEED_ID = "feed_id"
        const val MODE_DUE = "due"
        const val MODE_ALL = "all"
        const val MODE_SINGLE = "single"
    }
}

class ExactWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val req = OneTimeWorkRequestBuilder<RefreshWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(workDataOf(RefreshWorker.KEY_MODE to RefreshWorker.MODE_DUE))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("pods_exact_wake", ExistingWorkPolicy.REPLACE, req)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            (context.applicationContext as? PodsApp)?.refreshEngine?.scheduleNextWake()
        }
    }
}
