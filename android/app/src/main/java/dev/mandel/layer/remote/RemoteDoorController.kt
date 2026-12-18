package dev.mandel.layer.remote

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import dev.mandel.layer.Layer
import dev.mandel.layer.remote.adb.Mdns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

/**
 * Single source of truth for Layer Remote Agent Access.
 * UI screens, the foreground service, and the Quick Settings tile all observe [state].
 */
object RemoteDoorController {
    private const val PREFS = "remote_door"
    private const val KEY_DURATION = "selected_duration"

    // Dedicated executors so a slow status ping never blocks an explicit pair/start/stop action.
    private val statusIo = Executors.newSingleThreadExecutor { r -> Thread(r, "remote-door-status") }
    private val actionIo = Executors.newSingleThreadExecutor { r -> Thread(r, "remote-door-action") }
    private val _state = MutableStateFlow(DoorSnapshot())
    val state: StateFlow<DoorSnapshot> = _state.asStateFlow()

    @Volatile private var initialized = false

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        Layer.init(app)
        if (!initialized) {
            initialized = true
            val savedDur = DoorDuration.fromId(
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DURATION, null),
            )
            val paired = HelperBootstrap.isPaired(app)
            _state.update {
                it.copy(
                    duration = savedDur,
                    paired = paired,
                    layerJoined = Layer.hasDevice && Layer.joined,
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
            val pong = HelperBootstrap.ping(app)
            _state.update { cur ->
                val nextHelper = when {
                    pong != null -> HelperStatus.Running(pong.first, pong.second)
                    cur.helperStatus is HelperStatus.Starting -> cur.helperStatus
                    cur.helperStatus is HelperStatus.Error -> cur.helperStatus
                    !paired -> HelperStatus.NotPaired
                    else -> HelperStatus.Stopped
                }
                cur.copy(
                    paired = paired || pong != null,
                    layerJoined = joined,
                    helperStatus = nextHelper,
                    localNetworkPermissionMissing = localNetMissing,
                )
            }
            RemoteDoorService.notifyStatusChanged(helperReadyOverride = pong != null)
            requestTileSync(app)
            onComplete()
        }
    }

    fun clearNotice() {
        _state.update { cur ->
            val nextHelper = if (cur.helperStatus is HelperStatus.Error) {
                if (cur.paired) HelperStatus.Stopped else HelperStatus.NotPaired
            } else {
                cur.helperStatus
            }
            cur.copy(statusNotice = null, helperStatus = nextHelper)
        }
    }

    fun setNotice(notice: String?) {
        _state.update { it.copy(statusNotice = notice) }
    }

    fun updateLocalNetworkPermission(missing: Boolean) {
        _state.update { it.copy(localNetworkPermissionMissing = missing) }
    }

    fun pairWithCode(
        ctx: Context,
        code: String,
        portOverride: Int? = null,
        onComplete: (Result<String>) -> Unit = {},
    ) {
        val app = ctx.applicationContext
        _state.update { it.copy(statusNotice = DoorStateMachine.pairingProgressNotice(portOverride)) }
        actionIo.execute {
            val r = runCatching { HelperBootstrap.pair(app, code, portOverride) }
            r.onSuccess {
                _state.update {
                    it.copy(
                        paired = true,
                        helperStatus = if (it.helperStatus is HelperStatus.NotPaired) HelperStatus.Stopped else it.helperStatus,
                        statusNotice = "Paired. You can now start the local helper.",
                    )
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
        actionIo.execute {
            val r = runCatching { HelperBootstrap.startHelper(app, portOverride) }
            r.onSuccess { port ->
                _state.update {
                    it.copy(
                        paired = true,
                        helperStatus = HelperStatus.Running(port, HelperBootstrap.HELPER_VERSION),
                        statusNotice = "Helper running. You can turn Wireless debugging off as long as USB debugging stays on.",
                    )
                }
                RemoteDoorService.notifyStatusChanged(helperReadyOverride = true)
            }.onFailure { err ->
                val paired = HelperBootstrap.isPaired(app)
                _state.update {
                    it.copy(
                        paired = paired,
                        helperStatus = HelperStatus.Error(err.message ?: "Could not start helper"),
                        statusNotice = null,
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
        actionIo.execute {
            HelperBootstrap.stopHelper(app)
            val paired = HelperBootstrap.isPaired(app)
            _state.update {
                it.copy(
                    helperStatus = if (paired) HelperStatus.Stopped else HelperStatus.NotPaired,
                    statusNotice = "Local helper stopped.",
                )
            }
            requestTileSync(app)
        }
    }

    fun enableDoor(ctx: Context, duration: DoorDuration = _state.value.duration) {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DURATION, duration.id).apply()
        val now = System.currentTimeMillis()
        val exp = DoorStateMachine.computeExpiryMs(now, duration)
        _state.update {
            it.copy(
                doorOpen = true,
                duration = duration,
                expiresAtMs = exp,
                tunnelStatus = TunnelStatus.Connecting("woodear", 1),
                statusNotice = null,
            )
        }
        RemoteDoorService.start(app, duration)
        requestTileSync(app)
    }

    fun disableDoor(ctx: Context) {
        val app = ctx.applicationContext
        _state.update {
            it.copy(
                doorOpen = false,
                expiresAtMs = 0L,
                tunnelStatus = TunnelStatus.Off,
                activeCommands = 0,
            )
        }
        RemoteDoorService.stop(app)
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

    internal fun onServiceHelperUnreachable(ctx: Context) {
        val paired = HelperBootstrap.isPaired(ctx)
        _state.update {
            it.copy(helperStatus = if (paired) HelperStatus.Stopped else HelperStatus.NotPaired)
        }
        requestTileSync(ctx)
    }

    internal fun onServiceStopped(ctx: Context, notice: String? = null) {
        _state.update {
            it.copy(
                doorOpen = false,
                expiresAtMs = 0L,
                tunnelStatus = TunnelStatus.Off,
                activeCommands = 0,
                statusNotice = notice ?: it.statusNotice,
            )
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
