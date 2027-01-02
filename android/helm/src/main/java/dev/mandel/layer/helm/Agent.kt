package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.*
import dev.mandel.layer.client.appapi.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import dev.mandel.layer.client.inference.SynthesisCapability
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.Conversation
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.SearchResult
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.client.inference.ToolDef
import dev.mandel.layer.helm.call.CallManager
import dev.mandel.layer.helm.call.CallTurn
import dev.mandel.layer.helm.call.fastVoiceModel
import dev.mandel.layer.helm.call.LayerCallLlmClient
import dev.mandel.layer.helm.call.dispatchCall
import dev.mandel.layer.helm.server.IHelmServer
import dev.mandel.layer.helm.server.Light
import dev.mandel.layer.helm.server.Publish
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

private fun JSONObject.childTools(): ChildTools {
    if (isNull("tools")) return ChildTools()
    val tools = optJSONObject("tools") ?: error("Expected tools to be an object with boolean web/linux options")
    for (key in tools.keys()) {
        require(key == "web" || key == "linux") { "Unknown tools option '$key'. Expected web or linux" }
        require(tools.get(key) is Boolean) { "tools.$key must be a boolean" }
    }
    return ChildTools(web = tools.optBoolean("web", true), linux = tools.optBoolean("linux", true))
}

internal fun JSONObject.chatNotice(): Pair<String, String> {
    fun field(key: String, limit: Int): String {
        val value = opt(key)
        require(value is String && value.isNotBlank()) { "$key must be a nonblank string" }
        return value.take(limit)
    }
    return field("title", 120) to field("body", 2000)
}

internal fun JSONObject.directSpec(model: ModelChoice?): DirectSpec {
    require(!has("idle")) { "idle is only available on swarm.spawn" }
    return DirectSpec(getString("name"), getString("task"), model, optBoolean("fork"), childTools())
}

internal fun JSONObject.swarmSpec(model: ModelChoice?, many: Boolean = false): SwarmSpec {
    if (!many) require(!has("tasks") && !has("n")) { "Use swarm.spawnMany for tasks or n" }
    else require(!isNull("tasks") || !isNull("n")) { "swarm.spawnMany requires tasks or n" }
    require(!has("idle") || opt("idle") is Boolean) { "idle must be a boolean" }
    val idle = optBoolean("idle")
    require(!many || !idle) { "Use swarm.spawn for idle workers" }
    val tools = childTools()
    val tasks = if (isNull("tasks")) null else getJSONArray("tasks").let { values ->
        List(values.length()) { values.getString(it) }
    }
    return SwarmSpec(getString("name"), getString("brief"), model, optBoolean("fork"), tools, tasks,
        if (isNull("n")) null else getInt("n"), idle)
}

internal fun Skills.childGuide(access: AgentPolicy.ChildAccess, name: String, info: Boolean, section: String? = null) =
    guide(name, privateMemory = false, info = info, section = section)

/** A chat being worked on. */
data class Run(
    val chatId: String,
    val startedAt: Long,
    val status: String,
    /** Monotonic elapsedRealtime when [status] last changed, for subtle elapsed indicators. */
    val statusAt: Long = SystemClock.elapsedRealtime(),
    /** Current turn id, used to scope live streaming indicators in the chat view. */
    val turnId: String = "",
    /** Its hidden screen, once it has opened something. */
    val screen: Int? = null,
    val ownership: ScreenOwnership = ScreenOwnership.Helm,
    val operations: Mutex = Mutex(),
    val appLabel: String = "the app",
    /** The hidden screen's shape, fixed when it's made. */
    val shape: Shape = Shape.PHONE,
    /** Pixels of the screen per pixel of the last picture the model took. */
    val pictureScale: Float? = null,
    /** The screen as last read, and how it looked. */
    val read: String = "",
    val looked: Light? = null,
    /** How the last picture given of the whole screen looked. */
    val pictured: Light? = null,
    /** Whether the app from the last answer has been looked for. */
    val lookedForApp: Boolean = false,
    /** What the owner added meanwhile, in display order. Each message says when to read it. */
    val queued: List<Ask> = emptyList(),
    val preview: PreviewAvailability = PreviewAvailability.Unknown,
    /** Package name of the foreground app on the hidden screen, if known. */
    val screenApp: String? = null,
    /** Consecutive failed or no-op screen interactions on the current screen. */
    val screenErrors: Int = 0,
    val sessionId: String? = null,
    val runToken: String = newId(),
    val attempt: Int? = null,
    val routineModel: ModelChoice? = null,
    val rootId: String = chatId,
    /** Owning routine for scheduled chats and scripts. */
    val routineId: String? = null,
    val claimId: String? = null,
    val chatModel: String? = null,
    /** A display can outlive a run or be replaced within one. Shared holders inherit this ID. */
    val displaySession: Long = System.nanoTime(),
)

internal val Run.transfer get() = ownership as? ScreenOwnership.Transfer
internal val Run.ownerStatus get() = when (val state = ownership) {
    is ScreenOwnership.OnPhone -> "Waiting for you in $appLabel"
    is ScreenOwnership.OpeningOnPhone -> "Opening on phone…"
    is ScreenOwnership.ReturningToHelm -> if (state.reopen) "Reopening $appLabel…" else "Returning to Helm…"
    is ScreenOwnership.RecoveryRequired -> when (state.reason) {
        ScreenOwnership.Reason.Closed -> "$appLabel was closed"
        ScreenOwnership.Reason.Opening -> "Couldn’t open on phone"
        ScreenOwnership.Reason.Returning -> "Couldn’t return $appLabel"
    }
    ScreenOwnership.OwnerPreview -> "Helm is waiting for you"
    ScreenOwnership.Stopped -> "Stopping…"
    else -> status
}

internal fun validatePaste(options: JSONObject) {
    require(!options.has("image")) { "Image paste is unsupported. Share with ui.open or edit the document in Linux." }
}

internal fun ModelChoice.selector(): String =
    if (accountId != null && modelId != null) "$accountId/$modelId" else "auto"

internal fun isFastTier(optionsJson: String?): Boolean =
    runCatching { JSONObject(optionsJson!!).optString("serviceTier").equals("fast", ignoreCase = true) }.getOrDefault(false)

/** Prefers a model configured for the fast tier, then the chat's own, then any cloud model. */
internal fun selectCallModel(
    chatModel: ModelChoice?, models: List<ModelChoice> = emptyList(), fastTier: Set<Pair<String, String>> = emptySet(),
): ModelChoice? {
    models.firstOrNull {
        !it.onPhone && it.accountId != null && it.modelId != null && (it.accountId to it.modelId) in fastTier
    }?.let { return it }
    if (chatModel != null && !chatModel.onPhone && chatModel.modelId != null) return chatModel
    return models.firstOrNull { !it.onPhone && it.accountId != null && it.modelId != null }
}

internal fun resolveModelChoice(models: List<ModelChoice>, query: String): ModelChoice {
    val q = query.trim()
    require(q.isNotEmpty()) { "Model name is required" }
    val low = q.lowercase(Locale.US)
    val slash = q.indexOf('/')
    if (slash > 0) {
        val accPrefix = q.substring(0, slash)
        val rest = q.substring(slash + 1)
        val inAccount = models.filter { it.accountId != null && it.accountId.equals(accPrefix, ignoreCase = true) }
        if (inAccount.isNotEmpty()) {
            val exact = inAccount.filter { it.modelId != null && it.modelId.equals(rest, ignoreCase = true) }
            if (exact.size == 1) return exact.single()
            if (rest.startsWith("preset:", ignoreCase = true)) {
                val known = inAccount.joinToString { "${it.label} (${it.selector()})" }
                error("Unknown model preset '$q'. Available in $accPrefix: $known")
            }
            val byLabel = inAccount.filter { it.label.equals(rest, ignoreCase = true) }
            if (byLabel.size == 1) return byLabel.single()
            val sub = inAccount.filter {
                it.label.lowercase(Locale.US).contains(rest.lowercase(Locale.US)) ||
                    (it.modelId?.lowercase(Locale.US)?.contains(rest.lowercase(Locale.US)) == true)
            }
            if (sub.size == 1) return sub.single()
            if (sub.size > 1) error("Ambiguous model '$q'; matches: ${sub.joinToString { "${it.label} (${it.selector()})" }}")
            val known = inAccount.joinToString { "${it.label} (${it.selector()})" }
            error("Unknown model '$q'. Available in $accPrefix: $known")
        }
    }
    val exactId = models.filter { it.modelId != null && it.modelId.equals(q, ignoreCase = true) }
    if (exactId.size == 1) return exactId.single()
    if (exactId.size > 1) error("Ambiguous model '$q'; matches: ${exactId.joinToString { "${it.label} (${it.selector()})" }}")
    if (low.startsWith("preset:")) {
        val known = models.joinToString { "${it.label} (${it.selector()})" }
        error("Unknown model preset '$q'. Available: $known")
    }
    val exactLabel = models.filter { it.label.equals(q, ignoreCase = true) }
    if (exactLabel.size == 1) return exactLabel.single()
    if (low == "auto" || low == "default") {
        models.firstOrNull { it.accountId == null && it.modelId == null }?.let { return it }
        return ModelChoice()
    }
    if (low == "local" || low == "on-device" || low == "on phone") {
        val locals = models.filter { it.onPhone }
        if (locals.size == 1) return locals.single()
        require(locals.isNotEmpty()) { "No on-device model is ready" }
        error("Ambiguous on-device model '$q'; matches: ${locals.joinToString { "${it.label} (${it.selector()})" }}")
    }
    val matches = models.filter {
        it.label.lowercase(Locale.US).contains(low) ||
            (it.modelId?.lowercase(Locale.US)?.contains(low) == true)
    }
    if (matches.size == 1) return matches.single()
    if (matches.size > 1) error("Ambiguous model '$q'; matches: ${matches.joinToString { "${it.label} (${it.selector()})" }}")
    val known = models.joinToString { "${it.label} (${it.selector()})" }
    error("Unknown model '$q'. Available: $known")
}

private fun IHelmServer.availability(screen: Int) =
    runCatching { PreviewAvailability.valueOf(previewAvailability(screen)) }.getOrDefault(PreviewAvailability.Unknown)

/** Whether a program already printed the screen as it still is. [saw]: how it last read it, if it did nothing since. */
internal fun printed(said: String, saw: String?, now: String) = saw != null && saw.trim() == now.trim() && saw.trim() in said

private const val BROWSER = "com.chrome.canary" // signed in only where the owner chose to
private const val MAPS = "com.google.android.apps.maps"

/** Leave explicit app and action routing intact. */
internal fun defaultBrowserArgs(target: String, named: String?, action: String): List<String> =
    if (named == null && action.isEmpty() && (target.startsWith("https:", true) || target.startsWith("http:", true)))
        listOf("-p", BROWSER, "-c", Intent.CATEGORY_BROWSABLE)
    else emptyList()

/** Route map/navigation URIs straight to Google Maps when installed instead of popping the Android chooser. */
internal fun defaultMapsArgs(target: String, named: String?, action: String): List<String> =
    if (named == null && action.isEmpty() && (target.startsWith("google.navigation:", true) || target.startsWith("geo:", true)))
        listOf("-p", MAPS)
    else emptyList()

internal const val MIN_ASK_USER_CONTEXT_TOKENS = MIN_FULL_CONTEXT_TOKENS

internal fun hasContextForQuestions(model: ModelChoice, limits: Map<Pair<String?, String?>, Int>): Boolean =
    hasFullContext(limits[model.accountId to model.modelId], model.onPhone)

internal fun outputTokensFor(model: ModelChoice, limit: Int?, estimatedInput: Int): Int {
    val base = if (model.onPhone) 2_048 else 16_000
    val window = limit?.takeIf { it > 0 } ?: return base
    val headroom = (window - (estimatedInput + estimatedInput * 3 / 20)).coerceAtLeast(1_024)
    return minOf(base, headroom)
}

/** A burst during a pass schedules just one follow-up, even when Layer notifies us of our own writes. */
internal fun CoroutineScope.startSync(ready: CompletableDeferred<Unit>, pass: () -> Unit): Channel<Unit> {
    val requests = Channel<Unit>(Channel.CONFLATED)
    launch(Dispatchers.IO.limitedParallelism(1)) {
        ready.await()
        for (request in requests) {
            try {
                pass()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Helm", "Sync failed", e)
            }
        }
    }
    return requests
}

internal fun httpResult(status: Int, type: String?, body: String, browserEnabled: Boolean): String {
    if (status < 400) return body
    val result = "error: HTTP $status ${body.take(300)}"
    return if (browserEnabled && needsBrowser(status, type, body))
        "$result\n(Hint: this page may need a browser — try web.open(url))"
    else result
}

internal fun needsBrowser(status: Int, type: String?, body: String): Boolean {
    val sample = body.take(32_768)
    if (status in setOf(403, 503)) return true
    if (type?.contains("html", true) != true && !sample.trimStart().startsWith("<")) return false
    if (listOf("enable javascript", "cloudflare", "verify you are human").any { sample.contains(it, true) }) return true
    if (!sample.contains("<script", true)) return false
    // Scan tags once so repeated unclosed scripts never rescan the rest of the sample.
    val text = StringBuilder()
    var hiddenUntil: String? = null
    var start = 0
    for (tag in Regex("<[^<>]*>").findAll(sample)) {
        val name = tag.value.drop(1).takeWhile { it.isLetter() || it == '/' }.lowercase()
        if (hiddenUntil == null) {
            text.append(sample, start, tag.range.first).append(' ')
            if (name == "script" || name == "style" || name == "head") hiddenUntil = "/$name"
        } else if (name == hiddenUntil) hiddenUntil = null
        start = tag.range.last + 1
    }
    if (hiddenUntil == null) text.append(sample, start, sample.length)
    return text.toString().replace(Regex("\\s+"), " ").trim().length < 200
}

/** Runs chats: streams the model's answer, does what it calls for, and goes on until it's done talking. */
class Agent(private val app: Context) {
    internal val browser get() = app.browser

    private fun browserAccessFor(id: String) = browserAccess(authority(id), disabled(id),
        worker.restrictions(id)?.privateData == true, browser.isSupported)

    private fun browserKey(id: String) = if (authority(id).unattendedCoordinator)
        "$id:${store.run(id)?.runToken ?: "run"}" else id

    /** A turn that a browser event woke goes on with that tab, signed in or not. Any other it opens is a guest's. */
    private fun browserOwner(id: String): BrowserOwner =
        BrowserOwner(id, browserKey(id), browserAccessFor(id), worker.watchWake(id)?.watchedTabId) { browserAccessFor(id) }

    /** Puts a page in the thread, under the step [entry]. Its title and address come from the browser and not from a program. */
    private suspend fun addTabCard(id: String, entry: String, owner: BrowserOwner, tabId: String, kind: TabCard.Kind, note: String): BrowserTabSummary {
        val tab = browser.find(owner, tabId) ?: error("Unknown browser tab")
        validateHttpUrl(tab.url)
        withContext(Dispatchers.IO) {
            chats.db.browserTabs.add(TabCard(newId(), id, entry, tabId, kind, note.trim().take(500), tab.url, tab.title, tab.ephemeral, System.currentTimeMillis()))
        }
        return tab
    }

    /** show(tab): the page for the owner to look over. */
    private suspend fun showTab(id: String, entry: String, a: JSONObject): String {
        check(trials[id] == null) { "Browser tabs can't be shown in a trial" }
        check(authority(id).coordinator) { "Only coordinator programs can show tabs" }
        val owner = browserOwner(id)
        check(owner.access != BrowserAccess.NONE) { "Browser access denied" }
        val step = chatForRun(id)?.entry(entry)
        check(step?.kind == Entry.Kind.TOOL && step.tool?.name == "js") { "No active program" }
        val tab = addTabCard(id, entry, owner, a.getString("tab"), TabCard.Kind.REVIEW, a.optString("note"))
        browser.awaitReview(tab.id)
        return tab.toJson(redactForAgent = true).toString()
    }

    private fun closeBrowser(id: String) {
        scope.launch {
            withContext(NonCancellable) {
                browser.closeTabsForChat(id)
                browser.releaseEphemeralLeasesForChat(id)
            }
        }
    }

    val chats = Chats(app)
    @Volatile internal var lastDeck = Deck()
    val skills = Skills(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inference = LayerInference(app)
    val linux = Linux(app)
    val linuxPreviews = linux.previews

    init {
        scope.launch {
            while (linuxPreviews.hasRegistrations() && linux.refreshPreviewAccess(scope) == null) delay(5_000)
        }
    }

    private val prefs = app.getSharedPreferences("helm", Context.MODE_PRIVATE)
    private val _fullScreen = MutableStateFlow(prefs.getBoolean("fullScreen", true))
    val fullScreen: StateFlow<Boolean> = _fullScreen.asStateFlow()
    fun setFullScreen(enabled: Boolean) {
        _fullScreen.value = enabled
        prefs.edit().putBoolean("fullScreen", enabled).apply()
    }

    private val store = Store(chats.db)
    internal val chartRenderer by lazy { ChartRenderer(app) }

    private fun freezeCharts(chat: Chat, entry: Entry) =
        freezeChartData(chat, entry, ::chatScratchKey) { ref, bytes ->
            Attached.deliver(chats, "chart.json", purpose = FilePurpose.CHART_DATA, ref = ref,
                maxBytes = CHART_DATA_LIMIT.toLong()) { it.write(bytes) }
        }

    private val appClient = LayerAppApiClient(app)
    private val personalData = dev.mandel.layer.client.LayerPersonalData(app)
    private val binaries = ScratchFiles(File(app.noBackupFilesDir, "binary-scratch"))
    init { scope.launch { binaries.sweep() } }

    private val scratch = ScratchStore(File(app.noBackupFilesDir, "scratch.db")) { store.open.value[it] }
    /** Opaque, in-memory KV-cache scopes per chat id. Never persisted; discarded on purge/delete. */
    private val cacheScopes = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Serialize with transcript saves, forks and deletes, off the main thread.
    private fun workingData(f: ScratchStore.() -> Unit) = chats.db.later {
        runCatching { scratch.f() }.onFailure { _trouble.value = "Couldn't update working data." }
    }

    val scratchRevision get() = scratch.revision
    fun chatScratchKey(chat: Chat, key: String): String? = chats.db.on { scratch.chatKey(chat, key) }
    fun chatScratch(chat: Chat) = chats.db.on { scratch.chatEntries(chat) }
    private fun checklist(chat: Chat): Checklist? = runCatching {
        chats.db.on { scratch.checklist(chat) }
    }.onFailure { _trouble.value = "Couldn't read working data." }.getOrNull()

    internal fun observeChecklist(chat: Chat): Flow<Checklist?> =
        scratch.revision.map { checklist(chat) }.distinctUntilChanged().flowOn(Dispatchers.IO)

    fun clearPlan(chatId: String) {
        val leaf = open.value[chatId]?.leaf ?: return
        if (store.run(chatId) != null || worker.working(chatId)) return
        scope.launch {
            // Keep run admission and version switches out until the marker commits.
            worker.idle(chatId, go = false) {
                if (store.run(chatId) != null) return@idle
                runCatching { chats.db.on { scratch.clearPlan(chatId, leaf) } }
                    .onFailure { _trouble.value = "Couldn't clear the plan." }
            }
        }
    }

    fun deleteScratchKey(chatId: String, key: String) = workingData { deleteChatKey(chatId, key) }

    /** Copies a Linux workspace file into cacheDir/handoff so Viewer, ArtifactViewer, or FileProvider can open it safely. */
    suspend fun materializeLinuxFile(chatId: String, relativePath: String): File =
        withContext(Dispatchers.IO) {
            check(linux.ready && linux.used(chatId)) { "Linux isn't ready" }
            val key = java.security.MessageDigest.getInstance("SHA-256")
                .digest("$chatId\u0000$relativePath".toByteArray()).take(10).joinToString("") { "%02x".format(it) }
            val root = File(app.cacheDir, "handoff")
            val now = System.currentTimeMillis()
            root.listFiles()?.filter { it.lastModified() < now - 86_400_000L }?.forEach { it.deleteRecursively() }
            val dir = File(root, "lx-$key").apply { mkdirs() }
            val target = File(dir, safeFileName(relativePath))
            val tmp = File.createTempFile("lxf", ".tmp", dir)
            try {
                linux.copyBrowserFile(chatId, relativePath, tmp)
                check(tmp.renameTo(target)) { "Could not stage file" }
                dir.setLastModified(now)
                target
            } finally {
                tmp.delete()
            }
        }

    fun clearWorkingData(id: String) = workingData { clear(id) }

    /** Null until read from disk. */
    val list: StateFlow<List<Head>?> = store.list.asStateFlow()
    /** The chats in use, whole. */
    val open: StateFlow<Map<String, Chat>> = store.open.asStateFlow()
    /** What the owner should know about how their chats are kept. */
    private val _trouble = MutableStateFlow<String?>(null)
    val trouble: Flow<String?> = _trouble.combine(store.problem) { a, b -> b ?: a }
    val runs: StateFlow<Map<String, Run>> = store.runs.asStateFlow()

    private val asides = java.util.concurrent.ConcurrentHashMap<String, SideChatManager>()
    internal fun sideChats(id: String) = asides.computeIfAbsent(id) {
        SideChatManager(id, chats.db, scope, snapshot = {
            open.value[id]?.let { chat ->
                val model = runs.value[id]?.routineModel
                if (model == null || chat.model.onPhone) chat else chat.copy(model = model)
            }
        }, turn = { runs.value[id]?.turnId }, limit = { limits[it.accountId to it.modelId] },
            part = ::textPart, generate = { inference.generate(it) }, trouble = { _trouble.value = it },
        ).also { manager ->
            // Release cached transcript projections on eviction, after any background answer
            // has queued its final checkpoint. Reopening loads behind it on the same writer.
            scope.launch {
                open.combine(manager.threads) { chats, threads ->
                    id !in chats && threads != null && threads.none { it.busy != null }
                }.first { it }
                asides.remove(id, manager)
            }
        }
    }

    private val _synthesisCapabilities = MutableStateFlow<List<SynthesisCapability>>(emptyList())
    val synthesisCapabilities = _synthesisCapabilities.asStateFlow()
    private val _ttsProtocolVersion = MutableStateFlow(7)
    val ttsProtocolVersion = _ttsProtocolVersion.asStateFlow()
    @Volatile private var searchProviders: Set<String> = emptySet()
    private val _liveVoiceProviders = MutableStateFlow<Set<String>>(emptySet())
    val liveVoiceProviders: StateFlow<Set<String>> = _liveVoiceProviders.asStateFlow()
    private val _models = MutableStateFlow<List<ModelChoice>>(emptyList())
    val models: StateFlow<List<ModelChoice>> = _models.asStateFlow()
    private val _fastCallModels = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    /** Connected cloud models, as account to model, configured with the fast service tier. */
    val fastCallModels: StateFlow<Set<Pair<String, String>>> = _fastCallModels.asStateFlow()

    private val _model = MutableStateFlow(ModelChoice(prefs.getString("modelLabel", null) ?: "Auto", prefs.getString("modelAccount", null), prefs.getString("modelId", null)))
    /** For new chats: the last one chosen. */
    val model: StateFlow<ModelChoice> = _model.asStateFlow()

    private val _assistModel = MutableStateFlow(
        prefs.getString("assistModelLabel", null)?.let { label ->
            ModelChoice(label, prefs.getString("assistModelAccount", null), prefs.getString("assistModelId", null))
        },
    )
    /** Optional default model for power-button / assistant-activated turns; null follows [model]. */
    val assistModel: StateFlow<ModelChoice?> = _assistModel.asStateFlow()
    fun effectiveAssistModel(): ModelChoice = _assistModel.value ?: _model.value

    /** Set when Layer hasn't given Helm access to its models yet. */
    val needsModelAccess = MutableStateFlow(false)
    /** Set when the Layer app is from before conversations with tools. */
    val needsLayerUpdate = MutableStateFlow(false)

    internal val questionDrafts = QuestionDrafts(File(app.filesDir, "question-drafts.json"), scope)
    val drafts = Drafts(File(app.filesDir, "drafts.json"), scope, gone = { !chats.db.unsure && store.absent(it) }, delete = ::discard)
    private val unread = Unread(File(app.filesDir, "unread.json"))
    private val activeRuns = ActiveRuns(File(app.filesDir, ActiveRuns.FILE_NAME))
    private val appUpdateTime = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)
    private val history = History(chats, sees = { (it.accountId to it.modelId) !in blind }, linux = { linux.ready })
    private val compactor = Compactor(store, history, limit = { limits[it.accountId to it.modelId] }, told = ::told).apply {
        hasOpenPlan = { checklist(it)?.active == true }
        measure = { if (Log.isLoggable("HelmCompaction", Log.DEBUG)) Log.d("HelmCompaction", it.toString()) }
    }
    // One immutable snapshot per active run. Its identity is the committed revision,
    // including tool results that replace an entry without moving the leaf.
    private class Snapshot(val chat: Chat, val request: ContextUsage? = null)
    private val activeContexts = MutableStateFlow<Map<String, Snapshot>>(emptyMap())
    private val capabilityRevision = MutableStateFlow(0)

