package dev.mandel.layer

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.client.feedback.ShakeFeedback
import dev.mandel.layer.feedback.FeedbackActivity
import dev.mandel.layer.inference.InferenceStore
import dev.mandel.layer.inference.ModelCatalog
import dev.mandel.layer.inference.ui.AiModelsActivity
import dev.mandel.layer.remote.RemoteDoorActivity
import dev.mandel.layer.remote.RemoteDoorController
import dev.mandel.layer.remote.adb.Mdns
import dev.mandel.layer.ui.LayerTheme
import dev.mandel.layer.ui.formatRelativeTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Setup, status, waiting approvals, and manual sync for Layer on this phone. */
class MainActivity : ComponentActivity() {
    private val state = MutableStateFlow(HomeState())
    private var tick by mutableLongStateOf(0L)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val loadIo = Dispatchers.IO.limitedParallelism(1)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val syncIo = Dispatchers.IO.limitedParallelism(1)

    private val syncing = AtomicBoolean(false)
    private val reloadQueued = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var cachedAiModels: String = ""
    @Volatile private var cachedAiGrants: String = ""

    private val changes = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = scheduleReload()
    }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        RemoteDoorController.updateLocalNetworkPermission(Mdns.needsLocalNetworkPermission(this))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Layer.init(this)
        RemoteDoorController.init(this)
        ShakeFeedback.attach(
            activity = this,
            appName = "Layer",
            screenProvider = { "Home" },
            stateProvider = { layerDebugState() },
        )

        if (savedInstanceState == null) {
            intent?.data?.let(::queueJoinLink)
            requestStartupPermissions()
        }

        observeDoorAndBt()
        runClock()

        setContent {
            val uiState by state.collectAsState()
            val nowMs = remember(uiState, tick) { System.currentTimeMillis() }
            LayerTheme(dark = isSystemInDarkTheme()) {
                HomeScreen(
                    state = uiState,
                    nowMs = nowMs,
                    onSyncNow = ::triggerSync,
                    onBluetoothSync = ::startBluetoothSync,
                    onOpenAccess = { startActivity(Intent(this, AccessActivity::class.java)) },
                    onOpenAiModels = { startActivity(Intent(this, AiModelsActivity::class.java)) },
                    onOpenFeedback = { startActivity(FeedbackActivity.intent(this)) },
                    onOpenRemoteDoor = { startActivity(Intent(this, RemoteDoorActivity::class.java)) },
                    onOpenTrash = { startActivity(Intent(this, TrashActivity::class.java)) },
                    onWaitingAction = ::handleWaitingAction,
                    onCreateDevice = ::createDevice,
                    onSubmitJoinLink = { raw -> queueJoinLink(Uri.parse(raw.trim())) },
                    onConfirmJoin = ::applyConfirmedJoin,
                    onDismissJoin = { state.update { it.copy(pendingJoin = null) } },
                    onCopyText = ::copyToClipboard,
                    onWriteTestRecord = ::writeTestRecord,
                    onDismissNotice = { state.update { it.copy(notice = null, noticeIsError = false) } },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let(::queueJoinLink)
    }

    override fun onResume() {
        super.onResume()
        contentResolver.registerContentObserver(Uri.parse("content://${Layer.AUTHORITY}"), true, changes)
        RemoteDoorController.updateLocalNetworkPermission(Mdns.needsLocalNetworkPermission(this))
        RemoteDoorController.refreshHelperStatus(this)
        // Load cached/local state first so UI paints immediately even if woodear is unreachable, then sync.
        lifecycleScope.launch {
            reloadLocalState()
            if (Layer.hasDevice && Layer.joined) {
                triggerSync(silent = true)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        contentResolver.unregisterContentObserver(changes)
    }

    private fun requestStartupPermissions() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Mdns.needsLocalNetworkPermission(this@MainActivity)) add(Mdns.PERMISSION_ACCESS_LOCAL_NETWORK)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (perms.isNotEmpty()) {
            askPermissions.launch(perms.toTypedArray())
        }
    }

    private fun observeDoorAndBt() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    RemoteDoorController.state.collectLatest { door ->
                        state.update { it.copy(door = door) }
                    }
                }
                launch {
                    BtSyncService.running.collectLatest { running ->
                        state.update { it.copy(sync = it.sync.copy(btSyncing = running)) }
                        if (!running) scheduleReload()
                    }
                }
            }
        }
    }

    private fun runClock() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RemoteDoorController.state.map { it.doorOpen }.distinctUntilChanged().collectLatest { open ->
                    val step = if (open) 5_000L else 30_000L
                    while (true) {
                        tick++
                        delay(step)
                    }
                }
            }
        }
    }

    private fun scheduleReload() {
        if (!reloadQueued.compareAndSet(false, true)) return
        lifecycleScope.launch {
            reloadQueued.set(false)
            reloadLocalState()
        }
    }

    private suspend fun reloadLocalState() {
        val app = applicationContext
        val snapshot = withContext(loadIo) { readLocalSnapshot(app) }
        state.update { cur ->
            snapshot.copy(
                door = cur.door,
                sync = snapshot.sync.copy(
                    syncing = cur.sync.syncing,
                    btSyncing = BtSyncService.running.value,
                ),
                pendingJoin = cur.pendingJoin,
                notice = cur.notice,
                noticeIsError = cur.noticeIsError,
            )
        }
    }

    private fun readLocalSnapshot(app: android.content.Context): HomeState {
        if (!Layer.hasDevice) {
            return HomeState(phase = HomePhase.NeedsDevice(Build.MODEL))
        }

        val deviceId = runCatching { Layer.deviceId() }.getOrElse { e ->
            return HomeState(
                phase = HomePhase.Broken(
                    summary = HomeModel.humanizeSyncError(e.message) ?: "This phone's Layer key couldn't be read.",
                    detail = e.message ?: e.toString(),
                ),
            )
        }
        val card = runCatching { Layer.card() }.getOrDefault("")
        val addCmd = if (card.isNotBlank()) "layer add $card" else ""

        if (!Layer.joined) {
            return HomeState(
                phase = HomePhase.NeedsJoin(deviceId = deviceId, addCommand = addCmd),
                deviceId = deviceId,
                addCommand = addCmd,
            )
        }

        val (syncAt, syncRaw) = Layer.lastSync()
        val (btAt, btRaw) = Layer.lastBt()
        val syncStatus = Layer.syncStatus()
        val lastOkAt = syncStatus.optLong("lastOkAt", 0L)
        val syncErrorRaw = syncStatus.optString("error").takeIf { !syncStatus.isNull("error") && it.isNotEmpty() }

        // Only open/read the Go node if already open or previously synced; otherwise avoid stalling on a network dial.
        var statusJson: JSONObject? = null
        var openError: String? = null
        if (Layer.isOpen || lastOkAt > 0L) {
            runCatching { Layer.status() }
                .onSuccess { statusJson = it }
                .onFailure { openError = it.message ?: it.toString() }
        }

        val devices = HomeModel.parseDevices(statusJson)
        val deviceName = statusJson?.optString("name").orEmpty().ifBlank { Build.MODEL }
        val rosterVersion = statusJson?.optInt("roster", 0) ?: 0
        val pendingChanges = statusJson?.optInt("pending", 0) ?: 0
        val rejectedCount = statusJson?.optJSONArray("rejected")?.length() ?: 0

        val nowMs = System.currentTimeMillis()
        val waitingItems = if (statusJson != null) {
            runCatching { Waiting.load(app, nowMs) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val waitingUi = HomeModel.mapWaiting(waitingItems, nowMs, ::formatRelativeTime)

        val accessSummary = runCatching {
            val policy = JSONObject(Layer.access.snapshot())
            val appsCount = (policy.optJSONObject("namespaces")?.length() ?: 0)
            val reqCount = policy.optJSONArray("requests")?.length() ?: 0
            appsCount to reqCount
        }.getOrNull()

        // Cache non-secret AI model & grant summary off-main (NEVER call listAccounts(), which decrypts secrets).
        runCatching {
            val infStore = InferenceStore(app)
            val dlStates = infStore.listDownloadStates()
            cachedAiModels = ModelCatalog.ALL_MODELS.joinToString(",") { spec ->
                val st = when {
                    ModelCatalog.isInstalled(app, spec.id) -> "ready"
                    else -> dlStates[spec.id]?.status ?: "none"
                }
                "${spec.id}:$st"
            }
            cachedAiGrants = infStore.listGrants().joinToString(",") { g ->
                val appShort = g.principal.substringAfterLast('.')
                val flags = buildString {
                    if (g.localAllowed) append('L')
                    if (g.cloudAllowed) append('C')
                    if (isEmpty()) append('-')
                }
                "$appShort:$flags"
            }
        }

        val testRecords = if (statusJson != null) {
            runCatching {
                val n = Layer.node()
                val ids = JSONArray(n.iDs("test.ping"))
                (0 until ids.length()).mapNotNull { i ->
                    val id = ids.getString(i)
                    val rec = runCatching { JSONObject(n.get("test.ping", id)) }.getOrNull() ?: return@mapNotNull null
                    TestRecordUi(
                        id = id,
                        atMs = rec.optLong("at", 0L),
                        model = rec.optString("model", ""),
                    )
                }.sortedByDescending { it.atMs }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val phase = when {
            statusJson != null || lastOkAt > 0L -> HomePhase.Ready
            else -> HomePhase.AwaitingApproval(
                deviceId = deviceId,
                addCommand = addCmd,
                errorSummary = HomeModel.humanizeSyncError(openError ?: syncErrorRaw),
            )
        }

        return HomeState(
            phase = phase,
            deviceName = deviceName,
            deviceId = deviceId,
            rosterVersion = rosterVersion,
            addCommand = addCmd,
            sync = SyncUi(
                lastSyncAt = syncAt,
                lastOkAt = lastOkAt,
                lastSyncRaw = syncRaw,
                errorSummary = HomeModel.humanizeSyncError(syncErrorRaw ?: openError),
                pendingChanges = pendingChanges,
                rejectedSegments = rejectedCount,
                lastBtAt = btAt,
                lastBtSummary = HomeModel.humanizeBtResult(btRaw),
            ),
            waiting = waitingUi,
            devices = devices,
            accessAppCount = accessSummary?.first,
            accessRequestCount = accessSummary?.second ?: 0,
            testRecords = testRecords,
        )
    }

    private fun triggerSync() = triggerSync(silent = false)

    private fun triggerSync(silent: Boolean) {
        if (!Layer.hasDevice || !Layer.joined) return
        if (!syncing.compareAndSet(false, true)) return
        state.update { it.copy(sync = it.sync.copy(syncing = true)) }
        lifecycleScope.launch {
            val result = withContext(syncIo) { Layer.syncNow() }
            syncing.set(false)
            state.update { cur ->
                val errorMsg = result.exceptionOrNull()?.let { HomeModel.humanizeSyncError(it.message) }
                cur.copy(
                    sync = cur.sync.copy(syncing = false),
                    notice = if (!silent && errorMsg != null) errorMsg else cur.notice,
                    noticeIsError = if (!silent && errorMsg != null) true else cur.noticeIsError,
                )
            }
            reloadLocalState()
        }
    }

    private fun startBluetoothSync() {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            askPermissions.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
            state.update {
                it.copy(
                    notice = "Allow Nearby devices permission, then tap Other phone again.",
                    noticeIsError = true,
                )
            }
            return
        }
        runCatching { BtSyncService.start(this, 120_000) }
            .onSuccess {
                state.update {
                    it.copy(
                        notice = "Listening for 2 minutes. Tap Other phone on your second device too.",
                        noticeIsError = false,
                    )
                }
            }
            .onFailure { e ->
                state.update {
                    it.copy(
                        notice = HomeModel.humanizeBtResult("error: ${e.message}") ?: "Couldn't start Bluetooth sync.",
                        noticeIsError = true,
                    )
                }
            }
    }

    private fun handleWaitingAction(item: WaitingUi) {
        when (val kind = item.kind) {
            is WaitingUi.Kind.DeviceApproval -> {
                val i = Waiting.allowIntent(this, kind.item)
                if (i == null) {
                    state.update {
                        it.copy(
                            notice = "${kind.item.app} isn't installed on this phone; allow it from a device that has it.",
                            noticeIsError = true,
                        )
                    }
                } else {
                    runCatching { startActivity(i) }.onFailure {
                        state.update { cur -> cur.copy(notice = "Couldn't open ${kind.item.app}.", noticeIsError = true) }
                    }
                }
            }
            is WaitingUi.Kind.SelfAwaitingApproval -> {
                state.update {
                    it.copy(
                        notice = "Approve this phone for ${kind.item.app} from another device that already has access.",
                        noticeIsError = false,
                    )
                }
            }
            is WaitingUi.Kind.AppAccessRequest -> {
                startActivity(Intent(this, AccessActivity::class.java))
            }
            WaitingUi.Kind.SyncRetry -> triggerSync(silent = false)
        }
    }

    private fun createDevice(name: String) {
        lifecycleScope.launch {
            val r = withContext(loadIo) { runCatching { Layer.createDevice(name) } }
            r.onFailure { e ->
                state.update {
                    it.copy(
                        notice = HomeModel.humanizeSyncError(e.message) ?: "Couldn't create device key.",
                        noticeIsError = true,
                    )
                }
            }
            reloadLocalState()
        }
    }

    private fun queueJoinLink(uri: Uri) {
        if (uri.scheme != "layer" || uri.host != "join") return
        val parsed = HomeModel.parseJoinLink(uri.toString(), alreadyJoined = Layer.joined)
        parsed.onSuccess { req ->
            state.update { it.copy(pendingJoin = req) }
        }.onFailure { e ->
            state.update { it.copy(notice = e.message ?: "Invalid join link.", noticeIsError = true) }
        }
    }

    private fun applyConfirmedJoin(req: JoinRequest) {
        state.update { it.copy(pendingJoin = null) }
        lifecycleScope.launch {
            withContext(loadIo) {
                Layer.applyJoin(req.pinned, req.peers)
                Layer.schedulePeriodic()
                Nightly.schedule(this@MainActivity)
            }
            state.update {
                it.copy(
                    notice = "Joined. Once woodear has added this phone, sync will connect automatically.",
                    noticeIsError = false,
                )
            }
            reloadLocalState()
            triggerSync(silent = true)
        }
    }

    private fun writeTestRecord() {
        lifecycleScope.launch {
            val r = withContext(syncIo) {
                runCatching {
                    val n = Layer.node()
                    val me = JSONObject(n.status()).getString("name")
                    n.set(
                        "test.ping",
                        me,
                        JSONObject().put("at", System.currentTimeMillis()).put("model", Build.MODEL).toString(),
                    )
                    n.flush()
                    Layer.onChange()
                }
            }
            r.onSuccess {
                state.update { it.copy(notice = "Test record written and queued for sync.", noticeIsError = false) }
            }.onFailure { e ->
                state.update {
                    it.copy(
                        notice = HomeModel.humanizeSyncError(e.message) ?: "Couldn't write test record.",
                        noticeIsError = true,
                    )
                }
            }
            reloadLocalState()
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        runCatching {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText(label, text))
        }
        state.update { it.copy(notice = "Copied to clipboard.", noticeIsError = false) }
    }

    private fun layerDebugState(): Map<String, String> {
        val s = state.value
        val phaseLabel = when (s.phase) {
            HomePhase.Loading -> "loading"
            is HomePhase.NeedsDevice -> "needs_device"
            is HomePhase.NeedsJoin -> "needs_join"
            is HomePhase.AwaitingApproval -> "awaiting_approval"
            HomePhase.Ready -> "ready"
            is HomePhase.Broken -> "broken"
        }
        val out = LinkedHashMap<String, String>()
        out["phase"] = phaseLabel
        out["syncing"] = (s.sync.syncing || s.sync.btSyncing).toString()
        if (s.sync.lastOkAt > 0L) {
            out["last_ok_age_s"] = ((System.currentTimeMillis() - s.sync.lastOkAt) / 1000L).coerceAtLeast(0L).toString()
        }
        s.sync.errorSummary?.takeIf { it.isNotBlank() }?.let { out["sync_error"] = it }
        out["pending"] = s.sync.pendingChanges.toString()
        out["rejected"] = s.sync.rejectedSegments.toString()
        out["devices"] = s.devices.size.toString()
        out["waiting"] = s.waiting.size.toString()
        s.accessAppCount?.let { out["apps"] = it.toString() }
        out["requests"] = s.accessRequestCount.toString()
        out["door_open"] = s.door.doorOpen.toString()
        cachedAiModels.takeIf { it.isNotEmpty() }?.let { out["models"] = it }
        cachedAiGrants.takeIf { it.isNotEmpty() }?.let { out["ai_grants"] = it }
        return out
    }
}
