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
import dev.mandel.layer.pods.model.FeedFetchState
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.RefreshProgress
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.rss.RssParser
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Fetches RSS feeds with conditional `ETag` / `If-Modified-Since`, per-show User-Agent,
 * concurrency 6, high-priority on-demand single-feed refresh (bypassing the bulk queue with
 * per-feed deduplication), cadence-aware next-check scheduling, daily charging+unmetered full sweep,
 * and optional exact-alarm wake for pinned daily shows.
 */
class RefreshEngine(
    private val context: Context,
    private val repo: PodsRepository,
    private val http: OkHttpClient,
    private val onAutoDownloadCandidates: (List<Pair<String, String>>) -> Unit,
    onArtworkUrlsDiscovered: ((feedImageUrls: List<String>, episodeImageUrls: List<String>) -> Unit)? = null,
) {
    private val coordinator = FeedRefreshCoordinator(
        backend = object : FeedRefreshBackend {
            override fun getAllActiveFeeds(): List<Feed> = repo.getAllFeeds(includeArchived = false)
            override fun getFeed(feedId: String): Feed? = repo.getFeed(feedId)
            override fun hasPlayableEpisodes(feedId: String): Boolean = repo.hasPlayableEpisodes(feedId)
            override fun getFeedPrefs(feedId: String): FeedPrefs = repo.getFeedPrefs(feedId)
            override fun fetchAndApply(feed: Feed, forceUnconditional: Boolean): SingleFeedRefreshResult =
                refreshOne(feed, forceUnconditional = forceUnconditional)
            override fun sweepAfterBulkRefresh() {
                val protected = (context.applicationContext as? PodsApp)
                    ?.let { app -> runCatching { app.controllerImpl.protectedAutoDeleteMediaIds() }.getOrNull() }
                    .orEmpty()
                repo.sweepAutoDeleteDownloads(excludeMediaIds = protected)
            }
            override fun scheduleNextWake() {
                this@RefreshEngine.scheduleNextWake()
            }
            override fun firstFeedError(): String? {
                val prefsById = repo.getAllFeedPrefs()
                return repo.getAllFeeds(includeArchived = false)
                    .firstOrNull { (prefsById[it.id]?.autoRefresh ?: true) && !it.lastError.isNullOrBlank() }
                    ?.lastError
            }
        },
        onAutoDownloadCandidates = onAutoDownloadCandidates,
        onArtworkUrlsDiscovered = onArtworkUrlsDiscovered,
        concurrency = CONCURRENCY,
    )

    val progress: StateFlow<RefreshProgress> get() = coordinator.progress
    val feedStates: StateFlow<Map<String, FeedFetchState>> get() = coordinator.feedStates

    var onArtworkUrlsDiscovered: ((feedImageUrls: List<String>, episodeImageUrls: List<String>) -> Unit)?
        get() = coordinator.onArtworkUrlsDiscovered
        set(value) {
            coordinator.onArtworkUrlsDiscovered = value
        }

    /** Refresh a specific list of feeds (or all non-archived feeds when [feedIds] is null). */
    suspend fun refreshFeeds(feedIds: List<String>? = null): Int = coordinator.refreshFeeds(feedIds)

    /**
     * High-priority single-feed fetch bypassing the bulk refresh queue, deduplicated per [feedId].
     */
    suspend fun refreshSingleFeed(feedId: String, forceUnconditional: Boolean = false): SingleFeedRefreshResult =
        coordinator.refreshSingleFeed(feedId, forceUnconditional = forceUnconditional)

    /**
     * Auto-triggers a high-priority single-feed fetch when [feedId] has never been fetched
     * (`lastRefreshAt == 0L`) or has no playable episodes yet (and is not already fetching).
     */
    suspend fun ensureFeedLoaded(feedId: String): Boolean = coordinator.ensureFeedLoaded(feedId)

    /** True when an empty feed is outside its per-session auto-refresh cooldown. */
    fun canAutoRefreshEmpty(feedId: String): Boolean = coordinator.canAutoRefreshEmpty(feedId)

    /** Synchronously flips per-feed refreshing state before async IO starts. */
    fun markRefreshingPending(feedId: String) = coordinator.markRefreshingPending(feedId)

    /** Clears stored fetch error for [feedId] (and recomputes bulk lastError if requested). */
    fun clearFeedError(feedId: String, refreshBulkError: Boolean = true) =
        coordinator.clearFeedError(feedId, refreshBulkError = refreshBulkError)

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

    /** Returns IDs of active feeds with non-negligible probability (>= 5%) of having updated since last fetch. */
    fun getLikelyUpdatedFeedIds(now: Long = System.currentTimeMillis()): List<String> =
        RefreshPlanner.likelyUpdatedFeeds(repo.getFeedScheduleInputs(), now).map { it.feedId }

    private fun refreshOne(feed: Feed, forceUnconditional: Boolean = false): SingleFeedRefreshResult {
        val prefs = repo.getFeedPrefs(feed.id)
        val existingPlayableCount = if (repo.hasPlayableEpisodes(feed.id)) 1 else 0
        val request = buildFeedRequest(
            feed = feed,
            userAgent = prefs.userAgent,
            existingPlayableEpisodeCount = existingPlayableCount,
            forceUnconditional = forceUnconditional,
        )

        return try {
            http.newCall(request).execute().use { resp ->
                when (resp.code) {
                    304 -> {
                        if (prefs.autoRefresh) {
                            repo.recordFeedRefreshMiss(feed.id, error = null)
                        }
                        val feedArt = listOfNotNull(feed.imageUrl.takeIf { it.isNotBlank() })
                        SingleFeedRefreshResult(feedImageUrls = feedArt)
                    }
                    in 200..299 -> {
                        val body = resp.body ?: run {
                            if (prefs.autoRefresh) repo.recordFeedRefreshMiss(feed.id, error = "Empty response")
                            return SingleFeedRefreshResult(error = "Empty response")
                        }
                        val parsed = body.byteStream().use { RssParser.parse(it) }
                        val newEps = repo.applyParsedFeed(
                            feedId = feed.id,
                            feedUrl = feed.url,
                            parsed = parsed,
                            etag = resp.header("ETag") ?: feed.etag,
                            lastModified = resp.header("Last-Modified") ?: feed.lastModified,
                        )
                        val resolvedFeedArt = parsed.imageUrl.takeIf { it.isNotBlank() }
                            ?: feed.imageUrl.takeIf { it.isNotBlank() }
                        val feedArt = listOfNotNull(resolvedFeedArt)
                        val epArt = parsed.episodes.asSequence()
                            .map { it.imageUrl }
                            .filter { it.isNotBlank() && it != resolvedFeedArt }
                            .distinct()
                            .toList()
                        SingleFeedRefreshResult(
                            newEpisodeIds = newEps,
                            feedImageUrls = feedArt,
                            episodeImageUrls = epArt,
                        )
                    }
                    else -> {
                        val msg = "HTTP ${resp.code}"
                        if (prefs.autoRefresh) repo.recordFeedRefreshMiss(feed.id, error = msg)
                        SingleFeedRefreshResult(error = msg)
                    }
                }
            }
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: "Network error"
            Log.w(TAG, "refresh failed for ${feed.title}: $msg")
            if (prefs.autoRefresh) repo.recordFeedRefreshMiss(feed.id, error = msg)
            SingleFeedRefreshResult(error = msg)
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

        /**
         * Builds the OkHttp request for fetching [feed].
         * Whenever [existingPlayableEpisodeCount] == 0 or [forceUnconditional] is true,
         * `If-None-Match` and `If-Modified-Since` are OMITTED so the server cannot respond
         * `304 Not Modified` and leave the show stuck empty.
         */
        internal fun buildFeedRequest(
            feed: Feed,
            userAgent: UserAgentMode,
            existingPlayableEpisodeCount: Int,
            forceUnconditional: Boolean = false,
        ): Request {
            val reqBuilder = Request.Builder()
                .url(feed.url)
                .tag(UserAgentMode::class.java, userAgent)
            if (!forceUnconditional && existingPlayableEpisodeCount > 0) {
                feed.etag?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-None-Match", it) }
                feed.lastModified?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-Modified-Since", it) }
            }
            return reqBuilder.build()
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
                MODE_SINGLE -> if (feedId != null) app.refreshEngine.refreshSingleFeed(feedId)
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
