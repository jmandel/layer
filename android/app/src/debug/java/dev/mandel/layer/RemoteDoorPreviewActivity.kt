package dev.mandel.layer

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.mandel.layer.remote.CommandActivity
import dev.mandel.layer.remote.DoorDuration
import dev.mandel.layer.remote.DoorSnapshot
import dev.mandel.layer.remote.HelperStatus
import dev.mandel.layer.remote.RemoteDoorScreen
import dev.mandel.layer.remote.RemoteDoorTheme
import dev.mandel.layer.remote.TunnelStatus

/**
 * Debug-only: the real RemoteDoorScreen in a fixed state, for screenshots.
 * Its buttons do nothing, and it never touches the real door.
 *
 *   adb shell am start -S -n dev.mandel.layer/.RemoteDoorPreviewActivity \
 *       --es state setup|stopped|error|off|on --ez dark true|false
 */
class RemoteDoorPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val dark = intent.getBooleanExtra("dark", night)
        val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        val now = System.currentTimeMillis()
        val state = snapshot(intent.getStringExtra("state"), now)
        setContent {
            RemoteDoorTheme(dark) {
                RemoteDoorScreen(
                    state = state,
                    nowMs = now,
                    onBack = ::finish,
                    onRefresh = {},
                    onTurnOn = {},
                    onTurnOff = {},
                    onSelectDuration = {},
                    onPair = {},
                    onEnterCode = {},
                    onStartHelper = {},
                    onStopHelper = {},
                    onOpenWirelessDebugging = {},
                    onOpenLayer = {},
                    onDismissNotice = {},
                )
            }
        }
    }

    private fun snapshot(name: String?, now: Long): DoorSnapshot {
        val ready = DoorSnapshot(
            paired = true,
            helperStatus = HelperStatus.Running(port = 41823, version = 1),
            lastCommand = CommandActivity("Shell: getprop ro.product.model", now - 2 * 3_600_000L),
        )
        return when (name) {
            "off" -> ready
            "on" -> ready.copy(
                doorOpen = true,
                duration = DoorDuration.HOUR_1,
                expiresAtMs = now + 45 * 60_000L,
                tunnelStatus = TunnelStatus.Connected("woodear", now - 15 * 60_000L),
                activeCommands = 1,
                lastCommand = CommandActivity("Shell: getprop ro.product.model", now - 12_000L),
            )
            "stopped" -> DoorSnapshot(paired = true, helperStatus = HelperStatus.Stopped)
            "error" -> DoorSnapshot(
                paired = true,
                helperStatus = HelperStatus.Error(
                    "Wireless debugging is off. Turn it on briefly in Developer options (requires Wi-Fi) and try again.",
                ),
            )
            else -> DoorSnapshot(paired = false, helperStatus = HelperStatus.NotPaired)
        }
    }
}
