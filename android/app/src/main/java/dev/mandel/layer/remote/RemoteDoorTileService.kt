package dev.mandel.layer.remote

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The Quick Settings tile. Deliberately not an "active" tile: Android then binds
 * it every time the shade opens, so it can't keep claiming the door is on after
 * the process died.
 */
class RemoteDoorTileService : TileService() {
    private val main = Handler(Looper.getMainLooper())
    private val scope: CoroutineScope = MainScope()
    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        RemoteDoorController.init(this)
        listening?.cancel()
        listening = scope.launch {
            RemoteDoorController.state.collect { s ->
                draw(s)
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        RemoteDoorController.init(this)
        when {
            // Closing works from the lock screen; opening needs the owner.
            RemoteDoorController.state.value.doorOpen -> RemoteDoorController.disableDoor(this)
            isLocked -> unlockAndRun { openDoorOrScreen() }
            else -> openDoorOrScreen()
        }
    }

    private fun openDoorOrScreen() {
        val s = RemoteDoorController.state.value
        when {
            s.doorOpen -> Unit // turned on elsewhere while unlocking
            !s.layerJoined -> openScreen()
            s.helperReady || s.helperStatus is HelperStatus.Checking -> {
                RemoteDoorController.enableDoor(this, s.duration) { opened ->
                    if (!opened) {
                        tryAutoStartAndOpen(s.duration)
                    }
                }
            }
            s.paired && HelperBootstrap.hasWifi(this) -> {
                tryAutoStartAndOpen(s.duration)
            }
            else -> openScreen()
        }
    }

    private fun tryAutoStartAndOpen(duration: DoorDuration) {
        if (!HelperBootstrap.hasWifi(this)) {
            main.post { runCatching { openScreen() } }
            return
        }
        val doorGen = RemoteDoorController.currentDoorGeneration()
        RemoteDoorController.startHelper(this) { res ->
            if (RemoteDoorController.currentDoorGeneration() != doorGen) return@startHelper
            if (res.isSuccess) {
                RemoteDoorController.enableDoor(this, duration, expectedDoorGeneration = doorGen) { opened ->
                    if (!opened && RemoteDoorController.currentDoorGeneration() == doorGen) {
                        main.post { runCatching { openScreen() } }
                    }
                }
            } else {
                main.post { runCatching { openScreen() } }
            }
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openScreen() {
        val intent = RemoteDoorActivity.intent(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun draw(s: DoorSnapshot) {
        val tile = qsTile ?: return
        tile.state = if (s.doorOpen) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = DoorLabels.TITLE
        tile.subtitle = DoorLabels.tileSubtitle(s, System.currentTimeMillis())
        tile.updateTile()
    }
}
