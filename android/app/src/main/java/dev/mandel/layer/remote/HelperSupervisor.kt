package dev.mandel.layer.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "LayerHelperSupervisor"

/** Pure decision logic for silent auto-start eligibility, tested directly on the JVM. */
internal object HelperSupervisorPolicy {
    const val SILENT_COOLDOWN_MS = 15_000L

    fun shouldAttemptSilentStart(
        paired: Boolean,
        autoStartEnabled: Boolean,
        wifiConnected: Boolean,
        nowMs: Long,
        lastAttemptMs: Long,
        bypassCooldown: Boolean,
    ): Boolean {
        if (!paired || !autoStartEnabled || !wifiConnected) return false
        if (!bypassCooldown && lastAttemptMs > 0L && (nowMs - lastAttemptMs) < SILENT_COOLDOWN_MS) return false
        return true
    }

    fun shouldRetryWorker(kind: BootstrapFailureKind?, attemptCount: Int): Boolean {
        if (attemptCount >= 3) return false
        return kind == BootstrapFailureKind.WIRELESS_DEBUGGING_UNAVAILABLE ||
            kind == BootstrapFailureKind.NO_WIFI
    }
}

/**
 * Single serialized coordinator for the local uid 2000 helper lifecycle.
 *
 * Security & correctness invariants:
 * - ALL helper mutations (manual start, silent auto-start, upgrade, explicit stop) run on one
 *   serialized executor guarded by a monotonic [generation] counter.
 * - Explicit [stopExplicit] increments [generation] immediately, disables [isAutoStartEnabled],
 *   and cancels pending WorkManager retries so background triggers never fight the user.
 * - Silent auto-start ONLY prepares the local uid 2000 helper (for Helm virtual desktops, Linux VM,
 *   voice calls, and 1-tap door readiness); it NEVER opens Remote Agent Access.
 */
object HelperSupervisor {
    private const val PREFS = "remote_door"
    private const val KEY_AUTO_START = "auto_start_helper"
    internal const val WORK_NAME = "layer_helper_reconcile"

    private val lifecycleIo = Executors.newSingleThreadExecutor { r -> Thread(r, "layer-helper-lifecycle") }
    private val generation = AtomicLong(0L)
    private val watcherInstalled = AtomicBoolean(false)
    private val activeWifiNetworks = java.util.concurrent.ConcurrentHashMap.newKeySet<Network>()
    @Volatile private var lastSilentAttemptMs = 0L

