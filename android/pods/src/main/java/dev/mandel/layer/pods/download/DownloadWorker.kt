package dev.mandel.layer.pods.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadProgress
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.UserAgentMode
import dev.mandel.layer.pods.playback.AdCutPlaybackEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory download state/progress patch broadcast to `PodsControllerImpl` so `showCache`/`showFlows`
 * update smoothly 4x/s without re-querying 1,000 SQLite rows on every progress tick (H4).
 */
data class EpisodeDownloadPatch(
    val feedId: String,
    val episodeId: String,
    val state: DownloadState,
    val progress: Float,
    val localPath: String? = null,
    val origin: DownloadOrigin? = null,
    val fileSizeBytes: Long? = null,
)

/**
 * Lock-free concurrent cancel registry (`mediaId -> active OkHttp Call + cancelled set`).
 * Safe to invoke from the main thread (<1 ms, zero blocking I/O).
 */
class DownloadCancelRegistry {
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    /** Marks [mediaId] cancelled and immediately cancels any in-flight OkHttp [Call]. */
    fun cancel(mediaId: String) {
        cancelled.add(mediaId)
        activeCalls.remove(mediaId)?.cancel()
    }

    /** Clears cancellation when the user explicitly enqueues a fresh download for [mediaId]. */
    fun clearCancelled(mediaId: String) {
        cancelled.remove(mediaId)
    }

    fun isCancelled(mediaId: String): Boolean = mediaId in cancelled

    /**
     * Registers [call] for [mediaId]. If [mediaId] was already cancelled concurrently,
     * immediately cancels [call] and returns `false`.
     */
    fun registerCall(mediaId: String, call: Call): Boolean {
        if (mediaId in cancelled) {
            call.cancel()
            return false
        }
        activeCalls[mediaId] = call
        if (mediaId in cancelled) {
            activeCalls.remove(mediaId, call)
            call.cancel()
            return false
        }
        return true
    }

    fun unregisterCall(mediaId: String, call: Call) {
        activeCalls.remove(mediaId, call)
    }
}

internal class DownloadCancelledException : IOException("Download cancelled")

internal sealed interface CancellableDownloadResult {
    data class Completed(val file: File, val bytes: Long) : CancellableDownloadResult
    data object Cancelled : CancellableDownloadResult
    data class Failed(val error: Throwable) : CancellableDownloadResult
}

/**
 * Pure, testable OkHttp streaming download executor with instant cancellation:
 * - Registers the OkHttp [Call] in [cancelRegistry] before `.execute()`
 * - Checks cancellation on every read buffer and right before finalizing `.part` -> [target]
 * - Unlinks `.part` on cancel/failure and reports [CancellableDownloadResult.Cancelled] (never Failed)
 */
internal fun executeCancellableDownload(
    mediaId: String,
    request: Request,
    callFactory: Call.Factory,
    part: File,
    target: File,
    expectedSizeBytes: Long,
    cancelRegistry: DownloadCancelRegistry,
    progressIntervalMs: Long = 250L,
    clockMs: () -> Long = { System.currentTimeMillis() },
    onProgress: (Float) -> Unit = {},
): CancellableDownloadResult {
    if (cancelRegistry.isCancelled(mediaId)) {
        runCatching { part.delete() }
        return CancellableDownloadResult.Cancelled
    }
    val call = callFactory.newCall(request)
    if (!cancelRegistry.registerCall(mediaId, call)) {
        runCatching { part.delete() }
        return CancellableDownloadResult.Cancelled
    }
    return try {
        call.execute().use { resp ->
            if (cancelRegistry.isCancelled(mediaId) || call.isCanceled()) {
                throw DownloadCancelledException()
            }
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body ?: error("Empty body")
            val contentLen = body.contentLength().coerceAtLeast(expectedSizeBytes)
            var written = 0L
            var lastEmitAt = 0L
            part.parentFile?.mkdirs()
            body.byteStream().use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        if (cancelRegistry.isCancelled(mediaId) || call.isCanceled()) {
                            call.cancel()
                            throw DownloadCancelledException()
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        if (cancelRegistry.isCancelled(mediaId) || call.isCanceled()) {
                            call.cancel()
                            throw DownloadCancelledException()
                        }
                        out.write(buf, 0, n)
                        written += n
                        val now = clockMs()
                        if (now - lastEmitAt >= progressIntervalMs) {
                            lastEmitAt = now
                            val frac = if (contentLen > 0L) (written.toFloat() / contentLen).coerceIn(0f, 1f) else 0f
                            onProgress(frac)
                        }
                    }
                }
            }
            if (cancelRegistry.isCancelled(mediaId) || call.isCanceled()) {
                throw DownloadCancelledException()
            }
            if (target.exists()) target.delete()
            check(part.renameTo(target)) { "Failed to finalize ${target.name}" }
            CancellableDownloadResult.Completed(target, target.length())
        }
    } catch (t: Throwable) {
        runCatching { part.delete() }
        if (t is DownloadCancelledException || cancelRegistry.isCancelled(mediaId) || call.isCanceled()) {
            CancellableDownloadResult.Cancelled
        } else {
            CancellableDownloadResult.Failed(t)
        }
    } finally {
        cancelRegistry.unregisterCall(mediaId, call)
    }
}

