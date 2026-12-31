package dev.mandel.layer.pods.refresh

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.model.EffectiveFeedPrefs
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedFetchState
import dev.mandel.layer.pods.model.RefreshErrorClassifier
import dev.mandel.layer.pods.model.RefreshErrorKind
import dev.mandel.layer.pods.model.RefreshProgress
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.rss.RssParser
import dev.mandel.layer.pods.widget.PodsShortcuts
import dev.mandel.layer.pods.widget.PodsWidgets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    private val activeWorkerCount = AtomicInteger(0)
    private val deferredWakeReschedule = AtomicBoolean(false)

    val isRefreshWorkerActive: Boolean get() = activeWorkerCount.get() > 0

    internal fun beginWorkerRun() {
        activeWorkerCount.incrementAndGet()
    }

    internal fun endWorkerRun(): Boolean {
        val remaining = activeWorkerCount.decrementAndGet().coerceAtLeast(0)
        return remaining == 0 && deferredWakeReschedule.getAndSet(false)
    }

    private val coordinator = FeedRefreshCoordinator(
        backend = object : FeedRefreshBackend {
            override fun getAllActiveFeeds(): List<Feed> = repo.getAllFeeds(includeArchived = false)
            override fun getFeed(feedId: String): Feed? = repo.getFeed(feedId)
            override fun hasPlayableEpisodes(feedId: String): Boolean = repo.hasPlayableEpisodes(feedId)
            override fun getFeedPrefs(feedId: String): EffectiveFeedPrefs = repo.getEffectiveFeedPrefs(feedId)
            override fun fetchAndApply(feed: Feed, forceUnconditional: Boolean): SingleFeedRefreshResult =
                refreshOne(feed, forceUnconditional = forceUnconditional)
            override fun sweepAfterBulkRefresh() {
                val app = context.applicationContext as? PodsApp
                val protected = app
                    ?.let { runCatching { it.controllerImpl.protectedAutoDeleteMediaIds() }.getOrNull() }
                    .orEmpty()
                val sinceMs = app?.localPrefs?.globalImmediateDeleteSinceMs ?: 0L
                repo.sweepAutoDeleteDownloads(excludeMediaIds = protected, globalImmediateSinceMs = sinceMs)
            }
            override fun scheduleNextWake() {
                this@RefreshEngine.scheduleNextWake()
            }
            override fun firstFeedError(): String? {
                val defaults = repo.getShowDefaults()
                val prefsById = repo.getAllFeedPrefs()
                return repo.getAllFeeds(includeArchived = false)
                    .firstOrNull { (prefsById[it.id]?.autoRefresh ?: defaults.autoRefresh) && !it.lastError.isNullOrBlank() }
                    ?.lastError
            }
            override fun isNetworkAvailable(): Boolean = this@RefreshEngine.isNetworkAvailable()
        },
        onAutoDownloadCandidates = onAutoDownloadCandidates,
        onArtworkUrlsDiscovered = onArtworkUrlsDiscovered,
        concurrency = CONCURRENCY,
    )

    init {
        registerNetworkRecoveryCallback()
    }

    val progress: StateFlow<RefreshProgress> get() = coordinator.progress
    val feedStates: StateFlow<Map<String, FeedFetchState>> get() = coordinator.feedStates

    /** True when the device has an active network with validated internet reachability. */
    fun isNetworkAvailable(): Boolean = hasValidatedNetwork(context)

    @Volatile var onNetworkChanged: (() -> Unit)? = null

    private fun registerNetworkRecoveryCallback() {
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) { onNetworkChanged?.invoke() }

                override fun onAvailable(network: Network) {
                    onNetworkChanged?.invoke()
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ) {
                        coordinator.clearTransientErrors()
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    onNetworkChanged?.invoke()
                    if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ) {
                        coordinator.clearTransientErrors()
                    }
                }
            })
        }
    }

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

    /** Clears ephemeral session-only transient connectivity errors while preserving persistent feed errors. */
    fun clearTransientErrors() = coordinator.clearTransientErrors()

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
        val prefs = repo.getEffectiveFeedPrefs(feed.id)
        val existingPlayableCount = if (repo.hasPlayableEpisodes(feed.id)) 1 else 0
        val request = buildFeedRequest(
            feed = feed,
            userAgent = prefs.userAgent,
            existingPlayableEpisodeCount = existingPlayableCount,
            forceUnconditional = forceUnconditional,
        )

        return try {
            executeWithCleartextHttpsFallback(request) { req ->
                http.newCall(req).execute()
            }.use { resp ->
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
                            return SingleFeedRefreshResult(
                                error = "Empty response",
                                errorKind = RefreshErrorKind.PERSISTENT_FEED_ERROR,
                            )
                        }
                        val source = body.source()
                        val htmlError = inspectResponseForHtml(resp.header("Content-Type"), source)
                        if (htmlError != null) {
                            if (prefs.autoRefresh) repo.recordFeedRefreshMiss(feed.id, error = htmlError)
                            return SingleFeedRefreshResult(
                                error = htmlError,
                                errorKind = RefreshErrorKind.PERSISTENT_FEED_ERROR,
                            )
                        }
                        val parsed = source.inputStream().use {
                            RssParser.parse(it, baseUrl = resp.request.url.toString())
                        }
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
                        SingleFeedRefreshResult(
                            error = msg,
                            errorKind = RefreshErrorKind.PERSISTENT_FEED_ERROR,
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName.ifBlank { "Network error" }
            val kind = classifyCaughtError(t, networkAvailable = isNetworkAvailable())
            Log.w(TAG, "refresh failed (${kind.name}) for ${feed.title}: $msg")
            // Never stamp transient device/connectivity errors into SQLite feeds.last_error or consecutive_misses!
            if (kind == RefreshErrorKind.PERSISTENT_FEED_ERROR && prefs.autoRefresh) {
                repo.recordFeedRefreshMiss(feed.id, error = msg)
            }
            SingleFeedRefreshResult(error = msg, errorKind = kind)
        }
    }

    /**
     * Schedules Doze-friendly WorkManager jobs only (zero AlarmManager exact alarms):
     * 1. Cancels any legacy exact alarm left behind by older installs.
     * 2. Single unique `OneTimeWork` waking at `min(nextCheckAt)` with `CONNECTED` + `batteryNotLow`
     *    so Android batches it into Doze maintenance windows. Never replaces/cancels an actively
     *    running `RefreshWorker` (P9): defers while in-process worker is active, and uses
     *    `APPEND_OR_REPLACE` when `WORK_NEXT_WAKE` is currently `RUNNING`.
     * 3. Daily full sweep (`CHARGING + UNMETERED + batteryNotLow`, `UPDATE`).
     */
    fun scheduleNextWake() {
        if (isRefreshWorkerActive) {
            deferredWakeReschedule.set(true)
            return
        }
        val wm = WorkManager.getInstance(context)
        val running = isNextWakeWorkRunning(wm)
        scheduleNextWakeInternal(wm, workerActive = running)
    }

    /** Called once cleanly at the end of [RefreshWorker.doWork] so the worker never self-cancels (P9). */
    internal fun scheduleNextWakeAtWorkerEnd() {
        val wm = WorkManager.getInstance(context)
        scheduleNextWakeInternal(wm, workerActive = true)
    }

    private fun scheduleNextWakeInternal(wm: WorkManager, workerActive: Boolean) {
        val now = System.currentTimeMillis()
        val inputs = repo.getFeedScheduleInputs()
        applyWakeSchedule(
            inputs = inputs,
            now = now,
            cancelLegacyExactAlarm = { cancelLegacyExactAlarm(context) },
            enqueueNextWake = { name, policy, req -> wm.enqueueUniqueWork(name, policy, req) },
            cancelNextWake = { name -> wm.cancelUniqueWork(name) },
            enqueueDailySweep = { name, policy, req -> wm.enqueueUniquePeriodicWork(name, policy, req) },
            workerActive = workerActive,
        )
    }

    private fun isNextWakeWorkRunning(wm: WorkManager): Boolean = runCatching {
        wm.getWorkInfosForUniqueWork(WORK_NEXT_WAKE)
            .get(150L, TimeUnit.MILLISECONDS)
            .any { it.state == WorkInfo.State.RUNNING }
    }.getOrDefault(false)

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

    companion object {
        private const val TAG = "RefreshEngine"
        private const val CONCURRENCY = 6
        internal const val WORK_NEXT_WAKE = "pods_refresh_next_wake"
        internal const val WORK_DAILY_SWEEP = "pods_refresh_daily_sweep"
        internal val NEXT_WAKE_POLICY = ExistingWorkPolicy.REPLACE
        internal val DAILY_SWEEP_POLICY = ExistingPeriodicWorkPolicy.UPDATE
        private const val WORK_MANUAL = "pods_refresh_manual"
        private const val EXACT_WAKE_REQ_CODE = 4201

        /** Cancels any legacy AlarmManager exact alarm left behind by older installs. */
        fun cancelLegacyExactAlarm(ctx: Context) {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                ctx,
                EXACT_WAKE_REQ_CODE,
                Intent(ctx, ExactWakeReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            ) ?: return
            am.cancel(pi)
            pi.cancel()
        }

        internal fun buildNextWakeRequest(delayMs: Long): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<RefreshWorker>()
                .setInitialDelay(delayMs.coerceAtLeast(60_000L), TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setInputData(workDataOf(RefreshWorker.KEY_MODE to RefreshWorker.MODE_DUE))
                .build()

        internal fun buildDailySweepRequest(): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<RefreshWorker>(24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresCharging(true)
                        .setRequiredNetworkType(NetworkType.UNMETERED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setInputData(workDataOf(RefreshWorker.KEY_MODE to RefreshWorker.MODE_ALL))
                .build()

        internal fun nextWakePolicy(workerActive: Boolean): ExistingWorkPolicy =
            if (workerActive) ExistingWorkPolicy.APPEND_OR_REPLACE else NEXT_WAKE_POLICY

        internal fun applyWakeSchedule(
            inputs: List<RefreshPlanner.FeedScheduleInput>,
            now: Long,
            cancelLegacyExactAlarm: () -> Unit,
            enqueueNextWake: (String, ExistingWorkPolicy, OneTimeWorkRequest) -> Unit,
            cancelNextWake: (String) -> Unit,
            enqueueDailySweep: (String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest) -> Unit,
            workerActive: Boolean = false,
        ) {
            cancelLegacyExactAlarm()

            val nextWake = RefreshPlanner.nextWakeAt(inputs, now)
            if (nextWake != null) {
                val delayMs = (nextWake - now).coerceAtLeast(60_000L)
                enqueueNextWake(WORK_NEXT_WAKE, nextWakePolicy(workerActive), buildNextWakeRequest(delayMs))
            } else if (!workerActive) {
                cancelNextWake(WORK_NEXT_WAKE)
            }

            enqueueDailySweep(WORK_DAILY_SWEEP, DAILY_SWEEP_POLICY, buildDailySweepRequest())
        }

        const val UA_ANTENNAPOD = "AntennaPod/3.13.0"
        const val UA_CHROME =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        internal const val HTML_FEED_ERROR = "This link opens a web page, not a podcast feed"
        private const val HTML_SNIFF_BYTES = 2048L

        fun resolveUserAgent(mode: UserAgentMode): String? = when (mode) {
            UserAgentMode.AUTO -> UA_ANTENNAPOD
            UserAgentMode.ANTENNAPOD -> UA_ANTENNAPOD
            UserAgentMode.CHROME -> UA_CHROME
            UserAgentMode.NONE -> null
        }

        /**
         * Returns true when a 2xx feed response is actually an HTML web page (either via
         * `Content-Type` or leading document markup) so we never feed HTML into `XmlPullParser`.
         */
        internal fun looksLikeHtml(contentType: String?, headUtf8: String): Boolean {
            val ct = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (ct == "text/html" || ct == "application/xhtml+xml") return true
            var s = headUtf8.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            repeat(4) {
                when {
                    s.startsWith("<?xml", ignoreCase = true) -> {
                        val end = s.indexOf("?>")
                        if (end < 0) return@repeat
                        s = s.substring(end + 2).trimStart(' ', '\t', '\r', '\n')
                    }
                    s.startsWith("<!--") -> {
                        val end = s.indexOf("-->")
                        if (end < 0) return@repeat
                        s = s.substring(end + 3).trimStart(' ', '\t', '\r', '\n')
                    }
                    else -> return@repeat
                }
            }
            val low = s.lowercase(Locale.ROOT)
            if (low.startsWith("<!doctype html")) return true
            if (low.startsWith("<html") && (low.length == 5 || low[5].isWhitespace() || low[5] == '>')) return true
            return false
        }

        /**
         * Peeks up to [HTML_SNIFF_BYTES] from [source] without consuming it, returning
         * [HTML_FEED_ERROR] if the response looks like HTML or `null` if it may be parsed as XML.
         */
        internal fun inspectResponseForHtml(contentType: String?, source: BufferedSource): String? {
            source.request(HTML_SNIFF_BYTES)
            val available = minOf(source.buffer.size, HTML_SNIFF_BYTES)
            val head = if (available > 0L) source.peek().readByteString(available).utf8() else ""
            return if (looksLikeHtml(contentType, head)) HTML_FEED_ERROR else null
        }

        internal fun upgradeHttpToHttps(request: Request): Request? {
            val urlStr = request.url.toString()
            if (!urlStr.startsWith("http://", ignoreCase = true)) return null
            val upgraded = "https://" + urlStr.substring("http://".length)
            return request.newBuilder().url(upgraded).build()
        }

        internal fun isCleartextError(t: Throwable): Boolean {
            var cur: Throwable? = t
            while (cur != null) {
                if (cur.message.orEmpty().contains("CLEARTEXT", ignoreCase = true)) return true
                cur = cur.cause
            }
            return false
        }

        /**
         * Executes [request], automatically retrying over `https://` when Android's cleartext
         * network security policy blocks an `http://` feed address.
         */
        internal fun executeWithCleartextHttpsFallback(
            request: Request,
            executor: (Request) -> Response,
        ): Response {
            return try {
                executor(request)
            } catch (t: Throwable) {
                if (!isCleartextError(t)) throw t
                val httpsReq = upgradeHttpToHttps(request) ?: throw t
                try {
                    executor(httpsReq)
                } catch (httpsErr: Throwable) {
                    if (RefreshErrorClassifier.isTransientConnectivityError(httpsErr)) {
                        throw httpsErr
                    }
                    throw t
                }
            }
        }

        /**
         * Classifies an exception caught during [refreshOne], treating non-feed IO failures while
         * the device has no validated network as [RefreshErrorKind.TRANSIENT_CONNECTIVITY].
         */
        internal fun classifyCaughtError(t: Throwable, networkAvailable: Boolean): RefreshErrorKind {
            val classified = RefreshErrorClassifier.classify(t)
            if (classified == RefreshErrorKind.TRANSIENT_CONNECTIVITY) return classified
            if (!networkAvailable && !RefreshErrorClassifier.isExplicitFeedError(t)) {
                return RefreshErrorKind.TRANSIENT_CONNECTIVITY
            }
            return RefreshErrorKind.PERSISTENT_FEED_ERROR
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
        app.refreshEngine.beginWorkerRun()
        var completedOk = false
        return try {
            when (mode) {
                MODE_SINGLE -> if (feedId != null) app.refreshEngine.refreshSingleFeed(feedId)
                MODE_ALL -> app.refreshEngine.refreshFeeds(null)
                else -> app.refreshEngine.refreshDue()
            }
            // Event-driven shortcut & tile refresh after feed refreshes (no periodic ShortcutWorker).
            runCatching { PodsShortcuts.refresh(applicationContext) }
            runCatching { PodsWidgets.updateTiles(applicationContext) }
            completedOk = true
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w("RefreshWorker", "worker failed", t)
            Result.retry()
        } finally {
            val hadDeferred = app.refreshEngine.endWorkerRun()
            if (completedOk || hadDeferred) {
                runCatching { app.refreshEngine.scheduleNextWakeAtWorkerEnd() }
            }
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
        RefreshEngine.cancelLegacyExactAlarm(context)
        val req = OneTimeWorkRequestBuilder<RefreshWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true)
                    .build(),
            )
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

internal fun hasValidatedNetwork(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
    return runCatching {
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)
}
