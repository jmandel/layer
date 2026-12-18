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
import dev.mandel.layer.pods.model.DownloadProgress
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.refresh.RefreshEngine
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
 * - Supports single, multi-select batch, Download All, auto keep-N, and per-show auto-delete.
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
                continue
            }
            repo.updateDownloadState(feedId, epId, DownloadState.QUEUED, progress = 0f)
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
            ep?.localPath?.let { runCatching { File(it).delete() } }
            runCatching { fileFor(feedId, epId).delete() }
            runCatching { partFileFor(feedId, epId).delete() }
            repo.updateDownloadState(feedId, epId, DownloadState.NONE, localPath = null, progress = 0f)
        }
    }

    fun fileFor(feedId: String, episodeId: String): File = File(dir, "${feedId}_${episodeId}.audio")
    private fun partFileFor(feedId: String, episodeId: String): File = File(dir, "${feedId}_${episodeId}.part")

    suspend fun processQueued(onNotificationUpdate: suspend (title: String, pct: Int) -> Unit) =
        withContext(Dispatchers.IO) {
            while (true) {
                val queued = findQueuedEpisodes()
                if (queued.isEmpty()) break

                val total = queued.size
                for ((idx, ep) in queued.withIndex()) {
                    val prefs = repo.getFeedPrefs(ep.feedId)
                    val target = fileFor(ep.feedId, ep.id)
                    val part = partFileFor(ep.feedId, ep.id)

                    repo.updateDownloadState(ep.feedId, ep.id, DownloadState.DOWNLOADING, progress = 0f)
                    _progress.value = DownloadProgress(
                        activeCount = total - idx,
                        overallFraction = idx.toFloat() / total.toFloat(),
                        currentTitle = ep.title,
                    )
                    onNotificationUpdate(ep.title, (idx * 100) / total)

                    try {
                        val reqBuilder = Request.Builder()
                            .url(ep.mediaUrl)
                            .tag(dev.mandel.layer.pods.model.UserAgentMode::class.java, prefs.userAgent)

                        http.newCall(reqBuilder.build()).execute().use { resp ->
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
                                            repo.updateDownloadState(ep.feedId, ep.id, DownloadState.DOWNLOADING, progress = frac)
                                            _progress.value = DownloadProgress(
                                                activeCount = total - idx,
                                                overallFraction = ((idx + frac) / total).coerceIn(0f, 1f),
                                                currentTitle = ep.title,
                                            )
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
                            )
                            onDownloadComplete(ep.feedId, ep.id, target)
                            trimKeepCount(ep.feedId, prefs.keepCount)
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "download failed for ${ep.title}: ${t.message}")
                        runCatching { part.delete() }
                        repo.updateDownloadState(ep.feedId, ep.id, DownloadState.FAILED, progress = 0f)
                    }
                }
            }
            _progress.value = DownloadProgress()
        }

    private fun trimKeepCount(feedId: String, keepCount: Int) {
        val prefs = repo.getFeedPrefs(feedId)
        if (!prefs.autoDownload) return
        val downloaded = repo.getEpisodesForFeed(feedId, limit = 100)
            .filter { it.downloadState == DownloadState.DOWNLOADED }
        if (downloaded.size > keepCount) {
            val excess = downloaded.drop(keepCount)
            deleteDownloads(excess.map { it.feedId to it.id })
        }
    }

    private fun findQueuedEpisodes() = repo.getAllFeeds(includeArchived = true)
        .flatMap { repo.getEpisodesForFeed(it.id, limit = 200) }
        .filter { it.downloadState == DownloadState.QUEUED || it.downloadState == DownloadState.DOWNLOADING }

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
