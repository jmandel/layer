package dev.mandel.layer.pods.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import androidx.work.workDataOf
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.refresh.hasValidatedNetwork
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

    /** Aborts the in-flight OkHttp call for [mediaId] WITHOUT marking it user-cancelled (for OS preemption). */
    fun abortCallOnly(mediaId: String) {
        activeCalls.remove(mediaId)?.cancel()
    }
}

/**
 * Per-episode ownership gate (`mediaId -> workerToken`) guaranteeing that two concurrent workers
 * (or `PredictiveCacheWorker`) can NEVER download or write the same `.part` file simultaneously (P4).
 */
internal class DownloadOwnershipGate {
    private val owners = ConcurrentHashMap<String, String>()

    fun tryAcquire(mediaId: String, ownerToken: String): Boolean {
        val existing = owners.putIfAbsent(mediaId, ownerToken)
        return existing == null || existing == ownerToken
    }

    fun release(mediaId: String, ownerToken: String) {
        owners.remove(mediaId, ownerToken)
    }

    fun isOwnedBy(mediaId: String, ownerToken: String): Boolean = owners[mediaId] == ownerToken

    fun activeMediaIds(): Set<String> = owners.keys.toSet()

    fun mediaIdsOwnedBy(ownerToken: String): List<String> =
        owners.entries.filter { it.value == ownerToken }.map { it.key }
}

/**
 * Pure, testable keep-count trim policy (P3):
 * Selects excess episodes ONLY from [DownloadOrigin.AUTO] downloads, NEVER deleting
 * [DownloadOrigin.MANUAL] downloads or any episode in [protectedMediaIds] (e.g. currently loaded).
 */
internal fun selectAutoTrimCandidates(
    downloaded: List<Episode>,
    keepCount: Int,
    protectedMediaIds: Set<String> = emptySet(),
): List<Episode> {
    val safeKeep = keepCount.coerceAtLeast(1)
    val autoOnly = downloaded.filter { it.downloadOrigin == DownloadOrigin.AUTO }
    if (autoOnly.size <= safeKeep) return emptyList()
    return autoOnly.drop(safeKeep).filter { it.mediaId !in protectedMediaIds }
}

/**
 * Runs [setForegroundBlock] safely inside a WorkManager `CoroutineWorker` (P5):
 * catches `ForegroundServiceStartNotAllowedException` / `IllegalStateException` / `SecurityException`
 * when Android 12+ refuses background FGS promotion so background downloads continue cleanly instead
 * of aborting and stranding `QUEUED` rows. Always rethrows [CancellationException].
 */
internal suspend fun runWithSafeForeground(
    setForegroundBlock: suspend () -> Unit,
    onForegroundRefused: (Throwable) -> Unit = {},
): Boolean = try {
    setForegroundBlock()
    true
} catch (ce: CancellationException) {
    throw ce
} catch (e: IllegalStateException) {
    onForegroundRefused(e)
    false
} catch (e: SecurityException) {
    onForegroundRefused(e)
    false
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
    data class Deferred(val error: Throwable) : CancellableDownloadResult
    data class PermanentFailure(val error: Throwable) : CancellableDownloadResult
}

internal fun episodeRequest(url: String, userAgent: UserAgentMode): Request? = try {
    Request.Builder().url(url).tag(UserAgentMode::class.java, userAgent).build()
} catch (_: IllegalArgumentException) {
    null
}

internal class HttpDownloadError(val status: Int) : IOException("HTTP $status")
private class NetworkReadError(val error: IOException) : IOException(error)

internal fun classifyDownloadError(error: Throwable, online: Boolean): CancellableDownloadResult {
    val transient = when (error) {
        is DownloadCancelledException -> return CancellableDownloadResult.Cancelled
        is HttpDownloadError -> error.status == 408 || error.status == 429 || error.status in 500..599
        is SSLException -> !online
        is java.net.MalformedURLException -> false
        is IOException -> true // Only network I/O reaches this classifier.
        else -> false
    }
    return if (transient) CancellableDownloadResult.Deferred(error)
    else CancellableDownloadResult.PermanentFailure(error)
}

