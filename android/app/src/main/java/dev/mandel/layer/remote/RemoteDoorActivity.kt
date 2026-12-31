package dev.mandel.layer.remote

import dev.mandel.layer.client.feedback.ShakeFeedback
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import dev.mandel.layer.remote.adb.Mdns
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Hosts [RemoteDoorScreen]: live state, the clock, runtime permissions, and Android settings handoffs. */
class RemoteDoorActivity : ComponentActivity() {
    private var tick by mutableLongStateOf(0L)
    private var refreshing by mutableStateOf(false)

    private enum class PendingPermissionAction { PAIR, START_HELPER, LOCAL_NET_ONLY }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ShakeFeedback.attach(this, "Layer") { "RemoteDoor" }
        RemoteDoorController.init(this)
        runClock()
        watchLiveMdnsWhileNeeded()
        setContent {
            RemoteDoorTheme(dark = isSystemInDarkTheme()) { Content() }
        }
    }

    override fun onResume() {
        super.onResume()
        RemoteDoorController.updateLocalNetworkPermission(Mdns.needsLocalNetworkPermission(this))
        RemoteDoorController.updateWifiConnected(HelperBootstrap.hasWifi(this))
        // Back from Settings, or after a restart: is the helper really there?
        RemoteDoorController.refreshHelperStatus(this) {
            val s = RemoteDoorController.state.value
            if (s.paired && !s.helperReady && s.wifiConnected && s.autoStartHelper) {
                HelperSupervisor.requestSilentStart(applicationContext, "screen_resume")
            }
        }
    }

    /**
     * While this screen is visible on Wi-Fi with a stopped helper, passively watch mDNS for
     * Wireless debugging so toggling it in split-screen starts the helper automatically with
     * zero port typing. Always closes NsdManager discovery immediately on stop or helper ready.
     */
    private fun watchLiveMdnsWhileNeeded() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RemoteDoorController.state
                    .map { it.paired && !it.helperReady && it.wifiConnected && it.autoStartHelper }
                    .distinctUntilChanged()
                    .collectLatest { shouldWatch ->
                        if (!shouldWatch) return@collectLatest
                        val handle = Mdns.watchConnect(applicationContext) { port ->
                            HelperSupervisor.requestSilentStart(
                                ctx = applicationContext,
                                reason = "live_mdns",
                                portOverride = port,
                                bypassCooldown = true,
                            )
                        }
                        try {
                            awaitCancellation()
                        } finally {
                            runCatching { handle.close() }
                        }
                    }
            }
        }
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
        var askHelperPort by rememberSaveable { mutableStateOf(false) }
        var askStop by rememberSaveable { mutableStateOf(false) }
        var pendingAction by remember { mutableStateOf<PendingPermissionAction?>(null) }
        var askedLocalNetOnce by rememberSaveable { mutableStateOf(false) }

        fun beginPairingAfterPerms() {
            val missingLocalNet = Mdns.needsLocalNetworkPermission(this)
            RemoteDoorController.updateLocalNetworkPermission(missingLocalNet)
            if (missingLocalNet) {
                RemoteDoorController.setNotice(
                    "Local network permission is off. Allow it so Layer can find Wireless debugging automatically, or enter the code and port manually.",
                )
                askCode = true
            } else {
                // Without notifications there is nowhere to reply, so type the code here instead.
                if (PairingNotificationReceiver.showPrompt(this)) openWirelessDebugging() else askCode = true
            }
        }

        fun beginStartHelperAfterPerms() {
            val missingLocalNet = Mdns.needsLocalNetworkPermission(this)
            RemoteDoorController.updateLocalNetworkPermission(missingLocalNet)
            if (missingLocalNet) {
                RemoteDoorController.setNotice(
                    "Local network permission is off. Allow it to find Wireless debugging automatically, or enter the port shown on the Wireless debugging screen.",
                )
                askHelperPort = true
            } else {
                RemoteDoorController.startHelper(this)
            }
        }

        val askPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val missingLocalNet = Mdns.needsLocalNetworkPermission(this)
            RemoteDoorController.updateLocalNetworkPermission(missingLocalNet)
            val action = pendingAction
            pendingAction = null
            when (action) {
                PendingPermissionAction.PAIR -> beginPairingAfterPerms()
                PendingPermissionAction.START_HELPER -> beginStartHelperAfterPerms()
                PendingPermissionAction.LOCAL_NET_ONLY -> {
                    if (!missingLocalNet) {
                        RemoteDoorController.clearNotice(this)
                    } else {
                        RemoteDoorController.setNotice(
                            "Local network permission is still off. Open App info to allow it, or enter the port manually.",
                        )
                    }
                }
                null -> Unit
            }
        }

        val pair: () -> Unit = {
            val needed = buildList {
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (Mdns.needsLocalNetworkPermission(this@RemoteDoorActivity)) {
                    add(Mdns.PERMISSION_ACCESS_LOCAL_NETWORK)
                }
            }
            if (needed.isNotEmpty()) {
                if (Mdns.PERMISSION_ACCESS_LOCAL_NETWORK in needed) askedLocalNetOnce = true
                pendingAction = PendingPermissionAction.PAIR
                askPerms.launch(needed.toTypedArray())
            } else {
                beginPairingAfterPerms()
            }
        }

        val startHelper: () -> Unit = {
            if (Mdns.needsLocalNetworkPermission(this)) {
                askedLocalNetOnce = true
                pendingAction = PendingPermissionAction.START_HELPER
                askPerms.launch(arrayOf(Mdns.PERMISSION_ACCESS_LOCAL_NETWORK))
            } else {
                RemoteDoorController.startHelper(this)
            }
        }

        val requestLocalNetwork: () -> Unit = {
            if (Mdns.needsLocalNetworkPermission(this)) {
                if (!askedLocalNetOnce || shouldShowRequestPermissionRationale(Mdns.PERMISSION_ACCESS_LOCAL_NETWORK)) {
                    askedLocalNetOnce = true
                    pendingAction = PendingPermissionAction.LOCAL_NET_ONLY
                    askPerms.launch(arrayOf(Mdns.PERMISSION_ACCESS_LOCAL_NETWORK))
                } else {
                    openAppSettings()
                }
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
            onStartHelper = startHelper,
            onStartHelperWithPort = { askHelperPort = true },
            onStopHelper = { askStop = true },
            onOpenWirelessDebugging = ::openWirelessDebugging,
            onOpenLayer = { startActivity(Intent(this, MainActivity::class.java)) },
            onRetryTunnel = { RemoteDoorController.reconnectTunnel(this) },
            onOpenTailscale = ::openTailscale,
            onRequestLocalNetwork = requestLocalNetwork,
            onToggleAutoStart = { RemoteDoorController.setAutoStartHelper(this, it) },
            onCopyDiagnostics = { copyDiagnostics(state) },
            onDismissNotice = { RemoteDoorController.clearNotice(this) },
            refreshing = refreshing,
        )

        if (askCode) {
            PairingCodeDialog(
                onPair = { code, portOverride ->
                    askCode = false
                    val app = applicationContext
                    RemoteDoorController.pairWithCode(app, code, portOverride) { r ->
                        if (r.isSuccess) PairingNotificationReceiver.cancel(app)
                    }
                },
                onOpenWirelessDebugging = ::openWirelessDebugging,
                onDismiss = { askCode = false },
                portRequired = state.localNetworkPermissionMissing,
            )
        }
        if (askHelperPort) {
            HelperPortDialog(
                onStart = { port ->
                    askHelperPort = false
                    RemoteDoorController.startHelper(applicationContext, portOverride = port)
                },
                onOpenWirelessDebugging = ::openWirelessDebugging,
                onDismiss = { askHelperPort = false },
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

    private fun copyDiagnostics(state: DoorSnapshot) {
        val text = HelperSupervisor.buildDiagnostics(this, state)
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("Layer helper diagnostics", text))
        Toast.makeText(this, "Diagnostics copied", Toast.LENGTH_SHORT).show()
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
    }

    private fun openTailscale() {
        val launch = packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launch != null) {
            runCatching { startActivity(launch) }
            return
        }
        runCatching {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
