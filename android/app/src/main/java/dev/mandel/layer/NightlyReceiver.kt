package dev.mandel.layer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.util.Calendar

/** Nightly Bluetooth window: both phones wake at 03:00 and sync if charging. */
object Nightly {
    const val ACTION = "dev.mandel.layer.NIGHTLY"
    private const val HOUR = 3

    fun schedule(ctx: Context) {
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, HOUR); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        val pi = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, NightlyReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        ctx.getSystemService(AlarmManager::class.java)
            .setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.timeInMillis, pi)
    }
}

const val SYNC_ACTION = "dev.mandel.layer.SYNC"

class NightlyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Layer.init(ctx)
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> if (Layer.hasDevice && Layer.joined) Nightly.schedule(ctx)
            // "Sync with woodear now", e.g. over adb or from an automation app.
            SYNC_ACTION -> if (Layer.joined) {
                val pending = goAsync()
                Thread { Layer.syncNow(); pending.finish() }.start()
            }
            Nightly.ACTION -> {
                Nightly.schedule(ctx)
                val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                if (plugged != 0) BtSyncService.start(ctx, 5 * 60_000L)
                else Layer.recordBt("nightly skipped: not charging")
            }
        }
    }
}