    init {
        store.onRunCommit = { id, chat ->
            activeContexts.update { if (chat == null) it - id else it + (id to Snapshot(chat)) }
        }
    }

    private val readings = mutableMapOf<String, StateFlow<ContextUsage?>>()

    /** Share one measurement per observed thread and release it when Store evicts the chat. */
    @Synchronized
    fun observeContext(chatId: String): StateFlow<ContextUsage?> = readings.getOrPut(chatId) {
        val job = Job(scope.coroutineContext.job)
        val owner = CoroutineScope(scope.coroutineContext + job)
        owner.launch {
            open.first { chatId !in it }
            synchronized(this@Agent) { readings.remove(chatId) }
            job.cancel()
        }
        contextReadings(chatId).stateIn(owner, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)
    }

    private data class ContextKey(
        val snapshot: Snapshot?, val chat: Chat?, val capabilities: Int, val linuxReady: Boolean, val skills: Long,
    )

    /** During a stream, open changes but the snapshot stays put. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun contextReadings(chatId: String): Flow<ContextUsage?> =
        combine(open, activeContexts, capabilityRevision, linux.state, skills.revision) { chats, active, revision, linux, skills ->
            val snapshot = active[chatId]
            ContextKey(snapshot, snapshot?.chat ?: chats[chatId], revision, linux == Linux.State.READY, skills)
        }.distinctUntilChanged().transformLatest { key ->
            val (snapshot, chat) = key
            if (chat == null) return@transformLatest emit(null)
            val run = execution(chatId)
            val model = run?.spec?.model ?: chat.model
            val policy = contextPolicy(chatId, model, run)
            val reading = snapshot?.request?.let {
                // Limits can arrive mid-stream. Preserve the exact messages and strategy sent.
                it.copy(tokenLimit = ContextBudget(policy.limit, it.routineContext).tokens)
            } ?: try {
                // Coalesce closely spaced saves and allow a prepared request to supersede this preview.
                delay(75)
                val view = if (chat.model == model) chat else chat.copy(model = model)
                val (system, tools) = told(chatId)
                compactor.usage(view, history.request(view, system, tools, null, run, policy.limit, policy, worker.watchWake(chatId)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A routine run may already exceed its budget. Keep the last valid reading.
                return@transformLatest
            }
            if (key.capabilities == capabilityRevision.value && key.linuxReady == linux.ready &&
                key.skills == skills.revision.value && activeContexts.value[chatId] === snapshot &&
                (snapshot != null || open.value[chatId] === chat)) emit(reading)
        }.distinctUntilChanged().flowOn(Dispatchers.Default)

    private val worker = Worker(scope, store, drafts, unread, OnPhone(), SystemClock::elapsedRealtime, ::discard, began = { RunService.start(app) }, notice = { id, title, body ->
        RunService.notice(app, id, title, body)
    }, ended = { id, notified ->
        if (!guests.containsKey(id)) {
            if (!notified) RunService.finished(app, chat(id))
            syncNow()
        }
    }, active = activeRuns, appUpdateTime = appUpdateTime, freezeCharts = ::freezeCharts).apply { foreground = false }

    private fun authority(id: String) = when {
        guests.containsKey(id) -> TurnAuthority.Guest
        trials.containsKey(id) || scripts.containsKey(id) -> TurnAuthority.Restricted
        else -> worker.authority(id)
    }

    private fun interactiveWatch(id: String) = authority(id).manageAutomation

    internal val watches = WatchManager(app, scope, worker, store, ::interactiveWatch, disabled = { chat(it)?.off.orEmpty() }, linux = linux, installationOff = ::without,
        browser = { browser }, browserOwner = { browserOwner(it) })
    private fun defaultCallModel(chatId: String? = null): ModelChoice? =
        selectCallModel(chatId?.let(::chat)?.model ?: model.value, _models.value, _fastCallModels.value)

    internal val calls: CallManager = CallManager(app, chats.db, inference,
        modelCallFactory = { selector ->
            val model = if (selector.isBlank() || selector == "fast" || selector == "fast-local")
                defaultCallModel(calls.activeChatId()) else resolveModel(selector)
            LayerCallLlmClient(app, inference, fastVoiceModel(model))
        },
        liveVoiceProviders = { liveVoiceProviders.value },
        displayedSynthesis = { synthesisCapabilities.value },
        onWakeCoordinator = worker::wakeCall,
        onApproved = { RunService.start(app) },
        prepareCellular = { check(Phone.connect(app)) { "Phone bridge unavailable" } },
    )

    internal fun callAction(action: suspend CallManager.() -> Unit) {
        scope.launch { runCatching { calls.action() }.onFailure(app.jobs::failed) }
    }

    internal val linuxTasks = LinuxTasks(app, scope, linux, watches)
    internal fun stopTask(chat: String, id: String) {
        scope.launch { runCatching { linuxTasks.stop(chat, id) }.onFailure(app.jobs::failed) }
    }
    internal val watchViews = watches.watches
    internal fun stopWatching(id: String, token: String) = watches.stop(id, token)

    private val sync: Sync = Sync(app, chats, store, skills, idle = { id, f -> worker.idle(id, go = false, f) }, drop = ::remove)

    /** Every chat is in the list. Until then, one that isn't may only be yet to come. */
    private val ready = CompletableDeferred<Unit>()
    private val syncRequests = scope.startSync(ready) {
        if (sync.run(store.runs.value.keys)) {
            store.sort()
            drafts.prune()
        }
        sync.describe()
    }

    /** Startup recovery (including auto-resuming update-interrupted runs) has completed. */
    private val recovered = CompletableDeferred<Unit>()

    internal suspend fun awaitRecovered() = recovered.await()

