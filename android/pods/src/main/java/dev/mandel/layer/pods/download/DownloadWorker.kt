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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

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

    private val _progress = MutableStateFlow(DownloadProgress())
    val progress: StateFlow<DownloadProgress> = _progress.asStateFlow()

    fun enqueue(episodes: List<Pair<String, String>>) {
        if (episodes.isEmpty()) return
        var queuedAny = false
        for ((feedId, epId) in episodes) {
            val ep = repo.getEpisode(feedId, epId) ?: continue
            if (ep.mediaUrl.isBlank()) continue
            if (ep.downloadState == DownloadState.DOWNLOADED && ep.localPath != null && File(ep.localPath).exists()) {
                // Promote AUTO_CACHE -> MANUAL if the user explicitly requested Download!
                if (ep.downloadOrigin != DownloadOrigin.MANUAL) {
                    repo.pinDownload(feedId, epId)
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

    fun deleteDownloads(episodes: List<Pair<String, String>>) {
        for ((feedId, epId) in episodes) {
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
     * @return finalized [File] on success, or null on failure.
     */
    suspend fun downloadSingleEpisode(
        ep: Episode,
        origin: DownloadOrigin,
        onProgress: (Float) -> Unit = {},
    ): File? = withContext(Dispatchers.IO) {
        if (ep.mediaUrl.isBlank()) return@withContext null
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

        try {
            val req = Request.Builder()
                .url(ep.mediaUrl)
                .tag(UserAgentMode::class.java, prefs.userAgent)
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body ?: error("Empty body")
                val contentLen = body.contentLength().coerceAtLeast(ep.fileSizeBytes)
                var written = 0L
                var lastEmitAt = 0L
                body.byteStream().use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            written += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmitAt >= 250L) {
                                lastEmitAt = now
                                val frac = if (contentLen > 0L) (written.toFloat() / contentLen).coerceIn(0f, 1f) else 0f
                                repo.updateDownloadState(
                                    feedId = ep.feedId,
                                    episodeId = ep.id,
                                    state = DownloadState.DOWNLOADING,
                                    progress = frac,
                                    origin = origin,
                                )
                                onProgress(frac)
                            }
                        }
                    }
                }
                if (target.exists()) target.delete()
                check(part.renameTo(target)) { "Failed to finalize ${target.name}" }
                repo.updateDownloadState(
                    feedId = ep.feedId,
                    episodeId = ep.id,
                    state = DownloadState.DOWNLOADED,
                    localPath = target.absolutePath,
                    progress = 1f,
                    fileSizeBytes = target.length(),
                    origin = origin,
                )
                onDownloadComplete(ep.feedId, ep.id, target)
                target
            }
        } catch (t: Throwable) {
            Log.w(TAG, "download ($origin) failed for ${ep.title}: ${t.message}")
            runCatching { part.delete() }
            if (origin == DownloadOrigin.AUTO_CACHE) {
                // Don't leave failed error badges on speculative background auto-cache items
                repo.updateDownloadState(ep.feedId, ep.id, DownloadState.NONE, localPath = null, progress = 0f)
            } else {
                repo.updateDownloadState(ep.feedId, ep.id, DownloadState.FAILED, progress = 0f, origin = origin)
            }
            null
        }
    }

    suspend fun processQueued(onNotificationUpdate: suspend (title: String, pct: Int) -> Unit) =
        withContext(Dispatchers.IO) {
            while (true) {
                val queued = findQueuedManualEpisodes()
                if (queued.isEmpty()) break

                val total = queued.size
                for ((idx, ep) in queued.withIndex()) {
                    val prefs = repo.getFeedPrefs(ep.feedId)
                    _progress.value = DownloadProgress(
                        activeCount = total - idx,
                        overallFraction = idx.toFloat() / total.toFloat(),
                        currentTitle = ep.title,
                    )
                    onNotificationUpdate(ep.title, (idx * 100) / total)

                    val file = downloadSingleEpisode(ep, origin = DownloadOrigin.MANUAL) { frac ->
                        _progress.value = DownloadProgress(
                            activeCount = total - idx,
                            overallFraction = ((idx + frac) / total).coerceIn(0f, 1f),
                            currentTitle = ep.title,
                        )
                    }
                    if (file != null) {
                        trimKeepCount(ep.feedId, prefs.keepCount)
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
