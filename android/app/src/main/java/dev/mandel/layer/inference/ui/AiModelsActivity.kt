package dev.mandel.layer.inference.ui

import dev.mandel.layer.client.feedback.ShakeFeedback
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.StatFs
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.mandel.layer.R
import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.inference.AsrArchitecture
import dev.mandel.layer.inference.CloudModelCatalog
import dev.mandel.layer.inference.CloudModelOption
import dev.mandel.layer.inference.InferenceGrant
import dev.mandel.layer.inference.InferenceStore
import dev.mandel.layer.inference.LocalModelSpec
import dev.mandel.layer.inference.ModelCatalog
import dev.mandel.layer.inference.ModelDownloadRecord
import dev.mandel.layer.inference.ModelDownloader
import dev.mandel.layer.inference.ModelKind
import dev.mandel.layer.inference.UsageRecord
import dev.mandel.layer.inference.providers.ChatGptAuth
import dev.mandel.layer.inference.providers.OpenRouterEngine
import dev.mandel.layer.inference.providers.PkceValidationResult
import dev.mandel.layer.ui.BusyLine
import dev.mandel.layer.ui.LayerTheme
import dev.mandel.layer.ui.LayerTopBar
import dev.mandel.layer.ui.PillShape
import dev.mandel.layer.ui.SectionTitle
import dev.mandel.layer.ui.TileShape
import dev.mandel.layer.ui.TwoPaneMin
import dev.mandel.layer.ui.formatRelativeTime
import dev.mandel.layer.ui.screenGutter
import dev.mandel.layer.inference.search.SearchProviders
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

// ---------------------------------------------------------------------------------------------
// UI state (pure in-memory snapshots; every disk / IPC / JSON read happens on Dispatchers.IO)
// ---------------------------------------------------------------------------------------------

private data class AppGrantRow(
    val pkg: String,
    val label: String,
    val installed: Boolean,
    val cloudProhibited: Boolean,
    val grant: InferenceGrant,
)

/** Decoded, display-ready cloud account (no secrets, no JSON in composition). */
private data class AccountUi(
    val id: String,
    /** Active model id from `meta.model`; null until the live catalog picks one (never a hard-coded default). */
    val model: String?,
    val zdrOnly: Boolean,
    val email: String?,
)

/**
 * Per-account live model catalog: the cached list paints on frame 0 (§2) and is replaced in place
 * when a background refresh returns. A failed refresh never clears what is already known.
 */
private data class CloudModelsUi(
    val models: List<CloudModelOption> = emptyList(),
    /** When [models] was fetched from the provider (0 when nothing has ever been fetched). */
    val updatedAtMs: Long = 0L,
    val refreshing: Boolean = false,
    /** Plain-English reason the most recent refresh failed (§6), or null. */
    val error: String? = null,
)

/** A browser sign-in currently in flight for [accountId]. */
private data class AuthBusy(val accountId: String, val label: String)

/** What can be done with a search provider. Only the button for the one under way says so. */
internal enum class SearchAction(private val idle: String, private val underWay: String) {
    CONNECT("Connect", "Connecting…"), TEST("Test", "Testing…"), DISCONNECT("Disconnect", "Disconnecting…");

    fun label(busy: SearchAction?) = if (busy == this) underWay else idle
}

/** Calm plain-English feedback, scoped to the card it concerns when [accountId] is set (§4, §6). */
private data class Notice(val text: String, val isError: Boolean, val accountId: String? = null)

/** An app sent the user here to approve AI access (deep link from Scroll, Pods, …). */
private data class AccessRequest(
    val pkg: String,
    val label: String,
    val cloudProhibited: Boolean,
    /** True when we were opened on top of the requesting app, so granting can return straight to it. */
    val fromOtherApp: Boolean,
)

/** Optimistic download status shown on the very next frame after a tap (§1). */
private data class PendingOp(val status: String, val atMs: Long)

/** Disk measurements taken together on IO so the header and per-model sizes never disagree. */
private data class StorageSnapshot(val usedBytes: Long, val perModel: Map<String, Long>, val freeBytes: Long)

/** Speech preferences read together on the same dispatcher as writes. */
private data class SpeechSelection(val preferredAsrId: String?, val selectedAsrId: String, val preferredTtsId: String?)

private data class AiUiState(
    val loaded: Boolean = false,
    val accounts: Map<String, AccountUi> = emptyMap(),
    /** Live / cached model catalogs, keyed by connected account id. */
    val cloudModels: Map<String, CloudModelsUi> = emptyMap(),
    val grants: List<AppGrantRow> = emptyList(),
    val usage: List<UsageRecord> = emptyList(),
    /** [ModelCatalog.totalDiskUsageBytes]: installed Gemma + ASR files plus any partial / staged downloads. */
    val usedModelBytes: Long = 0L,
    /** Measured per-model footprint ([ModelCatalog.diskUsageBytes]), keyed by model id. */
    val modelDiskBytes: Map<String, Long> = emptyMap(),
    val freeStorageBytes: Long = -1L,
    /** The user's explicit transcription choice, or null when they never picked one. */
    val preferredAsrModelId: String? = null,
    /** The transcription model apps get right now ([ModelCatalog.resolvePreferredAsr]). */
    val selectedAsrModelId: String? = null,
    val preferredTtsModelId: String? = null,
    val braveConnected: Boolean = false,
    val searchBusy: SearchAction? = null,
    val authBusy: AuthBusy? = null,
    val notice: Notice? = null,
    val request: AccessRequest? = null,
)

/**
 * Layer's "AI & Models" control surface:
 * - On-device model manager, grouped by role: Gemma 4 E2B / E4B (language & vision) and
 *   the ASR catalog (speech transcription, with a one-tap choice of which installed model is
 *   active). Real byte progress, pause/resume/cancel/remove.
 * - Cloud accounts: OpenRouter (OAuth PKCE or API key + ZDR), ChatGPT subscription (official SIWC
 *   loopback PKCE), and OpenAI and Gemini API keys
 * - Web search: a Brave Search API key, kept apart from the model accounts
 * - Per-app inference grants (On-device & Cloud switches; Pass & Codes locked to local-only)
 * - One-tap approval when an app deep-links here ([ACTION_REQUEST_ACCESS])
 * - Metadata-only usage log
 */
class AiModelsActivity : ComponentActivity() {
    private lateinit var store: InferenceStore
    private lateinit var chatGptAuth: ChatGptAuth

    /** Created off the main thread: ModelDownloader's constructor reads SQLite (§1). */
    private val downloader = MutableStateFlow<ModelDownloader?>(null)
    private val uiState = MutableStateFlow(AiUiState())
    private val pendingOps = MutableStateFlow<Map<String, PendingOp>>(emptyMap())

    private var chatGptSignInJob: Job? = null
    private var openRouterSignInJob: Job? = null
    private val modelRefreshJobs = HashMap<String, Job>()

    /** One FIFO lane for speech preferences: reads always see every pick made before them. */
    private val speechIo = Dispatchers.IO.limitedParallelism(1)

    /** Bumped per pick (main thread only); a selection read started before the latest pick is dropped. */
    private var speechPickSeq = 0

    private var requestPkg: String? = null
    private var requestDismissed = false

    /** Live model lists are refreshed once per screen open, after the first local hydration. */
    private var refreshModelsOnLoad = true

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ShakeFeedback.attach(this, "Layer") { "AiModels" }
        // Both constructors are allocation-only (SQLiteOpenHelper opens lazily on first query).
        store = InferenceStore.shared(this)
        chatGptAuth = ChatGptAuth(store)
        requestDismissed = savedInstanceState?.getBoolean(STATE_REQUEST_DISMISSED) ?: false
        // Folding / unfolding recreates the activity; that isn't a new open, so don't refetch.
        refreshModelsOnLoad = savedInstanceState == null

        lifecycleScope.launch {
            downloader.value = withContext(Dispatchers.IO) { ModelDownloaderHolder.get(this@AiModelsActivity, store) }
        }

        captureAccessRequest(intent)
        if (savedInstanceState == null) handleAuthIntent(intent)