    private fun wasKilledByPackageUpdate(): Boolean {
        if (packageReplaced) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            val am = app.getSystemService(android.app.ActivityManager::class.java) ?: return false
            am.getHistoricalProcessExitReasons(app.packageName, 0, 5)
                .firstOrNull { it.processName == app.packageName }
                ?.reason == android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED
        }.getOrDefault(false)
    }

    init {
        compactor.watchWake = worker::watchWake
        scope.launch {
            try {
                val waiting = drafts.files + unread.files // before the chats, or one sent meanwhile would be in neither
                while (true) {
                    try {
                        // One may have been started already, by a share or the power button.
                        store.found { chats.db.heads() }
                        chats.db.import { h -> store.found { listOf(h) } }
                        break
                    } catch (e: Exception) {
                        _trouble.value = "Helm can't read all your chats yet: ${e.message ?: e}"
                        delay(30_000)
                    }
                }
                store.found { chats.db.heads() }
                browser.remember(chats.db.browserTabs, ::browserAccessFor)
                watches.recover()
                Phone.watches = watches
                ready.complete(Unit)
                val news = notRead() - prefs.getStringSet("told", emptySet()).orEmpty()
                _trouble.value = when {
                    news.isEmpty() -> null
                    news.any { it in chats.db.aside } -> "Helm's chats were damaged. Those that could still be read are here, and the damaged file is kept."
                    news.size == 1 -> "One old chat couldn't be read. Its file is kept."
                    else -> "${news.size} old chats couldn't be read. Their files are kept."
                }
                chats.sweep(waiting)
                worker.recover(resumeActive = wasKilledByPackageUpdate())
                linuxTasks.reconcile(recover = true)
                if (worker.needsBackgroundDispatch()) app.jobs.requestDispatch()
                if (chats.db.aside.isNotEmpty()) drafts.rescue(store::absent)
                drafts.prune()
            } finally {
                if (!recovered.isCompleted) recovered.complete(Unit)
            }
        }
    }

    private fun notRead(): Set<String> = chats.db.unread + chats.db.aside

    /** The owner has read [trouble]. */
    fun understood() {
        _trouble.value = null
        store.problem.value = null // it's back if it goes on
        prefs.edit().putStringSet("told", notRead()).apply()
    }

    internal val queuedAgents get() = worker.agents.queuedIds
    internal val activeGroups get() = store.swarm.activeGroups
    internal fun observeSwarm(rootId: String) = store.swarm.groupSummary(rootId)
    internal fun observeBoard(rootId: String) = store.swarm.observeBoard(rootId)
    internal fun postBoardMessage(rootId: String, text: String) = worker.agents.postBoardAsOwner(rootId, text)
    internal fun sendDirectInstruction(rootId: String, memberId: String, memberName: String, text: String) =
        worker.agents.sendDirect(rootId, memberName, text, expectedRecipient = memberId)

    // Keep the question check and admission together. A normal send clears any answer draft.
    internal fun sendArtifactReview(chatId: String, text: String): Unit = synchronized(worker.lock) {
        val chat = checkNotNull(open.value[chatId]) { "Chat deleted" }
        check(chat.canSendReview()) { REVIEW_BLOCKED }
        val link = chat.agent
        if (link == null) send(chatId, text, how = How.AFTER)
        else sendDirectInstruction(link.rootId, chatId, link.name, text)
    }

    internal fun switchAgentModel(rootId: String, memberId: String, model: ModelChoice) =
        worker.agents.swarmModel(rootId, memberId, model)
    internal fun stopAgent(rootId: String, memberId: String) = worker.agents.stop(rootId, memberId)
    internal fun stopAllAgents(rootId: String) {
        callAction { hangupAllForChat(rootId, notify = false) }
        worker.agents.stopAll(rootId)
    }
    internal fun childUsageSummary(rootId: String) = store.childUsageSummary(rootId)

    internal fun boardUsageFlow(rootId: String) = open.map { chats ->
        chats.values.filter { it.id == rootId || it.agent?.rootId == rootId }.associate { it.id to it.boardUsage }
    }.distinctUntilChanged().map { childUsageSummary(rootId) }.flowOn(Dispatchers.IO)

    internal fun memberDetails(rootId: String) = chats.db.db {
        all("select id,model,tokens_in,tokens_out,spent from chats where agent_root_id=?", rootId) {
            getString(0) to (getString(1) to BoardUsage(getLong(2) + getLong(3), getLong(4)))
        }.toMap()
    }

    internal fun rootFor(id: String) = runs.value[id]?.rootId ?: worker.child(id)?.rootId ?: id

    internal fun pinVisible(ids: Set<String>) {
        store.shown = ids
        ids.forEach { id -> scope.launch { store.chat(id) } }
    }

    /** Chats that can't be read. */
    val lost: StateFlow<Set<String>> = chats.db.lost.asStateFlow()

    /** Deletes a file that nobody will send now, unless something after all has it. */
    fun discard(a: Attached) {
        scope.launch {
            ready.await()
            if (a.key !in drafts.files + unread.files) chats.delete(store.unused(setOf(a.key)))
        }
    }

    // ---- sync ----

    /** Exchanges chats, notes and skills with the owner's other phone, through Layer. */
    fun syncNow() {
        syncRequests.trySend(Unit)
    }

    fun forgetNote(note: String) {
        chats.setNotes(chats.notes() - note)
        sync.deleted(Sync.NOTE, Sync.hash(note))
        syncNow()
    }

    fun saveSkill(originalName: String?, name: String, text: String, expectedRevision: String?, allowAgentUpdate: Boolean = false) =
        skills.save(originalName, name, text, expectedRevision, allowAgentUpdate).also { syncNow() }

    fun forgetSkill(name: String, revision: String) {
        skills.remove(name, revision, reset = false)
        syncNow()
    }

    fun resetSkill(name: String, revision: String) {
        skills.remove(name, revision, reset = true)
        syncNow()
    }

    internal fun resolveSkill(conflict: SkillConflict, keepLocal: Boolean) {
        skills.resolve(conflict, keepLocal)
        syncNow()
    }

    // ---- models ----

    /** Live configured models formatted for capabilities().models. */
    internal fun modelsJson(): JSONArray = JSONArray().apply {
        for (m in _models.value) {
            val key = m.accountId to m.modelId
            put(
                JSONObject()
                    .put("label", m.label)
                    .put("accountId", m.accountId)
                    .put("modelId", m.modelId)
                    .put("selector", m.selector())
                    .put("onPhone", m.onPhone)
                    .put("vision", key !in blind)
                    .apply {
                        limits[key]?.let { put("contextTokens", it) }
                        upstreamModelIds[key]?.let { put("upstreamModelId", it) }
                        val optRaw = modelOptions[key]
                        val effRaw = modelEffectiveOptions[key]
                        optRaw?.let { runCatching { JSONObject(it) }.getOrNull()?.let { obj -> put("options", obj) } }
                        if (effRaw != null && effRaw != optRaw) {
                            runCatching { JSONObject(effRaw) }.getOrNull()?.let { obj -> put("effectiveOptions", obj) }
                        }
                    },
            )
        }
    }

    /** Resolves a model name/id string against live configured models. */
    internal fun resolveModel(query: String): ModelChoice = resolveModelChoice(_models.value, query)
    @Volatile private var blind: Set<Pair<String?, String?>> = emptySet()

    /** How many tokens each takes, with (null, null) for the default. */
    @Volatile private var limits: Map<Pair<String?, String?>, Int> = emptyMap()
    @Volatile private var upstreamModelIds: Map<Pair<String?, String?>, String> = emptyMap()
    @Volatile private var modelOptions: Map<Pair<String?, String?>, String> = emptyMap()
    @Volatile private var modelEffectiveOptions: Map<Pair<String?, String?>, String> = emptyMap()
    @Volatile private var layerProtocolVersion: Int = 0
    @Volatile private var cloudGranted: Boolean = false
    private val refreshMutex = Mutex()

    private fun supportsModelCatalog(): Boolean =
        cloudGranted && layerProtocolVersion >= InferenceWire.MODEL_CATALOG_PROTOCOL_VERSION

    fun refreshCapabilities() = refreshModels()

    fun refreshModels() = scope.launch { refreshModelsNow() }

    internal suspend fun refreshModelsNow(onlyIfEmpty: Boolean = false) = refreshMutex.withLock {
        if (onlyIfEmpty && _models.value.isNotEmpty()) return@withLock
        val caps: Capabilities = inference.capabilities() ?: return@withLock
        _synthesisCapabilities.value = caps.synthesis
        _ttsProtocolVersion.value = caps.ttsProtocolVersion
        _liveVoiceProviders.value = caps.liveVoiceProviders
        layerProtocolVersion = caps.protocolVersion
        cloudGranted = caps.cloudGranted
        needsLayerUpdate.value = caps.protocolVersion < InferenceWire.CONVERSATION_PROTOCOL_VERSION
        needsModelAccess.value = !caps.cloudGranted
        val connectedAccounts = if (caps.cloudGranted) {
            caps.profiles.filter { !it.local }.mapTo(HashSet()) { it.accountId } + setOf(ModelChoice.ON_PHONE)
        } else {
            setOf(ModelChoice.ON_PHONE)
        }
        val previousBlind = blind
        val previousLimits = limits
        val previousUpstream = upstreamModelIds
        val previousOptions = modelOptions
        val previousEffective = modelEffectiveOptions

        // Retain last-known metadata for models on still-connected accounts (e.g. removed offers still used by old chats).
        val nextBlind = previousBlind.filterTo(HashSet()) { (acc, _) -> acc != null && acc in connectedAccounts }
        val nextLimits = HashMap<Pair<String?, String?>, Int>()
        for ((k, v) in previousLimits) {
            val acc = k.first
            if (acc != null && acc in connectedAccounts) nextLimits[k] = v
        }
        val nextUpstream = HashMap<Pair<String?, String?>, String>()
        for ((k, v) in previousUpstream) {
            if (k.first != null && k.first in connectedAccounts) nextUpstream[k] = v
        }
        val nextOptions = HashMap<Pair<String?, String?>, String>()
        for ((k, v) in previousOptions) {
            if (k.first != null && k.first in connectedAccounts) nextOptions[k] = v
        }
        val nextEffective = HashMap<Pair<String?, String?>, String>()
        val nextFast = HashSet<Pair<String, String>>()
        for ((k, v) in previousEffective) {
            if (k.first != null && k.first in connectedAccounts) nextEffective[k] = v
        }
        for (m in caps.models) {
            val key = m.accountId to m.id
            if (InputModality.IMAGE !in m.inputs) nextBlind += key else nextBlind -= key
            val ctx = m.contextTokens?.takeIf { it > 0 }
            if (ctx != null) nextLimits[key] = ctx else nextLimits.remove(key)
            val up = m.upstreamModelId?.takeIf { it.isNotBlank() && it != m.id }
            if (up != null) nextUpstream[key] = up else nextUpstream.remove(key)
            val opt = m.optionsJson?.takeIf { it.isNotBlank() }
            if (opt != null) nextOptions[key] = opt else nextOptions.remove(key)
            val eff = m.effectiveOptionsJson?.takeIf { it.isNotBlank() }
            if (eff != null) nextEffective[key] = eff else nextEffective.remove(key)
            if (!m.provider.local && m.accountId in connectedAccounts && isFastTier(eff ?: opt)) nextFast += m.accountId to m.id
        }
        val cloudProfiles = caps.profiles.filter { !it.local }
        val defaultId = caps.defaults[Tier.SMART_CLOUD]
        val defaultCloud = cloudProfiles.firstOrNull { it.id == defaultId }
            ?: cloudProfiles.firstOrNull { it.id == "openrouter" }
            ?: cloudProfiles.firstOrNull { it.id == "chatgpt" }
            ?: cloudProfiles.firstOrNull { it.id == "openai_api" }
            ?: cloudProfiles.firstOrNull()
        if (defaultCloud != null) {
            val key = defaultCloud.accountId to defaultCloud.modelId
            nextLimits[key]?.let { nextLimits[null to null] = it }
            nextUpstream[key]?.let { nextUpstream[null to null] = it }
            nextOptions[key]?.let { nextOptions[null to null] = it }
            nextEffective[key]?.let { nextEffective[null to null] = it }
            if (key in nextBlind) nextBlind += (null to null) else nextBlind -= (null to null)
        }
        upstreamModelIds = nextUpstream
        modelOptions = nextOptions
        modelEffectiveOptions = nextEffective
        val nextSearch = if (caps.cloudGranted && caps.protocolVersion >= InferenceWire.SEARCH_PROTOCOL_VERSION)
            caps.searchProviders else emptySet()
        if (limits != nextLimits || blind != nextBlind || searchProviders != nextSearch) {
            searchProviders = nextSearch
            limits = nextLimits
            blind = nextBlind
            capabilityRevision.update { it + 1 }
        }
        _fastCallModels.value = nextFast
        _models.value = listOf(ModelChoice()) + caps.models.filter { !it.provider.local || it.availability == Availability.READY }
            .map { ModelChoice(if (it.provider.local) it.label + " · On this phone" else it.label, it.accountId, it.id) }
    }

    /** Uses [m] from here on in [chatId], and for new chats. */
    fun choose(m: ModelChoice, chatId: String?) {
        _model.value = m
        prefs.edit().putString("modelLabel", m.label).putString("modelAccount", m.accountId).putString("modelId", m.modelId).apply()
        if (chatId != null) store.edit(chatId) { it.copy(model = m) }
        prewarm(m)
    }

    /** Sets the default model for power-button / assistant-activated turns, or null to follow [model]. */
    fun chooseAssistModel(m: ModelChoice?) {
        _assistModel.value = m
        if (m == null) {
            prefs.edit().remove("assistModelLabel").remove("assistModelAccount").remove("assistModelId").apply()
        } else {
            prefs.edit()
                .putString("assistModelLabel", m.label)
                .putString("assistModelAccount", m.accountId)
                .putString("assistModelId", m.modelId)
                .apply()
            prewarm(m)
        }
    }

    /** Warms a local model into Layer's memory ahead of the user pressing Send. */
    fun prewarm(choice: ModelChoice = _model.value) {
        if (!choice.onPhone) return
        val id = choice.modelId?.takeIf { it.isNotBlank() } ?: return
        scope.launch { inference.prewarm(id, chat = true) }
    }

    // ---- tools ----

    /** What this phone hasn't got. */
    private fun missing(): Set<Tools.Group> = if (linux.ready) emptySet() else setOf(Tools.Group.LINUX)

    private val scripts = java.util.concurrent.ConcurrentHashMap<String, Pair<Execution, ScriptEffects>>()
    private val trials = java.util.concurrent.ConcurrentHashMap<String, TrialSession>()
    private val parentTrials = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val trialRuns = java.util.concurrent.ConcurrentHashMap<String, Run>()
    private val _trialPreviews = MutableStateFlow<Map<String, TrialPreview>>(emptyMap())
    val trialPreviews: StateFlow<Map<String, TrialPreview>> = _trialPreviews.asStateFlow()

    fun stopTrial(parentChatId: String) {
        val tid = parentTrials.remove(parentChatId) ?: return
        val session = trials.remove(tid) ?: return
        session.activeJob?.cancel()
        scope.launch { session.close() }
    }

    private fun runState(id: String): Run? = trialRuns[id] ?: store.run(id)
    private fun chatForRun(id: String): Chat? = trials[id]?.chat ?: store.chat(id)
    private fun changeRun(id: String, f: (Run) -> Run) {
        if (trialRuns.containsKey(id)) {
            val updated = trialRuns.compute(id) { _, r -> r?.let(f) }
            val trial = trials[id]
            if (updated != null && trial != null && updated.screen != null) {
                _trialPreviews.update {
                    it + (trial.parentChatId to TrialPreview(id, trial.parentChatId, trial.state.plan.spec.name, updated.screen, updated.shape, updated.preview))
                }
            }
        } else store.change(id, f)
    }

    private suspend fun awaitRunHelm(id: String) {
        val trial = trials[id]
        if (trial != null) {
            if (trial.closed) throw CancellationException("Trial closed")
            store.awaitHelm(trial.parentChatId)
        } else store.awaitHelm(id)
    }

    private suspend fun <T> withRunHelm(id: String, work: suspend () -> T): T {
        val trial = trials[id] ?: return store.withHelm(id, work)
        val run = trialRuns[id] ?: throw CancellationException("Trial closed")
        return run.operations.withLock {
            if (trial.closed) throw CancellationException("Trial closed")
            store.awaitHelm(trial.parentChatId)
            work()
        }
    }

    private fun execution(id: String) = trials[id]?.execution ?: scripts[id]?.first ?: worker.execution(id)
    private fun triggerAgent(id: String) =
        trials[id]?.takeIf { !it.inTriageScript }?.execution
            ?: worker.execution(id).triggerAgent(guests.containsKey(id), scripts.containsKey(id))
    private fun scheduled(id: String) = execution(id)?.spec
    internal fun pin(items: JSONArray, source: String) = app.jobs.bindings.snapshot(items,requireNotNull(chat(source)),chats,skills)
    internal fun clearRoutine(id: String) = chats.db.on { scratch.clearRoutine(id) }
    internal fun routineScratchKeys(id: String): List<String> = chats.db.on { scratch.routineKeys(id) }
    internal fun routineScratchEntries(id: String): List<Pair<String, String>> = chats.db.on { scratch.routineEntries(id) }
    internal fun routineScratchCall(id: String, args: JSONObject): String = chats.db.on { scratch.routine(id, args) }
    internal fun sweepRoutines(ids: Set<String>) = chats.db.on { scratch.sweep(ids) }
    init {
        worker.checkingAdmission = { app.jobs.checkAdmission(it) }
        worker.admitting = { run,id -> app.jobs.admit(run,id) }
    }

    private fun linuxFolder(id: String): String = worker.child(id)?.rootId ?: id

    private fun childAccess(id: String) = worker.child(id)?.let { worker.agents.access(chat(id), it, browser.isSupported) }

    private fun disabled(id: String): Set<Tools.Group> {
        val transient = trials[id]?.execution ?: scripts[id]?.first
        if (transient != null) return transient.off
        childAccess(id)?.let { return it.off }
        val limits = worker.restrictions(id)
        val scheduled = worker.scheduledSpec(id)
        val inherited = if (scheduled != null) limits?.routineOff else limits?.effective
        return chat(id)?.off.orEmpty() + scheduled?.off.orEmpty() + inherited.orEmpty()
    }
    private fun without(id: String) = disabled(id) + missing()

    private val _off = MutableStateFlow(Tools.Group.parse(prefs.getStringSet("off", emptySet()).orEmpty()))
    /** What new chats start without. */
    val off: StateFlow<Set<Tools.Group>> = _off.asStateFlow()

    /** Turns a group of tools on or off, in [chatId] or, with none, for new chats. */
    fun allow(g: Tools.Group, on: Boolean, chatId: String?) {
        fun Set<Tools.Group>.with() = if (on) this - g else this + g
        if (chatId != null) return synchronized(worker.lock) {
            store.edit(chatId) { it.copy(off = it.off.with()) }
            if (!on && g == Tools.Group.PHONE) parking.evict(chatId)
            if (!on && g == Tools.Group.WEB) {
                closeBrowser(chatId)
                for (child in store.children(chatId)) closeBrowser(child)
            }
            if (!on && g == Tools.Group.CALLS) callAction { hangupAllForChat(chatId, notify = false) }
            if (!on && g == Tools.Group.LINUX) {
                linuxTasks.clear(chatId)
                linuxPreviews.closeForChat(chatId)
            }
            if (!on) watches.disabled(chatId, g)
            Unit
        }
        _off.update { it.with() }
        prefs.edit().putStringSet("off", _off.value.map { it.name }.toSet()).apply()
    }

    fun accessIntent(): Intent = inference.requestAccessIntent()

    /** Layer's AI & Models screen, where voices are installed and saved. */
    internal fun layerSettingsIntent(): Intent = inference.settingsIntent()

    // ---- chats ----

    fun chat(id: String): Chat? = store.chat(id)

    internal fun addChat(chat: Chat) {
        store.add(chat)
        store.save(chat.id)
        store.flush()
    }

    internal fun foreground(active: Boolean) {
        worker.foreground = active
        if (!active) scope.launch { questionDrafts.save() }
        if (active) {
            scope.launch { if (worker.foreground) worker.resumeQueued() }
        }
    }

    /**
     * Sends [text]. In a chat that's working it's read when [how] says, with [at]
     * its place among those waiting. Returns the chat's id.
     */
    fun send(chatId: String?, text: String, seen: String? = null, files: List<Attached> = emptyList(), how: How = DEFAULT_ENQUEUED_HOW, at: Int? = null, model: ModelChoice? = null): String {
        val id = chatId ?: newId()
        val pending = chatId?.let(::chat)?.pendingQuestions()
        if (pending != null) {
            questionDrafts.drop(id, pending.id)
            RunService.clear(app, id)
        }
        worker.say(id, Ask(newId(), text, files, how), seen.orEmpty(), at) {
            if (chatId == null || chat(id) == null)
                store.add(Chat(id, text.lineSequence().first().ifBlank { files.firstOrNull()?.name.orEmpty() }.take(60), model = model ?: _model.value, updatedAt = System.currentTimeMillis(), off = _off.value))
        }
        store.sort()
        returnLoans(id)
        return id
    }

    /** The owner has turned back to the chat, so a page they only had a look at is Helm's again. */
    private fun returnLoans(id: String) {
        if (browser.tabs.value.any { it.onLoan && it.chatId == id }) scope.launch { browser.returnLoans(id) }
    }

    /** The owner gives a page back. If Helm had asked them for it and isn't at work, that's also its cue to go on. */
    internal suspend fun returnTab(tabId: String) {
        val source = browser.tabs.value.find { it.id == tabId }?.chatId ?: return
        val handedOff = browser.returnToAgent(tabId)
        val root = rootFor(source)
        if (resumesAfterReturn(handedOff, worker.working(root) || worker.working(source), chat(root)?.pendingQuestions() != null))
            send(root, HANDED_BACK)
    }

    internal suspend fun openTabCard(card: TabCard) {
        browser.remembered()
        val tab = browser.tabs.value.find { it.id == card.tabId }
        browser.openCard(card, browserOwner(card.chatId), busy = tab?.usedIn(runs.value[card.chatId]) == true)
    }

    internal fun answerQuestions(id: String, leaf: String, entry: String, answers: List<Selection>): Boolean {
        returnLoans(id)
        if (!worker.answerQuestions(id, leaf, entry, answers)) return false
        questionDrafts.drop(id, entry)
        RunService.clear(app, id)
        store.sort()
        return true
    }

    // What waits in a chat that's working. Each does nothing to a message that's been read already.
    fun editAsk(chatId: String, askId: String, text: String, files: List<Attached>) = worker.edit(chatId, askId, text, files)
    /** Takes one out. Its files are left, for it may be sent again after all. Null if it's been read already. */
    fun removeAsk(chatId: String, askId: String): Ask? = worker.remove(chatId, askId)
    /** Move a waiting message without changing when it's read. */
    fun moveAsk(chatId: String, askId: String, to: Int) = worker.move(chatId, askId, to)
    fun hasten(chatId: String, askId: String, how: How) = worker.hasten(chatId, askId, how)
    /** Takes one out into the draft, to be changed there. Null if it's been read already. */
    fun takeAsk(chatId: String, askId: String): Ask? = worker.take(chatId, askId)

    /** Answers the same question again, beside the first answer. With [model], that model takes over the chat. */
    fun rerun(chatId: String, entryId: String, model: ModelChoice? = null) {
        val q = chat(chatId)?.question(entryId) ?: return
        worker.idle(chatId, go = true) {
            parking.evict(chatId)
            watches.stopScreen(chatId)
            if (model != null) choose(model, chatId)
            store.edit(chatId) { it.copy(leaf = q.id) }
        }
    }

    /** Asks [entryId] differently, on a branch of its own. */
    fun rewrite(chatId: String, entryId: String, text: String) {
        val old = chat(chatId)?.entry(entryId) ?: return
        returnLoans(chatId)
        parking.evict(chatId)
        worker.rewrite(chatId, Entry(parent = old.parent, kind = Entry.Kind.OWNER, text = text, seen = old.seen, files = old.files))
    }

    /** Shows the branch through [entryId]. */
    fun show(chatId: String, entryId: String) = worker.idle(chatId, go = false) {
        parking.evict(chatId)
        watches.stopScreen(chatId)
        store.edit(chatId) { it.copy(leaf = it.newestLeaf(entryId)) }
    }

    /** Copies the chat up to [entryId] into a new one. Returns its id. */
    fun branch(chatId: String, entryId: String): String? {
        val from = chat(chatId) ?: return null
        parking.evict(chatId)
        watches.stopScreen(chatId)
        val c = from.branch(entryId)
        store.branch(chatId, c)
        workingData { this.branch(chatId, c) }
        val folder = linuxFolder(chatId)
        if (linux.used(folder)) scope.launch { linux.copy(folder, c.id) }
        return c.id
    }

    fun rename(id: String, title: String) {
        store.rename(id, title)
        syncNow()
    }

    fun setPinned(id: String, pinned: Boolean) {
        store.setPinned(id, pinned)
        syncNow()
    }

    /** The owner has this chat in front of them. */
    fun markSeen(id: String) { scope.launch { store.markSeen(id) } }

    /** Stop this snapshot of executions. In particular, don't retire the coordinator's watches. */
    fun stopAllRunning(rootIds: Collection<String>) {
        val roots = rootIds.toSet()
        val snapshot = runs.value.values.filter { it.rootId in roots }.groupBy { it.rootId }
        val groups = activeGroups.value.filterKeys { it in roots }
        scope.launch(Dispatchers.IO) {
            for (root in roots) calls.hangupAllForChat(root, notify = false)
            for (root in roots) synchronized(worker.lock) {
                val group = groups[root]
                val stoppedGroup = group != null && activeGroups.value[root]?.generation == group.generation &&
                    runCatching { worker.agents.stopAll(root, includeCoordinator = false) }
                        .onFailure(app.jobs::failed).isSuccess
                for (run in snapshot[root].orEmpty()) {
                    if (stoppedGroup && run.chatId != root) continue
                    if (runs.value[run.chatId]?.runToken != run.runToken) continue
                    runCatching {
                        run.claimId?.let(app.jobs::stopClaim)
                        stop(run.chatId)
                    }.onFailure(app.jobs::failed)
                }
            }
        }
    }

    fun shutDownAllActive(rootIds: Collection<String>) {
        val roots = rootIds.toSet()
        scope.launch(Dispatchers.IO) {
            for (root in roots) runCatching { shutDownThread(root) }.onFailure(app.jobs::failed)
        }
    }

    /** Stops the coordinator, all subagents, watches, live previews, and Linux workspace servers for this thread. */
    fun shutDownThread(id: String) {
        val rootId = worker.child(id)?.rootId ?: id
        synchronized(worker.lock) {
            linuxTasks.clear(rootId)
            watches.deleteChat(rootId)
            stop(rootId)
        }
        runCatching { stopAllAgents(rootId) }
        linuxPreviews.closeForChat(rootId)
        val folder = linuxFolder(rootId)
        if (linux.used(folder)) scope.launch { linux.stopWorkspace(folder) }
    }

    fun setArchived(id: String, archived: Boolean) {
        if (archived) shutDownThread(id)
        store.setArchived(id, archived)
        syncNow()
    }

    fun delete(id: String) {
        synchronized(worker.lock) {
            linuxTasks.clear(id)
            parking.evict(id)
            watches.deleteChat(id)
            stop(id)
        }
        store.list.update { l -> l?.filter { it.id != id } }
        drafts.drop(id)
        scope.launch {
            calls.hangupAllForChat(id, notify = false)
            remove(id)
            sync.deleted(Sync.CHAT, id)
            syncNow()
        }
    }

    /** Permanently erases a chat, its local database traces (FTS/WAL/freed pages), routine history, and synced Layer payload. */
    fun purge(id: String) {
        scope.launch { purgeNow(id) }
    }

    internal suspend fun purgeNow(id: String) {
        synchronized(worker.lock) {
            linuxTasks.clear(id)
            parking.evict(id)
            watches.deleteChat(id)
            stop(id)
        }
        cacheScopes.remove(id)
        runCatching { RunService.clear(app, id) }
        store.list.update { l -> l?.filter { it.id != id } }
        drafts.drop(id)
        questionDrafts.drop(id)
        calls.hangupAllForChat(id, notify = false)
        val files = deleteFamily(id, purge = true)
        store.flush()
        deleteLookupDb(id)
        runCatching { chats.db.scrub() }.onFailure { _trouble.value = "Couldn't finish compacting chat database." }
        workingData { this.purge(id) }
        compactor.forget(id)
        if (linux.used(id)) scope.launch {
            linux.stopWorkspace(id)
            linux.drop(id)
        }
        runCatching { app.jobs.purgeChat(id) }.onFailure(app.jobs::failed)
        worker.forgetQueued(id)
        unread.forget(id)
        activeRuns.clear(id)
        scope.launch { ready.await(); chats.delete(files) }
        sync.purged(Sync.CHAT, id)
        syncNow()
    }

    private fun deleteFamily(id: String, purge: Boolean): Set<String> = synchronized(worker.lock) {
        linuxPreviews.closeForChat(id)
        parking.evict(id)
        val children = store.children(id)
        worker.agents.forgetQueued(id)
        worker.cancelWakes(id)
        for (child in children) {
            worker.cancelWakes(child)
            worker.stop(child)
            cacheScopes.remove(child)
            compactor.forget(child)
            deleteLookupDb(child)
            workingData { if (purge) this.purge(child) else this.delete(child) }
            if (linux.used(child)) scope.launch { linux.drop(child) }
        }
        for (chat in children + id) {
            binaries.delete(chat)
            closeBrowser(chat)
            asides.remove(chat)?.dispose()
        }
        calls.forgetChat(id)
        store.delete(id)
    }

    private fun deleteLookupDb(id: String) {
        for (suffix in listOf("", "-journal", "-wal", "-shm")) {
            File(lookups, "$id.db$suffix").delete()
        }
    }

    private fun remove(id: String) {
        linuxTasks.clear(id)
        watches.deleteChat(id)
        cacheScopes.remove(id)
        questionDrafts.drop(id)
        val files = deleteFamily(id, purge = false)
        workingData { this.delete(id) }
        compactor.forget(id)
        if (linux.used(id)) scope.launch {
            linux.stopWorkspace(id)
            linux.drop(id)
        }
        runCatching { app.jobs.chatDeleted(id) }.onFailure(app.jobs::failed)
        worker.forgetQueued(id)
        unread.forget(id)
        activeRuns.clear(id)
        // One that hasn't been brought over yet may share them.
        scope.launch { ready.await(); chats.delete(files) }
    }

    fun stop(id: String) {
        val job = scriptJobs[id] ?: return worker.stop(id)
        store.transition(id) { ScreenOwnership.Stopped }
        scripts[id]?.first?.let { app.jobs.stopClaim(it.claimId) }
        job.cancel()
    }

    private val scriptJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** The room the owner has to watch a screen in, when there's a pane for it. New screens are made to fill it. */
    @Volatile var stage: Shape? = null

    /** The owner turned to something else: every screen is Helm's again, now (except apps explicitly handed off to the main display). */
    fun handBack() {
        for (r in store.runs.value.values) if (r.ownership == ScreenOwnership.OwnerPreview) r.screen?.let { preview(it, false) }
    }

    internal fun releaseParkedScreen(chatId: String) = parking.evict(chatId)

    fun handoffToOwner(chatId: String) {
        releaseParkedScreen(chatId)
        transfer(chatId) { run ->
            run.screen?.let { run.ownership.open(chatId, it, run.screenApp.orEmpty()) }
        }
    }

    fun reclaimFromOwner(chatId: String, token: String) = transfer(chatId) { it.ownership.requestReturn(token) }

    fun recover(chatId: String, recovery: ScreenOwnership.RecoveryRequired) = transfer(chatId) {
        if (it.ownership == recovery) recovery.retry() else null
    }

    private fun transfer(id: String, reserve: (Run) -> ScreenOwnership.Transfer?) {
        val run = synchronized(worker.lock) {
            val reserved = store.transition(id, reserve) ?: return
            watches.stopScreen(id)
            reserved
        }
        val screen = run.screen ?: return
        val pending = run.ownership as ScreenOwnership.Transfer
        desks[id]?.clearObservation()
        scope.launch {
            run.operations.withLock {
                if (store.run(id)?.ownership != pending) return@withLock
                // A package update must never auto-resume a chat whose task is on display 0.
                if (pending is ScreenOwnership.OpeningOnPhone) activeRuns.pause(id)
                val receipt = runCatching {
                    val server = checkNotNull(servers[id])
                    JSONObject(when (pending) {
                        is ScreenOwnership.OpeningOnPhone -> server.handoffToOwner(screen)
                        is ScreenOwnership.ReturningToHelm -> if (pending.reopen) server.reopen(screen, pending.taskId)
                            else server.reclaimFromOwner(screen, pending.taskId)
                        else -> error("Unexpected transfer")
                    })
                }.getOrNull()
                val next = pending.complete(receipt)
                val pkg = (next as? ScreenOwnership.Transfer)?.pkg ?: pending.pkg
                val label = if (pkg.isBlank()) "the app" else Apps.label(app, pkg)
                if (next == ScreenOwnership.Helm) activeRuns.resume(id)
                val preview = if (next == ScreenOwnership.Helm) servers[id]?.availability(screen) else null
                store.change(id) {
                    if (it.runToken != run.runToken || it.ownership != pending || it.screen != screen) it
                    else it.copy(ownership = next, appLabel = label, screenApp = pkg, screenErrors = 0,
                        preview = preview ?: PreviewAvailability.Unknown, read = "", looked = null, pictureScale = null)
                }
            }
        }
    }

    init {
        scope.launch { Phone.ownerTook.collect { preview(it, true) } }
        scope.launch {
            Phone.frames.collect { (screen, availability) ->
                val run = store.runs.value.values.firstOrNull { it.screen == screen } ?: return@collect
                store.change(run.chatId) {
                    if (it.runToken != run.runToken || it.screen != screen || it.ownership is ScreenOwnership.Transfer) it else it.copy(preview = availability)
                }
            }
        }
    }

    fun preview(screen: Int, active: Boolean) {
        val run = store.runs.value.values.firstOrNull { it.screen == screen } ?: return
        synchronized(worker.lock) {
            if (active) watches.stopScreen(run.chatId)
            store.transition(run.chatId) { if (it.screen == screen && it.runToken == run.runToken) it.ownership.preview(active) else null }
        }
    }

    suspend fun ownerInput(screen: Int, action: (IHelmServer) -> Unit) {
        val run = store.runs.value.values.firstOrNull { it.screen == screen } ?: return
        run.operations.withLock {
            val current = store.run(run.chatId)
            if (current?.runToken == run.runToken && current.screen == screen && current.ownership == ScreenOwnership.OwnerPreview) servers[run.chatId]?.let(action)
        }
    }

    internal val scheduledRunner = ScheduledRunner(
        script = ::script,
        chat = { run, prompt ->
            ready.await()
            val target = run.targetChatId
            try { worker.scheduled(target ?: newId(), run, prompt) } finally { syncNow() }
        },
        onWorkspaceTriageError = { run, file, err ->
            app.jobs.disableWorkspaceTriage(run.jobId, "Disabled after error in $file: ${err.take(220)}", "System")
        },
        transition = { run, action, json, done, phase -> app.jobs.transition(run, action, json, done, phase) },
    )

    /** A transient Run lets scripts use the exact same display, Linux and tool dispatcher as chats. */
    private suspend fun script(run: Execution, effects: ScriptEffects): Outcome = coroutineScope {
        val spec = run.spec
        val effective = run.effectiveScript ?: spec.code?.let { EffectiveScript(it, spec.triage) }
            ?: error("No script to execute")
        val id = newId()
        val world = OnPhone()
        scripts[id] = run to effects
        scriptJobs[id] = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        store.begin(Run(id, System.currentTimeMillis(), spec.name, routineId = run.jobId, claimId = run.claimId))
        val kill = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { withContext(NonCancellable + Dispatchers.IO) { world.kill(id) } }
        }
        try {
            if (Tools.Group.PHONE !in spec.off || Tools.Group.LINUX !in spec.off) {
                if (Phone.connect(app)) Phone.server.value?.let { servers[id] = it }
            }
            if (Tools.Group.PHONE !in spec.off) servers[id]?.let { handOver(id,it) }
            val desk = desk(id, servers[id])
            if (effective.triage) desk.session.triage = effects
            val text = desk.session.run(effective.code, 3_600_000L) {}
            store.finishWork(id)
            Outcome(if (desk.session.failed) ResultKind.Failed else ResultKind.Success, text)
        } finally {
            withContext(NonCancellable) {
                kill.cancelAndJoin()
                desks.remove(id)?.let { d ->
                    d.fetched.forEach(File::delete)
                    runCatching { d.close() }
                }
                val server = servers.remove(id)
                store.run(id)?.screen?.let { runCatching { server?.releaseScreen(it) } }
                store.end(id)
                binaries.delete(id)
                scripts.remove(id)
                scriptJobs.remove(id)
                if (linux.used(id)) linux.drop(id)
            }
        }
    }

    private fun trialFixture(plan: Plan, tid: String, a: JSONObject): Pair<TrialState, String?> {
        val phase = if (a.has("phase")) a.text("phase") else plan.activePhase ?: plan.spec.initialPhase
        val raw = if (a.isNull("triggerData")) null else a.text("triggerData")
        val input = if (phase == null) raw else {
            val sources = plan.spec.phase(phase)
            val data = JSONObject(raw ?: batchInput(emptyList(), 0, true))
            if (data.has("phase")) require(data.text("phase") == phase)
            val kind = if (raw == null) "manual" else data.text("kind")
            when (kind) {
                "manual" -> Unit
                "notification" -> require(sources.notification != null)
                "timeout" -> require(sources.afterSeconds != null)
                else -> error("Invalid wake kind")
            }
            data.put("kind", kind).put("phase", phase).put("manual", kind == "manual").toString()
        }
        val scratch = if (a.has("scratch")) JSONObject(a.text("scratch")) else JSONObject()
        val overrides = scratch.keys().asSequence().associateWith { key ->
            when (val value = scratch.get(key)) {
                is String -> JSONObject.quote(value)
                else -> value.toString()
            }
        }
        val (ws, files) = app.jobs.workspaceBundle(plan.id)
        return TrialState.create(plan, tid, ws, files, routineScratchEntries(plan.id),
            phaseOverride = phase, scratchOverrides = overrides) to input
    }

    private suspend fun testTriage(chatId: String, a: JSONObject): String {
        val plan = app.jobs.routineForInteractive(chatId, a.text("id"), disabled(chatId))
        val tid = "triage-${newId()}"
        val live = a.optBoolean("live", false)
        val (state, input) = trialFixture(plan, tid, a)
        val effective = state.effectiveScript()
            ?: run {
                state.close()
                error("Routine has no js or routine.triage script configured")
            }
        val exec = Execution(
            spec = plan.spec,
            jobId = plan.id,
            revision = plan.revision,
            source = plan.source,
            input = input,
            effectiveScript = effective,
            dryRun = true,
        )
        val session = TrialSession(
            id = tid,
            parentChatId = chatId,
            state = state,
            initialExecution = exec,
            initialChat = Chat(tid, plan.spec.name, model = plan.spec.model, off = plan.spec.off),
            promptOverride = null,
            driver = trialDriver,
            liveExternal = live,
        ).apply { inTriageScript = true }
        trials[tid] = session
        trialRuns[tid] = Run(tid, System.currentTimeMillis(), plan.spec.name)
        val effects = ScriptEffects(legacy = !effective.triage, phases = plan.spec.phases.keys)
        val timeout = minOf(60_000L, currentCoroutineContext()[ProgramBudget]?.left() ?: 60_000L)
        return try {
            val outcome = withTimeoutOrNull(timeout) {
                withContext(ProgramBudget(timeout)) { trialDriver.runTriage(session, effective, effects) }
            } ?: Outcome(ResultKind.Failed, "Test triage timed out")
            val out = JSONObject()
                .put("script", effective.workspaceEntry ?: "js")
                .put("live", live)
                .put("decision", effects.decision ?: JSONObject.NULL)
                .put("notice", effects.notice ?: JSONObject.NULL)
                .put("printed", outcome.text)
                .put("error", if (outcome.kind != ResultKind.Success) outcome.text else JSONObject.NULL)
                .put("scratchChanges", state.scratchChangesJson())
                .put("workspaceChanges", state.workspaceChangesJson())
                .put("notifications", state.notificationsJson())
            effects.data?.let { raw ->
                out.put("data", runCatching { org.json.JSONTokener(raw).nextValue() }.getOrDefault(raw))
            }
            val resolved = outcome.kind == ResultKind.Success && effects.decision == "Resolved"
            state.preview(out, resolved, effects.requestedPhase.takeIf { resolved }, resolved && effects.done,
                outcome.kind == ResultKind.Failed && effective.workspaceEntry == null).toString()
        } finally {
            withContext(NonCancellable) {
                trials.remove(tid)
                session.close()
            }
        }
    }

    private suspend fun handleTrial(parentChatId: String, a: JSONObject): String {
        return when (val action = a.text("action")) {
            "start" -> {
                parentTrials.remove(parentChatId)?.let { prevId ->
                    trials.remove(prevId)?.close()
                }
                val plan = app.jobs.routineForInteractive(parentChatId, a.text("id"), disabled(parentChatId))
                val tid = "trial-${newId()}"
                val promptOverride = if (a.isNull("prompt")) null else a.optString("prompt").ifBlank { null }
                val historyMode = a.optString("history", "auto").ifBlank { "auto" }
                require(historyMode in setOf("auto", "fresh")) { "history must be 'auto' or 'fresh'" }
                val (state, input) = trialFixture(plan, tid, a)
                val parentChat = plan.spec.chatId?.let(store::chat)
                val initialChat = TrialSession.snapshotChat(
                    trialId = tid,
                    plan = plan,
                    parentChat = parentChat,
                    parentActiveTurnId = parentChat?.let { store.run(it.id)?.turnId },
                    historyMode = historyMode,
                )
                val exec = Execution(
                    spec = plan.spec,
                    jobId = plan.id,
                    revision = plan.revision,
                    source = plan.source,
                    input = input,
                    targetChatId = tid,
                    dryRun = true,
                )
                val session = TrialSession(
                    id = tid,
                    parentChatId = parentChatId,
                    state = state,
                    initialExecution = exec,
                    initialChat = initialChat,
                    promptOverride = promptOverride,
                    driver = trialDriver,
                    liveExternal = true,
                )
                trials[tid] = session
                parentTrials[parentChatId] = tid
                trialRuns[tid] = Run(tid, System.currentTimeMillis(), plan.spec.name)
                JSONObject()
                    .put("id", tid)
                    .put("jobId", plan.id)
                    .put("name", plan.spec.name)
                    .put("threadMode", plan.spec.threadMode?.name)
                    .put("history", historyMode)
                    .toString()
            }
            "step", "run", "reply", "inspect", "close" -> {
                val tid = a.text("trialId")
                val session = trials[tid]?.takeIf { it.parentChatId == parentChatId }
                    ?: error("Trial session not found or already closed")
                when (action) {
                    "step" -> session.step().toString()
                    "run" -> session.run().toString()
                    "reply" -> session.reply(a).toString()
                    "inspect" -> session.inspect().toString()
                    "close" -> {
                        parentTrials.remove(parentChatId, tid)
                        trials.remove(tid)
                        session.close()
                        JSONObject().put("closed", true).toString()
                    }
                    else -> error("Unknown trial action")
                }
            }
            else -> error("Unknown trial action: $action")
        }
    }

    private val trialDriver = object : TrialDriver {
        override fun clock(): Long = SystemClock.elapsedRealtime()
        override fun online(): Boolean {
            val c = app.getSystemService(ConnectivityManager::class.java)
            return c.getNetworkCapabilities(c.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }

        override fun ask(session: TrialSession): Flow<InferenceEvent> = flow {
            val id = session.id
            if (limits.isEmpty()) withTimeoutOrNull(5_000) { refreshModels().join() }
            val off = disabled(id)
            if (Tools.Group.LINUX !in off && !linux.ready) linux.refresh()
            if (Tools.Group.PHONE !in off && Phone.connect(app)) {
                Phone.server.value?.let { servers[id] = it }
            }
            val model = session.state.plan.spec.model
            if (model.modelId?.startsWith("preset:") == true &&
                layerProtocolVersion in 1 until InferenceWire.MODEL_PRESETS_PROTOCOL_VERSION
            ) {
                emit(
                    InferenceEvent.Failed(
                        InferenceError(
                            InferenceErrorCode.MODEL_MISSING,
                            "Update Layer to use model presets (${model.selector()}).",
                        ),
                    ),
                )
                return@flow
            }
            val view = if (session.chat.model == model) session.chat else session.chat.copy(model = model)
            val policy = contextPolicy(id, model, session.execution)
            val (system, tools) = told(id)
            val asked = history.request(view, system, tools, null, session.execution, policy.limit, policy)
            val parts = listOf(textPart(asked.encoded)) + asked.pictures.mapNotNull { picId ->
                val bmp = session.pictureFiles[picId]?.takeIf { it.exists() }?.let { android.graphics.BitmapFactory.decodeFile(it.path) }
                    ?: chats.picture(picId)
                bmp?.let(::imagePart)
            }
            val request = InferenceRequest(
                target = targetFor(model),
                parts = parts,
                privacy = privacyFor(model),
                maxOutputTokens = outputTokensFor(model, policy.limit, asked.estimate),
                conversation = true,
                cacheScope = null,
            )
            emitAll(scripted(asked.conversation) ?: inference.generate(request))
        }

        override suspend fun runTriage(session: TrialSession, effective: EffectiveScript, effects: ScriptEffects): Outcome {
            val id = session.id
            val spec = session.state.plan.spec
            if (session.liveExternal) {
                if (Tools.Group.PHONE !in spec.off || Tools.Group.LINUX !in spec.off) {
                    if (Phone.connect(app)) Phone.server.value?.let { servers[id] = it }
                }
                if (Tools.Group.PHONE !in spec.off) servers[id]?.let { handOver(id, it) }
            }
            scripts[id] = session.execution to effects
            return try {
                val desk = desk(id, servers[id])
                if (effective.triage) desk.session.triage = effects
                val text = desk.session.run(effective.code, 60_000L) {}
                Outcome(if (desk.session.failed) ResultKind.Failed else ResultKind.Success, text)
            } finally {
                withContext(NonCancellable) {
                    scripts.remove(id)
                    // Separate QuickJS engines between triage and agent phases, matching production.
                    desks.remove(id)?.let { d ->
                        d.fetched.forEach(File::delete)
                        runCatching { d.close() }
                    }
                }
            }
        }

        override suspend fun runTool(session: TrialSession, call: Entry): Pair<String, String?> {
            val id = session.id
            val off = disabled(id)
            if (Tools.Group.LINUX !in off && !linux.ready) linux.refresh()
            if (Tools.Group.PHONE !in off && servers[id] == null && Phone.connect(app)) {
                Phone.server.value?.let { servers[id] = it }
            }
            if (Tools.Group.PHONE !in off) servers[id]?.let { handOver(id, it) }
            val out = program(id, call, servers[id])
            val shown = desks[id]?.trialShown
            return out to shown
        }

        override suspend fun cleanup(session: TrialSession) {
            val id = session.id
            binaries.delete(id)
            scripts.remove(id)
            val server = servers.remove(id) ?: Phone.server.value
            runCatching { server?.stopRun(id) }
            runCatching { linux.stop(id) }
            desks.remove(id)?.let { d ->
                d.fetched.forEach(File::delete)
                runCatching { d.close() }
            }
            val run = trialRuns.remove(id)
            run?.screen?.let { s -> runCatching { server?.releaseScreen(s) } }
            _trialPreviews.update { m -> if (m[session.parentChatId]?.trialId == id) m - session.parentChatId else m }
            if (linux.used(id)) runCatching { linux.drop(id) }
            if (linux.used(session.state.linuxFolder)) runCatching { linux.drop(session.state.linuxFolder) }
        }
    }

    // ---- one run, as Worker has it ----

    private val parking = ScreenParking()

    /** The phone each run began with. */
    private val servers = java.util.concurrent.ConcurrentHashMap<String, IHelmServer>()

    private val callTurns = java.util.concurrent.ConcurrentHashMap<String, CallTurn>()

    private inner class OnPhone : World {
        override fun linuxState() = linux.state.value

        override suspend fun arrive(id: String) {
            if (limits.isEmpty()) withTimeoutOrNull(5_000) { refreshModels().join() }
            val off = disabled(id)
            if (Tools.Group.LINUX !in off) {
                if (!linux.ready) store.phase(id, "Checking Linux")
                linux.refresh()
            }
            if (Tools.Group.PHONE in off) {
                parking.evict(id)
                return
            }
            if (Phone.server.value?.asBinder()?.isBinderAlive != true) store.phase(id, "Connecting phone")
            val server = (if (Phone.connect(app)) Phone.server.value else null) ?: return
            store.run(id)?.takeIf { it.sessionId != null }?.let { run ->
                check(watches.attached(run, server)) { "Screen disconnected" }
                store.withHelm(id) { run.screen?.let(server::resetScreenReading) }
            }
            servers[id] = server
            synchronized(worker.lock) {
                val run = store.run(id)
                if (run?.ownership == ScreenOwnership.Helm && run.screen == null && run.sessionId == null &&
                    authority(id) == TurnAuthority.Interactive && Tools.Group.PHONE !in disabled(id)) {
                    parking.reclaim(id, store.chat(id), server)?.let { old ->
                        val preview = server.availability(old.screenId)
                        store.change(id) { it.copy(screen = old.screenId, shape = old.shape, screenApp = old.appPkg,
                            displaySession = old.displaySession, preview = preview) }
                    }
                }
            }
            findFunctions(server, id)
        }

        override fun endedCallTurn(id: String, calls: List<Entry>): Boolean {
            val chat = store.chat(id) ?: return false
            return callTurns[id]?.ended(calls.map { chat.entry(it.id) ?: return false },
                this@Agent.calls::wakesOnRemoteFinalOrEnded) == true
        }

        override fun prepare(id: String) {
            callTurns[id] = CallTurn(calls.remoteSequences(id))
            val run = execution(id)
            val model = run?.spec?.model ?: chat(id)?.model ?: return
            val policy = contextPolicy(id, model, run)
            if (policy.canCompact) compactor.prepare(id, run?.spec?.model, policy)
        }

        override fun ask(id: String, nudge: String?): Flow<InferenceEvent> = flow {
            store.phase(id, "Preparing history")
            store.withHelm(id) { if (Tools.Group.PHONE !in disabled(id)) servers[id]?.let { handOver(id, it) } }
            val chat = store.chat(id)!!
            val run = execution(id)
            val model = run?.spec?.model ?: chat.model
            if (model.modelId?.startsWith("preset:") == true &&
                layerProtocolVersion in 1 until InferenceWire.MODEL_PRESETS_PROTOCOL_VERSION
            ) {
                emit(
                    InferenceEvent.Failed(
                        InferenceError(
                            InferenceErrorCode.MODEL_MISSING,
                            "Update Layer to use model presets (${model.selector()}).",
                        ),
                    ),
                )
                return@flow
            }
            val view = if (chat.model == model) chat else chat.copy(model = model)
            val policy = contextPolicy(id, model, run)
            val (system, tools) = told(id)
            val asked = history.request(view, system, tools, nudge, run, policy.limit, policy, worker.watchWake(id))
            val usage = compactor.usage(view, asked)
            val estimate = asked.estimate
            activeContexts.update { it + (id to Snapshot(view, usage)) }
            val request = InferenceRequest(
                target = targetFor(model),
                parts = listOf(textPart(asked.encoded)) + asked.pictures.mapNotNull { chats.picture(it)?.let(::imagePart) },
                privacy = privacyFor(model),
                maxOutputTokens = outputTokensFor(model, policy.limit, estimate),
                conversation = true,
                cacheScope = cacheScopes.computeIfAbsent(id) { java.util.UUID.randomUUID().toString() },
            )
            store.awaitHelm(id)
            store.phase(id, "Waiting for the model")
            emitAll((scripted(asked.conversation) ?: inference.generate(request)).map {
                if (it is InferenceEvent.Completed) compactor.reported(id, model, estimate, it.usage.inputTokens, chat.leaf)
                val why = (it as? InferenceEvent.Failed)?.error
                if (why?.code == InferenceErrorCode.ACCESS_REQUIRED) needsModelAccess.value = true
                val tooLong = why?.code == InferenceErrorCode.CONTEXT_TOO_LARGE || why?.code == InferenceErrorCode.PROVIDER_ERROR && compactor.full(id)
                if (why != null && tooLong && policy.canCompact) it.copy(error = why.copy(message = TOO_LONG + why.message)) else it
            })
        }

        override suspend fun kill(id: String) {
            parentTrials[id]?.let { tid ->
                trials[tid]?.activeJob?.cancel()
                withContext(Dispatchers.IO) { runCatching { (servers[tid] ?: Phone.server.value)?.stopRun(tid) } }
                linux.stop(tid)
            }
            withContext(Dispatchers.IO) { runCatching { (servers[id] ?: Phone.server.value)?.stopRun(id) } }
            linux.stop(id)
        }

        /** Leaves the app behind as if the owner had used it and switched away. */
        override suspend fun leave(id: String, leaf: String?) {
            val turn = authority(id)
            if (turn == TurnAuthority.Child || turn.unattendedCoordinator) withContext(NonCancellable) {
                if (turn == TurnAuthority.Child) browser.closeTabsForChat(id)
                browser.releaseEphemeralLeasesForChat(id, runsOnly = turn != TurnAuthority.Child)
            }
            callTurns.remove(id)
            parentTrials.remove(id)?.let { tid ->
                trials.remove(tid)?.let { session -> scope.launch { session.close() } }
            }
            guests[id]?.work?.cancel()
            desks.remove(id)?.let { d -> runCatching { d.close(); if (desks.isEmpty()) lookup.rest() } }
            val server = servers.remove(id)
            val leaving = store.run(id) ?: return
            if (leaving.sessionId != null && (watches.retains(id) || server == null)) {
                watches.leave(leaving)
                return
            }
            val screen = leaving.screen ?: return
            if (server == null) return
            val helms = when (leaving.ownership) {
                ScreenOwnership.Finished -> true
                // Cut short. Stopping hides an earlier handoff, but that one left the preview unknown.
                ScreenOwnership.Helm, ScreenOwnership.Stopped -> leaving.preview == PreviewAvailability.Visible
                else -> false
            }
            if (helms && server.availability(screen) == PreviewAvailability.Visible) {
                runCatching { server.picture(screen, 900) }.getOrNull()?.let { b ->
                    if (leaf == null || store.chat(id) == null) return@let
                    runCatching { chats.savePicture("left-$leaf", b) }
                    store.edit(id) { it.copy(pictureAt = leaf) }
                }
            }
            if (leaving.sessionId != null) {
                watches.leave(leaving)
                return
            }
            val parked = synchronized(worker.lock) {
                leaf != null && turn == TurnAuthority.Interactive && worker.finishedNormally(id) &&
                    store.run(id)?.ownership == ScreenOwnership.Finished && store.chat(id)?.leaf == leaf &&
                    Tools.Group.PHONE !in disabled(id) &&
                    parking.park(ParkedScreen(id, leaf, screen, server, leaving.screenApp, leaving.shape, leaving.displaySession))
            }
            if (!parked) runCatching { server.releaseScreen(screen) }
        }

        override suspend fun perform(id: String, call: Entry): String = try {
            if (worker.child(id) != null) check(call.tool?.name == "js") { "Child agents can only call js" }
            if (call.tool!!.name == Questions.NAME) {
                check(canAskUser(id)) { "ask_user is unavailable in this run" }
                Questions.RECEIPT
            } else if (call.tool.name == Compactor.NAME) {
                val run = execution(id)
                val model = run?.spec?.model ?: chat(id)?.model
                val policy = model?.let { contextPolicy(id, it, run) }
                if (policy?.canCompact != true) "error: compaction isn't available in this run"
                else store.withHelm(id) { compactor.run(id, call, run?.spec?.model, policy) }
            } else program(id, call, servers[id]).also {
                if (desks[id]?.session?.failed == true) callTurns[id]?.preventYield()
            }
        } finally { keepWholes(id) }

        override suspend fun cut(id: String): String {
            val desk = desks.remove(id) ?: return ""
            desk.close()
            desk.session.whole()?.let { store.printed(id, desk.entry, it) }
            return desk.session.cutOff()
        }

        override fun online(): Boolean {
            val c = app.getSystemService(ConnectivityManager::class.java)
            return c.getNetworkCapabilities(c.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
    }

    private fun contextPolicy(id: String, model: ModelChoice? = null, run: Execution? = execution(id)): ContextPolicy {
        val effective = model ?: run?.spec?.model ?: chat(id)?.model ?: ModelChoice()
        val limit = limits[effective.accountId to effective.modelId]
        return ContextPolicy.resolve(
            limit = limit,
            onPhone = effective.onPhone,
            routine = run != null,
            guest = guests.containsKey(id) || trials.containsKey(id) || worker.child(id) != null,
        )
    }

    private fun compacts(id: String) = contextPolicy(id).canCompact

    private fun canAskUser(id: String): Boolean {
        chat(id) ?: return false
        return authority(id) == TurnAuthority.Interactive || authority(id) == TurnAuthority.Resumption
    }

    private data class WorkspacePromptKey(val jobId: String, val revision: Long, val keys: List<String>, val explicitJs: Boolean, val local: Boolean)
    private val workspacePromptCache = java.util.concurrent.ConcurrentHashMap<String, Pair<WorkspacePromptKey, String>>()

    /** What every request of a chat carries: the instructions, and the tools. */
    private fun told(id: String): Pair<String, List<ToolDef>> {
        val phone = servers.containsKey(id)
        val run = execution(id)
        run?.effects?.disposition?.let { return it.instruction to emptyList() }
        val job = run?.spec
        val authority = authority(id)
        val privateData = false
        val local = (job?.model ?: chat(id)?.model)?.onPhone == true
        worker.child(id)?.let { link ->
            val access = worker.agents.access(chat(id), link, browser.isSupported)
            val tools = if (local) Tools.localOffered(access.off, authority, child = access, privateData = privateData, browser = browser.isSupported, searchProviders = searchProviders)
                else Tools.offered(access.off, authority, child = access, privateData = privateData, browser = browser.isSupported, searchProviders = searchProviders)
            return Tools.childSystem(link.name, access) to tools
        }
        val interactive = authority.manageAutomation
        val hasWorkspace = !guests.containsKey(id) && job != null && job.recurring
        val system = buildString {
            append(system(id, phone, local))
            append(Tools.appHint(installedApis(id).map { it.id }))
            if (triggerAgent(id) != null) append("\n" + Tools.triggerPrompt(job!!))
            if (hasWorkspace && run != null) {
                val trial = trials[id]
                val block = if (trial != null) {
                    RoutineWorkspace.renderPromptBlock(
                        trial.state.snapshot(),
                        trial.state.scratchKeys(),
                        job.code != null,
                        local,
                    )
                } else {
                    val snap = app.jobs.workspace(run.jobId)
                    val scratchKeys = runCatching { routineScratchKeys(run.jobId) }.getOrDefault(emptyList())
                    val cacheKey = WorkspacePromptKey(run.jobId, snap.revision, scratchKeys, job.code != null, local)
                    workspacePromptCache[run.jobId]?.takeIf { it.first == cacheKey }?.second
                        ?: RoutineWorkspace.renderPromptBlock(snap, scratchKeys, job.code != null, local).also {
                            workspacePromptCache[run.jobId] = cacheKey to it
                        }
                }
                append("\n\n").append(block)
            }
            if (authority.coordinator && Tools.Group.PHONE !in disabled(id)) append("\nNotifications: notifications.recent(app, limit), .reply(n, text), .act(n, actionId), .dismiss(n).")
            if (!interactive) append("\nThis run cannot create or change automations.")
            if (!phone && Tools.Group.PHONE !in disabled(id)) {
                append("\nPhone access via Layer isn't connected. If the goal needs shell, files, or app screens, say that phone access needs starting in Layer.")
            }
        }
        val toolOff = without(id) + if (phone) emptySet() else NEED_PHONE
        return system to buildList {
            addAll(if (local) Tools.localOffered(toolOff, authority, hasWorkspace, job?.phased == true, privateData = privateData, browser = browser.isSupported, searchProviders = searchProviders)
                else Tools.offered(toolOff, authority, hasWorkspace, job?.phased == true, privateData = privateData, browser = browser.isSupported, searchProviders = searchProviders))
            if (compacts(id)) add(Compactor.TOOL)
            if (canAskUser(id)) add(Questions.TOOL)
        }
    }

    /** Which apps publish functions of their own, so that looking takes no step. */
    @Volatile private var functions = ""
    private var functionsAt = 0L

    private fun findFunctions(server: IHelmServer, chatId: String? = null) {
        if (functionsAt != 0L && SystemClock.elapsedRealtime() - functionsAt < 6 * 60 * 60_000L) return
        if (chatId != null) store.phase(chatId, "Finding app actions")
        val all = ParcelFileDescriptor.AutoCloseInputStream(server.shellStream(null, "cmd app_function list-app-functions", 20_000)).use { String(it.readAllBytes()) }.substringBefore('\u001e')
        val o = runCatching { JSONObject(all) }.getOrNull() ?: return
        functions = o.keys().asSequence().filter { p -> (o.optJSONArray(p)?.length() ?: 0) > 0 }.map { "${Apps.label(app, it)} = $it" }.sorted().joinToString("; ")
        functionsAt = SystemClock.elapsedRealtime()
    }

    private fun system(id: String, phone: Boolean = true, local: Boolean = false): String {
        val privateData = false
        val unavailable = without(id) + if (phone) emptySet() else setOf(Tools.Group.PHONE)
        val hide = Skills.hiddenFor(unavailable, authority(id), privateData) +
            if (functions.isBlank()) setOf("app-functions") else emptySet()
        val private = privateMemory(id) || scheduled(id) != null
        val pinned = scheduled(id)?.bindings.orEmpty().joinToString("") {
            if (it.type == "skill") "\nPinned guide: ${it.name}" else "\nPinned file: ${it.attachment().path}"
        }
        val notes = if (privateMemory(id)) emptyList() else chats.notes()
        val device = "${Build.MODEL}, Android ${Build.VERSION.RELEASE}"
        val missing = missing() + if (phone) emptySet() else NEED_PHONE
        val availableSearch = if (searchAllowed(authority(id), unavailable, privateData)) searchProviders else emptySet()
        return if (local) Tools.localSystem(
            guideNames = skills.names(hide, privateMemory = private),
            notes = notes,
            device = device,
            off = disabled(id),
            missing = missing,
            browser = browserAccessFor(id) != BrowserAccess.NONE,
            searchProviders = availableSearch,
            pinned = pinned,
            privateData = privateData,
        ) else Tools.system(
            skills = skills.index(hide, privateMemory = private) + pinned,
            notes = notes,
            device = device,
            functions = functions,
            privateData = privateData,
            off = disabled(id),
            missing = missing,
            browser = browserAccessFor(id) != BrowserAccess.NONE,
            searchProviders = availableSearch,
        )
    }

    private fun privateMemory(id: String) = Tools.Group.MEMORY in disabled(id)

    // ---- guests ----

    /** Chats a model outside the phone works in, by the same tools as Helm's own (tools/helm-try). */
    private val guests = java.util.concurrent.ConcurrentHashMap<String, Guest>()

    private class Guest {
        val work = Channel<Asked>(onUndeliveredElement = { it.said.completeExceptionally(IllegalStateException(OVER)) })
        val one = Mutex()
    }

    /** Calls a guest made, and what the owner had said by the time they were done. */
    private class Asked(val calls: List<Entry>, val said: CompletableDeferred<String> = CompletableDeferred())

    /** Opens a chat for a guest: what it's told, and the tools it gets. */
    suspend fun admit(text: String, name: String, off: Set<Tools.Group>): JSONObject {
        val server = (if (Phone.connect(app)) Phone.server.value else null) ?: return JSONObject().put("error", "phone control is off")
        linux.refresh()
        findFunctions(server)
        val id = newId()
        val c = Chat(id, text.lineSequence().first().take(60), model = ModelChoice(name), updatedAt = System.currentTimeMillis(), off = off)
        store.add(c)
        store.edit(id) { it.with(Entry(parent = null, kind = Entry.Kind.OWNER, text = text)) }
        val g = Guest()
        guests[id] = g
        servers[id] = server
        worker.start(id, resumable = false) {
            while (true) {
                val next = withTimeoutOrNull(GUEST_IDLE_MS) { g.work.receiveCatching() } ?: throw IllegalStateException("$name went away.")
                val a = next.getOrNull() ?: break
                try { a.said.complete(worker.serve(id, a.calls)) } finally { a.said.completeExceptionally(IllegalStateException(OVER)) }
            }
        }
        val tools = JSONArray()
        for (t in Tools.offered(without(id), authority = TurnAuthority.Guest)) tools.put(JSONObject().put("name", t.name).put("description", t.description).put("inputSchema", JSONObject(t.parameters)))
        return JSONObject().put("chat", id).put("system", system(id)).put("tools", tools).put("server", server.version())
    }

    /** Does a guest's calls: [[name, args], …]. Returns each result, and the ids of its pictures. */
    suspend fun serve(id: String, calls: JSONArray): JSONObject {
        val g = guests[id]?.takeIf { worker.working(id) } ?: return JSONObject().put("error", OVER)
        return g.one.withLock {
            val turn = newId()
            val made = List(calls.length()) { i ->
                val (name, args) = calls.getJSONArray(i).let { it.getString(0) to it.getJSONObject(1).toString() }
                Entry(parent = store.chat(id)?.leaf, kind = Entry.Kind.TOOL, turn = turn, model = store.chat(id)?.model?.label.orEmpty(), tool = ToolRun(newId(), name, args))
                    .also { e -> store.edit(id) { it.with(e) } }
            }
            val a = Asked(made)
            val said = try { g.work.send(a); a.said.await() } catch (e: CancellationException) { null } catch (e: IllegalStateException) { null }
                ?: return JSONObject().put("error", OVER)
            val out = JSONArray()
            for (m in made) store.chat(id)?.entry(m.id)?.tool?.let { out.put(JSONObject().put("output", it.output).put("pictures", JSONArray(it.pictures))) }
            JSONObject().put("results", out).put("owner", said)
        }
    }

    /** A guest is done. Its chat stays only if asked to. */
    suspend fun dismiss(id: String, answer: String, keep: Boolean) {
        val g = guests[id] ?: return
        if (answer.isNotBlank()) store.chat(id)?.let { chat ->
            val entry = Entry(parent = chat.leaf, kind = Entry.Kind.SAY, text = answer, turn = newId(), model = chat.model.label)
            val files = freezeCharts(chat.with(entry), entry)
            store.edit(id) { it.with(entry.copy(files = files)) }
        }
        g.work.close()
        worker.join(id)
        guests.remove(id)
        if (keep) syncNow() else delete(id)
    }

    private val handedOver = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Puts the chat's files where the shell can reach them. */
    private fun handOver(id: String, server: IHelmServer) {
        val pins = scheduled(id)?.bindings.orEmpty().filter { it.type == "file" }.associateBy { it.attachment() }
        for (a in chatForRun(id)?.path.orEmpty().flatMap { it.ownerFiles } + pins.keys) {
            val f = pins[a]?.let { app.jobs.bindings.file(it) } ?: chats.attachment(a.id)
            if (a !in pins && a.id in handedOver || !f.exists()) continue
            if (a in pins) server.shell(null, "rm -f " + quoted(a.path), 10000)
            val r = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { server.writeFile(a.inShell, it) }
            if (a in pins) {
                check(r == "ok")
                check(server.shell(null, "chmod 400 " + quoted(a.path) + " && echo ok", 10000).trim() == "ok")
            }
            if (r == "ok") handedOver += a.id
        }
    }

    /**
     * Debug builds: files/script.jsonl answers instead of a model, one JSON array
     * of [type, payload] events per turn, for tests without an account. What it was
     * asked goes to files/asked.jsonl.
     */
    private fun scripted(asked: Conversation): Flow<InferenceEvent>? {
        if (!BuildConfig.DEBUG) return null
        val f = File(app.filesDir, "script.jsonl")
        val lines = f.takeIf { it.exists() }?.readLines().orEmpty().filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        f.writeText(lines.drop(1).joinToString("\n"))
        File(app.filesDir, "asked.jsonl").appendText(JSONObject(asked.encode()).getJSONArray("messages").toString() + "\n")
        val a = org.json.JSONArray(lines[0])
        return flow {
            var terminal = false
            for (i in 0 until a.length()) {
                val e = a.getJSONArray(i)
                val type = e.getString(0)
                val text = e.getString(1)
                if (type == InferenceWire.TYPE_COMPLETED || type == InferenceWire.TYPE_FAILED || type == InferenceWire.TYPE_CANCELLED) terminal = true
                if (type == InferenceWire.TYPE_DELTA || type == InferenceWire.TYPE_THINKING) {
                    for (w in Regex("\\S+\\s*").findAll(text)) { emit(InferenceWire.decodeEventPayload(type, w.value)!!); delay(40) }
                } else { emit(InferenceWire.decodeEventPayload(type, text)!!); delay(120) }
            }
            if (!terminal) emit(InferenceEvent.Completed(dev.mandel.layer.client.inference.Usage()))
        }
    }

    // ---- tools ----

    /** Where a chat's programs run, and what the one running now has done to the screen. */
    private inner class Desk(val session: JsSession, /** What db reads where the chat's memory is off. */ val one: Lookup.One) {
        var entry = ""
        var browserHint = ""
        var report = ScreenReport()
        var usedScreen = false
        var actedOnScreen = false
        /** The screen as the program last read it, if it did nothing since. */
        var saw: String? = null
        var sawAt: Long = 0L
        var sawScreen: Int = -1
        fun clearObservation() { saw = null; sawAt = 0L; sawScreen = -1 }
        val appChanges = mutableListOf<String>()
        @Volatile var appPrivate = false
        fun recordObservation(screen: Int, text: String) {
            saw = text
            sawScreen = screen
            sawAt = SystemClock.elapsedRealtime()
        }
        fun freshObservation(screen: Int): String? =
            saw?.takeIf { sawScreen == screen && sawAt > 0L && (SystemClock.elapsedRealtime() - sawAt) in 0L..FRESH_SEE_MS }
        /** Model-facing screen receipt captured for transient trial runs without writing to Store. */
        var trialShown: String? = null
        /** Pictures to keep for the owner as they were before the model's copy was made. */
        val wholes = java.util.concurrent.ConcurrentLinkedQueue<Whole>()
        /** What they're read from, which can go after that. */
        val fetched = java.util.concurrent.ConcurrentLinkedQueue<File>()

        val captures = Captures(app, scope).apply { onChanged = { captureRevision.update { it + 1 } } }
        suspend fun close() { captures.close(); session.close(); one.close() }
    }

    /** [read] gives picture [id] at its full size, if that's more than [than]. */
    private class Whole(val id: String, val than: Int, val read: () -> Bitmap?)

    /** Saves the full pictures of the step that just ended, out of its way. Losing one only loses detail. */
    private fun keepWholes(id: String) {
        val desk = desks[id] ?: return
        val wholes = generateSequence { desk.wholes.poll() }.toList()
        val fetched = generateSequence { desk.fetched.poll() }.toList()
        if (wholes.isNotEmpty() || fetched.isNotEmpty()) scope.launch {
            for (w in wholes) {
                runCatching { w.read()?.let { if (maxOf(it.width, it.height) > w.than) chats.saveWhole(w.id, it) } }.onFailure { chats.wholeFile(w.id).delete() }
                if (chat(id) == null) chats.wholeFile(w.id).delete()
            }
            for (f in fetched) f.delete()
        }
    }

    private val desks = java.util.concurrent.ConcurrentHashMap<String, Desk>()
    internal val captureRevision = MutableStateFlow(0L)
    internal fun chatCaptures(id: String) = desks[id]?.captures?.available().orEmpty()

    private fun desk(id: String, server: IHelmServer?) = desks.getOrPut(id) {
        val context = scripts[id]?.first ?: trials[id]?.takeIf { it.inTriageScript }?.execution
            ?: triggerAgent(id)?.takeIf { it.spec.phased }
        val js = JsSession({
            AgentPolicy.prelude(authority(id), worker.child(id)?.kind) +
                "const _installedApps = ${JSONArray(installedApis(id).map { it.id })};\n" +
                "const _trialProgram = ${trials[id]?.inTriageScript == false};\n" +
                app.assets.open("prelude.js").bufferedReader().use { it.readText() } + "\ndb.chat = ${JSONObject.quote(id)};" +
                (worker.watchWake(id)?.binding() ?: "") +
                (if (triggerAgent(id) != null) TRIGGER_BRIDGE else "") +
                (context?.let { run ->
                    (run.activePhase?.let { "\nconst phase = ${JSONObject.quote(it)};" } ?: "") +
                    "\nconst triggerData = (function freeze(x){if(x && typeof x==='object'){Object.values(x).forEach(freeze);Object.freeze(x)}return x})(JSON.parse(_triggerInput()));"
                } ?: "")
        }, nap = {
            callTurns[id]?.preventYield()
            check(worker.child(id) == null) { "sleep is unavailable to child agents" }
            check(!watches.provisional(id)) { "End the program after arming a Watch (making another call aborts the program and rolls back the watch; call watch(...) last)" }
            desks[id]?.clearObservation()
            awaitRunHelm(id)
            worker.nap(id, it)
            awaitRunHelm(id)
        }) { what, args ->
            val turn = callTurns[id]
            if (turn == null) call(id, server, what, args)
            else turn.record(desks.getValue(id).entry, what, args) { call(id, server, what, args) }
        }
        js.beforeOperation = { if (execution(id)?.effects?.disposition != null) throw Halt() }
        js.triggerInput = context?.triggerInput
        Desk(js, Lookup.One(chats.db, id, File(lookups, "$id.db")))
    }

    private suspend fun program(id: String, e: Entry, server: IHelmServer?): String {
        val t = e.tool!!
        if (t.name != "js") {
            val example = if (server != null && Tools.Group.PHONE !in disabled(id))
                " Example: js({\"about\":\"Reading current date\",\"code\":\"print(sh('date'))\"})"
            else
                " Example: js({\"about\":\"Listing guides\",\"code\":\"print(capabilities())\"})"
            return "error: there's no tool called ${t.name}; the only tool is js.$example"
        }
        val a = runCatching { JSONObject(t.args.ifBlank { "{}" }) }.getOrElse { return "error: the arguments weren't valid JSON" }
        val isTrial = trials.containsKey(id)
        val desk = desk(id, server)
        desk.entry = e.id
        desk.appChanges.clear()
        desk.browserHint = ""
        desk.report = ScreenReport()
        desk.usedScreen = false
        desk.actedOnScreen = false
        desk.clearObservation()
        desk.trialShown = null
        awaitRunHelm(id)
        var watchRolledBack = false
        val ran = try {
            desk.session.model(a) { printed ->
                if (!isTrial) store.tool(id, e.id) { it.copy(output = printed.takeLast(LIVE_TAIL)) }
            }.also {
                currentCoroutineContext().ensureActive()
                watchRolledBack = watches.finishProgram(id, !desk.session.failed)
            }
        } catch (e: Throwable) {
            watches.finishProgram(id, false)
            throw e
        } finally {
            worker.agents.endProgram(id)
        }
        awaitRunHelm(id)
        if (!isTrial) desk.session.whole()?.let { store.printed(id, e.id, it) }
        val base = when {
            !desk.session.halted -> ran
            execution(id)?.effects?.disposition != null -> "Routine result recorded. Further calls skipped."
            else -> (Told.halted(desk.session.did) + "\n" + ran).trim()
        }
        val output = if (watchRolledBack) {
            ("error: Watch NOT armed — rolled back because this program failed. Re-arm watch(...) as the final call in a new program.\n" + base).trim()
        } else if (desk.browserHint.isEmpty()) base else (base + desk.browserHint).trimStart()
        val said = (listOf(output) + desk.appChanges).filter { it.isNotEmpty() }.joinToString("\n")
        val screen = runState(id)?.screen?.takeIf { desk.usedScreen && server != null } ?: return said.ifEmpty { PRINTED_NOTHING }
        return withRunHelm(id) { reportScreen(id, e, desk, said, screen, server!!) }
    }

    private fun reportScreen(id: String, e: Entry, desk: Desk, said: String, screen: Int, server: IHelmServer): String {
        val now = desk.freshObservation(screen) ?: server.see(screen)
        val preview = server.availability(screen)
        val unavailable = preview != PreviewAvailability.Visible
        val topApp = runCatching { server.topApp(screen) }.getOrNull()
        // A picture is the only way to know a screen without words, so one may be shown; the rest only say whether anything changed.
        val wordless = !unavailable && server.wordless(screen)
        val whole = if (wordless) server.picture(screen, 10_000) else null
        val b = if (unavailable) null else if (wordless) whole?.let(::forModel) else server.picture(screen, MODEL_SIDE)
        val looks = b?.let(Light::of)
        val run = runState(id)
        val same = now == run?.read
        val still = same && (unavailable || (looks != null && run.looked?.let(looks::differs) == false))
        if (whole != null && b != null && run?.pictured?.let(looks!!::differs) != false && chatForRun(id)?.entry(e.id)?.tool?.pictures.orEmpty().size < PER_PROGRAM) give(id, desk, b, whole)
        changeRun(id) {
            val errors = HandoffHint.nextErrors(it.screenErrors, desk.actedOnScreen, still,
                it.ownership == ScreenOwnership.Helm && it.screen == screen && topApp != null && topApp == it.screenApp)
            it.copy(read = now, looked = looks, screenApp = topApp, screenErrors = errors, preview = preview)
        }
        val popped = server.messages(screen).lines().filter { it.isNotBlank() }.joinToString("") { "\nA message popped up: $it" }
        if (printed(said, desk.saw, now)) {
            val scrollNote = desk.report.scrollStatus()
            return buildString {
                if (said.isNotEmpty()) append(said)
                if (scrollNote.isNotEmpty()) { if (isNotEmpty()) append("\n"); append(scrollNote) }
                if (popped.isNotEmpty()) append(popped)
            }.trim()
        }
        desk.report.receipt(said, run?.read.orEmpty(), now, still, popped, desk.session.failed)?.let { shown ->
            if (trials.containsKey(id)) desk.trialShown = shown
            else store.tool(id, e.id) { it.copy(shown = shown) }
        }
        return desk.report.output(said, run?.read.orEmpty(), now, still, popped)
    }

    private val modelCalls = ModelCalls(
        resolve = {
            if (_models.value.isEmpty()) refreshModelsNow(onlyIfEmpty = true)
            resolveModel(it)
        },
        textPart = ::textPart,
        generate = { inference.generate(it) },
    )

    private fun recordDirectModel(id: String, call: DirectModelCall) {
        val chat = store.open.value[id] ?: return
        if (call.result.usage != null) store.edit(id, f = call::charge)
        val turn = chat.entry(desks[id]?.entry)?.turn ?: return
        store.trace(call.trace(id, turn))
    }

    /** One call from a chat's program (assets/prelude.js). */
    private suspend fun call(id: String, server: IHelmServer?, what: String, a: JSONObject): String {
        check(!watches.provisional(id)) { "End the program after arming a Watch (making another call aborts the program and rolls back the watch; call watch(...) last)" }
        childAccess(id)?.checkChild(what)
        if (what.startsWith("agent") || what.startsWith("swarm") || what.startsWith("board")) {
            AgentPolicy.requireAgentAccess(authority(id))
            awaitRunHelm(id)
            val modelArg = if (what in setOf("agentSpawn", "swarmSpawn", "swarmSpawnMany", "swarmModel")) {
                a.opt("model")?.takeUnless { it === JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            } else null
            val resolved = modelArg?.let {
                if (_models.value.isEmpty()) refreshModelsNow(onlyIfEmpty = true)
                resolveModel(it)
            }
            fun checkAgentCall() {
                worker.check(id)
                AgentPolicy.requireAgentAccess(authority(id))
                check(store.run(id)?.ownership == ScreenOwnership.Helm) { "Helm no longer controls this run" }
            }
            val agents = worker.agents
            if (what == "agentAwait") {
                synchronized(worker.lock) { checkAgentCall() }
                val replies = agents.awaitReplies(id, a)
                awaitRunHelm(id)
                return replies.toString()
            }
            return synchronized(worker.lock) {
                checkAgentCall()
                when (what) {
                    "agentSpawn" -> agents.describe(agents.spawnDirect(id, a.directSpec(resolved), desks[id]?.entry))
                    "swarmTitle" -> {
                        agents.swarmTitle(id, a.getString("title"))
                        agents.swarmStatus(id)
                    }
                    "swarmSpawn" -> agents.describe(agents.swarmSpawn(id, a.swarmSpec(resolved), desks[id]?.entry))
                    "swarmSpawnMany" -> JSONArray(agents.swarmSpawnMany(id, a.swarmSpec(resolved, many = true), desks[id]?.entry).map(agents::describe))
                    "swarmStatus" -> agents.swarmStatus(id)
                    "swarmModel" -> JSONObject().put("changed", JSONArray(agents.swarmModel(id,
                        a.getString("name"), requireNotNull(resolved) { "Expected a model" })))
                    "swarmKill" -> { agents.swarmKill(id, a.getString("name")); JSONObject().put("killed", true) }
                    "boardPost" -> agents.boardPost(id, a)
                    "boardRead" -> agents.readBoard(id, a.optInt("since"), a.optInt("limit", 20),
                        a.optJSONArray("seqs")?.let { values -> List(values.length()) { values.getInt(it) } })
                    "boardWait" -> agents.waitBoard(id, a.optInt("since"), a.optBoolean("mentionsOnly", true))
                    "agentSend" -> agents.send(id, a)
                    "agentCapacity" -> agents.capacity(id)
                    "agentList" -> JSONArray(agents.list(id).map(agents::describe))
                    "agentInspect", "swarmInspect" -> agents.inspect(id, a.getString("name"), a.optInt("limit", 10))
                    "agentStop" -> { agents.stop(id, a.getString("name")); JSONObject().put("stopped", true) }
                    "agentStopAll", "swarmStopAll" -> { agents.stopAll(id, includeCoordinator = false); JSONObject().put("stopped", true) }
                    else -> error("Unknown agent operation")
                }.toString()
            }
        }
        if (what == "trial" || what == "testTriage") {
            store.withHelm(id) {
                worker.check(id)
                check(authority(id).manageAutomation) {
                    "Only an interactive chat may run trials"
                }
            }
            val result = if (what == "testTriage") testTriage(id, a) else handleTrial(id, a)
            store.awaitHelm(id)
            worker.check(id)
            return result
        }
        if (what == "llmAsk" || what == "llmAskAll") {
            awaitRunHelm(id)
            operationError(id, what)?.let { return it }
            val ctx = ModelCalls.Context(currentCoroutineContext()[ProgramBudget]) { recordDirectModel(id, it) }
            val result = modelCalls.call(ctx, what, a)
            awaitRunHelm(id)
            operationError(id, what)?.let { return it }
            return result
        }
        if (what == "watch") {
            awaitRunHelm(id)
            return dispatch(id, server, what, a)
        }
        return withRunHelm(id) { dispatch(id, server, what, a) }
    }

    private fun appPolicy(id: String): AppApiPolicy {
        val run = execution(id)
        return AppApiPolicy(authority(id), run != null, false, false, trials[id]?.liveExternal == false)
    }

    private fun installedApis(id: String): List<LayerAppApiClient.App> =
        if (!appPolicy(id).available || Tools.Group.APPS in disabled(id)) emptyList()
        else appClient.discover()

    private fun apiNote(api: LayerAppApiClient.App?) =
        if (api == null) "" else " Prefer ${api.id}.help() and the native ${api.id} API over ui.*."

    private suspend fun appOperation(id: String, desk: Desk, what: String, a: JSONObject): String =
        withContext(Dispatchers.IO) {
            val budget = currentCoroutineContext()[ProgramBudget] ?: ProgramBudget(120_000)
            currentCoroutineContext().ensureActive()
            check(appPolicy(id).available) { "App APIs unavailable in this run" }
            val installed = installedApis(id)
            if (what == "appApiList" && installed.isEmpty()) return@withContext "[]"
            val grants = appClient.grants()
            currentCoroutineContext().ensureActive()
            if (what == "appApiList") return@withContext JSONArray(installed.map {
                JSONObject().put("id", it.id).put("access", grants.levels[it.id]?.wire ?: "off")
            }).toString()
            val api = installed.singleOrNull { it.id == a.getString("id") } ?: error("App API unavailable")
            val level = grants.levels[api.id] ?: AppApiAccess.OFF
            if (level == AppApiAccess.OFF) {
                val policy = appPolicy(id)
                if (!policy.dryRun && api.id in grants.requestable) appClient.requestAccess(api)
                error("${api.id} access is off. Enable it in Layer → Apps with access.")
            }
            val description = appClient.describe(api, budget.left())
            if (what == "appApiDescribe") return@withContext description.put("access", level.wire).toString()
            val name = a.getString("method")
            val methods = description.getJSONArray("methods")
            val method = (0 until methods.length()).map { methods.getJSONObject(it) }
                .singleOrNull { it.getString("name") == name } ?: error("Unknown method. Call ${api.id}.help()")
            val mutating = method.getBoolean("mutating")
            val args = a.getJSONObject("args")
            operationError(id, what)?.let { error(it) }
            appPolicy(id).checkMethod(level, mutating, method.getBoolean("network"))
            val input = if (args.has("file")) {
                require(method.getBoolean("acceptsInputFd"))
                binaries.open(id, args.remove("file") as String)
            } else null
            val result = try {
                input.use { appClient.invoke(api, method, args, it, budget.left()) }
            } catch (e: AppApiError) {
                return@withContext JSONObject().put("error", e.code).put("message", e.message).toString()
            }
            result.output.use { fd ->
                if (mutating) desk.appChanges += "Changed ${api.id} · $name"
                if (fd != null) {
                    require(method.getBoolean("returnsOutputFd"))
                    val job = currentCoroutineContext().job
                    ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
                        result.data.put("file", binaries.save(id, stream) { job.ensureActive() })
                    }
                }
                result.data.toString()
            }
        }

    private fun operationError(id: String, what: String): String? {
        val activeTrial = trials[id]
        if (activeTrial != null) {
            if (activeTrial.closed) throw CancellationException("Trial closed")
            worker.check(activeTrial.parentChatId)
            if (!activeTrial.liveExternal && what in EXTERNAL_TRIAL_OPS && what != "appApiCall") { // Descriptor decides inside appOperation.
                return "error: $what is disabled in this isolated test. Pass {live: true} to execute external tools."
            }
        } else {
            worker.check(id)
        }
        disabled(id).firstOrNull { what in it.calls }?.let { return "error: the owner turned off ${it.label.lowercase()} for this chat" }
        return null
    }

    private suspend fun dispatch(id: String, server: IHelmServer?, what: String, a: JSONObject): String {
        operationError(id, what)?.let { return it }
        val access = childAccess(id)
        access?.checkChild(what)
        if (access != null && (what == "guide" || what == "guideInfo")) {
            return skills.childGuide(access, a.text("name"), what == "guideInfo", a.opt("section") as? String)
        }
        val authority = authority(id)
        if (what == "webSearch") {
            if (!searchAllowed(authority, disabled(id), false))
                return "error: Web search is unavailable in this run."
            if (searchProviders.isEmpty()) return "error: Connect a search provider and allow cloud access in Layer."
        }
        if (what == "learn" || what == "note") check(authority.memoryWrites) { "Memory writes are unavailable in this run" }
        if (what in Tools.CALL_CALLS) return calls.dispatchCall(id, authority, without(id), what, a, callTurns[id], desks[id]?.entry)
        if (what in Tools.TASK_CALLS) {
            check((authority == TurnAuthority.Interactive || authority == TurnAuthority.Resumption) && worker.working(id)) {
                "Tasks require a coordinator"
            }
            return when (what) {
                "linuxTasks" -> { a.only(); linuxTasks.list(id) }
                "linuxStop" -> linuxTasks.stop(id, taskId(a)).toString()
                else -> {
                    val limits = Restrictions(without(id), false)
                    val token = requireNotNull(store.run(id)).runToken
                    val task = taskRequest(id, a, limits, System.currentTimeMillis())
                    check(linux.ready) { "Linux isn't ready" }
                    handOverToLinux(id)
                    linuxTasks.start(task, a.getString("command")) { register ->
                        synchronized(worker.lock) {
                            val current = store.run(id)
                            check(current?.runToken == token && current.ownership == ScreenOwnership.Helm)
                            check(operationError(id, what) == null && worker.authority(id) in setOf(TurnAuthority.Interactive, TurnAuthority.Resumption))
                            register()
                        }
                    }
                }
            }
        }
        if (what in setOf("exposePort", "ports", "closePort")) {
            check(authority.coordinator && trials[id] == null) {
                "Live previews require a coordinator with Linux access"
            }
            val bootId = if (what == "closePort") null else linux.refreshPreviewAccess(scope)
            fun ExposedPort.json() = JSONObject().put("id", this.id).put("url", url).put("port", guestPort)
                .put("title", title).put("expiresAt", expiresAt).put("activeConnections", activeConnections)
            return synchronized(worker.lock) {
                operationError(id, what)?.let { return it }
                val mine = linuxPreviews.active.value.filter { it.chatId == id }
                when (what) {
                    "ports" -> JSONArray(mine.map { it.json() }).toString()
                    "closePort" -> {
                        val target = a.text("id")
                        linuxPreviews.close(target, chatId = id).toString()
                    }
                    else -> {
                        val port = a.getDouble("port")
                        require(port == port.toInt().toDouble())
                        synchronized(linuxPreviews) {
                            check(linux.ready) { "Linux isn't ready" }
                            linuxPreviews.expose(id, port.toInt(), a.optString("title"), a.optInt("expiresIn", 3600),
                                checkNotNull(bootId) { "Linux guest isn't running" })
                        }.json().put("state", "active").toString()
                    }
                }
            }
        }
        if (what == "snapshot" || what == "waitScreen") {
            if (Tools.Group.PHONE in disabled(id)) return "error: the owner turned off phone for this chat"
            val s = server ?: return "error: phone control is off. Start phone control in Layer"
            val display = store.run(id)?.screen ?: error("Open an app on a connected hidden screen first")
            desks[id]?.usedScreen = true
            if (what == "snapshot") return watches.snapshot(s, display).toString()
            val budget = currentCoroutineContext()[ProgramBudget]
            return ScreenDiff.waitForChange(
                args = a,
                budgetLeftMs = { budget?.left() ?: 60_000L },
                snapshot = {
                    val curDisplay = store.run(id)?.screen ?: error("Open an app on a connected hidden screen first")
                    watches.snapshot(s, curDisplay)
                },
                sleep = { ms -> delay(ms) },
            ).toString()
        }
        if (what in setOf("watch", "watchList", "watchStop")) {
            check(worker.working(id) && authority.coordinator)
            return when (what) {
                "watchStop" -> {
                    val target = a.text("id")
                    check(authority.manageAutomation || worker.watchWake(id)?.id == target)
                    JSONObject().put("stopped", watches.stop(id, target)).toString()
                }
                "watchList" -> watches.list(id)
                else -> {
                    check(authority == TurnAuthority.Interactive || authority == TurnAuthority.Resumption)
                    watches.start(id, server, a).also { desks[id]?.usedScreen = false }
                }
            }
        }
        if (what == "paste") validatePaste(a)
        if ((what == "open" || what in SCREEN_ACTIONS) && runState(id)?.sessionId != null) watches.beforeMutation(id)
        if(what=="capture" || what=="open" && a.optString("target").trim().startsWith(CACHE,true)){
            check(!guests.containsKey(id) && runState(id)?.ownership==ScreenOwnership.Helm)
            (app as? HelmApp)?.capturesReady?.await()
        }
        if(listOf("path","saveTo","to").any{a.optString(it).trim().startsWith(CACHE,true)}) error("Use ui.open or copy the capture to Linux")
        if (what == "http" && a.optBoolean("saveFile")) {
            require(!a.has("saveTo") && appPolicy(id).available && Tools.Group.APPS !in disabled(id))
        }
        if (what == "http" && a.has("saveTo")) {
            if (Tools.Group.PHONE in disabled(id)) return "error: the owner turned off phone for this chat"
            check(server != null && server.asBinder().isBinderAlive) { "Saving downloads needs phone access via Layer" }
            return Download(app.cacheDir).save(a) { path, file, overwrite ->
                val status = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                    server.publishFile(path, it, file.length(), overwrite)
                }
                check(status == "ok") { status.removePrefix("error: ") }
                if (path.startsWith(Publish.SHARED)) index(server, path)
            }
        }
        if (what == "recent") {
            check(authority.coordinator && Tools.Group.PHONE !in disabled(id))
            return app.jobs.recent(a)
        }
        if (what == "notifReply") {
            check(authority.coordinator && Tools.Group.PHONE !in disabled(id))
            return app.jobs.replyNotification(a)
        }
        if (what == "notifAct") {
            check(authority.coordinator && Tools.Group.PHONE !in disabled(id))
            return app.jobs.actNotification(a)
        }
        if (what == "notifDismiss") {
            check(authority.coordinator && Tools.Group.PHONE !in disabled(id))
            return app.jobs.dismissNotification(a)
        }
        if (what == "trigger") {
            val run = checkNotNull(triggerAgent(id)) { "No active routine trigger" }
            a.only("action", "json", "done", "phase")
            val action = TriggerAction.agent(a.text("action"))
            val (done, requestedPhase) = ResolutionOptions.parse(a, action == TriggerAction.Resolve)
            val trial = trials[id]
            if (trial != null) {
                trial.state.trigger.transition(action, "Agent", a.text("json"), enforcePayload = true, done = done, requestedPhase = requestedPhase)
                run.effects.disposition = trial.state.trigger.disposition
            } else {
                val json = a.text("json")
                if (action == TriggerAction.Update) app.jobs.transition(run, action, json)
                else worker.disposed(id, Disposition(action, json)) {
                    app.jobs.transition(run, action, json, done = done, requestedPhase = requestedPhase)
                }
            }
            return ""
        }
        if (what == "schedule") {
            val action = a.getString("action")
            return app.jobs.bridge(id, action, a, disabled(id), chat(id)?.model ?: model.value, authority)
        }
        if (what == "notify" || what == "ask") {
            val trial = trials[id]
            if (trial != null && what == "notify") {
                trial.state.recordNotice(a.getString("title"), a.getString("body"))
                scripts[id]?.second?.call(what, a)
                return ""
            }
            scripts[id]?.second?.let { return it.call(what, a) }
            if (what == "notify") {
                val run = triggerAgent(id)
                if (run != null) {
                    run.effects.notify(a.getString("title"), a.getString("body"))
                    return ""
                }
                check(Tools.canNotify(authority, disabled(id), false)) {
                    "notify is unavailable in this run"
                }
                val (title, body) = a.chatNotice()
                check(RunService.noticesEnabled(app)) { "Helm notifications are disabled" }
                worker.queueNotice(id, title, body)
                return ""
            }
            return "error: only available in a scheduled script"
        }
        val desk = desks.getValue(id)
        if (what == "show") return if (a.has("tab")) showTab(id, desk.entry, a) else deliver(id, desk.entry, server, a)
        if (what == "report") {
            desk.report.mode(a.getString("mode"))
            return ""
        }
        if (what in Tools.SCREEN_CALLS && what!="capture") {
            desk.usedScreen = true
            if (what in SCREEN_ACTIONS) desk.actedOnScreen = true
            if (what == "open") desk.actedOnScreen = false
            desk.report.action(what, a.optString("name"), a.optString("action"))
            if (what !in setOf("nodes", "item", "again", "look", "ocr", "scale", "see")) desk.clearObservation()
        } else if (what in Tools.LINUX_COMMANDS || what in setOf("sh", "shs", "http", "web", "webSearch", "routineLinux")) {
            desk.clearObservation()
        }
        if (what == "capabilities") {
            val off = disabled(id)
            if (Tools.Group.LINUX !in off) linux.refresh()
            return Tools.capabilities(off, server?.asBinder()?.isBinderAlive == true, linux.state.value,
                scheduled(id), guests.containsKey(id), scripts.containsKey(id), id, models = modelsJson(),
                modelCatalog = supportsModelCatalog() && !trials.containsKey(id), phase = execution(id)?.activePhase, authority = authority, privateData = false, child = childAccess(id), browser = browser.isSupported, searchProviders = searchProviders, appIds = installedApis(id).map { it.id }).toString()
        }
        if (what == "lookAt") {
            val path = a.getString("path")
            val group = Tools.previewGroup(path)
            if (group in disabled(id)) return "error: the owner turned off ${group.label.lowercase()} for this chat"
            if (group == Tools.Group.LINUX) {
                if (!linux.ready) return "error: Linux isn't ready"
                handOverToLinux(id)
                return linux.preview(linuxFolder(id), path.removePrefix("linux:"), app.cacheDir) { file ->
                    // Decode before unlinking. History saves the larger bitmap after this program.
                    val whole = fileAsPicture(file, a.optInt("page", 1), 2 * MODEL_SIDE)
                        ?: return@preview "error: can't show $path as a picture"
                    show(id, desk, forModel(whole)) { whole }
                }
            }
        }
        return if (what in NO_PHONE) act(id, desk, what, a)
        else if (server == null) "error: phone control is off. Start phone control in Layer"
        else try {
            act(id, server, desk, what, a).also { if (it.startsWith("error:") || it in setOf("uncertain", "unsupported")) desk.report.full = true }
        } catch (e: Exception) { desk.report.full = true; throw e }
    }

    /** Those of [NO_PHONE]. */
    private suspend fun act(id: String, desk: Desk, what: String, a: JSONObject): String = when (what) {
        "webSearch" -> searchWeb(a) { request ->
            inference.search(request).also { result ->
                if (result is SearchResult.Failed &&
                    result.error.code in setOf(InferenceErrorCode.ACCESS_REQUIRED, InferenceErrorCode.SIGN_IN_REQUIRED,
                        InferenceErrorCode.ACCOUNT_LOCKED, InferenceErrorCode.VERSION_UNSUPPORTED)) {
                    searchProviders = emptySet()
                    capabilityRevision.update { it + 1 }
                }
            }
        }
        "appApiList", "appApiDescribe", "appApiCall" -> appOperation(id, desk, what, a)
        "layerCollections", "layerSchema", "layerList", "layerGet", "layerSearch" -> {
            check(authority(id) != TurnAuthority.Guest) { "Layer data unavailable in guest chats" }
            withContext(Dispatchers.IO) {
                when (what) {
                    "layerCollections" -> personalData.collections().toString()
                    "layerSchema" -> personalData.schema(a.text("collection")).toString()
                    "layerList" -> personalData.list(
                        a.text("collection"),
                        a.optString("afterId").takeIf { it.isNotBlank() },
                        a.optInt("limit", 50).coerceIn(1, 200),
                    ).toString()
                    "layerGet" -> personalData.get(a.text("collection"), a.text("id")).toString()
                    else -> personalData.search(
                        a.text("query"),
                        a.optString("collection").takeIf { it.isNotBlank() },
                        a.optInt("limit", 50).coerceIn(1, 200),
                    ).toString()
                }
            }
        }
        "http" -> http(id, a, browserAccessFor(id) != BrowserAccess.NONE)
        "web" -> {
            val owner = browserOwner(id)
            if (owner.access != BrowserAccess.NONE) browser.remembered()
            val result = WebTools.dispatch(browser, owner, a)
            // The owner has the page by now, so a card that can't be made is no reason to say it failed.
            if (a.optString("action") == "handoff" && trials[id] == null && authority(id).coordinator)
                runCatching { addTabCard(id, desk.entry, owner, a.getString("tab"), TabCard.Kind.HANDOFF, a.getString("reason")) }
                    .onFailure { currentCoroutineContext().ensureActive() }
            if (result is ByteArray) {
                val whole = android.graphics.BitmapFactory.decodeByteArray(result, 0, result.size)
                    ?: error("Unable to decode browser screenshot")
                show(id, desk, forModel(whole)) { whole }
            } else if (result is String) JSONObject.quote(result) else result.toString()
        }
        "apps" -> {
            val apis = installedApis(id).associateBy { it.pkg }
            Apps.find(app, a.optString("query")).joinToString("\n") { it + apiNote(apis[it.substringAfter(" = ")]) }
        }
        "guide", "guideInfo" -> {
            val name = a.text("name")
            val job = scheduled(id)
            val pin = job?.bindings?.firstOrNull { it.type == "skill" && it.name == name }
            if (name in setOf("scheduled-jobs", "watches") && !authority(id).manageAutomation) "error: scheduling guide unavailable in this run"
            else if (pin == null) skills.guide(name,privateMemory(id) || job != null,what == "guideInfo",a.opt("section") as? String)
            else if (what == "guideInfo") pin.json().toString() else app.jobs.bindings.file(pin).readText()
        }
        "scratch" -> {
            check(ScratchStore.allowed(id, scheduled(id), guests.containsKey(id), scripts.containsKey(id))) { "No working data in this run" }
            val trial = trials[id]
            if (trial != null) return trial.state.scratch(a)
            val entry = desk.entry
            when (val scope = execution(id)?.scratchScope) {
                is ScratchScope.Routine -> chats.db.on { scratch.routine(scope.id,a) }
                else -> chats.db.on { scratch.call(chat(id) ?: error("Chat deleted"), entry, a) }
            }
        }
        "modelSearch" -> {
            check(authority(id).manageAutomation) {
                "Model catalog search is only available in interactive owner chats"
            }
            if (layerProtocolVersion == 0) refreshModelsNow()
            check(supportsModelCatalog()) { "Cloud model search requires cloud access and an updated Layer" }
            val q = dev.mandel.layer.client.inference.CloudModelSearchQuery(
                query = a.optString("query", ""),
                accountId = a.optString("accountId", "").trim().takeIf { it.isNotEmpty() && it != "null" },
                refresh = a.optBoolean("refresh", false),
                limit = a.optInt("limit", 20).coerceIn(1, 50),
            )
            val res = inference.searchCloudModels(q)
            if (!res.error.isNullOrBlank()) error(res.error!!)
            JSONObject()
                .put("results", JSONArray().apply {
                    for (m in res.results) {
                        put(
                            JSONObject()
                                .put("accountId", m.accountId)
                                .put("provider", m.provider.wire)
                                .put("modelId", m.modelId)
                                .put("selector", "${m.accountId}/${m.modelId}")
                                .put("label", m.label)
                                .put("vision", m.vision)
                                .put("active", m.active)
                                .put("offered", m.offered)
                                .apply {
                                    m.contextTokens?.let { put("contextTokens", it) }
                                    if (m.presetIds.isNotEmpty()) put("presetIds", JSONArray(m.presetIds))
                                },
                        )
                    }
                })
                .put("more", res.more)
                .put("accounts", JSONArray().apply {
                    for (acc in res.accounts) {
                        put(
                            JSONObject()
                                .put("accountId", acc.accountId)
                                .put("provider", acc.provider.wire)
                                .put("source", acc.source)
                                .put("updatedAtMs", acc.updatedAtMs)
                                .apply { if (!acc.error.isNullOrBlank()) put("error", acc.error) },
                        )
                    }
                })
                .toString()
        }
        "modelAdd", "modelRemove" -> {
            check(authority(id).manageAutomation) {
                "Changing offered models is only available in interactive owner chats"
            }
            if (layerProtocolVersion == 0) refreshModelsNow()
            check(supportsModelCatalog()) { "Managing offered models requires cloud access and an updated Layer" }
            val accountId = a.text("accountId")
            val modelId = a.text("modelId")
            val mutation = if (what == "modelAdd") {
                val presetId = if (a.has("presetId") && !a.isNull("presetId")) {
                    a.optString("presetId").trim().takeIf { it.isNotEmpty() }
                } else null
                val hasLabel = a.optBoolean("hasLabel", false)
                val label = if (hasLabel && !a.isNull("label")) a.optString("label") else null
                val hasOptions = a.optBoolean("hasOptions", false)
                val optionsJson = if (hasOptions && !a.isNull("optionsJson")) a.optString("optionsJson") else null
                dev.mandel.layer.client.inference.CloudModelOfferMutation(
                    accountId = accountId,
                    operation = "upsert",
                    modelId = modelId,
                    presetId = presetId,
                    hasLabel = hasLabel,
                    label = label,
                    hasOptions = hasOptions,
                    optionsJson = optionsJson,
                )
            } else {
                dev.mandel.layer.client.inference.CloudModelOfferMutation(
                    accountId = accountId,
                    operation = "remove",
                    modelId = modelId,
                )
            }
            val res = inference.setCloudModelOffer(mutation)
            if (!res.error.isNullOrBlank()) error(res.error!!)
            refreshModelsNow()
            val offerId = res.offerId.ifBlank { res.modelId }
            JSONObject()
                .put("accountId", res.accountId)
                .put("offerId", offerId)
                .put("modelId", res.modelId)
                .put("selector", "${res.accountId}/$offerId")
                .put("offered", res.offered)
                .put("changed", res.changed)
                .apply {
                    res.label?.let { put("label", it) }
                    res.optionsJson?.let { runCatching { JSONObject(it) }.getOrNull()?.let { obj -> put("options", obj) } }
                    if (res.effectiveOptionsJson != null && res.effectiveOptionsJson != res.optionsJson) {
                        runCatching { JSONObject(res.effectiveOptionsJson) }.getOrNull()?.let { obj -> put("effectiveOptions", obj) }
                    }
                }
                .toString()
        }
        "learn" -> {
            if (trials.containsKey(id)) return "error: learn is disabled during a trial"
            val expectedRevision = a.opt("expectedRevision")?.takeUnless { it == JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
            skills.learn(a.getString("name"), a.getString("text"), expectedRevision)
            syncNow()
            ""
        }
        "note" -> {
            if (trials.containsKey(id)) return "error: note is disabled during a trial"
            chats.addNote(a.optString("text")); ""
        }
        "db" -> {
            if (!scripts.containsKey(id) && chat(id) == null) return "error: this chat was deleted"
            if (scripts.containsKey(id) && privateMemory(id)) return "error: this script has no chat history"
            val file = withContext(Dispatchers.IO) {
                chats.db.on { /* what was just said and done is on its way there */ }
                if (Tools.Group.MEMORY in disabled(id)) desk.one.fresh() else chats.db.file
            }
            lookup.ask(file, a.optString("sql"), a.optJSONArray("params") ?: JSONArray())
        }
        "sideChat" -> {
            if (scripts.containsKey(id)) return "error: this script has no side chats"
            if (chat(id) == null) return "error: this chat was deleted"
            val sideId = a.text("id")
            val allowAll = Tools.Group.MEMORY !in disabled(id)
            val thread = withContext(Dispatchers.IO) {
                chats.db.on { /* flush pending side chat writes */ }
                chats.db.sideThread(id, sideId) ?: if (allowAll) chats.db.sideThreadById(sideId) else null
            }
            thread?.toSharedJson()?.put("chatId", thread.chatId)?.toString() ?: error("No side chat with id $sideId")
        }
        "sideChats" -> {
            if (scripts.containsKey(id)) return "error: this script has no side chats"
            if (chat(id) == null) return "error: this chat was deleted"
            val all = a.optBoolean("all", false) && Tools.Group.MEMORY !in disabled(id)
            val limit = a.optInt("limit", 50).coerceIn(1, 200)
            val rows = withContext(Dispatchers.IO) {
                chats.db.on { /* flush pending side chat writes */ }
                chats.db.listSideThreads(if (all) null else id, limit)
            }
            JSONArray(rows.map { t ->
                JSONObject().put("id", t.sideId).put("chatId", t.chatId).put("title", t.title)
                    .put("updatedAt", t.updatedAt).put("archived", t.archivedAt != null)
            }).toString()
        }
        "routine" -> {
            val run = execution(id)?.takeIf { !guests.containsKey(id) && it.spec.recurring }
                ?: error("Routine workspace is only available inside a recurring routine")
            val trial = trials[id]
            if (trial != null) trial.state.workspace(a, if (trial.inTriageScript) "Script" else "Routine")
            else app.jobs.callWorkspace(run, a, if (scripts.containsKey(id)) "Script" else "Routine")
        }
        "routineLinux" -> {
            val run = execution(id)?.takeIf { !guests.containsKey(id) && it.spec.recurring }
                ?: error("Routine Linux workspace is only available inside a recurring routine")
            if (!linux.ready) linux.refresh()
            check(linux.ready) { "Linux isn't ready" }
            handOverToLinux(id)
            val trial = trials[id]
            val folder = trial?.state?.linuxFolder ?: RoutineWorkspace.linuxFolderName(run.jobId)
            val snap = trial?.state?.snapshot() ?: app.jobs.workspace(run.jobId)
            val files = trial?.state?.files() ?: app.jobs.workspaceFiles(run.jobId)
            linux.syncWorkspaceSrc(folder, snap.revision, files, app.cacheDir)
            val available = currentCoroutineContext()[ProgramBudget]?.left() ?: 3_600_000L
            val limit = a.optInt("seconds", 60).coerceIn(1, (available / 1000).coerceIn(1, 3600).toInt())
            stream(linux.run(id, a.optString("command"), limit, folder = folder), limit)
        }
        "routineImport" -> {
            val run = execution(id)?.takeIf { !guests.containsKey(id) && it.spec.recurring }
                ?: error("Routine Linux workspace is only available inside a recurring routine")
            if (!linux.ready) linux.refresh()
            check(linux.ready) { "Linux isn't ready" }
            val trial = trials[id]
            val folder = trial?.state?.linuxFolder ?: RoutineWorkspace.linuxFolderName(run.jobId)
            val text = linux.readText(folder, a.text("linuxPath"), RoutineWorkspace.MAX_FILE_BYTES)
            val writeArgs = JSONObject().put("action", "write").put("path", a.text("path")).put("text", text)
            if (trial != null) trial.state.workspace(writeArgs, if (trial.inTriageScript) "Script" else "Routine")
            else app.jobs.callWorkspace(run, writeArgs, if (scripts.containsKey(id)) "Script" else "Routine")
        }
        "linuxRead", "linuxWrite", "linuxEdit" -> {
            handOverToLinux(id)
            linux.textFile(id, linuxFolder(id), what, a)
        }
        "linux" -> {
            handOverToLinux(id)
            val available = currentCoroutineContext()[ProgramBudget]?.left() ?: 3_600_000L
            val limit = a.optInt("seconds", 60).coerceIn(1, (available / 1000).coerceIn(1, 3600).toInt())
            stream(linux.run(id = id, script = a.optString("command"), seconds = limit, folder = linuxFolder(id)), limit)
        }
        else -> "error: there's no $what"
    }

    private suspend fun act(id: String, server: IHelmServer, desk: Desk, what: String, a: JSONObject): String {
        fun ok(r: String) = when (r) {
            "ok", "opened" -> ""
            "uncertain" -> "error: input delivery uncertain. Check the result before acting again."
            else -> r
        }
        val budget = currentCoroutineContext()[ProgramBudget]
        fun output(command: String) = ParcelFileDescriptor.AutoCloseInputStream(server.shellStream(id, "(\n$command\n) 2>&1", budget?.limit(3_600_000) ?: 3_600_000)).use { String(it.readAllBytes()) }
        val path = a.optString("path")
        return when (what) {
            "sh" -> runInterruptible(Dispatchers.IO) { output(a.optString("command")) }.trimEnd()
            "shs" -> coroutineScope {
                val c = a.getJSONArray("commands")
                JSONArray(List(c.length()) { async(Dispatchers.IO) { runInterruptible { output(c.getString(it)) }.trimEnd() } }.awaitAll()).toString()
            }
            "shRun" -> runInterruptible(Dispatchers.IO) {
                val arr = a.getJSONArray("argv")
                require(arr.length() > 0) { "sh.run requires a non-empty command array" }
                val cmd = (0 until arr.length()).joinToString(" ") { quoted(arr.getString(it)) }
                val sentinel = "__HELM_EXIT_${java.util.UUID.randomUUID().toString().replace("-", "")}__"
                val raw = output("$cmd\nprintf '\\n$sentinel%d' \"\$?\"")
                val idx = raw.lastIndexOf("\n$sentinel")
                if (idx < 0) return@runInterruptible "error: command ended without exit status: ${raw.trimEnd()}"
                val body = raw.substring(0, idx).trimEnd()
                val code = raw.substring(idx + 1 + sentinel.length).trim().toIntOrNull() ?: 1
                if (code != 0) "error: exit $code${if (body.isNotEmpty()) ": $body" else ""}" else body
            }
            "contentQuery", "contentInsert", "contentUpdate", "contentDelete" -> runInterruptible(Dispatchers.IO) {
                val op = what.removePrefix("content").lowercase()
                ParcelFileDescriptor.AutoCloseInputStream(server.contentOp(op, a.toString())).use { String(it.readAllBytes()) }
            }
            "read" -> if (server.shell(null, "[ -r ${quoted(path)} ] && echo yes", 10_000).trim() == "yes") output("cat ${quoted(path)}") else "error: can't read $path"
            "write" -> {
                val f = File.createTempFile("write", null, app.cacheDir)
                try {
                    f.writeText(a.optString("text"))
                    val r = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { server.writeFile(path, it) }
                    if (r == "ok" && path.startsWith("/sdcard/")) index(server, path)
                    ok(r)
                } finally { f.delete() }
            }
            "copy" -> copyFile(id, server, a.optString("from").trim(), a.optString("to").trim())
            "lookAt" -> {
                val f = fetch(id, desk, server, path)
                val page = a.optInt("page", 1)
                show(id, desk, fileAsPicture(f, page, MODEL_SIDE) ?: return "error: can't show $path as a picture") { fileAsPicture(f, page, 2 * MODEL_SIDE) }
            }
            "capture" -> withContext(Dispatchers.IO){
                a.only("at","ref","options")
                require(!a.has("at") || !a.has("ref"))
                val run=requireNotNull(runState(id))
                val screen=requireNotNull(run.screen){"No current hidden screen"}
                check(screen>0 && run.ownership==ScreenOwnership.Helm)
                visiblePreview{server.availability(screen)}
                val at=when{
                    a.has("at")->a.getJSONArray("at")
                    a.has("ref")->{
                        val ref=a.get("ref") as Number
                        require(ref.toInt()>0 && ref.toDouble()==ref.toInt().toDouble())
                        JSONObject(server.again(screen,ref.toInt())).getJSONArray("at")
                    }
                    else->null
                }
                val frame=requireNotNull(server.picture(screen,10000)){"No preview"}
                check(frame.width==run.shape.width && frame.height==run.shape.height){"Screen size changed"}
                val job=currentCoroutineContext()[kotlinx.coroutines.Job]!!
                desk.captures.save(frame,at,if(a.has("options"))a.getJSONObject("options") else JSONObject()){
                    val current=runState(id)
                    job.isActive && current?.operations === run.operations && current.screen == screen &&
                        current.ownership==ScreenOwnership.Helm && server.availability(screen)==PreviewAvailability.Visible
                }
            }
            "open" -> open(id, server, desk, a)
            else -> {
                val s = existing(id, server) ?: return "error: nothing is open on your screen; use ui.open"
                when (what) {
                    "see" -> server.see(s).also { desk.recordObservation(s, it) }
                    "nodes" -> ParcelFileDescriptor.AutoCloseInputStream(server.nodes(s)).use { String(it.readAllBytes()) }
                    "act" -> {
                        val action = a.optString("action")
                        val raw = server.act(s, a.optInt("ref"), action, a.optString("arg"))
                        if (action in setOf("up", "down", "left", "right")) desk.report.scrolled(action, raw)
                        if (raw == "end") raw else ok(raw)
                    }
                    "item" -> server.item(s, a.optInt("item"))
                    "again" -> server.again(s, a.optInt("ref"))
                    "tapAt" -> {
                        val run = runState(id)
                        val k = run?.pictureScale ?: return "error: take a picture with ui.look() first; x and y are places in it"
                        val r = ok(server.tapAt(s, (a.optDouble("x") * k).toFloat(), (a.optDouble("y") * k).toFloat(), false))
                        if (r.startsWith("error: that's off the screen")) {
                            "$r (last ui.look() picture is ${Math.round(run.shape.width / k)} by ${Math.round(run.shape.height / k)}; ui.tap(px, py) uses picture pixels, whereas ui.ocr() uses screen pixels)"
                        } else r
                    }
                    "point" -> ok(server.tapAt(s, a.optDouble("x").toFloat(), a.optDouble("y").toFloat(), a.optBoolean("hold")))
                    "drag" -> {
                        fun at(name: String) = a.getDouble(name).toFloat()
                        val r = ok(server.drag(s, at("x1"), at("y1"), at("x2"), at("y2"), (a.optDouble("seconds", 0.5) * 1000).toInt()))
                        val run = runState(id)
                        val k = run?.pictureScale
                        if (k != null && r.startsWith("error: that's off the screen")) {
                            "$r (last ui.look() picture is ${Math.round(run.shape.width / k)} by ${Math.round(run.shape.height / k)}; ui.drag([px, py], ...) uses picture pixels, whereas ui.ocr() uses screen pixels)"
                        } else r
                    }
                    "scale" -> runState(id)?.pictureScale?.toString() ?: "error: take a picture with ui.look() first"
                    "scroll" -> {
                        val dir = a.optString("direction")
                        val raw = server.scroll(s, dir)
                        desk.report.scrolled(dir, raw)
                        ok(raw)
                    }
                    "setText" -> {
                        require(a.optString("verify", "exact") == "exact") { "Use exact verification" }
                        server.setText(s, a.getInt("ref"), a.get("text") as String, a.optString("mode", "replace"))
                    }
                    "paste" -> server.paste(s, a.get("text") as String, if (a.has("html")) a.get("html") as String else null)
                    "keys" -> ok(server.keys(s, a.optString("text")))
                    "type" -> ok(server.type(s, a.optString("text"), a.optBoolean("enter")))
                    "key" -> ok(server.key(s, a.optString("name")))
                    "back" -> ok(server.key(s, "back"))
                    "ocr" -> {
                        if (server.availability(s) == PreviewAvailability.Unavailable) {
                            return "error: preview unavailable for OCR; use ui.see() or ui.all() instead"
                        }
                        val b = server.picture(s, 10_000) ?: return "error: no picture yet"
                        val at = a.optJSONArray("at")
                        // The recognizer takes nothing smaller than 32 across.
                        val part = if (at == null) Rect(0, 0, b.width, b.height) else part(at, b, 0, 32)
                        val lines = try { sight.read(Bitmap.createBitmap(b, part.left, part.top, part.width(), part.height())) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { return "error: can't read text off the picture: ${e.message}" }
                        JSONArray(lines.map { (text, r) -> JSONObject().put("text", text).put("at", JSONArray(listOf(r.left + part.left, r.top + part.top, r.right + part.left, r.bottom + part.top))) }).toString()
                    }
                    "look" -> {
                        delay(400)
                        if (server.availability(s) == PreviewAvailability.Unavailable) {
                            return "Preview unavailable. Use ui.see() or ui.all() to read controls, and el.do('click') if ui.tap() doesn't respond."
                        }
                        val at = a.optJSONArray("at")
                        if (at == null) {
                            val whole = server.picture(s, 10_000) ?: return "error: no picture yet"
                            give(id, desk, forModel(whole), whole)
                        } else {
                            val b = server.picture(s, 10_000) ?: return "error: no picture yet"
                            val r = part(at, b, 24, 1)
                            show(id, desk, Bitmap.createBitmap(b, r.left, r.top, r.width(), r.height()))
                        }
                    }
                    else -> "error: there's no $what"
                }
            }
        }
    }

    private val lookup = Lookup(app)
    /** The chats that db reads alone. Not in the cache, which Android may clear at any moment. Whatever is there now was left when Helm was killed. */
    private val lookups = File(app.noBackupFilesDir, "lookup").apply { deleteRecursively() }

    private val sight = Sight()

    /** An area of a picture with some room around it, and no smaller than [least] either way where the picture isn't. */
    private fun part(at: JSONArray, b: Bitmap, room: Int, least: Int): Rect {
        fun side(from: Int, to: Int, max: Int): Pair<Int, Int> {
            val size = (to - from + 2 * room).coerceIn(minOf(least, max), max)
            return (from - room).coerceIn(0, max - size).let { it to it + size }
        }
        val (left, right) = side(at.getInt(0), at.getInt(2), b.width)
        val (top, bottom) = side(at.getInt(1), at.getInt(3), b.height)
        return Rect(left, top, right, bottom)
    }


    /** Shows the model its whole screen. Places it gives next are in this picture. */
    private fun give(id: String, desk: Desk, b: Bitmap, whole: Bitmap): String {
        val r = show(id, desk, b) { whole }
        if (r.isEmpty()) changeRun(id) { it.copy(pictureScale = it.shape.height.toFloat() / b.height, pictured = Light.of(b)) }
        return r
    }

    /** A screen as the model gets it. */
    private fun forModel(b: Bitmap): Bitmap {
        val k = minOf(1f, MODEL_SIDE.toFloat() / maxOf(b.width, b.height))
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { setScale(k, k) }, true)
    }

    /** Puts a picture with a call's result. [whole] is it at full size, where [b] had to be made smaller. */
    private fun show(id: String, desk: Desk, b: Bitmap, whole: (() -> Bitmap?)? = null): String {
        if (scripts.containsKey(id)) return ""
        val trial = trials[id]
        if (trial != null) {
            val entry = desk.entry
            val n = trial.chat.entry(entry)?.tool?.pictures?.size ?: return ""
            if (n >= PER_PROGRAM) return "error: $PER_PROGRAM pictures are the most for one program"
            val picId = "$entry.$n"
            val f = File.createTempFile("trial-pic-", ".jpg", app.cacheDir)
            f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            trial.pictureFiles[picId] = f
            trial.chat = trial.chat.update(entry) { e -> e.copy(tool = e.tool?.copy(pictures = e.tool.pictures + picId)) }
            return ""
        }
        val entry = desk.entry
        val n = chat(id)?.entry(entry)?.tool?.pictures?.size ?: return ""
        if (n >= PER_PROGRAM) return "error: $PER_PROGRAM pictures are the most for one program"
        chats.savePicture("$entry.$n", b)
        // Most guests' chats aren't kept, and which will be isn't known until they leave.
        if (whole != null && !guests.containsKey(id)) desk.wholes += Whole("$entry.$n", maxOf(b.width, b.height), whole)
        store.tool(id, entry) { it.copy(pictures = it.pictures + "$entry.$n") }
        return ""
    }

    private fun screen(id: String, server: IHelmServer): Int = runState(id)?.screen ?: (stage ?: Shape.PHONE).let { shape ->
        parking.evict()
        server.createScreen(shape.width, shape.height, Shape.DPI).also { s -> changeRun(id) { it.copy(screen = s, displaySession = System.nanoTime(), shape = shape, preview = PreviewAvailability.Unknown, screenErrors = 0, screenApp = null) } }
    }

    /** If arrive could not reclaim a live display, try the app in the owner's recents on first use. */
    private fun existing(id: String, server: IHelmServer): Int? = runState(id)?.screen ?: chatForRun(id)?.lastApp?.takeIf { !trials.containsKey(id) && runState(id)?.lookedForApp != true }?.let { last ->
        changeRun(id) { it.copy(lookedForApp = true) }
        // Don't expose a tentative display to the owner until takeBack has succeeded.
        val shape = stage ?: Shape.PHONE
        parking.takeBack(server, shape, last)?.also { s ->
            val preview = server.availability(s)
            changeRun(id) { it.copy(screen = s, displaySession = System.nanoTime(), shape = shape, preview = preview, screenErrors = 0, screenApp = last) }
        }
    }

    /** Opens an app, link, file, settings page or exact intent on the chat's screen. */
    private fun open(id: String, server: IHelmServer, desk: Desk, a: JSONObject): String {
        val target = a.optString("target").trim()
        if(target.startsWith(CACHE,true)){
            val display=requireNotNull(runState(id)?.screen)
            return desks.getValue(id).captures.share(target,a){args,pkg->
                check(display>0 && runState(id)?.screen==display && runState(id)?.ownership==ScreenOwnership.Helm)
                launchOnDisplay(id,server,display,args,pkg)
            }
        }
        fun noApp(name: String): String {
            val closest = Apps.find(app, name).take(8)
            return if (closest.isEmpty()) "error: no installed app matches $name (call apps() to list installed apps)"
            else "error: no app is called $name. Closest:\n" + closest.joinToString("\n")
        }
        val app0 = a.optString("app").trim()
        val named = app0.takeIf { it.isNotEmpty() }?.let { Apps.component(app, it) ?: return noApp(it) }
        var pkg = named?.substringBefore('/')
        val args = ArrayList<String>()
        var action = a.optString("action")
        when {
            target.startsWith("/") -> {
                val (uri, mime) = index(server, target) ?: return "error: there's no file $target, or it can't be shared with an app"
                if (action.isEmpty()) action = Intent.ACTION_VIEW
                args += listOf("-d", uri, "-t", a.optString("type").ifEmpty { mime }, "--grant-read-uri-permission")
            }
            Regex("^[a-z][a-z0-9+.-]*:.*", RegexOption.DOT_MATCHES_ALL).matches(target) -> {
                // Default phone links go to Canary; map/navigation links go straight to Maps when installed.
                val browser = defaultBrowserArgs(target, named, action)
                val maps = if (browser.isEmpty()) defaultMapsArgs(target, named, action) else emptyList()
                if (browser.isNotEmpty() && Apps.has(app, BROWSER)) {
                    pkg = BROWSER
                    args += browser
                } else if (maps.isNotEmpty() && Apps.has(app, MAPS)) {
                    pkg = MAPS
                    args += maps
                }
                if (action.isEmpty()) action = Intent.ACTION_VIEW
                args += listOf("-d", target)
            }
            Regex("^[\\w.]+/[\\w.$]+$").matches(target) -> { pkg = target.substringBefore('/'); args += listOf("-n", target) }
            Regex("^\\w+(\\.\\w+)*\\.[A-Z0-9_]{3,}$").matches(target) -> action = target
            target.isNotEmpty() -> {
                val c = Apps.component(app, target) ?: return noApp(target)
                pkg = c.substringBefore('/')
                args += if (action.isEmpty()) listOf("-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-n", c) else listOf("-p", pkg)
            }
        }
        if (action.isNotEmpty()) args.addAll(0, listOf("-a", action))
        if ("-t" !in args) a.optString("type").takeIf { it.isNotEmpty() }?.let { args += listOf("-t", it) }
        if (named != null && "-n" !in args && "-p" !in args) args += listOf("-p", pkg!!)
        a.optJSONObject("extras")?.let { x ->
            for (k in x.keys()) when (val v = x.get(k)) {
                is Boolean -> args += listOf("--ez", k, "$v")
                is Int -> args += listOf("--ei", k, "$v")
                is Long -> args += listOf("--el", k, "$v")
                is Number -> args += listOf("--ef", k, "$v")
                is JSONArray -> args += listOf(if (v.opt(0) is Int) "--eial" else "--esal", k, List(v.length()) { v.get(it).toString().replace(",", "\\,") }.joinToString(","))
                else -> args += listOf("--es", k, "$v")
            }
        }
        val result = launchOnDisplay(id,server,screen(id,server),args.toTypedArray(),pkg)
        if (result.isEmpty() && named == null && pkg == BROWSER &&
            (target.startsWith("http://", true) || target.startsWith("https://", true)) &&
            browserAccessFor(id) != BrowserAccess.NONE) {
            desk.browserHint = "\nOpened in Chrome Canary. For faster web reading or multi-tab comparisons without using the phone screen, prefer web.open(url)."
        }
        if (result.isEmpty()) desk.browserHint += apiNote(installedApis(id).find { it.pkg == pkg })
        return result
    }
    private fun launchOnDisplay(id:String,server:IHelmServer,display:Int,args:Array<String>,pkg:String?):String{
        changeRun(id) { it.copy(preview = PreviewAvailability.Unknown, screenErrors = 0, screenApp = null) }
        parking.evict()
        val r = server.open(display, args, pkg)
        val preview = server.availability(display)
        val top = runCatching { server.topApp(display) }.getOrNull()
        changeRun(id) { it.copy(preview = preview, screenApp = top) }
        if (r == "opened" && pkg != null) {
            val trial = trials[id]
            if (trial != null) trial.chat = trial.chat.copy(lastApp = pkg)
            else store.edit(id, save = false) { it.copy(lastApp = pkg) }
        }
        return if (r == "opened") "" else r
    }

    /** Lets the phone's media index know of a file. Returns its shareable address and type. */
    private fun index(server: IHelmServer, path: String): Pair<String, String>? {
        val real = path.replaceFirst(Regex("^/sdcard/"), "/storage/emulated/0/")
        val out = server.shell(
            null,
            "[ -r ${quoted(path)} ] || exit 1; content call --uri content://media --method scan_file --arg ${quoted(real)} >/dev/null 2>&1; " +
                "content query --uri content://media/external/file --projection _id:mime_type --where ${quoted("_data='" + real.replace("'", "''") + "'")}",
            15_000,
        )
        val m = Regex("_id=(\\d+), mime_type=(\\S+)").find(out) ?: return null
        return "content://media/external/file/${m.groupValues[1]}" to m.groupValues[2].takeIf { it != "NULL" }.orEmpty().ifEmpty { "*/*" }
    }

    /** A picture, or a page of a PDF, no longer than [side] either way. */
    private fun fileAsPicture(f: File, page: Int, side: Int): Bitmap? {
        if (f.inputStream().use { String(it.readNBytes(5)) } == "%PDF-") {
            android.graphics.pdf.PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                pdf.openPage((page - 1).coerceIn(0, pdf.pageCount - 1)).use { p ->
                    val k = side.toFloat() / maxOf(p.width, p.height)
                    val b = Bitmap.createBitmap((p.width * k).toInt(), (p.height * k).toInt(), Bitmap.Config.ARGB_8888)
                    b.eraseColor(android.graphics.Color.WHITE)
                    p.render(b, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return b
                }
            }
        }
        val size = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, size)
        if (size.outWidth <= 0) return null
        val b = android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(size.outWidth, size.outHeight) / side) }) ?: return null
        val k = minOf(1f, side.toFloat() / maxOf(b.width, b.height))
        return Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true)
    }

    /** A copy of one of the phone's files, for as long as this step takes. */
    private fun fetch(id: String, desk: Desk, server: IHelmServer, path: String): File = File.createTempFile("look", null, app.cacheDir).also { f ->
        desk.fetched += f
        ParcelFileDescriptor.AutoCloseInputStream(server.shellStream(id, "cat ${quoted(path)}", 60_000)).use { i -> f.outputStream().use { i.copyTo(it) } }
    }

    private suspend fun http(id: String, a: JSONObject, browserEnabled: Boolean): String = coroutineScope {
        val c = java.net.URL(a.getString("url")).openConnection() as java.net.HttpURLConnection
        // Closing it is the only way to end a read that's waiting.
        val ends = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { withContext(NonCancellable + Dispatchers.IO) { c.disconnect() } } }
        try { withContext(Dispatchers.IO) { fetch(id, c, a, currentCoroutineContext()[ProgramBudget], browserEnabled) } } finally { ends.cancel() }
    }

    private suspend fun fetch(id: String, c: java.net.HttpURLConnection, a: JSONObject, budget: ProgramBudget?, browserEnabled: Boolean): String {
        c.connectTimeout = budget?.limit(15_000) ?: 15_000
        c.readTimeout = budget?.limit(30_000) ?: 30_000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Helm")
        a.optJSONObject("headers")?.let { h -> for (k in h.keys()) c.setRequestProperty(k, h.getString(k)) }
        a.optString("method").takeIf { it.isNotEmpty() }?.let { c.requestMethod = it.uppercase(Locale.ROOT) }
        if (a.has("body")) {
            if (c.requestMethod == "GET") c.requestMethod = "POST"
            c.doOutput = true
            c.outputStream.use { it.write(a.getString("body").toByteArray()) }
        }
        if (a.optBoolean("saveFile")) {
            check(c.responseCode in 200..299) { "HTTP ${c.responseCode}" }
            val job = currentCoroutineContext().job
            binaries.sweep()
            val file = c.inputStream.use { binaries.save(id, it) { job.ensureActive() } }
            return JSONObject().put("file", file).toString()
        }
        val body = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.use { String(it.readNBytes(HTTP_MAX)) }.orEmpty()
        return httpResult(c.responseCode, c.contentType, body, browserEnabled)
    }

    private val inLinux = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private suspend fun deliver(id: String, entry: String, server: IHelmServer?, a: JSONObject): String {
        val trial = trials[id]
        check(authority(id).coordinator || trial?.inTriageScript == false) { "Only coordinator programs can show files" }
        val step = chatForRun(id)?.entry(entry)
        check(step?.kind == Entry.Kind.TOOL && step.tool?.name == "js") { "No active program" }
        require(step.files.count { it.purpose == FilePurpose.DELIVERABLE } < 8) { "At most 8 files per program" }
        val path = a.opt("path") as? String
        val sourceName = path?.removePrefix("linux:")?.substringAfterLast('/').orEmpty()
        val name = a.optString("name").ifBlank { sourceName }
        require(name.isNotBlank()) { "Give the file a name" }
        val title = a.optString("title").trim()
        val mime = a.optString("mime").ifBlank { if (a.has("html")) "text/html" else "" }
        val limit = if (path == null) 10L shl 20 else 64L shl 20
        fun destination(key: String) = if (trial == null) chats.attachment(key) else File(app.cacheDir, "trial-att-$key")
        fun save(write: (java.io.OutputStream) -> Unit) = if (trial == null)
            Attached.deliver(chats, name, mime, title, ref = path.orEmpty(), maxBytes = limit, sourceName = sourceName, write = write)
        else Attached.deliverTo(::destination, name, mime, title, FilePurpose.DELIVERABLE, path.orEmpty(), limit, sourceName, write)

        val file = if (path == null) {
            require(a.has("html") xor a.has("text")) { "Supply text or html" }
            val text = (a.opt("html") ?: a.opt("text")) as? String ?: error("Expected a string")
            require(text.length <= limit) { "Inline text exceeds 10 MiB" }
            save { it.write(text.toByteArray()) }
        } else {
            require(path.removePrefix("linux:").isNotBlank() && '\u0000' !in path) { "Expected a file path" }
            val group = Tools.previewGroup(path)
            check(group !in disabled(id)) { "${group.label} is disabled" }
            check(trial == null || trial.liveExternal) { "External files are unavailable in an isolated trial" }
            var expected: Long? = null
            val fd = if (group == Tools.Group.LINUX) {
                linux.get(linuxFolder(id), path.removePrefix("linux:"))
            } else {
                require(path.startsWith('/')) { "Use an absolute phone path or linux:path" }
                checkNotNull(server) { "Phone unavailable" }
                val source = quoted(path)
                expected = server.shell(id, "test -f $source && stat -Lc %s $source", 10_000).trim().toLongOrNull()
                    ?: error("Cannot read $path")
                require(expected <= limit) { "File exceeds 64 MiB" }
                server.shellStream(id, "cat $source", 120_000)
            }
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                save { out ->
                    val bytes = input.copyTo(out)
                    check(expected == null || expected == bytes) { "Incomplete file transfer" }
                }
            }
        }
        val original = destination(file.id)
        fun attach(chat: Chat) = chat.update(entry) { it.copy(files = it.files + file) }
        if (trial != null) {
            trial.deliveries.add(original)
            trial.chat = attach(trial.chat)
        } else store.edit(id, f = ::attach)
        val warnings = if (file.isHtml) original.bufferedReader().use { scanHtmlWarnings(it) } else emptyList()
        return JSONObject().put("id", file.id).put("name", file.name).put("title", file.title)
            .put("mime", file.mime).put("size", file.size).put("link", HELM_FILE_PREFIX + file.id)
            .put("warnings", JSONArray(warnings)).toString()
    }

    /** Projects only owner inputs into the Linux workspace. */
    private suspend fun handOverToLinux(id: String) {
        val folder = linuxFolder(id)
        val pins = scheduled(folder)?.bindings.orEmpty().filter { it.type == "file" }.associateBy { it.attachment() }
        for (a in chatForRun(folder)?.path.orEmpty().flatMap { it.ownerFiles } + pins.keys) {
            val f = pins[a]?.let { app.jobs.bindings.file(it) } ?: chats.attachment(a.id)
            if ("$folder ${a.id}" in inLinux || !f.exists()) continue
            if (a in pins) linux.pin(id, folder, f, a.inShell) else linux.put(folder, f, a.inShell)
            inLinux += "$folder ${a.id}"
        }
    }

    private suspend fun copyFile(id: String, server: IHelmServer, from: String, to: String): String {
        fun String.inLinux() = removePrefix("linux:").takeIf { it != this }
        val folder = linuxFolder(id)
        val source = from.inLinux()
        val target = to.inLinux()
        if(from.startsWith(CACHE,true)){
            check(Tools.Group.PHONE !in disabled(id) && Tools.Group.LINUX !in disabled(id))
            require(!target.isNullOrBlank()){"Copy a capture to linux:path"}
            val file=desks.getValue(id).captures.resolve(from)
            linux.put(folder, file, if (target.endsWith("/")) target + file.name else target)
            return ""
        }
        if ((source == null) == (target == null)) return "error: write exactly one side as linux:path"
        if (target != null) {
            val size = server.shell(null, "stat -Lc %s " + quoted(from), 10_000).trim().toLongOrNull() ?: return "error: can't read $from"
            linux.put(folder, server.shellStream(id, "cat " + quoted(from), 600_000), size, if (target.endsWith("/")) target + from.substringAfterLast('/') else target)
        } else {
            val path = if (to.endsWith("/")) to + source!!.substringAfterLast('/') else to
            val r = linux.get(folder, source!!).use { server.writeFile(path, it) }
            if (r != "ok") return r
            server.shell(null, "content call --uri content://media --method scan_file --arg " + quoted(path) + " >/dev/null 2>&1", 10_000)
        }
        return ""
    }

    /** What a command prints, once it's done. */
    private suspend fun stream(fd: ParcelFileDescriptor, seconds: Int): String {
        val all = ParcelFileDescriptor.AutoCloseInputStream(fd).use { runInterruptible(Dispatchers.IO) { String(it.readNBytes(OUTPUT_READ)) } }
        return linuxResult(all, seconds)
    }

    private fun textPart(bytes: ByteArray): Part.TextFile {
        val f = File.createTempFile("chat", ".json", app.cacheDir)
        f.writeBytes(bytes)
        val size = bytes.size.toLong()
        val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        f.delete() // the descriptor keeps it readable
        return Part.TextFile(fd, size)
    }

    private fun imagePart(b: Bitmap): Part.Image {
        val f = File.createTempFile("look", ".jpg", app.cacheDir)
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        val size = f.length()
        val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        f.delete() // the descriptor keeps it readable
        return Part.Image(fd, "image/jpeg", size)
    }

    companion object {
        const val STOPPED = Worker.STOPPED
        @Volatile private var packageReplaced = false
        internal fun notePackageReplaced() { packageReplaced = true }
        /** Calls that work without phone control, and the tools that don't. */
        private val NO_PHONE = Tools.Group.APPS.calls + setOf("http", "web", "webSearch", "apps", "guide", "guideInfo", "scratch", "learn", "note", "db", "sideChat", "sideChats", "routine", "routineLinux", "routineImport", "modelSearch", "modelAdd", "modelRemove") + Tools.LINUX_COMMANDS.keys
        private val EXTERNAL_TRIAL_OPS = setOf("appApiCall", "llmAsk", "llmAskAll", "http", "web", "sh", "shs", "shRun", "contentQuery", "contentInsert", "contentUpdate", "contentDelete", "waitScreen", "read", "write", "routineLinux", "routineImport", "copy", "lookAt", "db", "recent") + Tools.SCREEN_CALLS + Tools.LINUX_COMMANDS.keys
        private val SCREEN_ACTIONS = setOf("act", "tapAt", "point", "drag", "scroll", "keys", "key", "type", "setText", "paste", "back")
        private val NEED_PHONE = setOf(Tools.Group.PHONE)
        private const val TOO_LONG = "This chat seems to have grown too long for the model, even with old results left out. Choose one that takes more, or go on in a new chat. What it said: "
        private const val OVER = "this chat is over: the owner stopped it"
        private const val LIVE_TAIL = 2_000
        private const val OUTPUT_READ = 2_000_000
        private const val HTTP_MAX = 5_000_000
        private const val MODEL_SIDE = 1400 // of a picture, at most
        const val PER_PROGRAM = 4 // pictures
        private const val GUEST_IDLE_MS = 10 * 60_000L
        private const val FRESH_SEE_MS = 500L
    }
}

