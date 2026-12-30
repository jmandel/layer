package dev.mandel.layer.remote

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import dev.mandel.layer.Layer
import dev.mandel.layer.remote.adb.Mdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

/**
 * Single source of truth for Layer Remote Agent Access.
 * UI screens, the foreground service, and the Quick Settings tile all observe [state].
 */
object RemoteDoorController {
    private const val PREFS = "remote_door"
    private const val KEY_DURATION = "selected_duration"
    private const val KEY_OPEN_UNTIL = "open_until"

    // Dedicated executors so a slow status ping never blocks an explicit pair/start/stop action.
    private val statusIo = Executors.newSingleThreadExecutor { r -> Thread(r, "remote-door-status") }
    private val actionIo = Executors.newSingleThreadExecutor { r -> Thread(r, "remote-door-action") }
    private val _state = MutableStateFlow(DoorSnapshot())
    val state: StateFlow<DoorSnapshot> = _state.asStateFlow()

    @Volatile private var initialized = false
    @Volatile private var openWhenKilled = 0L
    private val doorGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val doorTransitionLock = Any()
    private val openUntilIo = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    internal fun currentDoorGeneration(): Long = doorGeneration.get()

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        Layer.init(app)
        if (!initialized) {
            initialized = true
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // Still there only if the last process ended with access on. Good for one use, after an update.
            openWhenKilled = prefs.getLong(KEY_OPEN_UNTIL, 0L)
            openUntilIo.launch {
                state.map { DoorStateMachine.openUntil(it) }.distinctUntilChanged().collect { prefs.edit().putLong(KEY_OPEN_UNTIL, it).commit() }
            }
            val savedDur = DoorDuration.fromId(
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DURATION, null),
            )
            val paired = HelperBootstrap.isPaired(app)
            val wifi = HelperBootstrap.hasWifi(app)
            val autoStart = HelperSupervisor.isAutoStartEnabled(app)
            _state.update {
                it.copy(
                    duration = savedDur,
                    paired = paired,
                    layerJoined = Layer.hasDevice && Layer.joined,
                    wifiConnected = wifi,
                    autoStartHelper = autoStart,
                    helperStatus = if (paired) HelperStatus.Checking else HelperStatus.NotPaired,
                )
            }
        }
        refreshHelperStatus(app)
    }

    fun selectDuration(ctx: Context, duration: DoorDuration) {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DURATION, duration.id).apply()
        val now = System.currentTimeMillis()
        _state.update { cur ->
            val newExp = if (cur.doorOpen) DoorStateMachine.computeExpiryMs(now, duration) else cur.expiresAtMs
            cur.copy(duration = duration, expiresAtMs = newExp)
        }
        if (_state.value.doorOpen) {
            RemoteDoorService.updateDuration(app, duration)
        }
        requestTileSync(app)
    }

    /** [onComplete] runs on the status thread once the helper has answered (or not). */
    fun refreshHelperStatus(ctx: Context, onComplete: () -> Unit = {}) {
        val app = ctx.applicationContext
        statusIo.execute {
            val paired = HelperBootstrap.isPaired(app)
            val joined = Layer.hasDevice && Layer.joined
            val localNetMissing = Mdns.needsLocalNetworkPermission(app)
            val vpnActive = RemoteDoorService.isVpnActive(app)
            val wifiConnected = HelperBootstrap.hasWifi(app)
            val autoStart = HelperSupervisor.isAutoStartEnabled(app)
            val wasOpen = _state.value.doorOpen
            val pong = if (wasOpen) HelperBootstrap.pingConfirmed(app) else HelperBootstrap.ping(app)
            val now = System.currentTimeMillis()
            if (pong != null) {
                _state.update { cur ->
                    DoorStateMachine.withHelper(
                        cur.copy(
                            paired = true,
                            layerJoined = joined,
                            localNetworkPermissionMissing = localNetMissing,
                            vpnActive = vpnActive,
                            wifiConnected = wifiConnected,
                            autoStartHelper = autoStart,
                        ),
                        HelperStatus.Running(pong.first, pong.second),
                        now,
                    )
                }
                RemoteDoorService.cancelAutoClosedNotification(app)
                RemoteDoorService.notifyStatusChanged(helperReadyOverride = true)
                if (wasOpen) RemoteDoorService.reconnectNow()
            } else {
                val before = _state.getAndUpdate { cur ->
                    val nextHelper = when {
                        cur.doorOpen -> if (paired) HelperStatus.Stopped else HelperStatus.NotPaired
                        cur.helperStatus is HelperStatus.Starting -> cur.helperStatus
                        cur.helperStatus is HelperStatus.Error -> cur.helperStatus
                        !paired -> HelperStatus.NotPaired
                        else -> HelperStatus.Stopped
                    }
                    DoorStateMachine.withHelper(
                        cur.copy(
                            paired = paired,
                            layerJoined = joined,
                            localNetworkPermissionMissing = localNetMissing,
                            vpnActive = vpnActive,
                            wifiConnected = wifiConnected,
                            autoStartHelper = autoStart,
                        ),
                        nextHelper,
                        now,
                    )
                }
                if (before.doorOpen) {
                    RemoteDoorService.postAutoClosedNotification(app, now)
                    RemoteDoorService.stop(app)
                }
            }
            requestTileSync(app)
            onComplete()
        }
    }

    fun clearNotice(ctx: Context? = null) {
        _state.update { DoorStateMachine.dismissNotice(it) }
        ctx?.let { RemoteDoorService.cancelAutoClosedNotification(it) }
    }

    fun setNotice(notice: String?) {
        _state.update { it.copy(statusNotice = notice) }
    }

    fun updateLocalNetworkPermission(missing: Boolean) {
        _state.update { it.copy(localNetworkPermissionMissing = missing) }
    }

    fun updateVpnActive(active: Boolean) {
        _state.update { if (it.vpnActive == active) it else it.copy(vpnActive = active) }
    }

    fun updateWifiConnected(connected: Boolean) {
        _state.update { cur ->
            val clearedNoWifiErr = if (connected && (cur.helperStatus as? HelperStatus.Error)?.kind == BootstrapFailureKind.NO_WIFI) {
                if (cur.paired) HelperStatus.Stopped else HelperStatus.NotPaired
            } else {
                cur.helperStatus
            }
            if (cur.wifiConnected == connected && clearedNoWifiErr == cur.helperStatus) cur
            else cur.copy(wifiConnected = connected, helperStatus = clearedNoWifiErr)
        }
    }

    fun updateAutoStartEnabled(enabled: Boolean) {
        _state.update { if (it.autoStartHelper == enabled) it else it.copy(autoStartHelper = enabled) }
    }

    fun setAutoStartHelper(ctx: Context, enabled: Boolean) {
        HelperSupervisor.setAutoStartEnabled(ctx, enabled)
    }

    internal fun onHelperStartingSilently() {
        _state.update { cur ->
            if (cur.doorOpen || cur.helperStatus is HelperStatus.Running) cur
            else cur.copy(helperStatus = HelperStatus.Starting)
        }
    }

    internal fun onHelperReadyFromSupervisor(ctx: Context, port: Int, version: Int) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        _state.update { cur ->
            DoorStateMachine.withHelper(
                cur.copy(
                    paired = true,
                    wifiConnected = HelperBootstrap.hasWifi(app),
                    autoStartHelper = HelperSupervisor.isAutoStartEnabled(app),
                    statusNotice = if (DoorStateMachine.isProgressNotice(cur.statusNotice)) null else cur.statusNotice,
                ),
                HelperStatus.Running(port, version),
                now,
            )
        }
        RemoteDoorService.cancelAutoClosedNotification(app)
        RemoteDoorService.notifyStatusChanged(helperReadyOverride = true)
        requestTileSync(app)
    }

    internal fun onSilentStartFinishedWithoutHelper(ctx: Context, err: Throwable) {
        val app = ctx.applicationContext
        val bootErr = err as? BootstrapException
        val wifi = HelperBootstrap.hasWifi(app)
        val paired = HelperBootstrap.isPaired(app)
        val now = System.currentTimeMillis()
        _state.update { cur ->
            if (cur.doorOpen || cur.helperStatus is HelperStatus.Running) {
                cur.copy(wifiConnected = wifi)
            } else {
                val nextHelper = when (bootErr?.kind) {
                    BootstrapFailureKind.MISSING_ASSET -> HelperStatus.Error(
                        bootErr.message ?: "Layer APK is missing the helper.",
                        bootErr.kind,
                        bootErr.stage,
                    )
                    else -> if (paired) HelperStatus.Stopped else HelperStatus.NotPaired
                }
                DoorStateMachine.withHelper(
                    cur.copy(
                        paired = paired,
                        wifiConnected = wifi,
                        autoStartHelper = HelperSupervisor.isAutoStartEnabled(app),
                    ),
                    nextHelper,
                    now,
                )
            }
        }
        requestTileSync(app)
    }

    fun reconnectTunnel(ctx: Context) {
        val app = ctx.applicationContext
        updateVpnActive(RemoteDoorService.isVpnActive(app))
        RemoteDoorService.reconnectNow()
    }

    fun pairWithCode(
        ctx: Context,
        code: String,
        portOverride: Int? = null,
        autoStartAfterPair: Boolean = true,
        onComplete: (Result<String>) -> Unit = {},
    ) {
        val app = ctx.applicationContext
        val pairGen = HelperSupervisor.currentGeneration()
        _state.update { it.copy(statusNotice = DoorStateMachine.pairingProgressNotice(portOverride)) }
        actionIo.execute {
            val r = runCatching { HelperBootstrap.pair(app, code, portOverride) }
            r.onSuccess {
                _state.update {
                    it.copy(
                        paired = true,
                        helperStatus = if (it.helperStatus is HelperStatus.NotPaired) HelperStatus.Stopped else it.helperStatus,
                        statusNotice = if (autoStartAfterPair) "Paired. Starting local helper…" else "Paired. You can now start the local helper.",
                    )
                }
                if (autoStartAfterPair) {
                    HelperSupervisor.scheduleWifiReconcile(app)
                    HelperSupervisor.requestSilentStart(
                        ctx = app,
                        reason = "post_pair",
                        bypassCooldown = true,
                        expectedGeneration = pairGen,
                    ) { startRes ->
                        if (startRes.isFailure && HelperSupervisor.currentGeneration() == pairGen) {
                            Thread {
                                runCatching { Thread.sleep(1_500L) }
                                HelperSupervisor.requestSilentStart(
                                    ctx = app,
                                    reason = "post_pair_retry",
                                    bypassCooldown = true,
                                    expectedGeneration = pairGen,
                                ) { retryRes ->
                                    if (retryRes.isFailure) {
                                        _state.update { cur ->
                                            if (cur.helperReady) cur
                                            else cur.copy(statusNotice = "Paired. Tap Start helper once Wireless debugging shows a port.")
                                        }
                                    }
                                }
                            }.start()
                        }
                    }
                }
            }.onFailure { err ->
                _state.update { it.copy(statusNotice = DoorStateMachine.pairingFailureNotice(err.message)) }
            }
            requestTileSync(app)
            onComplete(r)
        }
    }

    fun startHelper(ctx: Context, portOverride: Int? = null, onComplete: (Result<Int>) -> Unit = {}) {
        val app = ctx.applicationContext
        val progress = if (portOverride != null) {
            "Starting local helper on port $portOverride…"
        } else {
            "Starting local helper via Wireless debugging…"
        }
        _state.update { it.copy(helperStatus = HelperStatus.Starting, statusNotice = progress) }
        HelperSupervisor.startManual(app, portOverride) { r ->
            r.onSuccess { port ->
                val now = System.currentTimeMillis()
                _state.update {
                    DoorStateMachine.withHelper(
                        it.copy(paired = true, wifiConnected = HelperBootstrap.hasWifi(app), statusNotice = null),
                        HelperStatus.Running(port, HelperBootstrap.HELPER_VERSION),
                        now,
                    )
                }
                RemoteDoorService.cancelAutoClosedNotification(app)
                RemoteDoorService.notifyStatusChanged(helperReadyOverride = true)
            }.onFailure { err ->
                val paired = HelperBootstrap.isPaired(app)
                val wifi = HelperBootstrap.hasWifi(app)
                val bootErr = err as? BootstrapException
                val now = System.currentTimeMillis()
                val nextHelper = when (bootErr?.kind) {
                    BootstrapFailureKind.CANCELLED -> if (paired) HelperStatus.Stopped else HelperStatus.NotPaired
                    BootstrapFailureKind.NO_WIFI -> if (paired) HelperStatus.Stopped else HelperStatus.NotPaired
                    else -> HelperStatus.Error(
                        message = err.message ?: "Could not start helper",
                        kind = bootErr?.kind,
                        stage = bootErr?.stage,
                    )
                }
                _state.update {
                    DoorStateMachine.withHelper(
                        it.copy(paired = paired, wifiConnected = wifi, statusNotice = null),
                        nextHelper,
                        now,
                    )
                }
            }
            requestTileSync(app)
            onComplete(r)
        }
    }

    fun stopHelper(ctx: Context) {
        val app = ctx.applicationContext
        disableDoor(app)
        HelperSupervisor.stopExplicit(app) {
            val paired = HelperBootstrap.isPaired(app)
            val now = System.currentTimeMillis()
            _state.update {
                DoorStateMachine.withHelper(
                    it.copy(paired = paired, autoStartHelper = false, statusNotice = null),
                    if (paired) HelperStatus.Stopped else HelperStatus.NotPaired,
                    now,
                )
            }
            requestTileSync(app)
        }
    }

    /**
     * Strict ON invariant: verifies the uid 2000 helper answers a live local ping off the main
     * thread before opening the door or starting [RemoteDoorService]. Invokes [onResult] on the
     * action thread with `true` if access opened, or `false` if refused.
     */
    fun enableDoor(
        ctx: Context,
        duration: DoorDuration = _state.value.duration,
        expectedDoorGeneration: Long? = null,
        onResult: (Boolean) -> Unit = {},
    ) {
        val app = ctx.applicationContext
        val openGen = expectedDoorGeneration ?: doorGeneration.get()
        if (doorGeneration.get() != openGen) {
            onResult(false)
            return
        }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DURATION, duration.id).apply()
        val snap = _state.value
        if (snap.doorOpen) {
            onResult(true)
            return
        }
        if (!snap.layerJoined) {
            onResult(false)
            return
        }
        _state.update { cur ->
            if (cur.doorOpen) cur
            else cur.copy(
                duration = duration,
                helperStatus = HelperStatus.Checking,
                statusNotice = null,
            )
        }
        actionIo.execute {
            val joined = Layer.hasDevice && Layer.joined
            val paired = HelperBootstrap.isPaired(app)
            val pong = if (joined) HelperBootstrap.ping(app) else null
            if (pong != null && joined) {
                val now = System.currentTimeMillis()
                var opened = false
                synchronized(doorTransitionLock) {
                    if (doorGeneration.get() != openGen) {
                        opened = false
                    } else {
                        _state.update { cur ->
                            val ready = DoorStateMachine.withHelper(
                                cur.copy(paired = true, layerJoined = true),
                                HelperStatus.Running(pong.first, pong.second),
                                now,
                            )
                            val next = DoorStateMachine.open(ready, now, duration)
                            opened = next.doorOpen
                            next
                        }
                        if (opened) {
                            RemoteDoorService.cancelAutoClosedNotification(app)
                            RemoteDoorService.start(app, duration)
                        }
                    }
                }
                requestTileSync(app)
                onResult(opened)
            } else {
                synchronized(doorTransitionLock) {
                    if (doorGeneration.get() == openGen) {
                        _state.update { cur ->
                            DoorStateMachine.refuseOpen(cur, paired = paired, layerJoined = joined)
                        }
                    }
                }
                requestTileSync(app)
                onResult(false)
            }
        }
    }

    /**
     * An update of Layer ends its process, and with it the owner's open door.
     * Opens it again until the time they had chosen, never later.
     */
    fun resumeAfterUpdate(ctx: Context, onDone: () -> Unit) {
        init(ctx)
        val app = ctx.applicationContext
        val until = openWhenKilled
        openWhenKilled = 0L
        refreshHelperStatus(app) {
            val helperAlive = _state.value.helperReady
            if (!helperAlive && HelperBootstrap.isPaired(app) && HelperSupervisor.isAutoStartEnabled(app)) {
                HelperSupervisor.scheduleWifiReconcile(app)
                HelperSupervisor.requestSilentStart(app, "package_replaced")
            }
            if (!DoorStateMachine.mayResume(until, System.currentTimeMillis())) return@refreshHelperStatus onDone()
            enableDoor(app) { opened ->
                if (opened && until > 0L) {
                    _state.update { if (it.doorOpen) it.copy(expiresAtMs = until) else it }
                    RemoteDoorService.updateDuration(app, _state.value.duration)
                }
                onDone()
            }
        }
    }

    fun disableDoor(ctx: Context) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        synchronized(doorTransitionLock) {
            doorGeneration.incrementAndGet()
            _state.update { cur -> DoorStateMachine.close(cur, now, DoorClosedReason.USER) }
            RemoteDoorService.stop(app)
        }
        requestTileSync(app)
    }

    // ---- Internal hooks invoked by RemoteDoorService ----

    internal fun onServiceTunnelStatus(ctx: Context, status: TunnelStatus) {
        _state.update { cur ->
            if (!cur.doorOpen && status !is TunnelStatus.Off) cur else cur.copy(tunnelStatus = status)
        }
        requestTileSync(ctx)
    }

    internal fun onServiceActivity(summary: String, activeCount: Int) {
        val now = System.currentTimeMillis()
        _state.update { cur ->
            cur.copy(
                activeCommands = activeCount,
                lastCommand = if (summary.isNotEmpty()) CommandActivity(summary, now) else cur.lastCommand,
            )
        }
    }

    /**
     * Atomically transitions to Stopped and closes an open door when the uid 2000 helper is
     * confirmed dead. Posts the one-shot auto-closed notification and stops [RemoteDoorService]
     * at most once per open-to-closed transition.
     */
    internal fun onHelperStopped(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val paired = HelperBootstrap.isPaired(app)
        val now = System.currentTimeMillis()
        val nextHelper = if (paired) HelperStatus.Stopped else HelperStatus.NotPaired
        val before = _state.getAndUpdate { cur ->
            DoorStateMachine.withHelper(cur.copy(paired = paired), nextHelper, now)
        }
        val autoClosed = before.doorOpen
        if (autoClosed) {
            RemoteDoorService.postAutoClosedNotification(app, now)
            RemoteDoorService.stop(app)
        }
        requestTileSync(app)
        return autoClosed
    }

    internal fun onServiceStopped(
        ctx: Context,
        notice: String? = null,
        reason: DoorClosedReason = DoorClosedReason.ERROR,
    ) {
        val now = System.currentTimeMillis()
        _state.update { cur ->
            if (cur.doorOpen) {
                DoorStateMachine.close(cur, now, reason, notice)
            } else {
                cur.copy(
                    tunnelStatus = TunnelStatus.Off,
                    activeCommands = 0,
                    statusNotice = notice ?: cur.statusNotice,
                )
            }
        }
        requestTileSync(ctx)
    }

    internal fun requestTileSync(ctx: Context) {
        runCatching {
            TileService.requestListeningState(
                ctx.applicationContext,
                ComponentName(ctx.applicationContext, RemoteDoorTileService::class.java),
            )
        }
    }
}
