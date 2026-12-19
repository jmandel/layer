package dev.mandel.layer.client

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors

/**
 * The one sync pattern for layer apps. Attach it to the activity:
 *
 *     session = LayerSession(this, listOf("totp.account", "totp.usage")) { reload() }
 *     lifecycle.addObserver(session)
 *     override fun dispatchTouchEvent(e) = super.dispatchTouchEvent(e).also { session.active() }
 *
 * While the activity is on screen the layer app pulls from woodear right away
 * and then every 15 s; touches renew that for another 2 minutes, so an app
 * left open untouched stops syncing. [onChange] runs on the main thread when
 * any of [colls] changed (another device's edit arrived, or any app wrote
 * them); the app reloads its data from the layer then. [onStatus] gets the
 * sync status on resume and after every sync attempt (for an offline line). Nothing runs while the
 * app is off screen: the layer app's own push-after-change and hourly sweep
 * cover that.
 */
class LayerSession(
    activity: Activity,
    private val colls: List<String>,
    private val onStatus: (LayerClient.SyncStatus) -> Unit = {},
    private val onChange: () -> Unit,
) : DefaultLifecycleObserver {
    private val app = activity.applicationContext
    private val client = LayerClient(activity)
    private val cr = activity.applicationContext.contentResolver
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "layer-session") }
    @Volatile private var lastRenew = 0L
    @Volatile private var onScreen = false
    @Volatile private var available = false

    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            if (available) this@LayerSession.onChange()
        }
    }

    private val statusObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            if (!available) return
            io.execute {
                if (!available) return@execute
                runCatching { client.status() }.onSuccess { st -> main.post { if (onScreen) onStatus(st) } }
            }
        }
    }

    // Lends this app's network access to the layer process while on screen
    // (Android 17 blocks background processes' network; see WatchService).
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
        override fun onServiceDisconnected(name: ComponentName?) {}
    }
    private var bound = false
    private var observersRegistered = false

    private val startWatch = Runnable {
        io.execute {
            if (onScreen && available) runCatching { client.watch(LEASE_MS, syncNow = true) }
        }
    }

    override fun onResume(owner: LifecycleOwner) {
        onScreen = true
        lastRenew = System.currentTimeMillis()
        io.execute {
            if (!onScreen) return@execute
            val nowAvail = LayerClient.isAvailable(app)
            available = nowAvail
            if (!nowAvail) {
                detachLocked()
                return@execute
            }
            if (!bound) {
                bound = runCatching {
                    app.bindService(
                        Intent().setClassName(LayerClient.LAYER_PACKAGE, "dev.mandel.layer.WatchService"),
                        conn,
                        Context.BIND_AUTO_CREATE or Context.BIND_INCLUDE_CAPABILITIES,
                    )
                }.getOrDefault(false)
            }
            if (!observersRegistered) {
                for (c in colls) runCatching { cr.registerContentObserver(LayerClient.uri(c), false, observer) }
                runCatching { cr.registerContentObserver(LayerClient.uri("_sync"), false, statusObserver) }
                observersRegistered = true
            }
            runCatching { client.status() }.onSuccess { st ->
                main.post { if (onScreen) onStatus(st) }
            }
            // Give the activity's initial local reads a brief head start before triggering
            // a network sync (which holds the Go Node lock in LayerProvider).
            main.removeCallbacks(startWatch)
            main.postDelayed(startWatch, WATCH_DELAY_MS)
        }
    }

    override fun onPause(owner: LifecycleOwner) {
        onScreen = false
        main.removeCallbacks(startWatch)
        io.execute {
            val wasAvail = available
            detachLocked()
            if (wasAvail) runCatching { client.unwatch() }
        }
    }

    private fun detachLocked() {
        if (bound) {
            runCatching { app.unbindService(conn) }
            bound = false
        }
        if (observersRegistered) {
            runCatching { cr.unregisterContentObserver(observer) }
            runCatching { cr.unregisterContentObserver(statusObserver) }
            observersRegistered = false
        }
    }

    /** Call on user activity (touches); renews the on-screen sync at most every 30 s. */
    fun active() {
        if (!onScreen || !available) return
        val now = System.currentTimeMillis()
        if (now - lastRenew < RENEW_EVERY_MS) return
        lastRenew = now
        io.execute {
            if (onScreen && available) runCatching { client.watch(LEASE_MS, syncNow = false) }
        }
    }

    companion object {
        const val LEASE_MS = 120_000L
        private const val RENEW_EVERY_MS = 30_000L
        private const val WATCH_DELAY_MS = 400L
    }
}
