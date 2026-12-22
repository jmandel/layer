package dev.mandel.layer.inference

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.mandel.layer.inference.ui.AiModelsActivity
import kotlinx.coroutines.CancellationException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Foreground [CoroutineWorker] that downloads, resumes, verifies, and atomically installs
 * pinned local models so downloads survive backgrounding and activity teardown.
 *
 * Uses `FOREGROUND_SERVICE_TYPE_DATA_SYNC` and catches [ForegroundServiceStartNotAllowedException]
 * (and related platform FGS exceptions) gracefully so work still executes if started while
 * backgrounded.
 */
class ModelDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val modelId = inputData.getString(KEY_MODEL_ID)?.takeIf { it.isNotBlank() }
            ?: return Result.failure()
        val spec = ModelCatalog.byId(modelId) ?: return Result.failure()
        if (isStopped) return Result.success()

        ensureChannel(applicationContext)
        val notifId = notificationIdFor(modelId)
        val initialBytes = ModelDownloader.currentStagedBytes(applicationContext, spec)
        val initialNotif = buildNotification(
            context = applicationContext,
            label = spec.label,
            status = ModelDownloader.STATUS_DOWNLOADING,
            bytesDownloaded = initialBytes,
            totalBytes = spec.expectedBytes,
        )
        val foregroundInfo = ForegroundInfo(
            notifId,
            initialNotif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        val promotedToForeground = promoteToForegroundSafely(
            setForegroundFn = { info -> setForeground(info) },
            info = foregroundInfo,
        )

        var lastNotifMs = System.currentTimeMillis()
        val nm = applicationContext.getSystemService(NotificationManager::class.java)

        return try {
            val ok = ModelDownloader.executeWorkerDownload(
                context = applicationContext,
                modelId = modelId,
                isWorkerStopped = { isStopped },
                onProgressRecord = { rec ->
                    if (!promotedToForeground || nm == null) return@executeWorkerDownload
                    val now = System.currentTimeMillis()
                    if (now - lastNotifMs >= NOTIF_UPDATE_INTERVAL_MS ||
                        rec.status == ModelDownloader.STATUS_VERIFYING
                    ) {
                        lastNotifMs = now
                        runCatching {
                            nm.notify(
                                notifId,
                                buildNotification(
                                    context = applicationContext,
                                    label = spec.label,
                                    status = rec.status,
                                    bytesDownloaded = rec.bytesDownloaded,
                                    totalBytes = rec.totalBytes,
                                ),
                            )
                        }
                    }
                },
            )
            if (ok) Result.success() else Result.failure()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "ModelDownloadWorker failed for $modelId", t)
            Result.failure()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val modelId = inputData.getString(KEY_MODEL_ID).orEmpty()
        val spec = ModelCatalog.byId(modelId)
        ensureChannel(applicationContext)
        val notif = buildNotification(
            context = applicationContext,
            label = spec?.label ?: "Local model",
            status = ModelDownloader.STATUS_DOWNLOADING,
            bytesDownloaded = if (spec != null) ModelDownloader.currentStagedBytes(applicationContext, spec) else 0L,
            totalBytes = spec?.expectedBytes ?: 0L,
        )
        return ForegroundInfo(
            notificationIdFor(modelId),
            notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    companion object {
        private const val TAG = "LayerModelDlWorker"
        const val KEY_MODEL_ID = "model_id"
        private const val CHANNEL_ID = "layer_model_downloads"
        private const val NOTIF_ID_BASE = 41_000
        private const val NOTIF_UPDATE_INTERVAL_MS = 1_000L

        fun workName(modelId: String): String = "layer_model_download_$modelId"

        fun notificationIdFor(modelId: String): Int =
            NOTIF_ID_BASE + (abs(modelId.hashCode()) % 1_000)

        fun enqueue(context: Context, modelId: String) {
            val req = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setInputData(Data.Builder().putString(KEY_MODEL_ID, modelId).build())
                .addTag(workName(modelId))
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(workName(modelId), ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(context: Context, modelId: String) {
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .cancelUniqueWork(workName(modelId))
                    .result
                    .get(2, TimeUnit.SECONDS)
            }
        }

        fun isWorkActive(context: Context, modelId: String): Boolean = runCatching {
            val infos = WorkManager.getInstance(context.applicationContext)
                .getWorkInfosForUniqueWork(workName(modelId))
                .get(2, TimeUnit.SECONDS)
            infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        }.getOrDefault(false)

        /**
         * Promotes a worker to foreground while gracefully catching Android 12+
         * [ForegroundServiceStartNotAllowedException] (and platform [IllegalStateException] /
         * [SecurityException]) so downloads continue running in WorkManager instead of crashing.
         */
        internal suspend fun promoteToForegroundSafely(
            setForegroundFn: suspend (ForegroundInfo) -> Unit,
            info: ForegroundInfo,
        ): Boolean = try {
            setForegroundFn(info)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val isExpectedFgsRefusal = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                t is ForegroundServiceStartNotAllowedException) ||
                t is IllegalStateException ||
                t is SecurityException
            if (isExpectedFgsRefusal) {
                Log.w(TAG, "Foreground service promotion unavailable; continuing in WorkManager", t)
                false
            } else {
                throw t
            }
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Model downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Progress while downloading on-device AI models."
            }
            nm.createNotificationChannel(channel)
        }

        private fun buildNotification(
            context: Context,
            label: String,
            status: String,
            bytesDownloaded: Long,
            totalBytes: Long,
        ): Notification {
            val openIntent = Intent(context, AiModelsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context,
                label.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val isVerifying = status == ModelDownloader.STATUS_VERIFYING
            val title = if (isVerifying) "Verifying $label" else "Downloading $label"
            val pct = if (totalBytes > 0L) {
                ((bytesDownloaded.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt()
            } else {
                0
            }
            val text = if (totalBytes > 0L) {
                "${formatSize(bytesDownloaded.coerceAtMost(totalBytes))} / ${formatSize(totalBytes)} ($pct%)"
            } else {
                "Preparing download…"
            }
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, totalBytes <= 0L)
                .setContentIntent(pending)
                .build()
        }

        private fun formatSize(bytes: Long): String = if (bytes >= 1024L * 1024L * 1024L) {
            String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        } else {
            String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
