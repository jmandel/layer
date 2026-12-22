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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Runs one foreground Bluetooth sync window for manual "Sync now" triggers.
 * Background nightly syncs execute directly inside [NightlyBtWorker] via
 * [runSyncWindow] so Android 12+ background foreground-service restrictions
 * never block them.
 */
class BtSyncService : Service() {
    companion object {
        const val EXTRA_DURATION = "durationMs"
        internal const val NOTIFICATION_ID = 1
        internal const val CHANNEL_ID = "bt"

        private val inFlight = AtomicBoolean(false)
        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running.asStateFlow()

        fun start(ctx: Context, durationMs: Long) {
            ctx.startForegroundService(Intent(ctx, BtSyncService::class.java).putExtra(EXTRA_DURATION, durationMs))
        }

        internal fun createNotification(ctx: Context): Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Phone sync", NotificationManager.IMPORTANCE_LOW))
            return Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Syncing with other phone")
                .build()
        }

        /**
         * Executes one Bluetooth sync window synchronously if none is already active.
         * Returns the recorded status string, or null if a sync was already running.
         */
        internal fun runSyncWindow(ctx: Context, durationMs: Long): String? {
            if (!inFlight.compareAndSet(false, true)) return null
            _running.value = true
            return try {
                val r = runCatching { BtSync.run(ctx, durationMs) }.getOrElse { "error: ${it.message}" }
                Layer.recordBt(r)
                r
            } finally {
                _running.value = false
                inFlight.set(false)
            }
        }
    }

    @Volatile private var serviceActive = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, createNotification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!inFlight.compareAndSet(false, true)) {
            if (!serviceActive) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        serviceActive = true
        _running.value = true
        val duration = intent?.getLongExtra(EXTRA_DURATION, 120_000) ?: 120_000
        thread(name = "bt-sync") {
            try {
                val r = runCatching { BtSync.run(this, duration) }.getOrElse { "error: ${it.message}" }
                Layer.recordBt(r)
            } finally {
                serviceActive = false
                _running.value = false
                inFlight.set(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