private inline fun <T> networkRead(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw NetworkReadError(e)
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
    online: () -> Boolean = { true },
    allowBytes: (Long) -> Boolean = { true },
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
        networkRead { call.execute() }.use { resp ->
            if (cancelRegistry.isCancelled(mediaId) || call.isCanceled()) {
                throw DownloadCancelledException()
            }
            if (!resp.isSuccessful) throw HttpDownloadError(resp.code)
            val body = resp.body ?: throw NetworkReadError(java.io.EOFException("Empty body"))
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
                        val n = networkRead { input.read(buf) }
                        if (n < 0) break
                        if (cancelRegistry.isCancelled(mediaId) || call.isCanceled()) {
                            call.cancel()
                            throw DownloadCancelledException()
                        }
                        if (!allowBytes(written + n)) throw DownloadCancelledException()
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
            // RSS size is only an estimate. The response length is authoritative.
            if (written == 0L || written < body.contentLength()) {
                throw NetworkReadError(java.io.EOFException("Incomplete audio stream"))
            }
            if (target.exists()) target.delete()
            check(part.renameTo(target)) { "Failed to finalize ${target.name}" }
            CancellableDownloadResult.Completed(target, target.length())
        }
    } catch (t: Throwable) {
        runCatching { part.delete() }
        when {
            t is DownloadCancelledException || cancelRegistry.isCancelled(mediaId) -> CancellableDownloadResult.Cancelled
            t is NetworkReadError -> classifyDownloadError(t.error, online())
            t is HttpDownloadError -> classifyDownloadError(t, online())
            t is IOException -> CancellableDownloadResult.PermanentFailure(IOException("Cannot save audio: ${t.message}", t))
            else -> CancellableDownloadResult.PermanentFailure(t)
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
    private val protectedMediaIds: () -> Set<String> = { emptySet() },
) {
    private val dir: File by lazy { File(context.filesDir, "episodes").apply { mkdirs() } }
    internal val cancelRegistry = DownloadCancelRegistry()
    internal val ownershipGate = DownloadOwnershipGate()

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
        val targetOrigin = if (requireUnmetered) DownloadOrigin.AUTO else DownloadOrigin.MANUAL
        var queuedManual = false
        var queuedAuto = false
        for ((feedId, epId) in episodes) {
            cancelRegistry.clearCancelled("$feedId.$epId")
            val ep = repo.getEpisode(feedId, epId) ?: continue
            if (ep.mediaUrl.isBlank()) continue
            if (ep.downloadState == DownloadState.DOWNLOADED && ep.localPath != null && File(ep.localPath).exists()) {
                // Promote AUTO / AUTO_CACHE -> MANUAL if the user explicitly requested Download!
                if (targetOrigin == DownloadOrigin.MANUAL && ep.downloadOrigin != DownloadOrigin.MANUAL) {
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
            if (ep.downloadState == DownloadState.QUEUED || ep.downloadState == DownloadState.DOWNLOADING) {
                if (targetOrigin == DownloadOrigin.AUTO) {
                    // Never downgrade an existing MANUAL queued/active download to Wi-Fi-only AUTO.
                    if (ep.downloadOrigin == DownloadOrigin.AUTO && ep.downloadState == DownloadState.QUEUED) {
                        queuedAuto = true
                    }
                    continue
                }
                // User explicitly tapped Download on a queued/active AUTO or AUTO_CACHE row: promote to MANUAL!
                if (ep.downloadOrigin != DownloadOrigin.MANUAL) {
                    repo.pinDownload(feedId, epId)
                    emitPatch(
                        feedId = feedId,
                        episodeId = epId,
                        state = ep.downloadState,
                        progress = ep.downloadProgress,
                        origin = DownloadOrigin.MANUAL,
                        totalBytes = ep.fileSizeBytes,
                    )
                }
                if (ep.downloadState == DownloadState.QUEUED) queuedManual = true
                continue
            }
            repo.updateDownloadState(
                feedId = feedId,
                episodeId = epId,
                state = DownloadState.QUEUED,
                progress = 0f,
                origin = targetOrigin,
            )
            val estTotal = ep.fileSizeBytes.takeIf { it > 0L }
                ?: DownloadQueueTracker.estimateBytesFromDuration(ep.effectiveDurationMs)
            emitPatch(
                feedId = feedId,
                episodeId = epId,
                state = DownloadState.QUEUED,
                progress = 0f,
                origin = targetOrigin,
                totalBytes = estTotal,
            )
            if (targetOrigin == DownloadOrigin.AUTO) queuedAuto = true else queuedManual = true
        }
        if (queuedManual) {
            scheduleDownloadWorker(requireUnmetered = false, policy = ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
        if (queuedAuto) {
            scheduleDownloadWorker(requireUnmetered = true, policy = ExistingWorkPolicy.KEEP)
        }
    }

    internal fun scheduleDownloadWorker(
        requireUnmetered: Boolean,
        policy: ExistingWorkPolicy = if (requireUnmetered) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE,
    ) {
        val networkType = requiredNetworkTypeForDownload(requireUnmetered)
        val workName = if (requireUnmetered) WORK_NAME_AUTO else WORK_NAME
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .apply { if (requireUnmetered) setRequiresBatteryNotLow(true) }
            .build()
        val req = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(DownloadWorker.KEY_WORK_NAME to workName))
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(workName, policy, req)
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
        workerToken: String = "single-${System.nanoTime()}",
        cacheLimit: Long = Long.MAX_VALUE,
        onProgress: (Float) -> Unit = {},
    ): File? = withContext(Dispatchers.IO) {
        val mediaId = ep.mediaId
        if (!ownershipGate.tryAcquire(mediaId, workerToken)) {
            Log.d(TAG, "Skipping ${ep.title}: already owned by another download worker")
            return@withContext null
        }
        try {
            if (cancelRegistry.isCancelled(mediaId)) {
                runCatching { partFileFor(ep.feedId, ep.id).delete() }
                repo.updateDownloadState(ep.feedId, ep.id, DownloadState.NONE, localPath = null, progress = 0f)
                emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, localPath = null, origin = DownloadOrigin.NONE)
                return@withContext null
            }

            // Re-check origin in case user promoted AUTO/AUTO_CACHE -> MANUAL concurrently
            val latestOrigin = repo.getEpisode(ep.feedId, ep.id)?.downloadOrigin
            val effectiveOrigin = if (latestOrigin == DownloadOrigin.MANUAL) DownloadOrigin.MANUAL else origin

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
                origin = effectiveOrigin,
            )
            emitPatch(
                feedId = ep.feedId,
                episodeId = ep.id,
                state = DownloadState.DOWNLOADING,
                progress = 0f,
                origin = effectiveOrigin,
                bytesDownloaded = 0L,
                totalBytes = initialTotal,
            )

            val req = episodeRequest(ep.mediaUrl, prefs.userAgent)
            var overBudget = false
            var limit = if (effectiveOrigin == DownloadOrigin.AUTO_CACHE) cacheLimit else Long.MAX_VALUE
            val outcome = when {
                req == null -> CancellableDownloadResult.PermanentFailure(IllegalArgumentException("Invalid episode URL"))
                !hasValidatedNetwork(context) -> CancellableDownloadResult.Deferred(UnknownHostException())
                else -> executeCancellableDownload(
                    allowBytes = { bytes ->
                        if (bytes > limit) {
                            if (repo.getEpisode(ep.feedId, ep.id)?.downloadOrigin == DownloadOrigin.MANUAL) {
                                limit = Long.MAX_VALUE
                            } else overBudget = true
                        }
                        !overBudget
                    },
                    online = { hasValidatedNetwork(context) },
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
                            val liveOrigin = if (repo.getEpisode(ep.feedId, ep.id)?.downloadOrigin == DownloadOrigin.MANUAL) {
                                DownloadOrigin.MANUAL
                            } else {
                                effectiveOrigin
                            }
                            if (bytesDown > 0L || frac > 0f) {
                                repo.updateDownloadState(
                                    feedId = ep.feedId,
                                    episodeId = ep.id,
                                    state = DownloadState.DOWNLOADING,
                                    progress = frac,
                                )
                            }
                            emitPatch(
                                feedId = ep.feedId,
                                episodeId = ep.id,
                                state = DownloadState.DOWNLOADING,
                                progress = frac,
                                origin = liveOrigin,
                                bytesDownloaded = bytesDown,
                                totalBytes = effectiveTotal,
                            )
                            onProgress(frac)
                        }
                    },
                )
            }
            when (outcome) {
                is CancellableDownloadResult.Completed -> {
                    val finalOrigin = if (repo.getEpisode(ep.feedId, ep.id)?.downloadOrigin == DownloadOrigin.MANUAL) {
                        DownloadOrigin.MANUAL
                    } else {
                        effectiveOrigin
                    }
                    repo.updateDownloadState(
                        feedId = ep.feedId,
                        episodeId = ep.id,
                        state = DownloadState.DOWNLOADED,
                        localPath = outcome.file.absolutePath,
                        progress = 1f,
                        fileSizeBytes = outcome.bytes,
                        origin = finalOrigin,
                    )
                    emitPatch(
                        feedId = ep.feedId,
                        episodeId = ep.id,
                        state = DownloadState.DOWNLOADED,
                        progress = 1f,
                        localPath = outcome.file.absolutePath,
                        origin = finalOrigin,
                        fileSizeBytes = outcome.bytes,
                        bytesDownloaded = outcome.bytes,
                        totalBytes = outcome.bytes,
                    )
                    onDownloadComplete(ep.feedId, ep.id, outcome.file)
                    outcome.file
                }
                CancellableDownloadResult.Cancelled -> {
                    Log.i(TAG, "download ($effectiveOrigin) cancelled for ${ep.title}")
                    runCatching { part.delete() }
                    if (overBudget && repo.clearSpeculativeDownload(ep.feedId, ep.id)) {
                        emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, origin = DownloadOrigin.NONE)
                    } else if (cancelRegistry.isCancelled(mediaId)) {
                        repo.updateDownloadState(ep.feedId, ep.id, DownloadState.NONE, localPath = null, progress = 0f)
                        emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, localPath = null, origin = DownloadOrigin.NONE)
                    } else {
                        deferDownload(ep, initialTotal)
                    }
                    null
                }
                is CancellableDownloadResult.Deferred -> {
                    deferDownload(ep, initialTotal)
                    null
                }
                is CancellableDownloadResult.PermanentFailure -> {
                    val originNow = repo.finishDownloadAttempt(ep.feedId, ep.id, DownloadState.FAILED)
                    if (originNow != null) {
                        emitPatch(ep.feedId, ep.id, DownloadState.FAILED, 0f, origin = originNow,
                            error = formatDownloadError(outcome.error))
                    }
                    null
                }
            }
        } finally {
            ownershipGate.release(mediaId, workerToken)
        }
    }

    /** Deferred speculative picks must still qualify on the next optimization pass. */
    internal fun discardStaleCacheRequests(selected: Set<String>) {
        for (ep in repo.getEpisodesByDownloadStates(listOf(DownloadState.QUEUED, DownloadState.DOWNLOADING))) {
            if (ep.downloadOrigin != DownloadOrigin.AUTO_CACHE || ep.mediaId in ownershipGate.activeMediaIds()) continue
            if (ep.mediaId in selected && ep.downloadState == DownloadState.QUEUED) continue
            if (repo.clearSpeculativeDownload(ep.feedId, ep.id)) {
                emitPatch(ep.feedId, ep.id, DownloadState.NONE, 0f, origin = DownloadOrigin.NONE)
            }
        }
    }

    private fun deferDownload(ep: Episode, total: Long) {
        val origin = repo.finishDownloadAttempt(ep.feedId, ep.id, DownloadState.QUEUED) ?: return
        emitPatch(ep.feedId, ep.id, DownloadState.QUEUED, 0f, origin = origin, totalBytes = total)
        if (origin == DownloadOrigin.MANUAL && ep.downloadOrigin != DownloadOrigin.MANUAL) {
            scheduleDownloadWorker(requireUnmetered = false, policy = ExistingWorkPolicy.KEEP)
        }
    }

    suspend fun processQueued(
        workerToken: String = "worker-${System.nanoTime()}",
        isUnmeteredNetwork: () -> Boolean = { isUnmeteredNetworkAvailable(context) },
        onNotificationUpdate: suspend (title: String, pct: Int) -> Unit,
    ) = withContext(Dispatchers.IO) {
        try {
            // Recover any rows orphaned in DOWNLOADING across process death (skipping live in-process owners).
            repo.recoverOrphanedDownloadingRows(ownershipGate.activeMediaIds())

            var completedInPass = 0
            val attempted = mutableSetOf<String>()
            while (hasValidatedNetwork(context)) {
                val allowAuto = isUnmeteredNetwork()
                val claimed = repo.claimNextQueuedDownload(
                    allowAuto = allowAuto,
                    excludedMediaIds = ownershipGate.activeMediaIds() + attempted,
                ) ?: break

                if (cancelRegistry.isCancelled(claimed.mediaId)) {
                    runCatching { partFileFor(claimed.feedId, claimed.id).delete() }
                    repo.updateDownloadState(claimed.feedId, claimed.id, DownloadState.NONE, localPath = null, progress = 0f)
                    emitPatch(claimed.feedId, claimed.id, DownloadState.NONE, 0f, localPath = null, origin = DownloadOrigin.NONE)
                    continue
                }

                val (manualLeft, autoLeft) = repo.countQueuedDownloadsByOrigin()
                val remaining = 1 + manualLeft + if (allowAuto) autoLeft else 0
                val total = (completedInPass + remaining).coerceAtLeast(1)
                val effectiveOrigin = if (claimed.downloadOrigin == DownloadOrigin.AUTO) {
                    DownloadOrigin.AUTO
                } else {
                    DownloadOrigin.MANUAL
                }
                val prefs = repo.getEffectiveFeedPrefs(claimed.feedId)

                _progress.value = DownloadProgress(
                    activeCount = remaining,
                    overallFraction = completedInPass.toFloat() / total.toFloat(),
                    currentTitle = claimed.title,
                )
                onNotificationUpdate(claimed.title, (completedInPass * 100) / total)

                val file = downloadSingleEpisode(
                    ep = claimed,
                    origin = effectiveOrigin,
                    workerToken = workerToken,
                ) { frac ->
                    _progress.value = DownloadProgress(
                        activeCount = remaining,
                        overallFraction = ((completedInPass + frac) / total).coerceIn(0f, 1f),
                        currentTitle = claimed.title,
                    )
                }
                if (file == null) attempted += claimed.mediaId else completedInPass++
                // Bound the SQL parameter count on older Android SQLite builds.
                if (attempted.size >= 900) break
                if (file != null && effectiveOrigin == DownloadOrigin.AUTO) {
                    trimKeepCount(claimed.feedId, prefs.keepCount)
                }
            }
        } finally {
            _progress.value = DownloadProgress()
        }
    }

    /**
     * Aborts only the in-flight HTTP calls owned by [workerToken] when WorkManager preempts a worker,
     * requeueing any non-user-cancelled rows back to `QUEUED` so they are never stranded.
     */
    internal fun onWorkerPreempted(workerToken: String) {
        val owned = ownershipGate.mediaIdsOwnedBy(workerToken)
        for (mediaId in owned) {
            cancelRegistry.abortCallOnly(mediaId)
            val parsed = Keys.parseQueueId(mediaId) ?: continue
            if (!cancelRegistry.isCancelled(mediaId)) {
                runCatching { partFileFor(parsed.first, parsed.second).delete() }
                val origin = repo.finishDownloadAttempt(parsed.first, parsed.second, DownloadState.QUEUED)
                if (origin != null) emitPatch(parsed.first, parsed.second, DownloadState.QUEUED, 0f, origin = origin)
            }
        }
    }

    /**
     * Inspects SQLite for leftover `QUEUED` rows after a worker pass finishes (P4/P5):
     * - Schedules the complementary unique worker (`WORK_NAME` or `WORK_NAME_AUTO`) if needed.
     * - Returns `true` if [currentWorkName] itself still has eligible/deferred rows and should
     *   return `ListenableWorker.Result.retry()`.
     */
    internal fun reconcileLeftoverWork(currentWorkName: String?): Boolean {
        val (manualQueued, autoQueued) = repo.countQueuedDownloadsByOrigin()
        if (manualQueued > 0 && currentWorkName != WORK_NAME) {
            scheduleDownloadWorker(requireUnmetered = false, policy = ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
        if (autoQueued > 0 && currentWorkName != WORK_NAME_AUTO) {
            scheduleDownloadWorker(requireUnmetered = true, policy = ExistingWorkPolicy.KEEP)
        }
        return when (currentWorkName) {
            WORK_NAME -> manualQueued > 0
            WORK_NAME_AUTO -> autoQueued > 0
            else -> manualQueued > 0 || autoQueued > 0
        }
    }

    private fun trimKeepCount(feedId: String, keepCount: Int) {
        val prefs = repo.getEffectiveFeedPrefs(feedId)
        if (!prefs.autoDownload) return
        val downloadedAuto = repo.getDownloadedEpisodesForFeed(feedId, origin = DownloadOrigin.AUTO)
        val excess = selectAutoTrimCandidates(
            downloaded = downloadedAuto,
            keepCount = keepCount,
            protectedMediaIds = protectedMediaIds(),
        )
        if (excess.isNotEmpty()) {
            deleteDownloads(excess.map { it.feedId to it.id })
        }
    }

    companion object {
        private const val TAG = "EpisodeDownloader"
        internal const val WORK_NAME = "pods_episode_downloads"
        internal const val WORK_NAME_AUTO = "pods_episode_downloads_auto"

        internal fun requiredNetworkTypeForDownload(requireUnmetered: Boolean): NetworkType =
            if (requireUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED

        internal fun isUnmeteredNetworkAvailable(context: Context): Boolean = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }.getOrDefault(false)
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
        val workName = inputData.getString(KEY_WORK_NAME)
        val workerToken = id.toString()
        ensureChannel()
        var foregroundAllowed = runWithSafeForeground(
            setForegroundBlock = { setForeground(createForegroundInfo("Downloading episodes…", 0)) },
            onForegroundRefused = { err ->
                Log.i(TAG, "Background foreground-service promotion refused; continuing in WorkManager: ${err.message}")
            },
        )
        return try {
            app.downloader.processQueued(
                workerToken = workerToken,
                isUnmeteredNetwork = { EpisodeDownloader.isUnmeteredNetworkAvailable(applicationContext) },
            ) { title, pct ->
                if (foregroundAllowed) {
                    foregroundAllowed = runWithSafeForeground(
                        setForegroundBlock = { setForeground(createForegroundInfo(title, pct)) },
                        onForegroundRefused = { err ->
                            Log.i(TAG, "Foreground update refused; continuing without FGS: ${err.message}")
                        },
                    )
                }
            }
            if (app.downloader.reconcileLeftoverWork(workName)) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (ce: CancellationException) {
            app.downloader.onWorkerPreempted(workerToken)
            runCatching { app.downloader.reconcileLeftoverWork(workName) }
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
        private const val TAG = "DownloadWorker"
        const val ACTION_CANCEL_ALL = "dev.mandel.layer.pods.ACTION_CANCEL_ALL_DOWNLOADS"
        internal const val KEY_WORK_NAME = "work_name"
        private const val CHANNEL_ID = "pods_downloads"
        private const val NOTIF_ID = 4202
    }
}