        setContent {
            val state by uiState.collectAsState()
            val dl by downloader.collectAsState()
            val downloads: Map<String, ModelDownloadRecord> = dl?.states?.collectAsState()?.value ?: emptyMap()
            val pending by pendingOps.collectAsState()
            // Re-measure disk whenever any model changes state (finished, removed, discarded, paused),
            // so the "On this device" footprint stays honest without polling the filesystem.
            val statusKey = remember(downloads) { downloads.mapValues { it.value.status } }
            // The active speech models can change with it (new install, or the active one removed).
            LaunchedEffect(statusKey) {
                if (statusKey.isNotEmpty()) {
                    refreshStorage()
                    refreshSpeechSelection()
                }
            }
            LayerTheme(dark = isSystemInDarkTheme()) {
                AiModelsScreen(
                    state = state,
                    downloaderReady = dl != null,
                    downloads = downloads,
                    pending = pending,
                    onBack = ::finish,
                    onDownload = { id -> runDownloadOp(id, ModelDownloader.STATUS_DOWNLOADING, settlesSynchronously = false) { it.startOrResume(id) } },
                    onPauseDownload = { id -> runDownloadOp(id, ModelDownloader.STATUS_PAUSED) { it.pause(id) } },
                    onDiscardDownload = { id -> runDownloadOp(id, ModelDownloader.STATUS_NONE) { it.cancel(id) } },
                    onRemoveModel = { id -> runDownloadOp(id, ModelDownloader.STATUS_NONE) { it.deleteInstalled(id) } },
                    onUseSpeechModel = ::useSpeechModel,
                    onConnectOpenRouterOAuth = ::startOpenRouterPkce,
                    onSaveOpenRouterKey = ::saveOpenRouterKey,
                    onSetModel = ::setAccountModel,
                    onRefreshModels = { id -> refreshCloudModels(id) },
                    onSetZdrOnly = ::setOpenRouterZdr,
                    onDisconnectAccount = ::disconnectAccount,
                    onConnectChatGpt = ::startChatGptSignIn,
                    onCancelAuth = ::cancelActiveAuth,
                    onSaveOpenAiKey = ::saveOpenAiKey,
                    onSaveGeminiKey = ::saveGeminiKey,
                    onConnectBraveSearch = ::connectBraveSearch,
                    onTestBraveSearch = ::testBraveSearch,
                    onDisconnectBraveSearch = ::disconnectBraveSearch,
                    onUpdateGrant = { pkg, local, cloud -> updateGrant(pkg, local, cloud) },
                    onGrantRequest = ::grantRequest,
                    onDismissRequest = ::dismissRequest,
                    onReturnToRequester = ::finish,
                    onDismissNotice = { uiState.update { it.copy(notice = null) } },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_REQUEST_DISMISSED, requestDismissed)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureAccessRequest(intent)
        handleAuthIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch(Dispatchers.IO) {
            downloader.filterNotNull().first().refreshFromDisk()
        }
        reloadState()
    }

    // ---- Access request deep link -----------------------------------------------------------

    private fun captureAccessRequest(intent: Intent?) {
        if (intent == null || intent.data?.scheme == "layer") return
        val explicit = intent.getStringExtra(EXTRA_REQUESTING_PACKAGE)?.trim()?.takeIf { it.isNotEmpty() }
        val fromReferrer = referrer?.takeIf { it.scheme == "android-app" }?.host
        val pkg = (explicit ?: fromReferrer)?.takeIf { it != packageName } ?: return
        if (pkg != requestPkg) requestDismissed = false
        requestPkg = pkg
    }

    private fun grantRequest(local: Boolean, cloud: Boolean, returnNow: Boolean) {
        val req = uiState.value.request ?: return
        updateGrant(req.pkg, local, cloud) {
            if (returnNow) finish()
        }
    }

    private fun dismissRequest() {
        val req = uiState.value.request
        requestDismissed = true
        uiState.update { it.copy(request = null) }
        if (req?.fromOtherApp == true) finish()
    }

    // ---- State loading ----------------------------------------------------------------------

    private val searches by lazy { SearchProviders(store) }
    private var searchSeq = 0

    private fun connectBraveSearch(key: String) =
        searchAction(SearchAction.CONNECT, "Brave Search connected.") { searches.connect("brave", key) }

    private fun testBraveSearch() =
        searchAction(SearchAction.TEST, "Brave Search is working.") { searches.test("brave") }

    private fun disconnectBraveSearch() =
        searchAction(SearchAction.DISCONNECT, "Brave Search disconnected.") {
            searches.disconnect("brave")
            null
        }

    private fun searchAction(kind: SearchAction, success: String, action: suspend () -> InferenceError?) {
        if (uiState.value.searchBusy != null) return
        uiState.update { it.copy(searchBusy = kind, notice = null) }
        lifecycleScope.launch {
            val (error, connected) = withContext(Dispatchers.IO) {
                val message = try {
                    action()?.let {
                        if (it.code == InferenceErrorCode.SIGN_IN_REQUIRED) "Brave didn't accept this API key. Check it and connect again."
                        else it.message
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    "Could not update Brave Search."
                }
                message to ("brave" in searches.capabilities())
            }
            searchSeq++
            uiState.update { it.copy(searchBusy = null, braveConnected = connected,
                notice = Notice(error ?: success, isError = error != null, accountId = "brave")) }
        }
    }

    private fun reloadState() {
        val searchSnapshot = searchSeq
        val reqPkg = requestPkg.takeUnless { requestDismissed }
        val fromOtherApp = !isTaskRoot
        val pickSeq = speechPickSeq
        lifecycleScope.launch {
            val snap = withContext(Dispatchers.IO) {
                val accounts = store.listAccounts().associate { acc ->
                    acc.id to AccountUi(
                        id = acc.id,
                        model = acc.meta.optString("model").trim().takeIf { it.isNotEmpty() },
                        zdrOnly = acc.meta.optBoolean("zdr_only", false),
                        email = acc.meta.optString("email").takeIf { it.isNotBlank() },
                    )
                }
                // Cached catalogs (one small settings row each) so the selected model's label paints on frame 0.
                val catalogs = accounts.keys.associateWith { id ->
                    val cached = store.getCachedCloudCatalog(id)
                    CloudModelsUi(models = cached.models, updatedAtMs = cached.updatedAtMs)
                }
                val knownPkgs = LinkedHashSet<String>().apply {
                    addAll(SUITE_PACKAGES)
                    for (g in store.listGrants()) add(g.principal)
                    if (reqPkg != null) add(reqPkg)
                }
                val grantRows = knownPkgs.mapNotNull { pkg ->
                    val (label, installed) = resolveAppLabel(pkg)
                    val g = store.getGrant(pkg)
                    if (!installed && !g.localAllowed && !g.cloudAllowed) return@mapNotNull null
                    AppGrantRow(
                        pkg = pkg,
                        label = label,
                        installed = installed,
                        cloudProhibited = InferenceStore.isCloudProhibited(pkg),
                        grant = g,
                    )
                }.sortedBy { it.label.lowercase(Locale.ROOT) }

                val request = reqPkg?.let { pkg ->
                    val (label, installed) = resolveAppLabel(pkg)
                    if (!installed) null
                    else AccessRequest(
                        pkg = pkg,
                        label = label,
                        cloudProhibited = InferenceStore.isCloudProhibited(pkg),
                        fromOtherApp = fromOtherApp,
                    )
                }

                val storage = readStorageSnapshot()
                val speech = withContext(speechIo) { readSpeechSelection() }

                AiUiState(
                    loaded = true,
                    braveConnected = "brave" in searches.capabilities(),
                    accounts = accounts,
                    cloudModels = catalogs,
                    grants = grantRows,
                    usage = store.recentUsage(USAGE_LOAD_LIMIT),
                    usedModelBytes = storage.usedBytes,
                    modelDiskBytes = storage.perModel,
                    freeStorageBytes = storage.freeBytes,
                    preferredAsrModelId = speech.preferredAsrId,
                    selectedAsrModelId = speech.selectedAsrId,
                    preferredTtsModelId = speech.preferredTtsId,
                    request = request,
                )
            }
            // A model picked while this snapshot was being read wins over it.
            val speechCurrent = pickSeq == speechPickSeq
            uiState.update { cur ->
                snap.copy(
                    preferredAsrModelId = if (speechCurrent) snap.preferredAsrModelId else cur.preferredAsrModelId,
                    preferredTtsModelId = if (speechCurrent) snap.preferredTtsModelId else cur.preferredTtsModelId,
                    selectedAsrModelId = if (speechCurrent) snap.selectedAsrModelId else cur.selectedAsrModelId,
                    // A refresh may have picked a model after this snapshot was read; never regress to "unset".
                    accounts = snap.accounts.mapValues { (id, acc) ->
                        if (acc.model == null) acc.copy(model = cur.accounts[id]?.model) else acc
                    },
                    cloudModels = snap.cloudModels.mapValues { (id, disk) -> mergeCatalog(disk, cur.cloudModels[id]) },
                    authBusy = cur.authBusy,
                    searchBusy = cur.searchBusy,
                    braveConnected = if (searchSnapshot == searchSeq) snap.braveConnected else cur.braveConnected,
                    notice = cur.notice,
                    request = if (requestDismissed) null else snap.request,
                )
            }
            if (refreshModelsOnLoad) {
                refreshModelsOnLoad = false
                snap.accounts.keys.forEach { refreshCloudModels(it) }
            }
        }
    }

    /** Keeps in-flight refresh status and any list newer than the disk snapshot (§2: never regress). */
    private fun mergeCatalog(disk: CloudModelsUi, live: CloudModelsUi?): CloudModelsUi {
        if (live == null) return disk
        val newest = if (live.updatedAtMs > disk.updatedAtMs && live.models.isNotEmpty()) live else disk
        return newest.copy(refreshing = live.refreshing, error = live.error)
    }

    /** Must run on IO: walks model directories and calls StatFs. */
    private fun readStorageSnapshot(): StorageSnapshot {
        val ctx = this@AiModelsActivity
        val perModel = ModelCatalog.ALL_MODELS.associate { it.id to ModelCatalog.diskUsageBytes(ctx, it.id) }
        val free = runCatching { StatFs(ModelCatalog.modelsRoot(ctx).absolutePath).availableBytes }.getOrDefault(-1L)
        return StorageSnapshot(ModelCatalog.totalDiskUsageBytes(ctx), perModel, free)
    }

    private fun refreshStorage() {
        lifecycleScope.launch {
            val snap = withContext(Dispatchers.IO) { readStorageSnapshot() }
            uiState.update {
                it.copy(usedModelBytes = snap.usedBytes, modelDiskBytes = snap.perModel, freeStorageBytes = snap.freeBytes)
            }
        }
    }

    // ---- Active speech models ---------------------------------------------------------

    /** Must run on [speechIo]: reads SQLite and checks installed files. */
    private fun readSpeechSelection(): SpeechSelection {
        val preferred = store.getPreferredAsrModelId()
        return SpeechSelection(preferred, ModelCatalog.resolvePreferredAsr(this, preferred).id, store.getPreferredTtsModelId())
    }

    private fun refreshSpeechSelection() {
        val seq = speechPickSeq
        lifecycleScope.launch { applySpeechSelection(seq, withContext(speechIo) { readSpeechSelection() }) }
    }

    private fun applySpeechSelection(seq: Int, selection: SpeechSelection) {
        if (seq != speechPickSeq) return
        uiState.update {
            it.copy(
                preferredAsrModelId = selection.preferredAsrId,
                selectedAsrModelId = selection.selectedAsrId,
                preferredTtsModelId = selection.preferredTtsId,
            )
        }
    }

    /** "Active" moves on the next frame (§1); the write follows on IO and is read back to confirm it. */
    private fun useSpeechModel(modelId: String) {
        val seq = ++speechPickSeq
        val tts = ModelCatalog.isTtsModel(modelId)
        uiState.update {
            if (tts) it.copy(preferredTtsModelId = modelId)
            else it.copy(preferredAsrModelId = modelId, selectedAsrModelId = modelId)
        }
        lifecycleScope.launch {
            val selection = withContext(speechIo) {
                if (tts) store.setPreferredTtsModelId(modelId) else store.setPreferredAsrModelId(modelId)
                readSpeechSelection()
            }
            applySpeechSelection(seq, selection)
        }
    }

    // ---- Local model downloads --------------------------------------------------------------

    /**
     * Flips the row to [optimisticStatus] on the next frame, then performs the SQLite / file work on IO.
     * The optimistic value yields as soon as the downloader publishes a newer record.
     */
    private fun runDownloadOp(
        modelId: String,
        optimisticStatus: String,
        settlesSynchronously: Boolean = true,
        op: (ModelDownloader) -> Unit,
    ) {
        val marker = PendingOp(optimisticStatus, System.currentTimeMillis())
        pendingOps.update { it + (modelId to marker) }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { op(downloader.filterNotNull().first()) }
            if (!settlesSynchronously) delay(PENDING_FALLBACK_MS)
            pendingOps.update { cur -> if (cur[modelId] == marker) cur - modelId else cur }
            if (optimisticStatus == ModelDownloader.STATUS_NONE) reloadState()
        }
    }

    // ---- Cloud accounts ---------------------------------------------------------------------

    private fun startOpenRouterPkce() {
        openRouterSignInJob?.cancel()
        uiState.update {
            it.copy(
                authBusy = AuthBusy(InferenceStore.ACCOUNT_OPENROUTER, "Finish connecting in your browser…"),
                notice = null,
            )
        }
        openRouterSignInJob = lifecycleScope.launch {
            val res = OpenRouterEngine.signInInteractive { authUri ->
                withContext(Dispatchers.Main) { launchBrowser(authUri) }
            }
            res.onSuccess { key ->
                persistApiKey(InferenceStore.ACCOUNT_OPENROUTER, Provider.OPENROUTER, "OpenRouter", key)
                uiState.update { it.copy(authBusy = null) }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) return@onFailure
                uiState.update {
                    it.copy(
                        authBusy = null,
                        notice = Notice(friendlyAuthError("OpenRouter", err), isError = true, InferenceStore.ACCOUNT_OPENROUTER),
                    )
                }
            }
        }
    }

