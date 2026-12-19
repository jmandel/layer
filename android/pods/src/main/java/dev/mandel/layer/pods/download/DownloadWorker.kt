package dev.mandel.layer.pods.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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
import dev.mandel.layer.pods.sync.Keys
import kotlinx.coroutines.CancellationException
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
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

/**
 * In-memory download state/progress patch broadcast to `PodsControllerImpl` so `showCache`/`showFlows`
 * and `downloadsState` update smoothly 4x/s without re-querying 30k+ SQLite rows on every progress tick (H4).
 */
data class EpisodeDownloadPatch(
    val feedId: String,
    val episodeId: String,
    val state: DownloadState,
    val progress: Float,
    val localPath: String? = null,
    val origin: DownloadOrigin? = null,
    val fileSizeBytes: Long? = null,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
)

/**
 * Lock-free concurrent cancel registry (`mediaId -> active OkHttp Call + cancelled set`).
 * Safe to invoke from the main thread (<1 ms, zero blocking I/O).
 */
class DownloadCancelRegistry {
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val seq = AtomicLong(0L)
    private val clearedAtSeq = ConcurrentHashMap<String, Long>()

    /** Marks [mediaId] cancelled and immediately cancels any in-flight OkHttp [Call]. */
    fun cancel(mediaId: String) {
        cancelled.add(mediaId)
        activeCalls.remove(mediaId)?.cancel()
    }

    /** Immediately marks every active in-flight OkHttp [Call] cancelled and aborts it. */
    fun cancelAllActive(): Set<String> {
        val ids = activeCalls.keys.toSet()
        for (id in ids) {
            cancelled.add(id)
            activeCalls.remove(id)?.cancel()
        }
        return ids
    }

    /**
     * Captures a monotonic cancel-all watermark and aborts all active OkHttp calls immediately.
     * Any item re-enqueued after this watermark returns `true` from [wasReEnqueuedAfter].
     */
    fun beginCancelAll(): Pair<Long, Set<String>> {
        val watermark = seq.incrementAndGet()
        val activeIds = cancelAllActive()
        return watermark to activeIds
    }

    fun wasReEnqueuedAfter(mediaId: String, cancelWatermark: Long): Boolean =
        (clearedAtSeq[mediaId] ?: 0L) > cancelWatermark

