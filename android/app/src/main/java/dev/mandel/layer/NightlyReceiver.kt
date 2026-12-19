package dev.mandel.layer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Nightly Bluetooth sync window scheduled via Doze-friendly WorkManager while
 * charging (never via AlarmManager exact alarms).
 */
object Nightly {
    const val ACTION = "dev.mandel.layer.NIGHTLY"
    internal const val WORK_NAME = "nightly_bt_sync"
    internal val WORK_POLICY = ExistingPeriodicWorkPolicy.UPDATE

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

class NightlyBtWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        Layer.init(applicationContext)
        if (!Layer.hasDevice || !Layer.joined) return Result.success()
        val battery = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        if (plugged != 0) {
            runCatching { BtSyncService.start(applicationContext, 5 * 60_000L) }
                .onFailure { Layer.recordBt("nightly error: ${it.message}") }
        } else {
            Layer.recordBt("nightly skipped: not charging")
        }
        return Result.success()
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