    private fun handleAuthIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "layer" || uri.host != "auth" || uri.path != "/openrouter") return
        // Return-to-app trampoline after loopback OAuth completed in browser.
        if (uri.getQueryParameter("done") == "1") return
        val code = uri.getQueryParameter("code")
        val callbackState = uri.getQueryParameter("state")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val res = OpenRouterEngine.validatePkceCallback(store.getSetting(KEY_OR_VERIFIER), callbackState)
                // Never clear on StateMismatch: an unsolicited/spoofed intent must not cancel a real login.
                if (res is PkceValidationResult.Valid || res is PkceValidationResult.Expired) {
                    store.setSetting(KEY_OR_VERIFIER, null)
                }
                res
            }
            val verifier = when (result) {
                is PkceValidationResult.StateMismatch -> return@launch
                is PkceValidationResult.Expired -> {
                    uiState.update {
                        it.copy(
                            authBusy = null,
                            notice = Notice(
                                "That OpenRouter sign-in took too long and expired. Please try connecting again.",
                                isError = true,
                                InferenceStore.ACCOUNT_OPENROUTER,
                            ),
                        )
                    }
                    return@launch
                }
                is PkceValidationResult.Missing -> null
                is PkceValidationResult.Valid -> result.codeVerifier
            }
            if (code.isNullOrBlank() || verifier.isNullOrBlank()) {
                uiState.update {
                    it.copy(
                        authBusy = null,
                        notice = Notice("OpenRouter sign-in was cancelled.", isError = true, InferenceStore.ACCOUNT_OPENROUTER),
                    )
                }
                return@launch
            }
            uiState.update {
                it.copy(authBusy = AuthBusy(InferenceStore.ACCOUNT_OPENROUTER, "Finishing OpenRouter sign-in…"), notice = null)
            }
            OpenRouterEngine.exchangePkceCode(code, verifier)
                .onSuccess { key ->
                    persistApiKey(InferenceStore.ACCOUNT_OPENROUTER, Provider.OPENROUTER, "OpenRouter", key)
                    uiState.update { it.copy(authBusy = null) }
                }
                .onFailure { err ->
                    uiState.update {
                        it.copy(
                            authBusy = null,
                            notice = Notice(friendlyAuthError("OpenRouter", err), isError = true, InferenceStore.ACCOUNT_OPENROUTER),
                        )
                    }
                }
        }
    }

    private fun saveOpenRouterKey(apiKey: String) {
        val clean = sanitizePastedKey(InferenceStore.ACCOUNT_OPENROUTER, apiKey) ?: return
        persistApiKey(InferenceStore.ACCOUNT_OPENROUTER, Provider.OPENROUTER, "OpenRouter", clean)
    }

    private fun saveGeminiKey(apiKey: String) {
        val clean = sanitizePastedKey(InferenceStore.ACCOUNT_GEMINI_API, apiKey) ?: return
        persistApiKey(InferenceStore.ACCOUNT_GEMINI_API, Provider.GEMINI_API, "Gemini API", clean)
    }

    private fun saveOpenAiKey(apiKey: String) {
        val clean = sanitizePastedKey(InferenceStore.ACCOUNT_OPENAI_API, apiKey) ?: return
        persistApiKey(InferenceStore.ACCOUNT_OPENAI_API, Provider.OPENAI_API, "OpenAI API", clean)
    }

    /** Returns the cleaned key, or posts an inline card notice and returns null if it contains line breaks/control chars. */
    private fun sanitizePastedKey(accountId: String, apiKey: String): String? {
        if (apiKey.isBlank()) return null
        val clean = OpenRouterEngine.sanitizeApiKey(apiKey)
        if (clean == null) {
            uiState.update {
                it.copy(
                    notice = Notice(
                        "That key contains line breaks or hidden characters. Please copy just the key and paste it again.",
                        isError = true,
                        accountId,
                    ),
                )
            }
        }
        return clean
    }

    /**
     * Saves the key without stamping any model: the live catalog fetched right after picks the
     * provider's current default (or keeps a still-available earlier choice).
     */
    private fun persistApiKey(accountId: String, provider: Provider, label: String, apiKey: String) {
        val clean = apiKey.trim()
        if (clean.isBlank()) return
        // Optimistic: the card flips to "Connected" and "Loading available models…" on the next frame.
        uiState.update {
            val prev = it.accounts[accountId]
            it.copy(
                accounts = it.accounts + (accountId to (prev ?: AccountUi(accountId, model = null, zdrOnly = false, email = null))),
                cloudModels = it.cloudModels + (accountId to (it.cloudModels[accountId] ?: CloudModelsUi()).copy(refreshing = true, error = null)),
                notice = if (it.notice?.accountId == accountId) null else it.notice,
            )
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val prevMeta = store.getAccount(accountId)?.meta ?: JSONObject()
                store.saveAccount(id = accountId, provider = provider, label = label, secret = clean, meta = prevMeta)
            }
            reloadState()
            refreshCloudModels(accountId, force = true)
        }
    }

    /**
     * Fetches [accountId]'s live model list in the background. The cached list stays on screen
     * throughout (§2); on success it is replaced in place and the active model reconciled.
     */
    private fun refreshCloudModels(accountId: String, force: Boolean = false) {
        if (accountId == InferenceStore.ACCOUNT_GEMINI_API) return // Live voice only
        val running = modelRefreshJobs[accountId]
        if (running?.isActive == true) {
            if (!force) return
            running.cancel()
        }
        uiState.update { s ->
            if (accountId !in s.accounts) return@update s
            val cur = s.cloudModels[accountId] ?: CloudModelsUi()
            s.copy(cloudModels = s.cloudModels + (accountId to cur.copy(refreshing = true)))
        }
        val job = lifecycleScope.launch {
            val self = coroutineContext.job
            val result = try {
                CloudModelCatalog.refreshAccount(store, chatGptAuth, accountId)
            } catch (ce: CancellationException) {
                // Superseded by a newer refresh (which owns the spinner now) or by Disconnect: leave state alone.
                if (modelRefreshJobs[accountId] === self) {
                    uiState.update { s ->
                        val cur = s.cloudModels[accountId] ?: return@update s
                        s.copy(cloudModels = s.cloudModels + (accountId to cur.copy(refreshing = false)))
                    }
                }
                throw ce
            }
            uiState.update { s ->
                // Disconnected while the request was in flight: drop the result.
                val acc = s.accounts[accountId] ?: return@update s.copy(cloudModels = s.cloudModels - accountId)
                val cur = s.cloudModels[accountId] ?: CloudModelsUi()
                result.fold(
                    onSuccess = { r ->
                        s.copy(
                            // A pick made while the request was in flight wins if it's still offered.
                            accounts = s.accounts + (
                                accountId to acc.copy(
                                    model = CloudModelCatalog.selectActiveModel(acc.model, r.models) ?: r.selectedModelId,
                                )
                            ),
                            cloudModels = s.cloudModels + (
                                accountId to CloudModelsUi(models = r.models, updatedAtMs = System.currentTimeMillis())
                            ),
                        )
                    },
                    onFailure = { err ->
                        s.copy(
                            cloudModels = s.cloudModels + (
                                accountId to cur.copy(refreshing = false, error = friendlyModelsError(accountTitle(accountId), err))
                            ),
                        )
                    },
                )
            }
        }
        modelRefreshJobs[accountId] = job
        job.invokeOnCompletion { if (modelRefreshJobs[accountId] === job) modelRefreshJobs.remove(accountId) }
    }

    private fun setAccountModel(accountId: String, modelId: String) {
        val clean = modelId.trim()
        if (clean.isBlank()) return
        uiState.update { s ->
            val acc = s.accounts[accountId] ?: return@update s
            s.copy(accounts = s.accounts + (accountId to acc.copy(model = clean)))
        }
        patchAccountMeta(accountId) { it.put("model", clean) }
    }

    private fun setOpenRouterZdr(zdrOnly: Boolean) {
        val id = InferenceStore.ACCOUNT_OPENROUTER
        uiState.update { s ->
            val acc = s.accounts[id] ?: return@update s
            s.copy(accounts = s.accounts + (id to acc.copy(zdrOnly = zdrOnly)))
        }
        patchAccountMeta(id) { it.put("zdr_only", zdrOnly) }
    }

    private fun patchAccountMeta(accountId: String, patch: (JSONObject) -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) {
            val acc = store.getAccount(accountId) ?: return@launch
            val meta = JSONObject(acc.meta.toString()).also(patch)
            store.updateAccountMeta(acc.id, meta)
        }
    }

    private fun startChatGptSignIn() {
        chatGptSignInJob?.cancel()
        uiState.update {
            it.copy(
                authBusy = AuthBusy(InferenceStore.ACCOUNT_CHATGPT, "Finish signing in to ChatGPT in your browser…"),
                notice = null,
            )
        }
        chatGptSignInJob = lifecycleScope.launch {
            val res = chatGptAuth.signInInteractive { authUri ->
                withContext(Dispatchers.Main) { launchBrowser(authUri) }
            }
            res.onSuccess {
                // Sign-in already fetched the live list best-effort; refresh in the background either way
                // so a transient blip during sign-in still ends with a populated picker.
                uiState.update { s ->
                    val id = InferenceStore.ACCOUNT_CHATGPT
                    s.copy(
                        authBusy = null,
                        accounts = s.accounts + (id to (s.accounts[id] ?: AccountUi(id, model = null, zdrOnly = false, email = null))),
                        cloudModels = s.cloudModels + (id to (s.cloudModels[id] ?: CloudModelsUi()).copy(refreshing = true, error = null)),
                    )
                }
                reloadState()
                refreshCloudModels(InferenceStore.ACCOUNT_CHATGPT, force = true)
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) return@onFailure
                uiState.update {
                    it.copy(
                        authBusy = null,
                        notice = Notice(friendlyAuthError("ChatGPT", err), isError = true, InferenceStore.ACCOUNT_CHATGPT),
                    )
                }
            }
        }
    }

    private fun cancelActiveAuth() {
        chatGptSignInJob?.cancel()
        chatGptSignInJob = null
        openRouterSignInJob?.cancel()
        openRouterSignInJob = null
        uiState.update { it.copy(authBusy = null) }
        lifecycleScope.launch(Dispatchers.IO) { store.setSetting(KEY_OR_VERIFIER, null) }
    }

    private fun disconnectAccount(accountId: String) {
        modelRefreshJobs.remove(accountId)?.cancel()
        uiState.update { it.copy(accounts = it.accounts - accountId, cloudModels = it.cloudModels - accountId) }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                if (accountId == InferenceStore.ACCOUNT_CHATGPT) chatGptAuth.signOut()
                else store.deleteAccount(accountId)
            }
            reloadState()
        }
    }

    // ---- Grants -----------------------------------------------------------------------------

    private fun updateGrant(pkg: String, local: Boolean, cloud: Boolean, afterPersist: (() -> Unit)? = null) {
        val effectiveCloud = cloud && !InferenceStore.isCloudProhibited(pkg)
        uiState.update { s ->
            s.copy(
                grants = s.grants.map { row ->
                    if (row.pkg == pkg) row.copy(grant = row.grant.copy(localAllowed = local, cloudAllowed = effectiveCloud)) else row
                },
            )
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { store.setGrant(pkg, localAllowed = local, cloudAllowed = effectiveCloud) }
            afterPersist?.invoke()
        }
    }

    // ---- Helpers ----------------------------------------------------------------------------

    private fun launchBrowser(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            // Hint Custom Tabs without requiring androidx.browser dependency.
            putExtra("android.support.customtabs.extra.SESSION", null as Bundle?)
        }
        runCatching { startActivity(intent) }.onFailure {
            uiState.update { s ->
                s.copy(
                    authBusy = null,
                    notice = Notice("No browser is available to finish signing in.", isError = true, s.authBusy?.accountId),
                )
            }
        }
    }

    private fun resolveAppLabel(pkg: String): Pair<String, Boolean> = try {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString() to true
    } catch (_: PackageManager.NameNotFoundException) {
        (SUITE_LABELS[pkg] ?: pkg) to false
    }

    companion object {
        /** Apps open this to ask the user for AI access; Layer highlights them and offers 1-tap approval. */
        const val ACTION_REQUEST_ACCESS = "dev.mandel.layer.action.REQUEST_AI_ACCESS"

        /** Package asking for access (optional; the launch referrer is used when absent). */
        const val EXTRA_REQUESTING_PACKAGE = "dev.mandel.layer.extra.REQUESTING_PACKAGE"

        private const val KEY_OR_VERIFIER = "openrouter_pkce_verifier"
        private const val STATE_REQUEST_DISMISSED = "request_dismissed"
        private const val USAGE_LOAD_LIMIT = 50
        private const val PENDING_FALLBACK_MS = 4_000L

        private val SUITE_LABELS = linkedMapOf(
            "dev.mandel.layer.scroll" to "Scroll",
            "dev.mandel.layer.reed" to "Reed",
            "dev.mandel.layer.helm" to "Helm",
            "dev.mandel.layer.leaf" to "Leaf",
            "dev.mandel.layer.pods" to "Pods",
            "dev.mandel.layer.totp" to "Codes",
            "dev.mandel.layer.pass" to "Pass",
        )
        private val SUITE_PACKAGES = SUITE_LABELS.keys
    }
}

private object ModelDownloaderHolder {
    @Volatile
    private var instance: ModelDownloader? = null

    fun get(ctx: Context, store: InferenceStore): ModelDownloader =
        instance ?: synchronized(this) {
            instance ?: ModelDownloader(ctx.applicationContext, store).also { instance = it }
        }
}

