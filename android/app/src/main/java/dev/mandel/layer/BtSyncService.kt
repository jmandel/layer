package dev.mandel.layer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.thread

/** Runs one Bluetooth sync window in the foreground (Android requires it). */
class BtSyncService : Service() {
    companion object {
        const val EXTRA_DURATION = "durationMs"

        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running.asStateFlow()

        fun start(ctx: Context, durationMs: Long) {
            ctx.startForegroundService(Intent(ctx, BtSyncService::class.java).putExtra(EXTRA_DURATION, durationMs))
        }
    }

    @Volatile private var active = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bt", "Phone sync", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "bt")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Syncing with other phone")
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!active) {
            active = true
            _running.value = true
            val duration = intent?.getLongExtra(EXTRA_DURATION, 120_000) ?: 120_000
            thread(name = "bt-sync") {
                val r = runCatching { BtSync.run(this, duration) }.getOrElse { "error: ${it.message}" }
                Layer.recordBt(r)
                active = false
                _running.value = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
