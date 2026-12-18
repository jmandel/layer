package dev.mandel.layer.remote

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import dev.mandel.layer.Layer
import dev.mandel.layer.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

private const val TAG = "RemoteDoorService"

/**
 * Keeps the door open: runs the outbound tunnel, closes it when the time is up,
 * and shows the persistent notification with its Stop button.
 *
 * Runs only while [DoorSnapshot.doorOpen]; that lives in memory, so if Android
 * kills the process the door stays closed until the owner opens it again.
 * Everything except the tunnel thread happens on the main thread.
 */
class RemoteDoorService : Service() {
    /** One open door. Callbacks from an earlier session's dying thread are ignored. */
    private class Session {
        @Volatile var tunnel: RemoteDoorTunnel? = null
        @Volatile var closed = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var session: Session? = null
    private var lastStartId = 0
    private var ticker: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var shown: Pair<String, String>? = null

    /** Wakes the phone at the deadline; the ticker alone would pause with the CPU. */
    private val expiryAlarm = AlarmManager.OnAlarmListener { checkTime() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            // At most two updates a second, however fast commands come and go.
            RemoteDoorController.state.collect {
                if (session != null) showNotification()
                delay(500)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_STOP) {
            RemoteDoorController.disableDoor(this)
            shutdown()
            return START_NOT_STICKY
        }
        // Always go to the foreground first: Android requires it even if the door was closed meanwhile.
        if (!enterForeground()) {
            RemoteDoorController.onServiceStopped(this, "Android didn't allow remote access to start. Open Layer and try again.")
            shutdown()
            return START_NOT_STICKY
        }
        if (!RemoteDoorController.state.value.doorOpen) {
            shutdown()
            return START_NOT_STICKY
        }
        live = this // only now: stopping before startForeground would crash the app
        if (session == null) openSession()
        restartTicker()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Stopped by Android rather than by us: the door must not look open.
        if (session != null) RemoteDoorController.onServiceStopped(this, "Android stopped remote access.")
        release()
        scope.cancel()
        super.onDestroy()
    }

    // ---- tunnel ----

    private fun openSession() {
        val s = Session()
        session = s
        registerNetworkCallback()
        val app = applicationContext
        thread(name = "remote-door-tunnel") {
            val failure = runCatching { runTunnel(app, s) }.exceptionOrNull()
            main.post {
                if (session !== s) return@post
                if (failure != null) Log.w(TAG, "tunnel ended", failure)
                val expired = RemoteDoorController.state.value.isExpired(System.currentTimeMillis())
                RemoteDoorController.onServiceStopped(
                    this,
                    if (expired) TIME_UP else "Remote access stopped: ${failure?.message ?: "the connection ended"}",
                )
                shutdown()
            }
        }
    }

    /** Blocks until the door closes. Reads the device key, so never on the main thread. */
    private fun runTunnel(app: Context, s: Session) {
        val peers = Layer.peers.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        check(peers.isNotEmpty()) { "Layer has no address for woodear" }
        val tunnel = RemoteDoorTunnel(
            peerUrls = peers,
            deviceId = Layer.deviceId(),
            signRequest = { method, target, whenMs -> Layer.node().signRequest(method, target, whenMs, ByteArray(0)) },
            helperEndpoint = {
                HelperBootstrap.savedPort(app).takeIf { it > 0 }?.let { it to HelperBootstrap.token(app) }
            },
            checkHelperAlive = { HelperBootstrap.ping(app) != null },
            expiresAtMs = { RemoteDoorController.state.value.expiresAtMs },
            // Checked again for every request, so nothing runs after the deadline even if the alarm is late.
            isDoorStillOpen = {
                val st = RemoteDoorController.state.value
                !s.closed && st.doorOpen && !st.isExpired(System.currentTimeMillis())
            },
            onTunnelStatus = { if (!s.closed) RemoteDoorController.onServiceTunnelStatus(app, it) },
            onActivity = { summary, active -> if (!s.closed) RemoteDoorController.onServiceActivity(summary, active) },
            onHelperStatusChanged = { ready ->
                if (!s.closed) {
                    if (!ready) RemoteDoorController.onServiceHelperUnreachable(app)
                    RemoteDoorController.refreshHelperStatus(app) // one failed connect may be a blip
                }
            },
        )
        s.tunnel = tunnel
        if (s.closed) tunnel.stop()
        tunnel.runLoop()
    }

    /**
     * Wi-Fi to 5G and back. Over Tailscale the default network is the VPN and
     * doesn't change, but its transports follow the network underneath, so watch
     * those too.
     */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var last: String? = null
            private var seen = false

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val now = "$network wifi=${caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)}" +
                    " cell=${caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)}"
                if (now == last) return
                last = now
                if (seen) session?.tunnel?.notifyNetworkChanged()
                seen = true
            }

