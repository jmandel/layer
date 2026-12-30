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
import android.net.NetworkRequest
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

    private data class ShownNotification(
        val title: String,
        val text: String,
        val expiresAtMs: Long,
    )

    private val main = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var session: Session? = null
    private var lastStartId = 0
    private var expiryJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var vpnCallback: ConnectivityManager.NetworkCallback? = null
    private var shown: ShownNotification? = null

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
            RemoteDoorController.onServiceStopped(
                this,
                "Android didn't allow remote access to start. Open Layer and try again.",
                DoorClosedReason.ERROR,
            )
            shutdown()
            return START_NOT_STICKY
        }
        val cur = RemoteDoorController.state.value
        if (!cur.doorOpen || !cur.helperReady) {
            if (cur.doorOpen) {
                RemoteDoorController.onHelperStopped(this)
            }
            shutdown()
            return START_NOT_STICKY
        }
        live = this // only now: stopping before startForeground would crash the app
        if (session == null) openSession()
        scheduleExpiry()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Stopped by Android rather than by us: the door must not look open.
        if (session != null) {
            RemoteDoorController.onServiceStopped(this, "Android stopped remote access.", DoorClosedReason.ERROR)
        }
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
            // Strict ON invariant: verify the uid 2000 helper answers before dialing any outbound tunnel.
            if (HelperBootstrap.pingConfirmed(app) == null) {
                main.post {
                    if (session !== s) return@post
                    RemoteDoorController.onHelperStopped(this)
                    shutdown()
                }
                return@thread
            }
            val failure = runCatching { runTunnel(app, s) }.exceptionOrNull()
            main.post {
                if (session !== s) return@post
                if (failure != null) Log.w(TAG, "tunnel ended", failure)
                val st = RemoteDoorController.state.value
                if (st.doorOpen) {
                    val expired = st.isExpired(System.currentTimeMillis())
                    RemoteDoorController.onServiceStopped(
                        this,
                        if (expired) TIME_UP else "Remote access stopped: ${failure?.message ?: "the connection ended"}",
                        if (expired) DoorClosedReason.EXPIRED else DoorClosedReason.ERROR,
                    )
                }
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
                HelperBootstrap.currentEndpoint(app)?.let { it.port to it.token }
            },
            checkHelperAlive = { HelperBootstrap.pingConfirmed(app) != null },
            expiresAtMs = { RemoteDoorController.state.value.expiresAtMs },
            // Checked again for every request, so nothing runs after the deadline even if the alarm is late.
            isDoorStillOpen = {
                val st = RemoteDoorController.state.value
                !s.closed && st.doorOpen && st.helperReady && !st.isExpired(System.currentTimeMillis())
            },
            onTunnelStatus = { if (!s.closed) RemoteDoorController.onServiceTunnelStatus(app, it) },
            onActivity = { summary, active -> if (!s.closed) RemoteDoorController.onServiceActivity(summary, active) },
            onHelperDead = { if (!s.closed) RemoteDoorController.onHelperStopped(app) },
        )
        s.tunnel = tunnel
        if (s.closed) tunnel.stop()
        tunnel.runLoop()
    }

    /**
     * Watches both the default network (Wi-Fi <-> 5G) AND the VPN transport (Tailscale
     * toggled off/on or re-establishing). Any transition immediately wakes backoff,
     * aborts a wedged connect(), or probes an established socket for half-open zombies.
     */
    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java)
        RemoteDoorController.updateVpnActive(isVpnActive(this))

        if (networkCallback == null) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                private var last: String? = null
                private var seen = false

                override fun onAvailable(network: Network) {
                    RemoteDoorController.updateVpnActive(isVpnActive(this@RemoteDoorService))
                    RemoteDoorController.updateWifiConnected(HelperBootstrap.hasWifi(this@RemoteDoorService))
                    if (seen) session?.tunnel?.reconnectNow(resetBackoff = true)
                    seen = true
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    RemoteDoorController.updateVpnActive(hasVpn || isVpnActive(this@RemoteDoorService))
                    RemoteDoorController.updateWifiConnected(HelperBootstrap.hasWifi(this@RemoteDoorService))
                    val now = "$network vpn=$hasVpn wifi=${caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)}" +
                        " cell=${caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)}"
                    if (now == last) return
                    last = now
                    if (seen) session?.tunnel?.reconnectNow(resetBackoff = true)
                    seen = true
                }

                override fun onLost(network: Network) {
                    last = null
                    RemoteDoorController.updateVpnActive(isVpnActive(this@RemoteDoorService))
                    RemoteDoorController.updateWifiConnected(HelperBootstrap.hasWifi(this@RemoteDoorService))
                    session?.tunnel?.reconnectNow(resetBackoff = true)
                }
            }
            runCatching {
                cm.registerDefaultNetworkCallback(cb, main)
                networkCallback = cb
            }.onFailure { Log.w(TAG, "no network callback; relying on reconnect backoff", it) }
        }

        if (vpnCallback == null) {
            val vcb = object : ConnectivityManager.NetworkCallback() {
                private var seenVpn = false

                override fun onAvailable(network: Network) {
                    RemoteDoorController.updateVpnActive(true)
                    if (seenVpn) session?.tunnel?.reconnectNow(resetBackoff = true)
                    seenVpn = true
                }

                override fun onLost(network: Network) {
                    RemoteDoorController.updateVpnActive(isVpnActive(this@RemoteDoorService))
                    seenVpn = true
                    session?.tunnel?.reconnectNow(resetBackoff = true)
                }
            }
            runCatching {
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.registerNetworkCallback(req, vcb, main)
                vpnCallback = vcb
            }.onFailure { Log.w(TAG, "no VPN callback", it) }
        }
    }

    // ---- time limit ----

    private fun scheduleExpiry() {
        val alarms = getSystemService(AlarmManager::class.java)
        alarms.cancel(expiryAlarm)
        expiryJob?.cancel()
        expiryJob = null

        val exp = RemoteDoorController.state.value.expiresAtMs
        if (exp > 0L) {
            alarms.setExact(AlarmManager.RTC_WAKEUP, exp, "remote-door-expiry", expiryAlarm, main)
            expiryJob = scope.launch {
                val left = (exp - System.currentTimeMillis()).coerceAtLeast(1L)
                delay(left)
                checkTime()
            }
        }
        if (session != null) showNotification()
    }

    /** False once the door is closed, closing it if its time is up. */
    private fun checkTime(): Boolean {
        if (session == null) return false
        if (!RemoteDoorController.state.value.isExpired(System.currentTimeMillis())) return true
        RemoteDoorController.onServiceStopped(this, TIME_UP, DoorClosedReason.EXPIRED)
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

    private fun content(s: DoorSnapshot): ShownNotification =
        ShownNotification(
            title = DoorLabels.notificationTitle(s),
            text = DoorLabels.notificationText(s),
            expiresAtMs = s.expiresAtMs,
        )

    private fun buildNotification(spec: ShownNotification): Notification {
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
        val timed = spec.expiresAtMs > 0L
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_qs_remote_door)
            .setContentTitle(spec.title)
            .setContentText(spec.text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(timed)
            .apply {
                if (timed) {
                    setWhen(spec.expiresAtMs)
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                } else {
                    setUsesChronometer(false)
                }
            }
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
        expiryJob?.cancel()
        expiryJob = null
        getSystemService(AlarmManager::class.java).cancel(expiryAlarm)
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        vpnCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) }
        }
        vpnCallback = null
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
        private const val AUTO_CLOSED_NOTIFICATION_ID = 42
        private const val TIME_UP = "Time's up. Remote access turned off."

        /** The running instance (same process), so stopping never has to start a service. */
        @Volatile private var live: RemoteDoorService? = null

        /** The controller has already recorded [duration] and the deadline; the extra is for logs and dumpsys. */
        fun start(ctx: Context, duration: DoorDuration) {
            val i = Intent(ctx, RemoteDoorService::class.java).setAction(ACTION_START).putExtra(EXTRA_DURATION, duration.id)
            runCatching { ctx.startForegroundService(i) }.onFailure {
                Log.w(TAG, "start refused", it)
                RemoteDoorController.onServiceStopped(
                    ctx,
                    "Android didn't allow remote access to start. Open Layer and try again.",
                    DoorClosedReason.ERROR,
                )
            }
        }

        /**
         * Posts a calm, non-ongoing, dismissible notification explaining that remote access
         * automatically turned off because the local uid 2000 helper stopped.
         */
        fun postAutoClosedNotification(ctx: Context, closedAtMs: Long) {
            val app = ctx.applicationContext
            runCatching {
                val nm = app.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, DoorLabels.TITLE, NotificationManager.IMPORTANCE_LOW),
                )
                val open = PendingIntent.getActivity(
                    app,
                    1,
                    RemoteDoorActivity.intent(app),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val n = Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_qs_remote_door)
                    .setContentTitle(DoorLabels.AUTO_CLOSED_TITLE)
                    .setContentText(DoorLabels.AUTO_CLOSED_TEXT)
                    .setStyle(Notification.BigTextStyle().bigText(DoorLabels.AUTO_CLOSED_TEXT))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOngoing(false)
                    .setShowWhen(true)
                    .setWhen(closedAtMs)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .build()
                nm.notify(AUTO_CLOSED_NOTIFICATION_ID, n)
            }.onFailure { Log.w(TAG, "auto-closed notification skipped", it) }
        }

        fun cancelAutoClosedNotification(ctx: Context) {
            runCatching {
                ctx.applicationContext.getSystemService(NotificationManager::class.java)
                    .cancel(AUTO_CLOSED_NOTIFICATION_ID)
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
                it.scheduleExpiry()
                it.session?.tunnel?.notifyStatusChanged()
            }
        }

        fun notifyStatusChanged(helperReadyOverride: Boolean? = null) = onMain {
            it.session?.tunnel?.notifyStatusChanged(helperReadyOverride)
        }

        /** Immediately retries a stalled connect/backoff or probes an active socket for staleness. */
        fun reconnectNow() = onMain {
            it.session?.tunnel?.reconnectNow(resetBackoff = true)
        }

        fun isVpnActive(ctx: Context): Boolean = runCatching {
            val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)

        private fun onMain(action: (RemoteDoorService) -> Unit) {
            val s = live ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) action(s) else s.main.post { if (live === s) action(s) }
        }
    }
}