// ---------------------------------------------------------------------------------------------
// Screen
// ---------------------------------------------------------------------------------------------

private sealed interface PendingConfirm {
    data class RemoveModel(val spec: LocalModelSpec, val bytes: Long) : PendingConfirm
    data class DiscardDownload(val spec: LocalModelSpec, val bytes: Long) : PendingConfirm
    data class Disconnect(val accountId: String, val title: String) : PendingConfirm
    data object DisconnectSearch : PendingConfirm
}

@Composable
private fun AiModelsScreen(
    state: AiUiState,
    downloaderReady: Boolean,
    downloads: Map<String, ModelDownloadRecord>,
    pending: Map<String, PendingOp>,
    onBack: () -> Unit,
    onDownload: (String) -> Unit,
    onPauseDownload: (String) -> Unit,
    onDiscardDownload: (String) -> Unit,
    onRemoveModel: (String) -> Unit,
    onUseSpeechModel: (String) -> Unit,
    onConnectOpenRouterOAuth: () -> Unit,
    onSaveOpenRouterKey: (String) -> Unit,
    onSetModel: (accountId: String, modelId: String) -> Unit,
    onRefreshModels: (accountId: String) -> Unit,
    onSetZdrOnly: (Boolean) -> Unit,
    onDisconnectAccount: (String) -> Unit,
    onConnectChatGpt: () -> Unit,
    onCancelAuth: () -> Unit,
    onSaveOpenAiKey: (String) -> Unit,
    onSaveGeminiKey: (String) -> Unit,
    onConnectBraveSearch: (String) -> Unit,
    onTestBraveSearch: () -> Unit,
    onDisconnectBraveSearch: () -> Unit,
    onUpdateGrant: (pkg: String, local: Boolean, cloud: Boolean) -> Unit,
    onGrantRequest: (local: Boolean, cloud: Boolean, returnNow: Boolean) -> Unit,
    onDismissRequest: () -> Unit,
    onReturnToRequester: () -> Unit,
    onDismissNotice: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val ready = state.loaded && downloaderReady

    var openRouterKeyDialog by rememberSaveable { mutableStateOf(false) }
    var openAiKeyDialog by rememberSaveable { mutableStateOf(false) }
    var geminiKeyDialog by rememberSaveable { mutableStateOf(false) }
    var braveKeyDialog by rememberSaveable { mutableStateOf(false) }
    var modelPickerFor by rememberSaveable { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<PendingConfirm?>(null) }

    // Anti-flash: the hairline appears only if the local read takes longer than 120 ms (§2).
    var showBusy by remember { mutableStateOf(false) }
    LaunchedEffect(ready) {
        showBusy = false
        if (!ready) {
            delay(120)
            showBusy = true
        }
    }

    fun isReady(spec: LocalModelSpec) = downloads[spec.id]?.status == ModelDownloader.STATUS_READY
    // "Recommended" stays about general-purpose language & vision: installing transcription alone
    // must not hide the E2B hint, because Scroll and other text/image apps still can't run anything.
    val anyGenerationReady = ModelCatalog.LOCAL_MODELS.any(::isReady)
    // Any installed on-device capability (Gemma or ASR) means an approved app can do *something* locally.
    val anyOnDeviceReady = ModelCatalog.ALL_MODELS.any(::isReady)
    val firstRun = ready && !anyOnDeviceReady && state.accounts.isEmpty() &&
        downloads.values.none { it.status != ModelDownloader.STATUS_NONE }

    Surface(Modifier.fillMaxSize(), color = scheme.background) {
        BoxWithConstraints(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        ) {
            val gutter = screenGutter(maxWidth)
            val twoPane = maxWidth >= TwoPaneMin
            val maxContentWidth = if (twoPane) 960.dp else 560.dp + gutter * 2

            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                LayerTopBar(
                    title = "AI & Models",
                    gutter = gutter,
                    leadingIcon = R.drawable.pl_door_back,
                    leadingDescription = "Back",
                    onLeadingClick = onBack,
                )
                BusyLine(showBusy && !ready)

                if (ready) {
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(
                            Modifier
                                .widthIn(max = maxContentWidth)
                                .fillMaxWidth()
                                .padding(horizontal = gutter)
                                .padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            // Account-less notices only (card-scoped notices render inside their card).
                            val globalNotice = state.notice?.takeIf { it.accountId == null }
                            if (globalNotice != null) {
                                NoticeBanner(globalNotice, onDismissNotice)
                            }

                            val request = state.request
                            if (request != null) {
                                val requesterRow = state.grants.firstOrNull { it.pkg == request.pkg }
                                AccessRequestCard(
                                    request = request,
                                    grant = requesterRow?.grant,
                                    canServeOnDevice = anyOnDeviceReady,
                                    canServeCloud = state.accounts.isNotEmpty(),
                                    onGrant = onGrantRequest,
                                    onDismiss = onDismissRequest,
                                    onReturn = onReturnToRequester,
                                )
                            } else if (firstRun) {
                                Text(
                                    text = "Layer runs AI for your apps in one place. Download a model to keep " +
                                        "everything on this phone — language & vision for text and images, speech " +
                                        "transcription for podcasts and audio — or connect a cloud account for larger " +
                                        "models. Apps can use AI only after you allow them.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant,
                                )
                            }

                            val left: @Composable ColumnScope.() -> Unit = {
                                LocalModelsSection(
                                    usedBytes = state.usedModelBytes,
                                    modelDiskBytes = state.modelDiskBytes,
                                    freeBytes = state.freeStorageBytes,
                                    downloads = downloads,
                                    pending = pending,
                                    preferredAsrModelId = state.preferredAsrModelId,
                                    selectedAsrModelId = state.selectedAsrModelId,
                                    preferredTtsModelId = state.preferredTtsModelId,
                                    recommendGeneration = !anyGenerationReady,
                                    onDownload = onDownload,
                                    onPause = onPauseDownload,
                                    onDiscard = { spec, bytes ->
                                        if (bytes > 0L) confirm = PendingConfirm.DiscardDownload(spec, bytes)
                                        else onDiscardDownload(spec.id)
                                    },
                                    onRemove = { spec, bytes -> confirm = PendingConfirm.RemoveModel(spec, bytes) },
                                    onUseSpeechModel = onUseSpeechModel,
                                )
                                Spacer(Modifier.height(24.dp))
                                CloudAccountsSection(
                                    accounts = state.accounts,
                                    cloudModels = state.cloudModels,
                                    authBusy = state.authBusy,
                                    notice = state.notice?.takeIf { it.accountId != null },
                                    onConnectOpenRouterOAuth = onConnectOpenRouterOAuth,
                                    onOpenOpenRouterKeyDialog = { openRouterKeyDialog = true },
                                    onConnectChatGpt = onConnectChatGpt,
                                    onOpenOpenAiKeyDialog = { openAiKeyDialog = true },
                                    onOpenGeminiKeyDialog = { geminiKeyDialog = true },
                                    onCancelAuth = onCancelAuth,
                                    onDismissNotice = onDismissNotice,
                                    onSetZdrOnly = onSetZdrOnly,
                                    onOpenModelPicker = { modelPickerFor = it },
                                    onDisconnect = { id, title -> confirm = PendingConfirm.Disconnect(id, title) },
                                )
                                Spacer(Modifier.height(24.dp))
                                WebSearchSection(
                                    connected = state.braveConnected,
                                    busy = state.searchBusy,
                                    notice = state.notice?.takeIf { it.accountId == "brave" },
                                    onConnect = { braveKeyDialog = true },
                                    onTest = onTestBraveSearch,
                                    onDisconnect = { confirm = PendingConfirm.DisconnectSearch },
                                    onDismissNotice = onDismissNotice,
                                )
                            }
                            val right: @Composable ColumnScope.() -> Unit = {
                                AppAccessSection(
                                    grants = state.grants,
                                    highlightPkg = state.request?.pkg,
                                    onUpdateGrant = onUpdateGrant,
                                )
                                Spacer(Modifier.height(24.dp))
                                UsageSection(usage = state.usage, grants = state.grants, cloudModels = state.cloudModels)
                            }

                            if (twoPane) {
                                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                                    Column(Modifier.weight(1f), content = left)
                                    Column(Modifier.weight(1f), content = right)
                                }
                            } else {
                                Column {
                                    left()
                                    Spacer(Modifier.height(24.dp))
                                    right()
                                }
                            }
                        }
                        Spacer(Modifier.height(navBottom + 24.dp))
                    }
                }
            }
        }
    }

    if (openRouterKeyDialog) {
        ApiKeyDialog(
            title = "OpenRouter API key",
            body = "Create a key at openrouter.ai → Keys. It's stored encrypted on this phone only.",
            hint = "sk-or-v1-…",
            expectedPrefix = "sk-or-",
            onDismiss = { openRouterKeyDialog = false },
            onSave = {
                openRouterKeyDialog = false
                onSaveOpenRouterKey(it)
            },
        )
    }

    if (openAiKeyDialog) {
        ApiKeyDialog(
            title = "OpenAI API key",
            body = "Create a project key at platform.openai.com → API keys. It's stored encrypted on this phone only.",
            hint = "sk-proj-…",
            expectedPrefix = "sk-",
            onDismiss = { openAiKeyDialog = false },
            onSave = {
                openAiKeyDialog = false
                onSaveOpenAiKey(it)
            },
        )
    }

    if (geminiKeyDialog) {
        ApiKeyDialog(
            title = "Gemini API key",
            body = "Paste a key from Google AI Studio. It's stored encrypted on this phone only.",
            hint = "Gemini API key",
            expectedPrefix = "",
            onDismiss = { geminiKeyDialog = false },
            onSave = {
                geminiKeyDialog = false
                onSaveGeminiKey(it)
            },
        )
    }

    if (braveKeyDialog) {
        ApiKeyDialog(
            title = "Brave Search API key",
            body = "Create a key at api-dashboard.search.brave.com. Layer runs one test search to check it, then " +
                "stores it encrypted on this phone only.",
            hint = "Brave Search API key",
            expectedPrefix = "",
            onDismiss = { braveKeyDialog = false },
            onSave = {
                braveKeyDialog = false
                onConnectBraveSearch(it)
            },
        )
    }

    val pickerTarget = modelPickerFor
    val pickerAccount = pickerTarget?.let { state.accounts[it] }
    if (pickerTarget != null && pickerAccount == null && state.loaded) {
        // Disconnected (or never hydrated after recreation) while the sheet was open.
        LaunchedEffect(pickerTarget) { modelPickerFor = null }
    }
    if (pickerTarget != null && pickerAccount != null) {
        ModelPickerSheet(
            providerTitle = accountTitle(pickerTarget),
            selectedModelId = pickerAccount.model,
            catalog = state.cloudModels[pickerTarget] ?: CloudModelsUi(),
            onRefresh = { onRefreshModels(pickerTarget) },
            onSelect = { modelId -> onSetModel(pickerTarget, modelId) },
            onDismiss = { modelPickerFor = null },
        )
    }

    when (val c = confirm) {
        is PendingConfirm.RemoveModel -> ConfirmDialog(
            title = "Remove ${c.spec.label}?",
            body = when (c.spec.kind) {
                ModelKind.TRANSCRIPTION -> {
                    val remaining = readySpeechIds(ModelCatalog.ASR_MODELS, downloads, pending) - c.spec.id
                    val next = activeAsrModelId(state.selectedAsrModelId, state.preferredAsrModelId, remaining)
                    "Frees ${formatBytes(c.bytes)}. Transcripts your apps already saved are kept. " + when (val spec = next?.let(ModelCatalog::asrById)) {
                        null -> "New transcription stops until you download it again (${formatBytes(c.spec.expectedBytes)})."
                        else -> "New transcription uses ${modelRowTitle(spec)}."
                    }
                }
                ModelKind.SYNTHESIS -> {
                    val remaining = readySpeechIds(ModelCatalog.TTS_MODELS, downloads, pending) - c.spec.id
                    val next = activeTtsModel(state.preferredTtsModelId, remaining)
                    "Frees ${formatBytes(c.bytes)}. " + if (next == null) "Offline voice synthesis stops until you download a voice model."
                    else "Offline voice synthesis uses ${next.label}."
                }
                ModelKind.GENERATION -> {
                    "Frees ${formatBytes(c.bytes)}. Apps that use it will stop until you download it again " +
                        "(${formatBytes(c.spec.expectedBytes)})."
                }
            },
            confirmLabel = "Remove",
            onConfirm = {
                confirm = null
                onRemoveModel(c.spec.id)
            },
            onDismiss = { confirm = null },
        )
        is PendingConfirm.DiscardDownload -> ConfirmDialog(
            title = "Discard download?",
            body = "${formatBytes(c.bytes)} of ${c.spec.label} downloaded so far will be deleted. " +
                "Pause instead to keep it and resume later.",
            confirmLabel = "Discard",
            onConfirm = {
                confirm = null
                onDiscardDownload(c.spec.id)
            },
            onDismiss = { confirm = null },
        )
        is PendingConfirm.Disconnect -> ConfirmDialog(
            title = "Disconnect ${c.title}?",
            body = "Its credentials are deleted from this phone and apps lose access to its models. " +
                "You can connect again anytime.",
            confirmLabel = "Disconnect",
            onConfirm = {
                confirm = null
                onDisconnectAccount(c.accountId)
            },
            onDismiss = { confirm = null },
        )
        PendingConfirm.DisconnectSearch -> ConfirmDialog(
            title = "Disconnect Brave Search?",
            body = "Its API key is deleted from this phone and apps can't search the web through Layer. " +
                "Your AI models aren't affected. You can connect again anytime.",
            confirmLabel = "Disconnect",
            onConfirm = {
                confirm = null
                onDisconnectBraveSearch()
            },
            onDismiss = { confirm = null },
        )
        null -> Unit
    }
}

