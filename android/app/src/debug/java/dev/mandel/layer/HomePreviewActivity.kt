package dev.mandel.layer

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.mandel.layer.remote.DoorDuration
import dev.mandel.layer.remote.DoorSnapshot
import dev.mandel.layer.remote.HelperStatus
import dev.mandel.layer.remote.TunnelStatus
import dev.mandel.layer.ui.LayerTheme

/**
 * Debug-only: renders [HomeScreen] in fixed realistic states for emulator screenshot verification.
 *
 *   adb shell am start -S -n dev.mandel.layer/.HomePreviewActivity \
 *       --es state ready|waiting|setup --ez dark true|false
 */
class HomePreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val dark = intent.getBooleanExtra("dark", night)
        val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        val now = System.currentTimeMillis()
        val state = buildState(intent.getStringExtra("state"), now)
        setContent {
            LayerTheme(dark = dark) {
                HomeScreen(
                    state = state,
                    nowMs = now,
                    onSyncNow = {},
                    onBluetoothSync = {},
                    onOpenAccess = {},
                    onOpenRemoteDoor = {},
                    onOpenTrash = {},
                    onWaitingAction = {},
                    onCreateDevice = {},
                    onSubmitJoinLink = {},
                    onConfirmJoin = {},
                    onDismissJoin = {},
                    onCopyText = { _, _ -> },
                    onWriteTestRecord = {},
                    onDismissNotice = {},
                )
            }
        }
    }

    private fun buildState(kind: String?, now: Long): HomeState {
        if (kind == "setup") {
            return HomeState(
                phase = HomePhase.NeedsJoin(
                    deviceId = "dev_7f92b4c1",
                    addCommand = "layer add dev_7f92b4c1:age1ql3z7hjy54pw3hyww5ayyfg7zqgvc7w3j2elw8zmrj2kg5sfn9aqmcac8p",
                ),
                deviceId = "dev_7f92b4c1",
            )
        }
        val waitingItems = listOf(
            WaitingUi(
                key = "w:access",
                title = "Pods asks to read antennapod.",
                detail = null,
                monoDetail = false,
                actionLabel = "Review",
                kind = WaitingUi.Kind.AppAccessRequest("dev.mandel.layer.pods", "antennapod."),
            ),
            WaitingUi(
                key = "w:vault",
                title = "macbook-pro (laptop) asks to open Pass",
                detail = "4821 9034 1172",
                monoDetail = true,
                actionLabel = "Review",
                kind = WaitingUi.Kind.SyncRetry,
            ),
        )
        return HomeState(
            phase = HomePhase.Ready,
            deviceName = "Pixel 11 Pro Fold",
            deviceId = "dev_7f92b4c19a0e",
            rosterVersion = 5,
            sync = SyncUi(
                lastSyncAt = now - 4 * 60_000L,
                lastOkAt = now - 4 * 60_000L,
                lastSyncRaw = """{"pushed":0,"pulled":2}""",
                pendingChanges = 0,
                lastBtAt = now - 3 * 3_600_000L,
                lastBtSummary = "2 records synced",
            ),
            waiting = if (kind == "ready") emptyList() else waitingItems,
            devices = listOf(
                DeviceUi("Pixel 11 Pro Fold", isMe = true),
                DeviceUi("woodear", isMe = false),
                DeviceUi("Pixel 9 Pro", isMe = false),
            ),
            accessAppCount = 4,
            accessRequestCount = if (kind == "ready") 0 else 1,
            door = DoorSnapshot(
                doorOpen = true,
                duration = DoorDuration.HOUR_1,
                expiresAtMs = now + 45 * 60_000L,
                paired = true,
                helperStatus = HelperStatus.Running(41823, 1),
                tunnelStatus = TunnelStatus.Connected("woodear", now - 15 * 60_000L),
            ),
            testRecords = listOf(
                TestRecordUi("Pixel 11 Pro Fold", now - 10 * 60_000L, "Pixel 11 Pro Fold"),
                TestRecordUi("woodear", now - 25 * 60_000L, "Linux"),
            ),
        )
    }
}