/** Read-only preview metadata for a live routine trial owned by [parentChatId]. */
data class TrialPreview(
    val trialId: String,
    val parentChatId: String,
    val name: String,
    val screen: Int,
    val shape: Shape = Shape.PHONE,
    val preview: PreviewAvailability = PreviewAvailability.Visible,
)

/** Installed apps the owner can launch. */
/** A hidden screen's size in its own pixels. */
data class Shape(val width: Int, val height: Int) {
    val ratio get() = width.toFloat() / height

    companion object {
        const val DPI = 400
        val PHONE = Shape(1080, 2340)

        /** To fill [w] by [h] dp, within what apps still lay out as a phone. */
        fun filling(w: Float, h: Float): Shape {
            val width = w.coerceIn(360f, 590f)
            val height = (width * h / w).coerceIn(640f, 1000f)
            return Shape((width * DPI / 160).toInt() / 2 * 2, (height * DPI / 160).toInt() / 2 * 2)
        }
    }
}

object Apps {
    private fun launchers(ctx: Context) = ctx.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0,
    )

    /** Installed apps matching [query], best first, as "name = package". Everything for an empty one. */
    fun find(ctx: Context, query: String): List<String> = rank(
        launchers(ctx).filter { it.activityInfo.packageName != ctx.packageName }.map { it.loadLabel(ctx.packageManager).toString() to it.activityInfo.packageName }.distinct(), query,
    ).map { (name, pkg) -> "$name = $pkg" }

    fun rank(apps: List<Pair<String, String>>, query: String): List<Pair<String, String>> {
        val words = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return apps.sortedBy { it.first.lowercase() }
        return apps.map { a ->
            val name = a.first.lowercase()
            a to words.sumOf { w -> (if (name == w) 5 else if (name.startsWith(w)) 4 else if (w in name) 3 else if (w in a.second.lowercase()) 1 else 0).toInt() }
        }.filter { it.second > 0 }.sortedWith(compareBy({ -it.second }, { it.first.first.length })).map { it.first }
    }

    private val labels = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun label(ctx: Context, pkg: String): String = labels.computeIfAbsent(pkg) {
        runCatching {
            ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg.substringAfterLast('.'))
    }

    fun has(ctx: Context, pkg: String) = ctx.packageManager.getLaunchIntentForPackage(pkg) != null

    private fun plain(name: String) = name.lowercase().replace(Regex("\\b(google|app|the)\\b"), "").replace(Regex("[^\\p{L}\\p{N}]"), "")

    fun component(ctx: Context, app: String): String? {
        val all = launchers(ctx)
        val hit = all.firstOrNull { it.activityInfo.packageName == app }
            ?: all.firstOrNull { it.loadLabel(ctx.packageManager).toString().equals(app, ignoreCase = true) }
            ?: all.filter { plain(it.loadLabel(ctx.packageManager).toString()) == plain(app) }.singleOrNull() // "Google Translate" is just Translate on the phone
        return hit?.activityInfo?.let { "${it.packageName}/${it.name}" }
    }
}

internal fun quoted(s: String) = "'" + s.replace("'", "'\\''") + "'"

internal fun AgentRuntime.boardPost(id: String, args: JSONObject): JSONObject {
    val text = requireNotNull(args.opt("text") as? String) { "board.post requires a string" }
    val targets = args.getJSONArray("to")
    val posted = postBoard(id, text, List(targets.length()) {
        requireNotNull(targets.get(it) as? String) { "board.post requires string recipients" }
    })
    return JSONObject().put("seq", posted.seq).put("recipients", JSONArray(posted.recipientNames))
}


internal fun Run.screenDestination() =
    ActiveDest.Chat(rootId, ChatDetail.Screen(chatId))