    fun currentGeneration(): Long = generation.get()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Defaults to true once paired; set to false only by explicit user Stop helper or toggle. */
    fun isAutoStartEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO_START, true)

    fun setAutoStartEnabled(ctx: Context, enabled: Boolean) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean(KEY_AUTO_START, enabled).commit()
        RemoteDoorController.updateAutoStartEnabled(enabled)
        if (enabled) {
            if (HelperBootstrap.isPaired(app)) {
                scheduleWifiReconcile(app)
                requestSilentStart(app, reason = "toggle_on", bypassCooldown = true)
            }
        } else {
            cancelScheduledReconcile(app)
        }
    }

    /**
     * Installs a process-lifetime Wi-Fi [ConnectivityManager.NetworkCallback] in Layer's main process.
     * Deliberately requests TRANSPORT_WIFI + NOT_VPN without requiring NET_CAPABILITY_INTERNET so
     * even a brief offline phone/laptop hotspot triggers silent helper bootstrap.
     */
    fun installWifiWatcher(ctx: Context) {
        if (!watcherInstalled.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            private fun onWifiReady(network: Network, reason: String) {
                val added = activeWifiNetworks.add(network)
                RemoteDoorController.updateWifiConnected(true)
                if (added && HelperBootstrap.isPaired(app) && isAutoStartEnabled(app)) {
                    Log.i(TAG, "Wi-Fi ready ($reason); requesting silent helper reconcile")
                    requestSilentStart(app, reason = reason, bypassCooldown = true)
                }
            }

            override fun onAvailable(network: Network) {
                onWifiReady(network, "wifi_available")
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    onWifiReady(network, "wifi_caps")
                }
            }

            override fun onLost(network: Network) {
                activeWifiNetworks.remove(network)
                RemoteDoorController.updateWifiConnected(activeWifiNetworks.isNotEmpty())
            }
        }
        runCatching { cm.registerNetworkCallback(req, cb) }
            .onFailure {
                watcherInstalled.set(false)
                Log.w(TAG, "Failed to register Wi-Fi watcher", it)
            }
    }

    /**
     * Schedules a Wi-Fi-constrained WorkManager reconciliation job so Layer silently brings the
     * helper back up after reboot or process death the next time the phone connects to Wi-Fi.
     */
    fun scheduleWifiReconcile(ctx: Context) {
        val app = ctx.applicationContext
        if (!HelperBootstrap.isPaired(app) || !isAutoStartEnabled(app)) return
        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val constraints = Constraints.Builder()
            .setRequiredNetworkRequest(wifiRequest, NetworkType.CONNECTED)
            .build()
        val work = OneTimeWorkRequestBuilder<HelperReconcileWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()
        runCatching {
            WorkManager.getInstance(app).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, work)
        }.onFailure { Log.w(TAG, "Failed to enqueue helper reconcile worker", it) }
    }

    fun cancelScheduledReconcile(ctx: Context) {
        runCatching { WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(WORK_NAME) }
    }

    /**
     * Explicit user-initiated start (re-enables auto-start, bypasses cooldown, surfaces errors).
     */
    fun startManual(
        ctx: Context,
        portOverride: Int? = null,
        onComplete: (Result<Int>) -> Unit = {},
    ) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean(KEY_AUTO_START, true).commit()
        RemoteDoorController.updateAutoStartEnabled(true)
        val gen = generation.get()
        lifecycleIo.execute {
            if (generation.get() != gen) {
                onComplete(Result.failure(BootstrapException(BootstrapFailureKind.CANCELLED, "queued", "Cancelled by Stop helper.")))
                return@execute
            }
            val result = runCatching {
                HelperBootstrap.startHelper(app, portOverride) { generation.get() == gen }
            }
            result.onSuccess {
                cancelScheduledReconcile(app)
            }.onFailure { err ->
                if ((err as? BootstrapException)?.kind == BootstrapFailureKind.NO_WIFI && isAutoStartEnabled(app)) {
                    scheduleWifiReconcile(app)
                }
            }
            onComplete(result)
        }
    }

    /**
     * Non-blocking silent start triggered by Wi-Fi arrival, live mDNS, Helm ShellService, or boot.
     * Never opens Remote Agent Access and never splashes transient Wi-Fi/discovery red banners.
     */
    fun requestSilentStart(
        ctx: Context,
        reason: String,
        portOverride: Int? = null,
        bypassCooldown: Boolean = false,
        expectedGeneration: Long? = null,
        onComplete: (Result<Int>) -> Unit = {},
    ) {
        val app = ctx.applicationContext
        val gen = expectedGeneration ?: generation.get()
        if (generation.get() != gen) return
        val now = System.currentTimeMillis()
        val wifi = portOverride != null || activeWifiNetworks.isNotEmpty() || HelperBootstrap.hasWifi(app)
        if (!HelperSupervisorPolicy.shouldAttemptSilentStart(
                paired = HelperBootstrap.isPaired(app),
                autoStartEnabled = isAutoStartEnabled(app),
                wifiConnected = wifi,
                nowMs = now,
                lastAttemptMs = lastSilentAttemptMs,
                bypassCooldown = bypassCooldown,
            )
        ) {
            if (HelperBootstrap.isPaired(app) && isAutoStartEnabled(app) && !wifi) {
                scheduleWifiReconcile(app)
            }
            return
        }
        lifecycleIo.execute {
            if (generation.get() != gen || !isAutoStartEnabled(app) || !HelperBootstrap.isPaired(app)) return@execute
            // Fast path: already running & current version.
            val existing = HelperBootstrap.ping(app)
            if (existing != null && existing.second == HelperBootstrap.HELPER_VERSION) {
                RemoteDoorController.onHelperReadyFromSupervisor(app, existing.first, existing.second)
                onComplete(Result.success(existing.first))
                return@execute
            }
            val nowInside = System.currentTimeMillis()
            val wifiInside = portOverride != null || activeWifiNetworks.isNotEmpty() || HelperBootstrap.hasWifi(app)
            if (!HelperSupervisorPolicy.shouldAttemptSilentStart(
                    paired = true,
                    autoStartEnabled = isAutoStartEnabled(app),
                    wifiConnected = wifiInside,
                    nowMs = nowInside,
                    lastAttemptMs = lastSilentAttemptMs,
                    bypassCooldown = bypassCooldown,
                )
            ) {
                return@execute
            }
            lastSilentAttemptMs = nowInside
            Log.i(TAG, "Silent helper start ($reason, portOverride=$portOverride)")
            RemoteDoorController.onHelperStartingSilently()
            val res = runCatching {
                HelperBootstrap.startHelper(app, portOverride) {
                    generation.get() == gen && isAutoStartEnabled(app)
                }
            }
            res.onSuccess { port ->
                Log.i(TAG, "Silent helper start succeeded ($reason) on 127.0.0.1:$port")
                cancelScheduledReconcile(app)
                RemoteDoorController.onHelperReadyFromSupervisor(app, port, HelperBootstrap.HELPER_VERSION)
            }.onFailure { err ->
                val kind = (err as? BootstrapException)?.kind
                Log.i(TAG, "Silent helper start deferred ($reason, kind=$kind): ${err.message}")
                if (kind == BootstrapFailureKind.NO_WIFI || kind == BootstrapFailureKind.WIRELESS_DEBUGGING_UNAVAILABLE) {
                    scheduleWifiReconcile(app)
                }
                RemoteDoorController.onSilentStartFinishedWithoutHelper(app, err)
            }
            onComplete(res)
        }
    }

    /** Blocking silent reconcile invoked from [HelperReconcileWorker]. */
    internal fun reconcileBlocking(ctx: Context, reason: String): Result<Int> {
        val app = ctx.applicationContext
        val done = java.util.concurrent.CountDownLatch(1)
        var outcome: Result<Int> = Result.failure(BootstrapException(BootstrapFailureKind.CANCELLED, "worker", "Skipped"))
        if (!HelperBootstrap.isPaired(app) || !isAutoStartEnabled(app)) {
            return outcome
        }
        val gen = generation.get()
        lifecycleIo.execute {
            try {
                if (generation.get() != gen || !isAutoStartEnabled(app)) return@execute
                val existing = HelperBootstrap.ping(app)
                if (existing != null && existing.second == HelperBootstrap.HELPER_VERSION) {
                    RemoteDoorController.onHelperReadyFromSupervisor(app, existing.first, existing.second)
                    outcome = Result.success(existing.first)
                    return@execute
                }
                lastSilentAttemptMs = System.currentTimeMillis()
                RemoteDoorController.onHelperStartingSilently()
                val res = runCatching {
                    HelperBootstrap.startHelper(app, null) {
                        generation.get() == gen && isAutoStartEnabled(app)
                    }
                }
                res.onSuccess { port ->
                    RemoteDoorController.onHelperReadyFromSupervisor(app, port, HelperBootstrap.HELPER_VERSION)
                }.onFailure { err ->
                    RemoteDoorController.onSilentStartFinishedWithoutHelper(app, err)
                }
                outcome = res
            } finally {
                done.countDown()
            }
        }
        done.await(30, TimeUnit.SECONDS)
        return outcome
    }

    /**
     * Explicit user Stop helper: invalidates any in-flight start/upgrade immediately, suspends
     * automatic Wi-Fi preparation, cancels WorkManager retries, and shuts down the helper.
     */
    fun stopExplicit(ctx: Context, onComplete: () -> Unit = {}) {
        val app = ctx.applicationContext
        generation.incrementAndGet()
        prefs(app).edit().putBoolean(KEY_AUTO_START, false).commit()
        RemoteDoorController.updateAutoStartEnabled(false)
        cancelScheduledReconcile(app)
        lifecycleIo.execute {
            HelperBootstrap.stopHelper(app)
            onComplete()
        }
    }

    /** Builds a redacted, single-block diagnostic summary for easy copy-paste troubleshooting. */
    fun buildDiagnostics(ctx: Context, snapshot: DoorSnapshot): String {
        val app = ctx.applicationContext
        val err = snapshot.helperStatus as? HelperStatus.Error
        val adbWifi = HelperBootstrap.readAdbWifiEnabled(app)
        val hasAsset = runCatching { app.assets.open("layer-agent-helper.jar").use { it.available() > 0 } }.getOrDefault(false)
        return buildString {
            appendLine("Layer Remote Helper Diagnostics")
            appendLine("android_sdk=${Build.VERSION.SDK_INT} release=${Build.VERSION.RELEASE} model=${Build.MODEL}")
            appendLine("paired=${snapshot.paired} auto_start=${snapshot.autoStartHelper} door_open=${snapshot.doorOpen}")
            appendLine("wifi=${snapshot.wifiConnected} vpn=${snapshot.vpnActive} adb_wifi_enabled=$adbWifi")
            appendLine("local_net_missing=${snapshot.localNetworkPermissionMissing} bundled_jar=$hasAsset")
            appendLine("helper_status=${snapshot.helperStatus::class.simpleName} saved_port=${HelperBootstrap.savedPort(app)}")
            if (err != null) {
                appendLine("error_kind=${err.kind} stage=${err.stage}")
                appendLine("error=${err.message}")
            }
        }.trim()
    }
}

class HelperReconcileWorker(
    ctx: Context,
    params: WorkerParameters,
) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        if (!HelperBootstrap.isPaired(app) || !HelperSupervisor.isAutoStartEnabled(app)) {
            return Result.success()
        }
        val existing = HelperBootstrap.ping(app)
        if (existing != null && existing.second == HelperBootstrap.HELPER_VERSION) {
            RemoteDoorController.onHelperReadyFromSupervisor(app, existing.first, existing.second)
            return Result.success()
        }
        if (!HelperBootstrap.hasWifi(app)) {
            return if (HelperSupervisorPolicy.shouldRetryWorker(BootstrapFailureKind.NO_WIFI, runAttemptCount)) {
                Result.retry()
            } else {
                Result.success()
            }
        }
        val res = HelperSupervisor.reconcileBlocking(app, "workmanager")
        if (res.isSuccess) return Result.success()
        val kind = (res.exceptionOrNull() as? BootstrapException)?.kind
        return if (HelperSupervisorPolicy.shouldRetryWorker(kind, runAttemptCount)) {
            Result.retry()
        } else {
            Result.success()
        }
    }
}
