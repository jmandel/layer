package dev.mandel.layer.remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Hosts [RemoteDoorScreen]: live state, the clock, and the trips to Android's settings. */
class RemoteDoorActivity : ComponentActivity() {
    private var tick by mutableLongStateOf(0L)
    private var refreshing by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        RemoteDoorController.init(this)
        runClock()
        setContent {
            RemoteDoorTheme(dark = isSystemInDarkTheme()) { Content() }
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from Settings, or after a restart: is the helper really there?
        RemoteDoorController.refreshHelperStatus(this)
    }

    /** Every second while the door is on (the countdown), else just often enough for "2m ago". */
    private fun runClock() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RemoteDoorController.state.map { it.doorOpen }.distinctUntilChanged().collectLatest { open ->
                    val step = if (open) 1_000L else 30_000L
                    while (true) {
                        tick++
                        delay(step - System.currentTimeMillis() % step)
                    }
                }
            }
        }
    }

    @Composable
    private fun Content() {
        val state by RemoteDoorController.state.collectAsState()
        // Reread on every state change too, so a just-opened door never counts from a stale clock.
        val nowMs = remember(state, tick) { System.currentTimeMillis() }
        var askCode by rememberSaveable { mutableStateOf(false) }
        var askStop by rememberSaveable { mutableStateOf(false) }

        fun beginPairing() {
            // Without notifications there is nowhere to reply, so type the code here instead.
            if (PairingNotificationReceiver.showPrompt(this)) openWirelessDebugging() else askCode = true
        }
        val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { beginPairing() }
        val pair: () -> Unit = {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                beginPairing()
            }
        }

        RemoteDoorScreen(
            state = state,
            nowMs = nowMs,
            onBack = ::finish,
            onRefresh = ::refresh,
            onTurnOn = { RemoteDoorController.enableDoor(this) },
            onTurnOff = { RemoteDoorController.disableDoor(this) },
            onSelectDuration = { RemoteDoorController.selectDuration(this, it) },
            onPair = pair,
            onEnterCode = { askCode = true },
            onStartHelper = { RemoteDoorController.startHelper(this) },
            onStopHelper = { askStop = true },
            onOpenWirelessDebugging = ::openWirelessDebugging,
            onOpenLayer = { startActivity(Intent(this, MainActivity::class.java)) },
            onDismissNotice = RemoteDoorController::clearNotice,
            refreshing = refreshing,
        )

        if (askCode) {
            PairingCodeDialog(
                onPair = { code ->
                    askCode = false
                    val app = applicationContext
                    RemoteDoorController.pairWithCode(app, code) { r ->
                        if (r.isSuccess) PairingNotificationReceiver.cancel(app)
                    }
                },
                onOpenWirelessDebugging = ::openWirelessDebugging,
                onDismiss = { askCode = false },
            )
        }
        if (askStop) {
            StopHelperDialog(
                doorOpen = state.doorOpen,
                onStop = {
                    askStop = false
                    RemoteDoorController.stopHelper(this)
                },
                onDismiss = { askStop = false },
            )
        }
    }

    private fun refresh() {
        if (refreshing) return
        refreshing = true
        RemoteDoorController.refreshHelperStatus(this) {
            lifecycleScope.launch {
                // The check takes a few ms; hold the hairline long enough to be seen.
                delay(400)
                refreshing = false
            }
        }
    }

    /**
     * Wireless debugging has no public intent of its own. The extras ask Settings
     * to scroll to and highlight its row; a Settings that ignores them still
     * opens Developer options.
     */
    private fun openWirelessDebugging() {
        val key = "toggle_adb_wireless"
        val dev = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
            .putExtra(":settings:fragment_args_key", key)
            .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", key) })
        runCatching { startActivity(dev) }.onFailure {
            Toast.makeText(this, "Turn on Developer options in Settings first.", Toast.LENGTH_LONG).show()
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    companion object {
        fun intent(ctx: Context): Intent =
            Intent(ctx, RemoteDoorActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