// ---------------------------------------------------------------------------------------------
// Access request (deep link from an app)
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccessRequestCard(
    request: AccessRequest,
    grant: InferenceGrant?,
    canServeOnDevice: Boolean,
    canServeCloud: Boolean,
    onGrant: (local: Boolean, cloud: Boolean, returnNow: Boolean) -> Unit,
    onDismiss: () -> Unit,
    onReturn: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val localAllowed = grant?.localAllowed == true
    val cloudAllowed = grant?.cloudAllowed == true
    val app = request.label

    Surface(color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer, shape = TileShape) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    painterResource(R.drawable.pl_ai),
                    contentDescription = null,
                    tint = scheme.onSecondaryContainer,
                    modifier = Modifier.padding(top = 2.dp).size(24.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (localAllowed) "$app can use AI" else "$app wants to use AI",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = when {
                            localAllowed && !canServeOnDevice && !(cloudAllowed && canServeCloud) ->
                                "Download a model below to get started. $app will pick it up automatically."
                            localAllowed && cloudAllowed -> "On-device and cloud models are allowed."
                            localAllowed -> "On-device models are allowed. Nothing leaves this phone."
                            request.cloudProhibited ->
                                "On-device AI runs privately on this phone. Vault apps can never use cloud AI."
                            else ->
                                "On-device AI runs privately on this phone. Cloud access sends only what $app chooses " +
                                    "to the AI and web search providers you connect."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            if (!localAllowed) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Button(
                        onClick = {
                            onGrant(true, false, request.fromOtherApp && canServeOnDevice)
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Allow on-device") }
                    if (!request.cloudProhibited) {
                        OutlinedButton(
                            onClick = {
                                onGrant(true, true, request.fromOtherApp && (canServeOnDevice || canServeCloud))
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("Allow on-device + cloud") }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Not now")
                    }
                }
            } else if (request.fromOtherApp) {
                TextButton(onClick = onReturn, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Back to $app")
                }
            }
        }
    }
}

@Composable
private fun NoticeBanner(notice: Notice, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = if (notice.isError) scheme.errorContainer else scheme.surfaceContainerHigh,
        contentColor = if (notice.isError) scheme.onErrorContainer else scheme.onSurface,
        shape = TileShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(notice.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(vertical = 12.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Dismiss") }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// On this device
// ---------------------------------------------------------------------------------------------

@Composable
private fun LocalModelsSection(
    usedBytes: Long,
    modelDiskBytes: Map<String, Long>,
    freeBytes: Long,
    downloads: Map<String, ModelDownloadRecord>,
    pending: Map<String, PendingOp>,
    preferredAsrModelId: String?,
    selectedAsrModelId: String?,
    preferredTtsModelId: String?,
    recommendGeneration: Boolean,
    onDownload: (String) -> Unit,
    onPause: (String) -> Unit,
    onDiscard: (LocalModelSpec, Long) -> Unit,
    onRemove: (LocalModelSpec, Long) -> Unit,
    onUseSpeechModel: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    // Disk is re-measured on every status change; between measurements, bytes still streaming in are
    // added from the downloader's live counter so "use" and "free" move with the progress bar (§8).
    val streaming = ModelCatalog.ALL_MODELS.sumOf { spec ->
        val rec = downloads[spec.id]
        if (rec?.status == ModelDownloader.STATUS_DOWNLOADING) {
            (rec.bytesDownloaded - (modelDiskBytes[spec.id] ?: 0L)).coerceAtLeast(0L)
        } else 0L
    }
    val liveUsed = usedBytes + streaming
    val liveFree = if (freeBytes >= 0L) (freeBytes - streaming).coerceAtLeast(0L) else -1L

    SectionTitle("On this device", Modifier.padding(bottom = 4.dp))
    Text(
        text = buildString {
            append(if (liveUsed > 0L) "Models use ${formatBytes(liveUsed)}" else "Private models that run on this phone")
            if (liveFree >= 0L) append(" · ${formatBytes(liveFree)} free")
        },
        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
        color = scheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )

    val zonosAvailable = dev.mandel.layer.inference.tts.Zonos3Native.isAvailable()
    val readyTts = readySpeechIds(ModelCatalog.TTS_MODELS, downloads, pending)
    val usableReadyTts = readyTts.filter { it != ModelCatalog.ZONOS3_MINI_TTS_ID || zonosAvailable }.toSet()
    val visibleTtsModels = ModelCatalog.TTS_MODELS.filter {
        it.id != ModelCatalog.ZONOS3_MINI_TTS_ID || zonosAvailable || it.id in readyTts
    }
    val groups = listOf(
        "Language & vision" to ModelCatalog.LOCAL_MODELS,
        "Speech transcription" to ModelCatalog.ASR_MODELS,
        "Voice synthesis" to visibleTtsModels,
    ).filter { it.second.isNotEmpty() }

    val activeTts = activeTtsModel(preferredTtsModelId, usableReadyTts)?.id
    val readyAsr = readySpeechIds(ModelCatalog.ASR_MODELS, downloads, pending)
    val activeAsr = activeAsrModelId(selectedAsrModelId, preferredAsrModelId, readyAsr)
    // Each group recommends its top model until something in that group is installed.
    val recommendedIds = setOfNotNull(
        ModelCatalog.LOCAL_MODELS.firstOrNull()?.id?.takeIf { recommendGeneration },
        ModelCatalog.ASR_MODELS.firstOrNull()?.id?.takeIf { readyAsr.isEmpty() },
        ModelCatalog.TTS_MODELS.firstOrNull()?.id?.takeIf { readyTts.isEmpty() },
    )

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        groups.forEach { (caption, specs) ->
            Column {
                Text(
                    text = caption,
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurfaceVariant,
                    // Sits on the same left rail as the section title and the cards below (§10).
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                Surface(color = scheme.surfaceContainer, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        specs.forEachIndexed { idx, spec ->
                            if (idx > 0) RowDivider()
                            val onDisk = modelDiskBytes[spec.id] ?: 0L
                            LocalModelRow(
                                spec = spec,
                                record = downloads[spec.id],
                                pending = pending[spec.id],
                                diskBytes = onDisk,
                                freeBytes = liveFree,
                                recommended = spec.id in recommendedIds,
                                active = spec.id == activeAsr || spec.id == activeTts,
                                onUse = if ((spec.id in readyAsr && readyAsr.size > 1) ||
                                    (spec.id in usableReadyTts && usableReadyTts.size > 1)) {
                                    { onUseSpeechModel(spec.id) }
                                } else null,
                                onDownload = { onDownload(spec.id) },
                                onPause = { onPause(spec.id) },
                                onDiscard = { bytes -> onDiscard(spec, bytes) },
                                onRemove = { onRemove(spec, onDisk.takeIf { it > 0L } ?: spec.expectedBytes) },
                            )
                        }
                    }
                }
                if (caption == "Voice synthesis" && ModelCatalog.ZONOS3_MINI_TTS_ID in usableReadyTts) {
                    Spacer(Modifier.height(8.dp))
                    VoiceCloneCard()
                }
            }
        }
    }
}

/**
 * One on-device model. [active] marks the speech model apps currently get; [onUse] is
 * non-null only when there is more than one installed model of that kind.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalModelRow(
    spec: LocalModelSpec,
    record: ModelDownloadRecord?,
    pending: PendingOp?,
    diskBytes: Long,
    freeBytes: Long,
    recommended: Boolean,
    active: Boolean,
    onUse: (() -> Unit)?,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onDiscard: (Long) -> Unit,
    onRemove: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val status = effectiveStatus(record, pending)
    val total = record?.totalBytes?.takeIf { it > 0L } ?: spec.expectedBytes
    val bytes = when (status) {
        ModelDownloader.STATUS_NONE -> 0L
        else -> record?.bytesDownloaded ?: 0L
    }
    val pct = (bytes.toDouble() / total.coerceAtLeast(1L).toDouble()).coerceIn(0.0, 1.0)
    val pctLabel = "${(pct * 100).toInt()}%"
    val description = modelDescription(spec)
    var showDetails by rememberSaveable(spec.id) { mutableStateOf(false) }

    // Same headroom the downloader enforces, so the pre-warning matches the real refusal.
    val needed = (spec.expectedBytes - bytes).coerceAtLeast(0L) + headroomFor(spec)
    val lowSpace = freeBytes in 0 until needed

    // Honest stall detection while bytes should be flowing (§8): tick once per second only while downloading.
    val nowMs by produceState(System.currentTimeMillis(), status) {
        while (status == ModelDownloader.STATUS_DOWNLOADING) {
            value = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    val stalledSec = if (status == ModelDownloader.STATUS_DOWNLOADING && record != null && pending == null) {
        ((nowMs - record.updatedAtMs) / 1000L).coerceAtLeast(0L)
    } else 0L

    // The 48 dp Active / Use line brings its own space below the text, so it needs less padding.
    val bottomPadding = if (onUse != null) 4.dp else 16.dp
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            // Tapping the model's name inspects it (§4): reveals provenance, licence and capabilities.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(MaterialTheme.shapes.small)
                    .toggleable(value = showDetails, role = Role.Button, onValueChange = { showDetails = it }),
            ) {
                Column(Modifier.weight(1f)) {
                    // Balanced breaks: in the narrower unfolded pane a long name splits evenly
                    // ("Parakeet TDT / 0.6B v2") instead of orphaning its last token (§10).
                    Text(
                        modelRowTitle(spec),
                        style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
                        fontWeight = FontWeight.Medium,
                    )
                    Text(description, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                Icon(
                    painterResource(R.drawable.pl_chevron_right),
                    contentDescription = if (showDetails) "Hide model details" else "Show model details",
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp).size(20.dp).rotate(if (showDetails) 90f else 0f),
                )
            }
            Spacer(Modifier.width(8.dp))
            when (status) {
                ModelDownloader.STATUS_READY ->
                    TextButton(onClick = onRemove, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove") }
                ModelDownloader.STATUS_NONE ->
                    FilledTonalButton(onClick = onDownload, modifier = Modifier.heightIn(min = 48.dp)) { Text("Download") }
                else -> Unit
            }
        }

        if (showDetails) ModelDetails(spec)

        when (status) {
            ModelDownloader.STATUS_READY -> {
                val footprint = diskBytes.takeIf { it > 0L } ?: spec.expectedBytes
                when (spec.kind) {
                    ModelKind.TRANSCRIPTION, ModelKind.SYNTHESIS -> {
                        // Same height for "Active" and "Use", so switching never moves the rows (§3).
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().heightIn(min = if (onUse != null) 48.dp else 24.dp),
                        ) {
                            Box(Modifier.weight(1f)) {
                                StatusLine(lead = "Ready", leadColor = scheme.primary, rest = formatBytes(footprint))
                            }
                            // Shares a centerline with "Remove" above it.
                            Box(Modifier.widthIn(min = 72.dp), contentAlignment = Alignment.Center) {
                                if (active) {
                                    ActivePill()
                                } else if (onUse != null) {
                                    val purpose = if (spec.kind == ModelKind.SYNTHESIS) "voice synthesis" else "transcription"
                                    val useLabel = "Use ${modelRowTitle(spec)} for $purpose"
                                    TextButton(
                                        onClick = onUse,
                                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = useLabel },
                                    ) { Text("Use") }
                                }
                            }
                        }
                    }
                    ModelKind.GENERATION -> {
                        StatusLine(lead = "Ready", leadColor = scheme.primary, rest = "${formatBytes(footprint)} · SHA-256 verified")
                    }
                }
            }
            ModelDownloader.STATUS_NONE -> {
                StatusLine(
                    lead = if (recommended) "Recommended" else null,
                    leadColor = scheme.primary,
                    rest = "${formatBytes(spec.expectedBytes)} download",
                )
                if (lowSpace) LowSpaceWarning(needed, freeBytes)
                friendlyDownloadError(record?.error)?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = scheme.error)
                }
            }
            ModelDownloader.STATUS_DOWNLOADING -> {
                val stallNote = if (stalledSec >= STALL_AFTER_SEC) " · waiting for network (${stalledSec}s)" else ""
                ProgressBlock(
                    text = "Downloading · ${formatBytes(bytes)} / ${formatBytes(total)} · $pctLabel$stallNote",
                    progress = pct.toFloat(),
                    active = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onPause, modifier = Modifier.heightIn(min = 48.dp)) { Text("Pause") }
                    TextButton(onClick = { onDiscard(bytes) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            }
            ModelDownloader.STATUS_VERIFYING -> {
                ProgressBlock(
                    text = "${if (spec.assets.size > 1) "Verifying files" else "Verifying file"} · " +
                        "${formatBytes(bytes)} / ${formatBytes(total)} · $pctLabel",
                    progress = pct.toFloat(),
                    active = true,
                )
            }
            else -> { // PAUSED or ERROR
                val isError = status == ModelDownloader.STATUS_ERROR
                if (isError) {
                    Text(
                        text = friendlyDownloadError(record?.error) ?: "Download stopped. Tap Resume to continue.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                    )
                }
                if (bytes > 0L) {
                    ProgressBlock(
                        text = "${if (isError) "Saved" else "Paused"} · ${formatBytes(bytes)} / ${formatBytes(total)} · $pctLabel",
                        progress = pct.toFloat(),
                        active = false,
                    )
                }
                // The storage error already states the numbers; avoid saying it twice.
                if (lowSpace && record?.error?.lowercase(Locale.ROOT)?.startsWith("not enough free storage") != true) {
                    LowSpaceWarning(needed, freeBytes)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = onDownload, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (bytes > 0L) "Resume" else "Try again")
                    }
                    if (bytes > 0L) {
                        TextButton(onClick = { onDiscard(bytes) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Discard") }
                    }
                }
            }
        }
    }
}

/** Quiet marker for the speech model apps currently get. Status only, not a control. */
@Composable
private fun ActivePill() {
    val scheme = MaterialTheme.colorScheme
    Surface(color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer, shape = PillShape) {
        Text(
            "Active",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun LowSpaceWarning(needed: Long, freeBytes: Long) {
    Text(
        text = "Needs about ${formatBytes(needed)} free — ${formatBytes(freeBytes)} available.",
        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.error,
    )
}

/** Quiet provenance block: capabilities, packaging and licence attribution (CC BY 4.0 for Parakeet). */
@Composable
private fun ModelDetails(spec: LocalModelSpec) {
    val scheme = MaterialTheme.colorScheme
    val lines = buildList {
        when (spec.kind) {
            ModelKind.TRANSCRIPTION -> {
                add("Works offline on speech audio. Transcripts stay with the app that asked for them.")
                // The row shows a count; the names live here.
                if (spec.languages.size > 1) add("Understands ${languageNames(spec)}.")
                when {
                    spec.wordTimestamps -> add("Includes word timestamps.")
                    spec.segmentTimestamps -> add("Includes sentence timestamps.")
                }
                val files = if (spec.assets.size > 1) "${spec.assets.size} files, each SHA-256 pinned" else "Single file, SHA-256 pinned"
                add("$files · Revision ${spec.revision}")
            }
            ModelKind.SYNTHESIS -> {
                if (spec.id == ModelCatalog.ZONOS3_MINI_TTS_ID) {
                    add("Synthesizes natural speech completely offline on this phone with custom voice cloning (English).")
                } else {
                    add("Synthesizes natural speech completely offline on this phone. Supports 10 voices and 5 languages.")
                }
                add("${spec.installedAssets.size} files, each SHA-256 pinned · Revision ${spec.revision}")
            }
            ModelKind.GENERATION -> {
                add("Reads text and images · ${String.format(Locale.US, "%,d", spec.contextTokens)}-token context")
                add("Single file, SHA-256 pinned · Revision ${spec.revision}")
            }
        }
        add("Shared by every app you allow below. Nothing leaves this phone.")
    }
    Surface(color = scheme.surfaceContainerHigh, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant) }
            spec.attribution?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/** Optimistic status wins until the downloader publishes something newer than the tap (§1). */
private fun effectiveStatus(record: ModelDownloadRecord?, pending: PendingOp?): String =
    if (pending != null && (record == null || record.updatedAtMs < pending.atMs)) pending.status
    else record?.status ?: ModelDownloader.STATUS_NONE

/** Installed speech models as shown in the rows, including an optimistic removal. */
private fun readySpeechIds(
    models: List<LocalModelSpec>, downloads: Map<String, ModelDownloadRecord>, pending: Map<String, PendingOp>,
): Set<String> = models.map { it.id }
    .filterTo(LinkedHashSet()) { effectiveStatus(downloads[it], pending[it]) == ModelDownloader.STATUS_READY }

private fun activeTtsModel(preferredId: String?, readyIds: Set<String>): LocalModelSpec? =
    if (readyIds.isEmpty()) null else ModelCatalog.resolvePreferredTts(preferredId, readyIds::contains)

/**
 * Which row is "Active". Normally [selectedId], resolved from disk; if that model isn't among
 * [readyIds] (it was just removed) the same policy picks its successor at once, so one installed
 * model is always marked. Null when none is installed.
 */
internal fun activeAsrModelId(
    selectedId: String?,
    preferredId: String?,
    readyIds: Set<String>,
    catalog: List<LocalModelSpec> = ModelCatalog.ASR_MODELS,
): String? = when {
    readyIds.isEmpty() -> null
    selectedId in readyIds -> selectedId
    else -> ModelCatalog.resolvePreferredAsr(preferredId, isInstalled = { it in readyIds }, catalog = catalog).id
}

/**
 * Row title. Strips any parenthetical qualifier so names stay short on the cover screen.
 */
internal fun modelRowTitle(spec: LocalModelSpec): String =
    when (spec.kind) {
        ModelKind.TRANSCRIPTION -> spec.label.substringBefore(" (")
        ModelKind.GENERATION, ModelKind.SYNTHESIS -> spec.label
    }

/** What sets this model apart, in a few words; the size lives on the status line so it's never stated twice. */
internal fun modelDescription(spec: LocalModelSpec): String = when (spec.kind) {
    ModelKind.TRANSCRIPTION -> {
        val trait = when (spec.architecture) {
            AsrArchitecture.NEMO_CTC, AsrArchitecture.SENSE_VOICE -> "Fast"
            AsrArchitecture.NEMO_TRANSDUCER -> "Highest accuracy"
            AsrArchitecture.NONE -> null
        }
        val languages = when (spec.languages.size) {
            0 -> "Multilingual"
            1 -> languageNames(spec)
            else -> "${spec.languages.size}\u00A0languages" // Never wraps between the count and its noun.
        }
        listOfNotNull(trait, languages).joinToString(" · ")
    }
    ModelKind.SYNTHESIS -> spec.subtitle.substringBeforeLast(" · ")
    ModelKind.GENERATION -> spec.subtitle.substringBefore(" · ")
}

private fun languageNames(spec: LocalModelSpec): String =
    spec.languages.joinToString(", ") { Locale.forLanguageTag(it).getDisplayLanguage(Locale.US) }

/** Mirrors ModelDownloader's safety margin (multi-file installs stage before publishing). */
private fun headroomFor(spec: LocalModelSpec): Long =
    if (spec.isMultiFile) 256L * 1024L * 1024L else 128L * 1024L * 1024L

@Composable
private fun ProgressBlock(text: String, progress: Float, active: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
        color = scheme.onSurfaceVariant,
        maxLines = 2,
    )
    LinearProgressIndicator(
        progress = { progress },
        color = if (active) scheme.primary else scheme.onSurfaceVariant,
        trackColor = scheme.surfaceContainerHighest,
        drawStopIndicator = {},
        modifier = Modifier.fillMaxWidth().height(4.dp).clip(PillShape),
    )
}

@Composable
private fun StatusLine(lead: String?, leadColor: Color, rest: String) {
    val scheme = MaterialTheme.colorScheme
    Text(
        text = buildAnnotatedString {
            if (lead != null) {
                withStyle(SpanStyle(color = leadColor, fontWeight = FontWeight.Medium)) { append(lead) }
                append(" · ")
            }
            append(rest)
        },
        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
        color = scheme.onSurfaceVariant,
    )
}

// ---------------------------------------------------------------------------------------------
// Cloud accounts
// ---------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CloudAccountsSection(
    accounts: Map<String, AccountUi>,
    cloudModels: Map<String, CloudModelsUi>,
    authBusy: AuthBusy?,
    notice: Notice?,
    onConnectOpenRouterOAuth: () -> Unit,
    onOpenOpenRouterKeyDialog: () -> Unit,
    onConnectChatGpt: () -> Unit,
    onOpenOpenAiKeyDialog: () -> Unit,
    onOpenGeminiKeyDialog: () -> Unit,
    onCancelAuth: () -> Unit,
    onDismissNotice: () -> Unit,
    onSetZdrOnly: (Boolean) -> Unit,
    onOpenModelPicker: (accountId: String) -> Unit,
    onDisconnect: (accountId: String, title: String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    SectionTitle("Cloud accounts", Modifier.padding(bottom = 4.dp))
    Text(
        text = "Cloud requests send only what an app chooses to the provider you pick. " +
            "Each provider applies its own usage limits and billing.",
        style = MaterialTheme.typography.bodySmall,
        color = scheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 1. OpenRouter
        val orId = InferenceStore.ACCOUNT_OPENROUTER
        val or = accounts[orId]
        AccountCard(
            title = "OpenRouter",
            description = "One account for Claude, Gemini, GPT and open models. Billed to your OpenRouter credits.",
            connectedStatus = if (or != null) "Billed to your OpenRouter credits" else null,
            busy = authBusy?.takeIf { it.accountId == orId },
            notice = notice?.takeIf { it.accountId == orId },
            onCancelAuth = onCancelAuth,
            onDismissNotice = onDismissNotice,
            onDisconnect = { onDisconnect(orId, "OpenRouter") },
            connectActions = {
                Button(onClick = onConnectOpenRouterOAuth, modifier = Modifier.heightIn(min = 48.dp)) { Text("Connect OpenRouter") }
                TextButton(onClick = onOpenOpenRouterKeyDialog, modifier = Modifier.heightIn(min = 48.dp)) { Text("Use API key") }
            },
        ) {
            if (or != null) {
                ActiveModelRow(or, cloudModels[orId]) { onOpenModelPicker(orId) }
                SwitchRow(
                    title = "Zero data retention only",
                    subtitle = "Route only to providers that don't keep your prompts. Some models may be unavailable.",
                    checked = or.zdrOnly,
                    onCheckedChange = onSetZdrOnly,
                )
            }
        }

        // 2. ChatGPT subscription (official Sign in with ChatGPT, device-local)
        val cgId = InferenceStore.ACCOUNT_CHATGPT
        val cg = accounts[cgId]
        AccountCard(
            title = "ChatGPT",
            description = "Use your ChatGPT Plus or Pro plan. Requests count toward your plan's limits. " +
                "The sign-in stays on this phone.",
            connectedStatus = cg?.let { a ->
                a.email?.let { "Signed in as $it · uses your plan's limits" } ?: "Uses your ChatGPT plan's limits"
            },
            disconnectLabel = "Sign out",
            busy = authBusy?.takeIf { it.accountId == cgId },
            notice = notice?.takeIf { it.accountId == cgId },
            onCancelAuth = onCancelAuth,
            onDismissNotice = onDismissNotice,
            onDisconnect = { onDisconnect(cgId, "ChatGPT") },
            connectActions = {
                Button(onClick = onConnectChatGpt, modifier = Modifier.heightIn(min = 48.dp)) { Text("Sign in with ChatGPT") }
            },
        ) {
            if (cg != null) {
                ActiveModelRow(cg, cloudModels[cgId]) { onOpenModelPicker(cgId) }
            }
        }

        // 3. OpenAI API key (pay-as-you-go)
        val oaId = InferenceStore.ACCOUNT_OPENAI_API
        val oa = accounts[oaId]
        AccountCard(
            title = "OpenAI API",
            description = "Pay as you go with your own API key. Stored encrypted on this phone.",
            connectedStatus = if (oa != null) "Billed to your OpenAI account" else null,
            busy = null,
            notice = notice?.takeIf { it.accountId == oaId },
            onCancelAuth = onCancelAuth,
            onDismissNotice = onDismissNotice,
            onDisconnect = { onDisconnect(oaId, "OpenAI API") },
            connectActions = {
                FilledTonalButton(onClick = onOpenOpenAiKeyDialog, modifier = Modifier.heightIn(min = 48.dp)) { Text("Add API key") }
            },
        ) {
            if (oa != null) {
                ActiveModelRow(oa, cloudModels[oaId]) { onOpenModelPicker(oaId) }
            }
        }

        val geminiId = InferenceStore.ACCOUNT_GEMINI_API
        AccountCard(
            title = "Gemini API",
            description = "Use Gemini Live for voice calls. Your API key is stored encrypted on this phone.",
            connectedStatus = if (geminiId in accounts) "Gemini Live voice calls" else null,
            busy = null,
            notice = notice?.takeIf { it.accountId == geminiId },
            onCancelAuth = onCancelAuth,
            onDismissNotice = onDismissNotice,
            onDisconnect = { onDisconnect(geminiId, "Gemini API") },
            disconnectLabel = "Remove key",
            connectActions = {
                FilledTonalButton(onClick = onOpenGeminiKeyDialog, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Add API key")
                }
            },
        ) {}
    }
}

/** Search providers aren't model accounts: no model picker, no usage rows, and their own key storage. */
@Composable
private fun WebSearchSection(
    connected: Boolean,
    busy: SearchAction?,
    notice: Notice?,
    onConnect: () -> Unit,
    onTest: () -> Unit,
    onDisconnect: () -> Unit,
    onDismissNotice: () -> Unit,
) {
    SectionTitle("Web search", Modifier.padding(bottom = 4.dp))
    Text(
        text = "Lets apps with cloud access search the web. Each search goes to the provider you connect.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )
    AccountCard(
        title = "Brave Search",
        description = "Search the web with your own Brave Search API key. Stored encrypted on this phone.",
        connectedStatus = if (connected) "Billed to your Brave account" else null,
        busy = null,
        notice = notice,
        onCancelAuth = {},
        onDismissNotice = onDismissNotice,
        onDisconnect = onDisconnect,
        disconnectLabel = SearchAction.DISCONNECT.label(busy),
        disconnectEnabled = busy == null,
        connectActions = {
            Button(onClick = onConnect, enabled = busy == null, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(SearchAction.CONNECT.label(busy))
            }
        },
    ) {
        if (notice != null) CardNotice(notice, onDismissNotice)
        FilledTonalButton(onClick = onTest, enabled = busy == null, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(SearchAction.TEST.label(busy))
        }
    }
}

@Composable
private fun CardNotice(notice: Notice, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            notice.text,
            style = MaterialTheme.typography.bodySmall,
            color = if (notice.isError) scheme.error else scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Dismiss") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountCard(
    title: String,
    description: String,
    connectedStatus: String?,
    busy: AuthBusy?,
    notice: Notice?,
    onCancelAuth: () -> Unit,
    onDismissNotice: () -> Unit,
    onDisconnect: () -> Unit,
    disconnectLabel: String = "Disconnect",
    disconnectEnabled: Boolean = true,
    connectActions: @Composable () -> Unit,
    connectedContent: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val connected = connectedStatus != null
    Surface(color = scheme.surfaceContainer, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    if (connected) {
                        StatusLine(lead = "Connected", leadColor = scheme.primary, rest = connectedStatus.orEmpty())
                    }
                }
                if (connected) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onDisconnect, enabled = disconnectEnabled, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(disconnectLabel)
                    }
                }
            }
            when {
                busy != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        busy.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onCancelAuth, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
                !connected -> {
                    Text(description, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    if (notice != null) CardNotice(notice, onDismissNotice)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) { connectActions() }
                }
                else -> connectedContent()
            }
        }
    }
}

/**
 * The account's active model as one calm, full-width 56 dp row (§5). The label comes from the
 * cached catalog on frame 0 (§2) and upgrades in place when a live refresh lands.
 */
@Composable
private fun ActiveModelRow(account: AccountUi, catalog: CloudModelsUi?, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val models = catalog?.models.orEmpty()
    val refreshing = catalog?.refreshing == true
    val modelId = account.model
    val firstLoad = modelId == null && models.isEmpty() && refreshing
    val value = when {
        modelId != null -> CloudModelCatalog.resolveLabel(modelId, models)
        firstLoad -> "Loading available models…"
        else -> "Choose a model"
    }
    // Only worth saying on the card when there's nothing to pick from; otherwise the sheet explains.
    val error = catalog?.error?.takeIf { models.isEmpty() && !refreshing }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClickLabel = "Choose model", onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Model for apps", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (modelId != null) FontWeight.Medium else FontWeight.Normal,
                color = if (modelId != null) scheme.onSurface else scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (error != null) {
                Text(error, style = MaterialTheme.typography.bodySmall, color = scheme.error)
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (firstLoad) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = scheme.onSurfaceVariant)
            } else {
                Icon(
                    painterResource(R.drawable.pl_chevron_right),
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * Searchable live model picker. Server order is preserved (ChatGPT lists its recommended models
 * first); the cached list stays visible under a 2 dp hairline while a refresh runs (§2, §8), and
 * every status is shown inside the sheet, never behind it (§4).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerSheet(
    providerTitle: String,
    selectedModelId: String?,
    catalog: CloudModelsUi,
    onRefresh: () -> Unit,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    var visionOnly by rememberSaveable { mutableStateOf(false) }

    val models = catalog.models
    val index = remember(models) { buildModelSearchIndex(models) }
    val mixedVision = remember(models) { hasMixedVision(models) }
    val effectiveVisionOnly = visionOnly && mixedVision
    val filtered = remember(index, query, effectiveVisionOnly) { filterModels(index, query, effectiveVisionOnly) }

    // Open with the current choice in view; new queries start from the top (user-initiated only, §3).
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = remember { (filtered.indexOfFirst { it.id == selectedModelId } - 2).coerceAtLeast(0) },
    )
    val filterKey = query.trim() to effectiveVisionOnly
    var appliedFilterKey by remember { mutableStateOf(filterKey) }
    LaunchedEffect(filterKey) {
        if (filterKey != appliedFilterKey) {
            appliedFilterKey = filterKey
            listState.scrollToItem(0)
        }
    }

    fun pick(id: String) {
        onSelect(id)
        scope.launch { sheetState.hide() }.invokeOnCompletion { if (!sheetState.isVisible) onDismiss() }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainerLow,
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.92f)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Model for apps", style = MaterialTheme.typography.titleLarge)
                    val nowMs by produceState(System.currentTimeMillis(), catalog.updatedAtMs) {
                        while (true) {
                            value = System.currentTimeMillis()
                            kotlinx.coroutines.delay(60_000L)
                        }
                    }
                    Text(
                        text = buildString {
                            append(providerTitle)
                            if (models.isNotEmpty()) append(" · ${models.size} ${if (models.size == 1) "model" else "models"}")
                            if (catalog.updatedAtMs > 0L) append(" · updated ${formatRelativeTime(nowMs, catalog.updatedAtMs)}")
                        },
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(
                    onClick = onRefresh,
                    enabled = !catalog.refreshing,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(painterResource(R.drawable.pl_refresh), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (catalog.refreshing) "Refreshing…" else "Refresh list")
                }
            }
            // One indicator per fact (§8): the hairline when a list is showing, the centered ring when not.
            BusyLine(catalog.refreshing && models.isNotEmpty(), Modifier.padding(top = 4.dp))

            if (models.isNotEmpty()) {
                if (catalog.error != null && !catalog.refreshing) {
                    Text(
                        text = "${catalog.error} Showing the list from ${
                            formatRelativeTime(System.currentTimeMillis(), catalog.updatedAtMs)
                        }.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                    )
                }
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("Search ${models.size} models") },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.pl_search), contentDescription = null, modifier = Modifier.size(20.dp))
                    },
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            IconButton(onClick = { query = "" }) {
                                Icon(painterResource(R.drawable.pl_close), contentDescription = "Clear search", modifier = Modifier.size(20.dp))
                            }
                        }
                    } else null,
                    shape = RoundedCornerShape(28.dp),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = scheme.surfaceContainerHigh,
                        unfocusedContainerColor = scheme.surfaceContainerHigh,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent,
                    ),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                )
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (mixedVision) {
                        VisionFilterPill(selected = visionOnly, onToggle = { visionOnly = it })
                    }
                    Spacer(Modifier.weight(1f))
                    if (filtered.size != models.size) {
                        Text(
                            text = "${filtered.size} of ${models.size}",
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                    }
                }
            }

            when {
                models.isEmpty() -> PickerMessage(
                    title = when {
                        catalog.refreshing -> "Loading available models…"
                        catalog.error != null -> "Couldn't load models"
                        else -> "No models loaded yet"
                    },
                    body = when {
                        catalog.refreshing -> "Asking $providerTitle which models this account can use."
                        catalog.error != null -> catalog.error
                        else -> "Refresh to see the models $providerTitle offers this account."
                    },
                    loading = catalog.refreshing,
                    actionLabel = if (catalog.refreshing) null else "Try again",
                    onAction = onRefresh,
                )
                filtered.isEmpty() -> PickerMessage(
                    title = "No matching models",
                    body = if (query.isNotBlank()) {
                        "Nothing matches \u201C${query.trim()}\u201D${if (effectiveVisionOnly) " with vision" else ""}."
                    } else {
                        "None of these models can read images."
                    },
                    loading = false,
                    actionLabel = "Show all models",
                    onAction = {
                        query = ""
                        visionOnly = false
                    },
                )
                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(filtered, key = { it.id }) { m ->
                        ModelOptionRow(
                            option = m,
                            selected = m.id == selectedModelId,
                            showVision = mixedVision,
                            onClick = { pick(m.id) },
                        )
                    }
                }
            }
        }
    }
}