            override fun onLost(network: Network) {
                last = null
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb, main)
            networkCallback = cb
        }.onFailure { Log.w(TAG, "no network callback; relying on reconnect backoff", it) }
    }

    // ---- time limit ----

    private fun restartTicker() {
        val alarms = getSystemService(AlarmManager::class.java)
        alarms.cancel(expiryAlarm)
        val exp = RemoteDoorController.state.value.expiresAtMs
        if (exp > 0L) alarms.setExact(AlarmManager.RTC_WAKEUP, exp, "remote-door-expiry", expiryAlarm, main)

        ticker?.cancel()
        ticker = scope.launch {
            while (checkTime()) {
                showNotification()
                val left = RemoteDoorController.state.value.remainingMs(System.currentTimeMillis())
                val step = if (left != null && left < 120_000L) 5_000L else 15_000L
                delay(if (left != null) step.coerceAtMost(left.coerceAtLeast(1L)) else step)
            }
        }
    }

    /** False once the door is closed, closing it if its time is up. */
    private fun checkTime(): Boolean {
        if (session == null) return false
        if (!RemoteDoorController.state.value.isExpired(System.currentTimeMillis())) return true
        RemoteDoorController.onServiceStopped(this, TIME_UP)
        shutdown()
        return false
    }

    // ---- notification ----

    private fun enterForeground(): Boolean = runCatching {
        val s = RemoteDoorController.state.value
        val n = buildNotification(content(s).also { shown = it })
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        startForeground(NOTIFICATION_ID, n, type)
    }.onFailure { Log.w(TAG, "startForeground refused", it) }.isSuccess

    private fun showNotification() {
        val next = content(RemoteDoorController.state.value)
        if (next == shown) return
        shown = next
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(next))
    }

    private fun content(s: DoorSnapshot): Pair<String, String> {
        val now = System.currentTimeMillis()
        return DoorLabels.notificationTitle(s, now) to DoorLabels.notificationText(s, now)
    }

    private fun buildNotification(content: Pair<String, String>): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, DoorLabels.TITLE, NotificationManager.IMPORTANCE_LOW),
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, RemoteDoorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this, 0, RemoteDoorActivity.intent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_qs_remote_door)
            .setContentTitle(content.first)
            .setContentText(content.second)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.pl_door_stop), "Stop", stop).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    // ---- stopping ----

    private fun shutdown() {
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId) // by id, so a start already on its way still gets through
    }

    private fun release() {
        if (live === this) live = null
        ticker?.cancel()
        ticker = null
        getSystemService(AlarmManager::class.java).cancel(expiryAlarm)
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        session?.let { s ->
            s.closed = true
            // Closing a socket can block (TLS), so not on the main thread.
            s.tunnel?.let { t -> thread(name = "remote-door-close") { t.stop() } }
        }
        session = null
    }

    companion object {
        private const val ACTION_START = "dev.mandel.layer.remote.START"
        private const val ACTION_STOP = "dev.mandel.layer.remote.STOP"
        private const val EXTRA_DURATION = "duration"
        private const val CHANNEL = "remote_door"
        private const val NOTIFICATION_ID = 41
        private const val TIME_UP = "Time's up. Remote access turned off."

        /** The running instance (same process), so stopping never has to start a service. */
        @Volatile private var live: RemoteDoorService? = null

        /** The controller has already recorded [duration] and the deadline; the extra is for logs and dumpsys. */
        fun start(ctx: Context, duration: DoorDuration) {
            val i = Intent(ctx, RemoteDoorService::class.java).setAction(ACTION_START).putExtra(EXTRA_DURATION, duration.id)
            runCatching { ctx.startForegroundService(i) }.onFailure {
                Log.w(TAG, "start refused", it)
                RemoteDoorController.onServiceStopped(ctx, "Android didn't allow remote access to start. Open Layer and try again.")
            }
        }

        /**
         * If the service is still starting, there is no instance yet: it finds the
         * door closed in onStartCommand and stops itself. (stopService at that
         * moment would crash the app for never reaching the foreground.)
         */
        fun stop(ctx: Context) = onMain { it.shutdown() }

        fun updateDuration(ctx: Context, duration: DoorDuration) = onMain {
            if (it.session != null) {
                it.restartTicker()
                it.session?.tunnel?.notifyStatusChanged()
            }
        }

        fun notifyStatusChanged(helperReadyOverride: Boolean? = null) = onMain {
            it.session?.tunnel?.notifyStatusChanged(helperReadyOverride)
        }

        private fun onMain(action: (RemoteDoorService) -> Unit) {
            val s = live ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) action(s) else s.main.post { if (live === s) action(s) }
        }
    }
}