/**
 * Non-destructive episode download manager:
 * - Saves raw audio bytes in `filesDir/episodes/<feedId>_<epId>.audio` (no destructive transcoding,
 *   keeping ID3 chapters and enabling unified `EditMap` ad-unsplicing + Undo on downloaded files too!).
 * - Runs `:adcut` analysis on download completion to persist both SQLite `edit_map_json` and
 *   `.adcut.json` sidecar files.
 * - Supports single, multi-select batch, Download All, auto keep-N, manual pinning (`MANUAL`),
 *   and shared single-episode download helper for `PredictiveCacheManager` (`AUTO_CACHE`).
 */
class EpisodeDownloader(
    private val context: Context,
    private val repo: PodsRepository,
    private val http: OkHttpClient,
    private val onDownloadComplete: (feedId: String, episodeId: String, file: File) -> Unit = { _, _, _ -> },
) {
    private val dir = File(context.filesDir, "episodes").apply { mkdirs() }
    internal val cancelRegistry = DownloadCancelRegistry()

    private val _progress = MutableStateFlow(DownloadProgress())
    val progress: StateFlow<DownloadProgress> = _progress.asStateFlow()

    private val _episodePatches = MutableSharedFlow<EpisodeDownloadPatch>(extraBufferCapacity = 128)
    val episodePatches: SharedFlow<EpisodeDownloadPatch> = _episodePatches.asSharedFlow()

    private fun emitPatch(
        feedId: String,
        episodeId: String,
        state: DownloadState,
        progress: Float,
        localPath: String? = null,
        origin: DownloadOrigin? = null,
        fileSizeBytes: Long? = null,
    ) {
        _episodePatches.tryEmit(
            EpisodeDownloadPatch(
                feedId = feedId,
                episodeId = episodeId,
                state = state,
                progress = progress,
                localPath = localPath,
                origin = origin,
                fileSizeBytes = fileSizeBytes,
            ),
        )
    }

    /**
     * Lock-free, main-thread-safe immediate cancellation: marks [mediaId] cancelled and aborts
     * any active OkHttp Call right away before IO cleanup runs.
     */
    fun cancelImmediate(feedId: String, episodeId: String) {
        val mediaId = "$feedId.$episodeId"
        cancelRegistry.cancel(mediaId)
        emitPatch(
            feedId = feedId,
            episodeId = episodeId,
            state = DownloadState.NONE,
            progress = 0f,
            localPath = null,
            origin = DownloadOrigin.NONE,
        )
    }

    fun enqueue(episodes: List<Pair<String, String>>) {
        if (episodes.isEmpty()) return
        var queuedAny = false
        for ((feedId, epId) in episodes) {
            cancelRegistry.clearCancelled("$feedId.$epId")
            val ep = repo.getEpisode(feedId, epId) ?: continue
            if (ep.mediaUrl.isBlank()) continue
            if (ep.downloadState == DownloadState.DOWNLOADED && ep.localPath != null && File(ep.localPath).exists()) {
                // Promote AUTO_CACHE -> MANUAL if the user explicitly requested Download!
                if (ep.downloadOrigin != DownloadOrigin.MANUAL) {
                    repo.pinDownload(feedId, epId)
                    emitPatch(
                        feedId = feedId,
                        episodeId = epId,
                        state = DownloadState.DOWNLOADED,
                        progress = 1f,
                        localPath = ep.localPath,
                        origin = DownloadOrigin.MANUAL,
                        fileSizeBytes = ep.fileSizeBytes,
                    )
                }
                continue
            }
            repo.updateDownloadState(
                feedId = feedId,
                episodeId = epId,
                state = DownloadState.QUEUED,
                progress = 0f,
                origin = DownloadOrigin.MANUAL,
            )
            emitPatch(
                feedId = feedId,
                episodeId = epId,
                state = DownloadState.QUEUED,
                progress = 0f,
                origin = DownloadOrigin.MANUAL,
            )
            queuedAny = true
        }
        if (queuedAny) {
            val req = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }
    }

    fun cancelDownload(feedId: String, episodeId: String) {
        cancelImmediate(feedId, episodeId)
        deleteFilesFor(feedId, episodeId, localPath = null)
        repo.updateDownloadState(feedId, episodeId, DownloadState.NONE, localPath = null, progress = 0f)
    }

    fun deleteDownloads(episodes: List<Pair<String, String>>) {
        for ((feedId, epId) in episodes) {
            cancelImmediate(feedId, epId)
            val ep = repo.getEpisode(feedId, epId)
            deleteFilesFor(feedId, epId, ep?.localPath)
            repo.updateDownloadState(feedId, epId, DownloadState.NONE, localPath = null, progress = 0f)
        }
    }

    /** Deletes audio, `.adcut.json` sidecar, and any `.part` temp file for an episode. */
    fun deleteFilesFor(feedId: String, episodeId: String, localPath: String? = null) {
        if (!localPath.isNullOrBlank()) {
            val f = File(localPath)
            runCatching { f.delete() }
            runCatching { AdCutPlaybackEngine.sidecarFor(f).delete() }
        }
        val canonical = fileFor(feedId, episodeId)
        runCatching { canonical.delete() }
        runCatching { AdCutPlaybackEngine.sidecarFor(canonical).delete() }
        runCatching { partFileFor(feedId, episodeId).delete() }
    }

    fun fileFor(feedId: String, episodeId: String): File = File(dir, "${feedId}_${episodeId}.audio")
    private fun partFileFor(feedId: String, episodeId: String): File = File(dir, "${feedId}_${episodeId}.part")

    /**
     * Downloads a single episode atomically via OkHttp + [PodsUserAgentInterceptor], tags it with
     * [origin], and runs [onDownloadComplete] (ad-cut analysis + `.adcut.json` sidecar generation).
     *
     * @return finalized [File] on success, or null on cancellation/failure.
     */
    suspend fun downloadSingleEpisode(
        ep: Episode,
        origin: DownloadOrigin,
        onProgress: (Float) -> Unit = {},
    ): File? = withContext(Dispatchers.IO) {
        if (ep.mediaUrl.isBlank()) return@withContext null
        val mediaId = ep.mediaId
        if (cancelRegistry.isCancelled(mediaId)) {
            runCatching { partFileFor(ep.feedId, ep.id).delete() }
            repo.updateDownloadState(ep.feedId, ep.id, DownloadState.NONE, localPath = null, progress = 0f)
            emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, localPath = null, origin = DownloadOrigin.NONE)
            return@withContext null
        }

        val prefs = repo.getFeedPrefs(ep.feedId)
        val target = fileFor(ep.feedId, ep.id)
        val part = partFileFor(ep.feedId, ep.id)

        repo.updateDownloadState(
            feedId = ep.feedId,
            episodeId = ep.id,
            state = DownloadState.DOWNLOADING,
            progress = 0f,
            origin = origin,
        )
        emitPatch(ep.feedId, ep.id, DownloadState.DOWNLOADING, 0f, origin = origin)

        val req = Request.Builder()
            .url(ep.mediaUrl)
            .tag(UserAgentMode::class.java, prefs.userAgent)
            .build()

        when (
            val outcome = executeCancellableDownload(
                mediaId = mediaId,
                request = req,
                callFactory = http,
                part = part,
                target = target,
                expectedSizeBytes = ep.fileSizeBytes,
                cancelRegistry = cancelRegistry,
                onProgress = { frac ->
                    if (!cancelRegistry.isCancelled(mediaId)) {
                        repo.updateDownloadState(
                            feedId = ep.feedId,
                            episodeId = ep.id,
                            state = DownloadState.DOWNLOADING,
                            progress = frac,
                            origin = origin,
                        )
                        emitPatch(ep.feedId, ep.id, DownloadState.DOWNLOADING, frac, origin = origin)
                        onProgress(frac)
                    }
                },
            )
        ) {
            is CancellableDownloadResult.Completed -> {
                repo.updateDownloadState(
                    feedId = ep.feedId,
                    episodeId = ep.id,
                    state = DownloadState.DOWNLOADED,
                    localPath = outcome.file.absolutePath,
                    progress = 1f,
                    fileSizeBytes = outcome.bytes,
                    origin = origin,
                )
                emitPatch(
                    feedId = ep.feedId,
                    episodeId = ep.id,
                    state = DownloadState.DOWNLOADED,
                    progress = 1f,
                    localPath = outcome.file.absolutePath,
                    origin = origin,
                    fileSizeBytes = outcome.bytes,
                )
                onDownloadComplete(ep.feedId, ep.id, outcome.file)
                outcome.file
            }
            CancellableDownloadResult.Cancelled -> {
                Log.i(TAG, "download ($origin) cancelled for ${ep.title}")
                runCatching { part.delete() }
                repo.updateDownloadState(ep.feedId, ep.id, DownloadState.NONE, localPath = null, progress = 0f)
                emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, localPath = null, origin = DownloadOrigin.NONE)
                null
            }
            is CancellableDownloadResult.Failed -> {
                Log.w(TAG, "download ($origin) failed for ${ep.title}: ${outcome.error.message}")
                runCatching { part.delete() }
                if (origin == DownloadOrigin.AUTO_CACHE) {
                    // Don't leave failed error badges on speculative background auto-cache items
                    repo.updateDownloadState(ep.feedId, ep.id, DownloadState.NONE, localPath = null, progress = 0f)
                    emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, localPath = null, origin = DownloadOrigin.NONE)
                } else {
                    repo.updateDownloadState(ep.feedId, ep.id, DownloadState.FAILED, progress = 0f, origin = origin)
                    emitPatch(ep.feedId, ep.id, DownloadState.FAILED, 0f, origin = origin)
                }
                null
            }
        }
    }

    suspend fun processQueued(onNotificationUpdate: suspend (title: String, pct: Int) -> Unit) =
        withContext(Dispatchers.IO) {
            while (true) {
                val queued = findQueuedManualEpisodes()
                if (queued.isEmpty()) break

                val total = queued.size
                for ((idx, ep) in queued.withIndex()) {
                    // Re-read DB state AND check cancel registry right before dequeuing each item (C4)
                    val fresh = repo.getEpisode(ep.feedId, ep.id)
                    if (
                        fresh == null ||
                        cancelRegistry.isCancelled(ep.mediaId) ||
                        (fresh.downloadState != DownloadState.QUEUED && fresh.downloadState != DownloadState.DOWNLOADING)
                    ) {
                        if (cancelRegistry.isCancelled(ep.mediaId)) {
                            runCatching { partFileFor(ep.feedId, ep.id).delete() }
                            if (fresh != null && fresh.downloadState != DownloadState.NONE) {
                                repo.updateDownloadState(ep.feedId, ep.id, DownloadState.NONE, localPath = null, progress = 0f)
                                emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, localPath = null, origin = DownloadOrigin.NONE)
                            }
                        }
                        continue
                    }

                    val prefs = repo.getFeedPrefs(fresh.feedId)
                    _progress.value = DownloadProgress(
                        activeCount = total - idx,
                        overallFraction = idx.toFloat() / total.toFloat(),
                        currentTitle = fresh.title,
                    )
                    onNotificationUpdate(fresh.title, (idx * 100) / total)

                    val file = downloadSingleEpisode(fresh, origin = DownloadOrigin.MANUAL) { frac ->
                        _progress.value = DownloadProgress(
                            activeCount = total - idx,
                            overallFraction = ((idx + frac) / total).coerceIn(0f, 1f),
                            currentTitle = fresh.title,
                        )
                    }
                    if (file != null) {
                        trimKeepCount(fresh.feedId, prefs.keepCount)
                    }
                }
            }
            _progress.value = DownloadProgress()
        }

    private fun trimKeepCount(feedId: String, keepCount: Int) {
        val prefs = repo.getFeedPrefs(feedId)
        if (!prefs.autoDownload) return
        val downloaded = repo.getEpisodesForFeed(feedId, limit = 100)
            .filter { it.downloadState == DownloadState.DOWNLOADED && it.downloadOrigin == DownloadOrigin.MANUAL }
        if (downloaded.size > keepCount) {
            val excess = downloaded.drop(keepCount)
            deleteDownloads(excess.map { it.feedId to it.id })
        }
    }

    private fun findQueuedManualEpisodes() = repo.getAllFeeds(includeArchived = true)
        .flatMap { repo.getEpisodesForFeed(it.id, limit = 200) }
        .filter {
            (it.downloadState == DownloadState.QUEUED || it.downloadState == DownloadState.DOWNLOADING) &&
                it.downloadOrigin != DownloadOrigin.AUTO_CACHE
        }

    companion object {
        private const val TAG = "EpisodeDownloader"
        private const val WORK_NAME = "pods_episode_downloads"
    }
}

class DownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PodsApp ?: return Result.failure()
        ensureChannel()
        setForeground(createForegroundInfo("Downloading episodes…", 0))
        app.downloader.processQueued { title, pct ->
            setForeground(createForegroundInfo(title, pct))
        }
        return Result.success()
    }

    private fun ensureChannel() {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun createForegroundInfo(title: String, pct: Int): ForegroundInfo {
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading")
            .setContentText(title)
            .setProgress(100, pct, pct == 0)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val CHANNEL_ID = "pods_downloads"
        private const val NOTIF_ID = 4202
    }
}