    /** Clears cancellation when the user explicitly enqueues a fresh download for [mediaId]. */
    fun clearCancelled(mediaId: String) {
        cancelled.remove(mediaId)
        clearedAtSeq[mediaId] = seq.incrementAndGet()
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

internal fun formatDownloadError(error: Throwable): String = when (error) {
    is UnknownHostException -> "No internet connection"
    is SocketTimeoutException -> "Connection timed out"
    is SSLException -> "Secure connection failed"
    else -> error.message?.trim()?.takeIf { it.isNotEmpty() }?.take(80) ?: "Download failed"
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
    onProgressBytes: (bytesDownloaded: Long, totalBytes: Long, fraction: Float) -> Unit = { _, _, _ -> },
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
            val contentLen = body.contentLength().coerceAtLeast(expectedSizeBytes).coerceAtLeast(0L)
            if (contentLen > 0L) {
                onProgressBytes(0L, contentLen, 0f)
            }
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
                            onProgressBytes(written, contentLen, frac)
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
    private val dir: File by lazy { File(context.filesDir, "episodes").apply { mkdirs() } }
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
        bytesDownloaded: Long = 0L,
        totalBytes: Long = 0L,
        error: String? = null,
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
                bytesDownloaded = bytesDownloaded,
                totalBytes = totalBytes,
                error = error,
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

    /**
     * Lock-free, main-thread-safe immediate cancel-all: aborts every active OkHttp Call and marks
     * [knownTargets] cancelled right away, returning a monotonic watermark for IO cleanup.
     */
    fun cancelAllImmediate(knownTargets: List<Pair<String, String>>): Long {
        val (watermark, activeIds) = cancelRegistry.beginCancelAll()
        val seen = HashSet<String>(knownTargets.size + activeIds.size)
        for ((feedId, epId) in knownTargets) {
            val mediaId = "$feedId.$epId"
            if (seen.add(mediaId)) {
                cancelRegistry.cancel(mediaId)
                emitPatch(
                    feedId = feedId,
                    episodeId = epId,
                    state = DownloadState.NONE,
                    progress = 0f,
                    localPath = null,
                    origin = DownloadOrigin.NONE,
                )
            }
        }
        for (mediaId in activeIds) {
            if (seen.add(mediaId)) {
                val parsed = Keys.parseQueueId(mediaId) ?: continue
                emitPatch(
                    feedId = parsed.first,
                    episodeId = parsed.second,
                    state = DownloadState.NONE,
                    progress = 0f,
                    localPath = null,
                    origin = DownloadOrigin.NONE,
                )
            }
        }
        _progress.value = DownloadProgress()
        return watermark
    }

    fun cancelAllDownloads(knownTargets: List<Pair<String, String>>, cancelWatermark: Long) {
        runCatching {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(WORK_NAME)
            wm.cancelUniqueWork(WORK_NAME_AUTO)
        }
        val dbRows = repo.getEpisodesByDownloadStates(
            states = listOf(DownloadState.DOWNLOADING, DownloadState.QUEUED),
        ).map { it.feedId to it.id }

        val toClear = LinkedHashSet<Pair<String, String>>(knownTargets.size + dbRows.size)
        for (pair in knownTargets) {
            val mediaId = "${pair.first}.${pair.second}"
            if (!cancelRegistry.wasReEnqueuedAfter(mediaId, cancelWatermark)) {
                cancelRegistry.cancel(mediaId)
                runCatching { partFileFor(pair.first, pair.second).delete() }
                toClear += pair
            }
        }
        for (pair in dbRows) {
            val mediaId = "${pair.first}.${pair.second}"
            if (!cancelRegistry.wasReEnqueuedAfter(mediaId, cancelWatermark)) {
                cancelRegistry.cancel(mediaId)
                runCatching { partFileFor(pair.first, pair.second).delete() }
                toClear += pair
            }
        }
        if (toClear.isNotEmpty()) {
            repo.clearDownloadStates(
                episodes = toClear.toList(),
                onlyIfStates = listOf(DownloadState.DOWNLOADING, DownloadState.QUEUED),
            )
            for ((feedId, epId) in toClear) {
                emitPatch(
                    feedId = feedId,
                    episodeId = epId,
                    state = DownloadState.NONE,
                    progress = 0f,
                    localPath = null,
                    origin = DownloadOrigin.NONE,
                )
            }
        }
        _progress.value = DownloadProgress()
    }

    fun dismissFailedDownloads(episodes: List<Pair<String, String>>) {
        if (episodes.isEmpty()) return
        repo.clearDownloadStates(episodes = episodes, onlyIfStates = listOf(DownloadState.FAILED))
        for ((feedId, epId) in episodes) {
            runCatching { partFileFor(feedId, epId).delete() }
        }
    }

    fun enqueue(episodes: List<Pair<String, String>>, requireUnmetered: Boolean = false) {
        if (episodes.isEmpty()) return
        var queuedAny = false
        for ((feedId, epId) in episodes) {
            cancelRegistry.clearCancelled("$feedId.$epId")
            val ep = repo.getEpisode(feedId, epId) ?: continue
            if (ep.mediaUrl.isBlank()) continue
            if (ep.downloadState == DownloadState.DOWNLOADED && ep.localPath != null && File(ep.localPath).exists()) {
                // Promote AUTO_CACHE -> MANUAL if the user explicitly requested Download!
                if (!requireUnmetered && ep.downloadOrigin != DownloadOrigin.MANUAL) {
                    repo.pinDownload(feedId, epId)
                    emitPatch(
                        feedId = feedId,
                        episodeId = epId,
                        state = DownloadState.DOWNLOADED,
                        progress = 1f,
                        localPath = ep.localPath,
                        origin = DownloadOrigin.MANUAL,
                        fileSizeBytes = ep.fileSizeBytes,
                        bytesDownloaded = ep.fileSizeBytes,
                        totalBytes = ep.fileSizeBytes,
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
            val estTotal = ep.fileSizeBytes.takeIf { it > 0L }
                ?: DownloadQueueTracker.estimateBytesFromDuration(ep.effectiveDurationMs)
            emitPatch(
                feedId = feedId,
                episodeId = epId,
                state = DownloadState.QUEUED,
                progress = 0f,
                origin = DownloadOrigin.MANUAL,
                totalBytes = estTotal,
            )
            queuedAny = true
        }
        if (queuedAny) {
            val networkType = requiredNetworkTypeForDownload(requireUnmetered)
            val workName = if (requireUnmetered) WORK_NAME_AUTO else WORK_NAME
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(networkType)
                .apply { if (requireUnmetered) setRequiresBatteryNotLow(true) }
                .build()
            val req = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(workName, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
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

        val prefs = repo.getEffectiveFeedPrefs(ep.feedId)
        val target = fileFor(ep.feedId, ep.id)
        val part = partFileFor(ep.feedId, ep.id)
        val initialTotal = ep.fileSizeBytes.takeIf { it > 0L }
            ?: DownloadQueueTracker.estimateBytesFromDuration(ep.effectiveDurationMs)

        repo.updateDownloadState(
            feedId = ep.feedId,
            episodeId = ep.id,
            state = DownloadState.DOWNLOADING,
            progress = 0f,
            origin = origin,
        )
        emitPatch(
            feedId = ep.feedId,
            episodeId = ep.id,
            state = DownloadState.DOWNLOADING,
            progress = 0f,
            origin = origin,
            bytesDownloaded = 0L,
            totalBytes = initialTotal,
        )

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
                onProgressBytes = { bytesDown, totalBytes, frac ->
                    if (!cancelRegistry.isCancelled(mediaId)) {
                        val effectiveTotal = if (totalBytes > 0L) totalBytes else initialTotal
                        if (bytesDown > 0L || frac > 0f) {
                            repo.updateDownloadState(
                                feedId = ep.feedId,
                                episodeId = ep.id,
                                state = DownloadState.DOWNLOADING,
                                progress = frac,
                                origin = origin,
                            )
                        }
                        emitPatch(
                            feedId = ep.feedId,
                            episodeId = ep.id,
                            state = DownloadState.DOWNLOADING,
                            progress = frac,
                            origin = origin,
                            bytesDownloaded = bytesDown,
                            totalBytes = effectiveTotal,
                        )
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
                    bytesDownloaded = outcome.bytes,
                    totalBytes = outcome.bytes,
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
                val errMsg = formatDownloadError(outcome.error)
                Log.w(TAG, "download ($origin) failed for ${ep.title}: $errMsg")
                runCatching { part.delete() }
                if (origin == DownloadOrigin.AUTO_CACHE) {
                    // Don't leave failed error badges on speculative background auto-cache items
                    repo.updateDownloadState(ep.feedId, ep.id, DownloadState.NONE, localPath = null, progress = 0f)
                    emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, localPath = null, origin = DownloadOrigin.NONE)
                } else {
                    repo.updateDownloadState(ep.feedId, ep.id, DownloadState.FAILED, progress = 0f, origin = origin)
                    emitPatch(
                        feedId = ep.feedId,
                        episodeId = ep.id,
                        state = DownloadState.FAILED,
                        progress = 0f,
                        origin = origin,
                        error = errMsg,
                    )
                }
                null
            }
        }
    }

    suspend fun processQueued(onNotificationUpdate: suspend (title: String, pct: Int) -> Unit) =
        withContext(Dispatchers.IO) {
            try {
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

                        val prefs = repo.getEffectiveFeedPrefs(fresh.feedId)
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
            } finally {
                _progress.value = DownloadProgress()
            }
        }

    private fun trimKeepCount(feedId: String, keepCount: Int) {
        val prefs = repo.getEffectiveFeedPrefs(feedId)
        if (!prefs.autoDownload) return
        val downloaded = repo.getDownloadedEpisodesForFeed(feedId, origin = DownloadOrigin.MANUAL)
        if (downloaded.size > keepCount) {
            val excess = downloaded.drop(keepCount)
            deleteDownloads(excess.map { it.feedId to it.id })
        }
    }

    private fun findQueuedManualEpisodes() = repo.getEpisodesByDownloadStates(
        states = listOf(DownloadState.QUEUED, DownloadState.DOWNLOADING),
        excludeOrigin = DownloadOrigin.AUTO_CACHE,
    )

    companion object {
        private const val TAG = "EpisodeDownloader"
        private const val WORK_NAME = "pods_episode_downloads"
        private const val WORK_NAME_AUTO = "pods_episode_downloads_auto"

        internal fun requiredNetworkTypeForDownload(requireUnmetered: Boolean): NetworkType =
            if (requireUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED
    }
}

class DownloadActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DownloadWorker.ACTION_CANCEL_ALL) {
            val app = context.applicationContext as? PodsApp ?: return
            app.controllerImpl.cancelAllDownloads()
        }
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
        return try {
            app.downloader.processQueued { title, pct ->
                setForeground(createForegroundInfo(title, pct))
            }
            Result.success()
        } catch (ce: CancellationException) {
            app.downloader.cancelRegistry.cancelAllActive()
            throw ce
        }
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
        val openIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent().setClassName(applicationContext, "dev.mandel.layer.pods.ui.MainActivity"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getBroadcast(
            applicationContext,
            1,
            Intent(applicationContext, DownloadActionReceiver::class.java).setAction(ACTION_CANCEL_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading")
            .setContentText(title)
            .setContentIntent(openIntent)
            .setProgress(100, pct, pct == 0)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notif)
        }
    }

    companion object {
        const val ACTION_CANCEL_ALL = "dev.mandel.layer.pods.ACTION_CANCEL_ALL_DOWNLOADS"
        private const val CHANNEL_ID = "pods_downloads"
        private const val NOTIF_ID = 4202
    }
}
