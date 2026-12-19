package dev.mandel.layer

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.mandel.layer.remote.CommandActivity
import dev.mandel.layer.remote.DoorClosedReason
import dev.mandel.layer.remote.DoorDuration
import dev.mandel.layer.remote.DoorSnapshot
import dev.mandel.layer.remote.HelperStatus
import dev.mandel.layer.remote.PairingCodeDialog
import dev.mandel.layer.remote.RemoteDoorScreen
import dev.mandel.layer.remote.RemoteDoorTheme
import dev.mandel.layer.remote.TunnelStatus

/**
 * Debug-only: the real RemoteDoorScreen in a fixed state, for screenshots.
 * Its buttons do nothing, and it never touches the real door.
 *
 *   adb shell am start -S -n dev.mandel.layer/.RemoteDoorPreviewActivity \
 *       --es state setup|pairing|localnet_denied|stopped|auto_closed|error|off|on --ez dark true|false --ez dialog true|false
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
        val initialDialog = intent.getBooleanExtra("dialog", false)
        setContent {
            var showDialog by remember { mutableStateOf(initialDialog) }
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
                    onEnterCode = { showDialog = true },
                    onStartHelper = {},
                    onStartHelperWithPort = {},
                    onStopHelper = {},
                    onOpenWirelessDebugging = {},
                    onOpenLayer = {},
                    onRequestLocalNetwork = {},
                    onDismissNotice = {},
                )
                if (showDialog) {
                    PairingCodeDialog(
                        onPair = { _, _ -> showDialog = false },
                        onOpenWirelessDebugging = {},
                        onDismiss = { showDialog = false },
                        portRequired = state.localNetworkPermissionMissing,
                    )
                }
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
            "pairing" -> DoorSnapshot(
                paired = false,
                helperStatus = HelperStatus.NotPaired,
                statusNotice = "Pairing on port 36949…",
            )
            "localnet_denied" -> DoorSnapshot(
                paired = false,
                helperStatus = HelperStatus.NotPaired,
                localNetworkPermissionMissing = true,
                statusNotice = "Local network permission is required to find Wireless debugging automatically, or enter the port manually.",
            )
            "stopped" -> DoorSnapshot(paired = true, helperStatus = HelperStatus.Stopped)
            "auto_closed" -> DoorSnapshot(
                paired = true,
                helperStatus = HelperStatus.Stopped,
                lastClosedReason = DoorClosedReason.HELPER_STOPPED,
                lastClosedAtMs = now - 2 * 60_000L,
                lastCommand = CommandActivity("Shell: getprop ro.product.model", now - 14 * 60_000L),
            )
            "error" -> DoorSnapshot(
                paired = true,
                helperStatus = HelperStatus.Error(
                    "Wireless debugging is off. Turn it on briefly in Developer options (requires Wi-Fi), or enter the port shown on the Wireless debugging screen.",
                ),
            )
            else -> DoorSnapshot(paired = false, helperStatus = HelperStatus.NotPaired)
        }
    }
}
