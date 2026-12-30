package dev.mandel.layer

import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Nightly Bluetooth sync window scheduled via Doze-friendly WorkManager while
 * charging (never via AlarmManager exact alarms).
 */
object Nightly {
    const val ACTION = "dev.mandel.layer.NIGHTLY"
    internal const val WORK_NAME = "nightly_bt_sync"
    internal val WORK_POLICY = ExistingPeriodicWorkPolicy.UPDATE
    internal const val NIGHTLY_DURATION_MS = 5 * 60_000L

    internal fun buildPeriodicRequest(): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<NightlyBtWorker>(24, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(true)
                    .setRequiresBatteryNotLow(true)
                    .build(),
            )
            .build()

    /** Cancels any legacy 03:00 exact alarm left behind by older installs. */
    fun cancelLegacyAlarm(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx,
            0,
            Intent(ctx, NightlyReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        ) ?: return
        am.cancel(pi)
        pi.cancel()
    }

    internal fun schedule(
        cancelLegacyAlarm: () -> Unit,
        enqueuePeriodic: (String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest) -> Unit,
    ) {
        cancelLegacyAlarm()
        enqueuePeriodic(WORK_NAME, WORK_POLICY, buildPeriodicRequest())
    }

    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        schedule(
            cancelLegacyAlarm = { cancelLegacyAlarm(ctx) },
            enqueuePeriodic = { name, policy, req -> wm.enqueueUniquePeriodicWork(name, policy, req) },
        )
    }
}

internal suspend fun runNightlyBtSync(
    hasDevice: () -> Boolean,
    joined: () -> Boolean,
    isPlugged: () -> Boolean,
    tryPromoteForeground: suspend () -> Unit,
    runSync: suspend () -> Unit,
    recordBt: (String) -> Unit,
): ListenableWorker.Result {
    if (!hasDevice() || !joined()) return ListenableWorker.Result.success()
    if (!isPlugged()) {
        recordBt("nightly skipped: not charging")
        return ListenableWorker.Result.success()
    }
    // Best-effort foreground promotion inside WorkManager; Android 12+ commonly
    // refuses background FGS starts, in which case we fall back smoothly to
    // executing Bluetooth sync directly in the worker's execution window.
    try {
        tryPromoteForeground()
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        // Includes ForegroundServiceStartNotAllowedException on Android 12+.
    } catch (_: SecurityException) {
    }
    try {
        runSync()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        recordBt("nightly error: ${e.message}")
    }
    return ListenableWorker.Result.success()
}

class NightlyBtWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Layer.init(applicationContext)
        return runNightlyBtSync(
            hasDevice = { Layer.hasDevice },
            joined = { Layer.joined },
            isPlugged = {
                val battery = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            },
            tryPromoteForeground = {
                val info = ForegroundInfo(
                    BtSyncService.NOTIFICATION_ID,
                    BtSyncService.createNotification(applicationContext),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
                try {
                    setForeground(info)
                } catch (e: Throwable) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                        // Expected when triggered from background on Android 12+; fall back to worker execution.
                    } else if (e is IllegalStateException || e is SecurityException) {
                        // Fall back to worker execution.
                    } else {
                        throw e
                    }
                }
            },
            runSync = {
                withContext(Dispatchers.IO) {
                    BtSyncService.runSyncWindow(applicationContext, Nightly.NIGHTLY_DURATION_MS)
                }
            },
            recordBt = Layer::recordBt,
        )
    }
}

const val SYNC_ACTION = "dev.mandel.layer.SYNC"

class NightlyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Layer.init(ctx)
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                Nightly.cancelLegacyAlarm(ctx)
                if (Layer.hasDevice && Layer.joined) Nightly.schedule(ctx)
                if (dev.mandel.layer.remote.HelperBootstrap.isPaired(ctx) &&
                    dev.mandel.layer.remote.HelperSupervisor.isAutoStartEnabled(ctx)
                ) {
                    dev.mandel.layer.remote.HelperSupervisor.scheduleWifiReconcile(ctx)
                    dev.mandel.layer.remote.HelperSupervisor.requestSilentStart(ctx, reason = "boot_completed")
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val pending = goAsync()
                dev.mandel.layer.remote.RemoteDoorController.resumeAfterUpdate(ctx) { pending.finish() }
            }
            // "Sync with woodear now", e.g. over adb or from an automation app.
            SYNC_ACTION -> if (Layer.joined) {
                val pending = goAsync()
                Thread { Layer.syncNow(); pending.finish() }.start()
            }
            // Legacy exact alarm action: cancel it and migrate to charging-only WorkManager.
            Nightly.ACTION -> {
                Nightly.cancelLegacyAlarm(ctx)
                if (Layer.hasDevice && Layer.joined) Nightly.schedule(ctx)
            }
        }
    }
}