/** Centered empty / loading / error pane inside the sheet (§8), always with the one fixing action. */
@Composable
private fun ColumnScope.PickerMessage(
    title: String,
    body: String,
    loading: Boolean,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.weight(1f).fillMaxWidth().padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (loading) {
                CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
                Spacer(Modifier.height(4.dp))
            }
            Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center)
            if (actionLabel != null) {
                FilledTonalButton(onClick = onAction, modifier = Modifier.padding(top = 4.dp).heightIn(min = 48.dp)) {
                    Text(actionLabel)
                }
            }
        }
    }
}

/** 32 dp tonal pill inside a full 48 dp touch target (§5). */
@Composable
private fun VisionFilterPill(selected: Boolean, onToggle: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = onToggle),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .clip(PillShape)
                .background(if (selected) scheme.secondaryContainer else scheme.surfaceContainerHighest)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected) {
                Icon(
                    painterResource(R.drawable.pl_door_check),
                    contentDescription = null,
                    tint = scheme.onSecondaryContainer,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = "Vision",
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ModelOptionRow(option: CloudModelOption, selected: Boolean, showVision: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val meta = remember(option, showVision) {
        listOfNotNull(
            option.id.takeUnless { it.equals(option.label, ignoreCase = true) },
            "Vision".takeIf { showVision && option.vision },
            formatContextTokens(option.contextTokens)?.let { "$it context" },
        ).joinToString(" · ")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .background(if (selected) scheme.secondaryContainer.copy(alpha = 0.45f) else Color.Transparent)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = option.label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        // Reserved so labels don't reflow when the selection moves.
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (selected) {
                Icon(painterResource(R.drawable.pl_door_check), contentDescription = "Selected", tint = scheme.primary)
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant,
            )
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

// ---------------------------------------------------------------------------------------------
// Apps
// ---------------------------------------------------------------------------------------------

@Composable
private fun AppAccessSection(
    grants: List<AppGrantRow>,
    highlightPkg: String?,
    onUpdateGrant: (pkg: String, local: Boolean, cloud: Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    SectionTitle("Apps", Modifier.padding(bottom = 4.dp))
    Text(
        text = "Allowed apps use AI without extra prompts. Turn access off anytime. Cloud access also covers the web " +
            "search providers you connect. Those may bill you for searches, which Usage doesn't show yet.",
        style = MaterialTheme.typography.bodySmall,
        color = scheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )

    Surface(color = scheme.surfaceContainer, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
        Column {
            if (grants.isEmpty()) {
                Text(
                    text = "No Layer apps that use AI are installed yet. They'll appear here when they ask for access.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            grants.forEachIndexed { idx, row ->
                if (idx > 0) RowDivider()
                val highlighted = row.pkg == highlightPkg
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(if (highlighted) scheme.secondaryContainer.copy(alpha = 0.45f) else Color.Transparent)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                        Text(row.label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        if (!row.installed) {
                            Text(
                                "  · Not installed",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                    SwitchRow(
                        title = "On-device AI",
                        subtitle = null,
                        checked = row.grant.localAllowed,
                        onCheckedChange = { onUpdateGrant(row.pkg, it, row.grant.cloudAllowed) },
                    )
                    if (row.cloudProhibited) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Cloud AI", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                                Text(
                                    "Never — vault apps keep everything on this phone",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Icon(
                                painterResource(R.drawable.pl_lock),
                                contentDescription = "Locked off",
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 12.dp).size(20.dp),
                            )
                        }
                    } else {
                        SwitchRow(
                            title = "Cloud AI",
                            subtitle = "Includes web search",
                            checked = row.grant.cloudAllowed,
                            onCheckedChange = { onUpdateGrant(row.pkg, row.grant.localAllowed, it) },
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Usage (metadata only)
// ---------------------------------------------------------------------------------------------

@Composable
private fun UsageSection(usage: List<UsageRecord>, grants: List<AppGrantRow>, cloudModels: Map<String, CloudModelsUi>) {
    val scheme = MaterialTheme.colorScheme
    val nowMs by produceState(System.currentTimeMillis(), usage) {
        while (true) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(60_000L)
        }
    }
    val labels = remember(grants) { grants.associate { it.pkg to it.label } }
    val modelLabels = remember(cloudModels) {
        HashMap<String, String>().apply {
            cloudModels.values.forEach { c -> c.models.forEach { m -> putIfAbsent(m.id, m.label) } }
        }
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val visible = if (expanded) usage else usage.take(USAGE_COLLAPSED)

    SectionTitle("Recent activity", Modifier.padding(bottom = 4.dp))
    Text(
        text = "Which app used which model. Prompts, images and answers are never logged.",
        style = MaterialTheme.typography.bodySmall,
        color = scheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )
    Surface(color = scheme.surfaceContainer, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
        Column {
            if (usage.isEmpty()) {
                Text(
                    text = "No requests yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            visible.forEachIndexed { idx, u ->
                if (idx > 0) RowDivider()
                UsageRow(u, labels[u.principal] ?: appLabelFallback(u.principal), modelLabel(u.modelId, modelLabels), nowMs)
            }
            if (usage.size > USAGE_COLLAPSED) {
                RowDivider()
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(if (expanded) "Show less" else "Show all ${usage.size}")
                }
            }
        }
    }
}

@Composable
private fun UsageRow(u: UsageRecord, appLabel: String, modelLabel: String, nowMs: Long) {
    val scheme = MaterialTheme.colorScheme
    val failed = u.outcome != "ok" && u.outcome != "cancelled"
    val detail = buildList {
        add(providerLabel(u.provider))
        tokenLabel(u.inputTokens, u.outputTokens)?.let(::add)
        costLabel(u)?.let(::add)
        add(formatRelativeTime(nowMs, u.tsMs))
    }.joinToString(" · ")

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "$appLabel · $modelLabel",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            when {
                failed -> Text("Failed", style = MaterialTheme.typography.labelMedium, color = scheme.error)
                u.outcome == "cancelled" -> Text("Stopped", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
        }
        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = scheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
    )
}

// ---------------------------------------------------------------------------------------------
// Dialogs
// ---------------------------------------------------------------------------------------------

@Composable
private fun ApiKeyDialog(
    title: String,
    body: String,
    hint: String,
    expectedPrefix: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var key by remember { mutableStateOf("") }
    val trimmed = key.trim()
    val looksOff = trimmed.length >= 6 && !trimmed.startsWith(expectedPrefix)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(body, style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    placeholder = { Text(hint) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    supportingText = if (looksOff) {
                        { Text("These keys usually start with \"$expectedPrefix\".") }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(trimmed) }, enabled = trimmed.isNotEmpty()) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun ConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirmLabel, color = scheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Keep") }
        },
    )
}

// ---------------------------------------------------------------------------------------------
// Formatting & plain-English mapping (§6: never show raw exception / protocol strings)
// ---------------------------------------------------------------------------------------------

private const val USAGE_COLLAPSED = 8
private const val STALL_AFTER_SEC = 15L

private fun formatBytes(bytes: Long): String {
    // Decimal units, matching Android's Storage settings and the catalog's published sizes (662 MB, 2.48 GB).
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / 1_000_000.0
    val gb = bytes / 1_000_000_000.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 10.0 -> String.format(Locale.US, "%.0f MB", mb)
        else -> String.format(Locale.US, "%.1f MB", mb)
    }
}

private fun providerLabel(p: Provider): String = when (p) {
    Provider.GEMMA, Provider.AICORE_PROMPT, Provider.AICORE_DESCRIPTION -> "On device"
    Provider.OPENROUTER -> "OpenRouter"
    Provider.OPENAI_API -> "OpenAI API"
    Provider.GEMINI_API -> "Gemini API"
    Provider.CHATGPT -> "ChatGPT plan"
}

/** On-device catalog first, then any connected account's live/cached list, then the id's last segment. */
private fun modelLabel(modelId: String, cloudLabels: Map<String, String>): String =
    ModelCatalog.byId(modelId)?.label
        ?: cloudLabels[modelId]
        ?: CloudModelCatalog.resolveLabel(modelId, emptyList()).ifBlank { "Model" }

private fun accountTitle(accountId: String): String = when (accountId) {
    InferenceStore.ACCOUNT_OPENROUTER -> "OpenRouter"
    InferenceStore.ACCOUNT_CHATGPT -> "ChatGPT"
    InferenceStore.ACCOUNT_OPENAI_API -> "OpenAI API"
    InferenceStore.ACCOUNT_GEMINI_API -> "Gemini API"
    else -> "this provider"
}

private fun appLabelFallback(pkg: String): String =
    pkg.substringAfterLast('.').replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }

private fun tokenLabel(input: Long?, output: Long?): String? {
    if (input == null && output == null) return null
    fun f(n: Long): String = if (n >= 10_000L) String.format(Locale.US, "%.0fk", n / 1000.0)
    else if (n >= 1_000L) String.format(Locale.US, "%.1fk", n / 1000.0) else n.toString()
    return listOfNotNull(input?.let { "${f(it)} in" }, output?.let { "${f(it)} out" }).joinToString(" / ")
}

/** Exact provider-reported cost only; estimates are labelled; plan and local usage never show "$0.00". */
private fun costLabel(u: UsageRecord): String? = when (u.costSource) {
    CostSource.LOCAL -> null
    CostSource.INCLUDED_IN_PLAN -> null
    CostSource.PROVIDER_REPORTED -> u.costMicrosUsd?.let { formatUsd(it) }
    CostSource.ESTIMATED -> u.costMicrosUsd?.let { "est. ${formatUsd(it)}" }
    CostSource.UNKNOWN -> null
}

private fun formatUsd(micros: Long): String {
    val usd = micros / 1_000_000.0
    return if (usd >= 0.01) String.format(Locale.US, "$%.2f", usd) else String.format(Locale.US, "$%.4f", usd)
}

private fun friendlyAuthError(provider: String, t: Throwable): String {
    val msg = t.message.orEmpty().lowercase(Locale.ROOT)
    return when {
        t is java.net.UnknownHostException || t is java.net.ConnectException ->
            "Couldn't reach $provider. Check your connection and try again."
        t is java.net.SocketTimeoutException ->
            "$provider sign-in timed out. Try again when you're ready."
        "cancel" in msg || "access_denied" in msg -> "$provider sign-in was cancelled."
        "401" in msg || "403" in msg || "invalid_grant" in msg || "unauthorized" in msg ->
            "$provider didn't accept the sign-in. Please try again."
        "tokens.use.direct" in msg || "scope" in msg ->
            "This $provider account can't be used for apps yet. Check your plan and try again."
        else -> "$provider sign-in didn't finish. Please try again."
    }
}

/** Maps stored download errors (including older raw ones) to calm, actionable copy. */
private fun friendlyDownloadError(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val m = raw.lowercase(Locale.ROOT)
    return when {
        m.startsWith("not enough free storage") -> raw
        "no internet" in m || "unable to resolve host" in m -> "No internet connection. Resume when you're back online."
        "timed out" in m || "timeout" in m -> "The download timed out. Resume to continue where it left off."
        "checksum" in m || "sha" in m -> "The file didn't pass verification, so it was discarded. Try again to download a fresh copy."
        "http 4" in m || "http 5" in m || "server" in m -> "The download server isn't responding right now. Try again in a little while."
        "offset reset" in m -> "The download needs to restart from the beginning."
        "incomplete" in m -> "The download ended early. Resume to finish it."
        "finalize" in m -> "Couldn't save the model file. Check free storage and try again."
        else -> "The download stopped unexpectedly. Resume to continue."
    }
}
