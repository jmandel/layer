package dev.mandel.layer.helm.web

import android.content.Context
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.io.IOException
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal data class BrowserTabSummary(
    val id: String, val chatId: String, val url: String = "", val title: String = "",
    val loading: Boolean = true, val error: String? = null, val crashed: Boolean = false,
    val ownerControl: Boolean = false, val handoffReason: String? = null,
    val ephemeral: Boolean = false, val openerId: String? = null,
    val canGoBack: Boolean = false, val canGoForward: Boolean = false
) {
    val hostOrTitle: String
        get() = runCatching { URI(url).host }.getOrNull() ?: title.ifBlank { "New tab" }

    fun toJson(redactForAgent: Boolean = false) = json("tab" to id, "loading" to loading,
        "ephemeral" to ephemeral, "openerId" to (openerId ?: JSONObject.NULL),
        "ownerControl" to ownerControl, "handoffReason" to handoffReason).apply {
        if (!redactForAgent || !ownerControl) {
            put("url", url)
            put("title", title)
            put("canGoBack", canGoBack)
            put("canGoForward", canGoForward)
            put("error", error)
            put("crashed", crashed)
        }
    }
}

internal fun canEvict(ownerControl: Boolean, locked: Boolean, work: Job?, attachedToUi: Boolean) =
    !ownerControl && !locked && work == null && !attachedToUi

internal fun ownsContainer(attached: Any?, parent: Any?, container: Any) =
    attached === container && parent === container

internal suspend fun <T> browserOperation(id: String, ownerControl: () -> Boolean, live: () -> Boolean,
                                         block: suspend CoroutineScope.() -> T): T = try {
    coroutineScope(block)
} catch (e: CancellationException) {
    currentCoroutineContext().ensureActive()
    throw IllegalStateException(when {
        ownerControl() -> "Owner took control of tab $id"
        !live() -> "Tab closed"
        e is TimeoutCancellationException -> "Browser operation timed out"
        else -> "Browser operation cancelled"
    }, e)
}

internal fun matchesEphemeralLease(chatId: String, key: String, runsOnly: Boolean = false) =
    key.startsWith("$chatId:") || (!runsOnly && key == chatId)

/** One process-wide host. Tab state and WebViews are confined to Main. */
internal class Browser private constructor(app: Context) : WebBrowserBackend {
    companion object {
        private var instance: Browser? = null
        @Synchronized fun get(context: Context) = instance ?: Browser(context.applicationContext).also { instance = it }
    }

    private val main = Dispatchers.Main.immediate
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val host = WebHost(app)
    val isSupported get() = host.isMultiProfileSupported
    private val display = WebDisplay(app)
    private val live = linkedMapOf<String, Tab>()
    private val history = linkedMapOf<String, Pair<BrowserOwner, BrowserTabSummary>>()
    private val leases = mutableMapOf<String, String>()
    private val lifecycle = Mutex()
    private val summaries = MutableStateFlow<List<BrowserTabSummary>>(emptyList())
    val tabs = summaries.asStateFlow()
    private var clearing = false
    private var idleSweeper: Job? = null

    private fun ensureIdleSweeper() {
        if (idleSweeper?.isActive == true || live.isEmpty()) return
        idleSweeper = scope.launch {
            while (live.isNotEmpty()) {
                delay(5 * 60_000L)
                val cutoff = System.nanoTime() - 20L * 60 * 1_000_000_000L
                live.values.filter {
                    it.used < cutoff && canEvict(it.ownerControl, it.lock.isLocked, it.work, it.attachedToUi)
                }.toList().forEach { dispose(it, "Closed after 20 min idle") }
            }
            idleSweeper = null
        }
    }

    private fun publish() {
        summaries.value = live.values.map { it.info } + history.values.map { it.second }.filter { it.crashed }
    }

    private inner class Tab(val owner: BrowserOwner, val profile: String, val bootstrap: String?, openerId: String?) : WebHost.Client {
        val id = UUID.randomUUID().toString()
        val lock = Mutex()
        var info = BrowserTabSummary(id, owner.chatId, ephemeral = profile != PERSISTENT_PROFILE, openerId = openerId)
        var used = System.nanoTime()
        lateinit var view: WebView
        var connection: CdpConnection? = null
        var page: WebPage? = null
        var targetId: String? = null
        var work: Job? = null
        var attachedContainer: ViewGroup? = null
        val attachedToUi get() = attachedContainer != null
        override val isAttachedToActivity get() = attachedToUi && view.isAttachedToWindow && view.parent === attachedContainer
        override val ownerControl get() = info.ownerControl
        override var ownerChrome: WebChromeClient? = null

        fun summary(): JSONObject {
            update(view.url, view.title, info.loading)
            return info.toJson(redactForAgent = true)
        }

        override fun update(url: String?, title: String?, loading: Boolean, error: String?) {
            if (live[id] !== this) return
            info = info.copy(url = url ?: info.url, title = title ?: info.title, loading = loading,
                canGoBack = view.canGoBack(), canGoForward = view.canGoForward(),
                error = if (loading) null else error ?: info.error)
            publish()
        }

        override fun popup(): WebView? {
            if (clearing || live.size >= MAX_TABS || live[id] !== this) return null
            if (live.values.count { it.info.openerId == id } >= 2) return null
            val popup = runCatching { create(owner, profile, openerId = id) }.getOrNull() ?: return null
            if (ownerControl) popup.control(true)
            scope.launch {
                yield() // Let WebViewTransport install the new WebContents first.
                try {
                    popup.lock.withLock { popup.connect(null) }
                } catch (_: Exception) {
                    if (!popup.ownerControl) popup.close(false)
                }
            }
            return popup.view
        }

        override fun close(crashed: Boolean) = dispose(this, if (crashed) "Renderer crashed" else null, crashed)

        fun control(enabled: Boolean, reason: String? = null) {
            info = info.copy(ownerControl = enabled, handoffReason = reason)
            publish()
        }

        suspend fun <T> operate(block: suspend () -> T) = lock.withLock {
            check(live[id] === this) { "Tab closed" }
            check(!ownerControl) { "Owner took control of tab $id" }
            used = System.nanoTime()
            browserOperation(id, { ownerControl }, { live[id] === this }) {
                work = coroutineContext.job
                try { block() } finally { work = null }
            }
        }

        private fun disconnected() {
            connection = null
            page = null
            targetId = null
        }

        suspend fun connect(bootstrap: String?): WebPage {
            if (connection?.isOpen == true) return checkNotNull(page)
            disconnected()
            val marker = "__helm_" + UUID.randomUUID().toString().replace("-", "")
            val transport = LocalSocketCdpTransport
            withTimeout(10_000) {
                while (page == null) {
                    check(live[id] === this@Tab)
                    if (bootstrap == null) view.evaluateJavascript("globalThis.$marker = true", null)
                    val candidates = try {
                        withContext(Dispatchers.IO) { CdpHttp.listPageTargets(transport) }
                    } catch (_: IOException) { emptyList() }
                    for (target in candidates) {
                        if (bootstrap != null && target.url != bootstrap || live.values.any { it.targetId == target.id }) continue
                        var candidate: CdpConnection? = null
                        try {
                            val sink = java.util.concurrent.atomic.AtomicReference<WebPage>()
                            withContext(Dispatchers.IO) {
                                candidate = CdpConnection(transport, target.wsPath, onClosed = {
                                    scope.launch {
                                        if (page != null && page === sink.get()) disconnected()
                                    }
                                }) { name, params ->
                                    sink.get()?.event(name, params)
                                }
                            }
                            val socket = checkNotNull(candidate)
                            val attached = withContext(Dispatchers.Default) {
                                if (bootstrap == null) {
                                    val result = socket.call("Runtime.evaluate", json("expression" to "globalThis.$marker === true"))
                                    if (!result.getJSONObject("result").optBoolean("value")) return@withContext null
                                }
                                val attached = WebPage(socket)
                                sink.set(attached)
                                socket.call("Page.enable")
                                attached.frameTree()
                                attached
                            } ?: continue
                            if (!socket.isOpen) continue
                            check(live[id] === this@Tab)
                            targetId = target.id
                            connection = socket
                            page = attached
                            break
                        } catch (_: IOException) {
                            // A target can vanish between discovery and upgrade.
                        } finally {
                            if (candidate !== connection) candidate?.let { scope.launch(Dispatchers.IO) { it.close() } }
                        }
                    }
                    if (page == null) delay(60)
                }
            }
            return checkNotNull(page) { "CDP closed" }
        }
    }

    private fun create(owner: BrowserOwner, profile: String, bootstrap: String? = null, openerId: String? = null): Tab {
        check(live.size < MAX_TABS) { "Four browser tabs already open" }
        val tab = Tab(owner, profile, bootstrap, openerId)
        if (live.isEmpty()) WebView.setWebContentsDebuggingEnabled(true)
        try {
            tab.view = host.create(profile, tab, bootstrap)
            try {
                display.returnToHeadless(tab.view)
            } catch (e: Throwable) {
                display.detach(tab.view)
                tab.view.destroy()
                throw e
            }
            live[tab.id] = tab
            ensureIdleSweeper()
            publish()
            return tab
        } finally {
            if (live.isEmpty()) WebView.setWebContentsDebuggingEnabled(false)
        }
    }

    private fun dispose(tab: Tab, reason: String? = null, crashed: Boolean = false) {
        if (live.remove(tab.id) == null) return
        if (reason != null) {
            history[tab.id] = tab.owner to tab.info.copy(loading = false, crashed = crashed, error = reason)
            if (history.size > 32) history.remove(history.keys.first())
        }
        tab.attachedContainer = null
        tab.ownerChrome = null
        tab.work?.cancel()
        tab.connection?.let { scope.launch(Dispatchers.IO) { it.close() } }
        if (!tab.info.ephemeral) runCatching { host.flushCookies(tab.profile) }
        // A renderer exit is shared by multiple views. Always acknowledge each callback.
        runCatching { display.detach(tab.view) }
        runCatching { tab.view.destroy() }
        if (live.isEmpty()) {
            WebView.setWebContentsDebuggingEnabled(false)
            idleSweeper?.cancel()
            idleSweeper = null
        }
        publish()
        // Interactive guest profiles last only while the chat has guest tabs.
        if (tab.info.ephemeral && tab.owner.access == BrowserAccess.PERSISTENT)
            releaseGuestIfIdle(tab.owner.ownerKey)
    }

    private fun releaseGuestIfIdle(key: String) {
        scope.launch {
            lifecycle.withLock {
                val profile = leases[key] ?: return@withLock
                if (live.values.none { it.profile == profile }) {
                    leases.remove(key)
                    // Allocation also clears the profile before anyone can reuse it.
                    runCatching { host.clearProfileData(profile) }
                }
            }
        }
    }

    private suspend fun open(owner: BrowserOwner, args: JSONObject): Any {
        val urls = openUrls(args)
        val ephemeral = owner.access == BrowserAccess.EPHEMERAL || args.optBoolean("ephemeral")
        val batch = mutableListOf<Tab>()
        try {
            lifecycle.withLock {
                val needed = live.size + urls.size - MAX_TABS
                if (needed > 0) {
                    val idle = live.values.filter { canEvict(it.ownerControl, it.lock.isLocked, it.work, it.attachedToUi) }
                        .sortedBy { it.used }
                    check(idle.size >= needed) { "At most four browser tabs" }
                    idle.take(needed).forEach { dispose(it, "Evicted to open a new tab") }
                }
                val profile = if (!ephemeral) PERSISTENT_PROFILE else leases[owner.ownerKey] ?: run {
                    val name = EPHEMERAL_PROFILES.firstOrNull { it !in leases.values } ?: error("No free browser profiles")
                    host.clearProfileData(name)
                    currentCoroutineContext().ensureActive()
                    check(live.size + urls.size <= MAX_TABS) { "At most four browser tabs" }
                    leases[owner.ownerKey] = name
                    name
                }
                check(owner.accessCheck() == owner.access && !clearing) { "Browser access revoked" }
                // Reserve the entire batch before suspending for discovery or navigation.
                repeat(urls.size) { batch += create(owner, profile, "https://${UUID.randomUUID()}.invalid/") }
            }
            val results = openParallel(batch.zip(urls), onFailure = { (tab, url), e ->
                if (!args.has("urls")) throw e
                if (!tab.ownerControl) tab.close(false)
                json("url" to url, "error" to (e.message ?: "Unable to open tab"))
            }) { (tab, url) ->
                tab.operate {
                    val bootstrap = checkNotNull(tab.bootstrap)
                    tab.view.loadUrl(bootstrap)
                    val page = tab.connect(bootstrap)
                    withContext(Dispatchers.Default) { page.navigate(url) }
                    check(live[tab.id] === tab) { "Tab closed while opening" }
                    tab.view.clearHistory() // Hide the discovery page from back navigation.
                    tab.summary()
                }
            }
            return if (args.has("urls")) results else results.getJSONObject(0)
        } catch (e: Throwable) {
            batch.filterNot { it.ownerControl }.forEach { it.close(false) }
            if (batch.isEmpty() && ephemeral && owner.access == BrowserAccess.PERSISTENT)
                releaseGuestIfIdle(owner.ownerKey)
            throw e
        }
    }

    override suspend fun execute(owner: BrowserOwner, action: WebAction, args: JSONObject): Any = withContext(main) {
        check(owner.access != BrowserAccess.NONE && !clearing)
        if (action == WebAction.OPEN) return@withContext open(owner, args)
        if (action == WebAction.TABS) return@withContext JSONArray(
            live.values.filter { owner.canAccess(it.owner, it.info.ephemeral) }.map { it.info.toJson(redactForAgent = true) }
        )
        val id = args.getString("tab")
        val tab = live[id]?.takeIf { owner.canAccess(it.owner, it.info.ephemeral) } ?: run {
            val old = history[id]?.takeIf { owner.canAccess(it.first, it.second.ephemeral) }?.second
            if (old == null) error("Unknown browser tab")
            if (old.ownerControl) error("Owner-controlled tab closed")
            error("${old.error} — reopen ${old.url}")
        }
        tab.operate {
            if (action == WebAction.HANDOFF) {
                tab.work = null
                control(tab, true, args.optString("reason"))
                return@operate tab.info.toJson(redactForAgent = true)
            }
            if (action == WebAction.CLOSE) {
                tab.work = null
                tab.close(false)
                return@operate true
            }
            val page = tab.connect(null)
            withContext(Dispatchers.Default) {
                when (action) {
                    WebAction.GOTO -> { page.navigate(args.getString("url")); withContext(main) { tab.summary() } }
                    WebAction.SEE -> page.see(args)
                    WebAction.FIND -> page.find(args.get("query"), args)
                    WebAction.WAIT -> page.wait(args.get("query"), args.optDouble("seconds", 10.0))
                    WebAction.CLICK -> page.click(args.get("target"))
                    WebAction.TYPE -> page.type(args.get("target"), args.getString("text"), args.optBoolean("append"), args.optBoolean("enter"))
                    WebAction.KEY -> page.key(args.getString("key"))
                    WebAction.SCROLL -> page.scroll(args.getInt("dy"), args.opt("target"))
                    WebAction.EVAL -> page.eval(args.getString("expression"), args.opt("arg"), args.optBoolean("isFunction"),
                        args.optLong("timeoutMs", 10_000).coerceIn(1, 60_000))
                    WebAction.LOOK -> page.screenshot(args.optBoolean("fullPage"))
                }
            }
        }
    }

    private fun control(tab: Tab, enabled: Boolean, reason: String? = null) {
        val seen = mutableSetOf<String>()
        var root = tab
        while (seen.add(root.id)) root = root.info.openerId?.let(live::get) ?: break
        val group = ArrayDeque(listOf(root))
        val visited = mutableSetOf(root.id)
        while (group.isNotEmpty()) {
            val member = group.removeFirst()
            for (child in live.values) if (child.info.openerId == member.id && visited.add(child.id)) group += child
            member.control(enabled, reason)
            if (enabled) member.work?.cancel()
        }
    }

    suspend fun takeControl(tabId: String) = withContext(main) {
        val tab = live[tabId] ?: return@withContext
        control(tab, true)
    }

    suspend fun returnToAgent(tabId: String) = withContext(main) {
        val tab = live[tabId] ?: return@withContext
        control(tab, false)
        host.flushCookies(tab.profile)
    }

    private suspend fun fromUi(tabId: String, action: WebView.() -> Unit) = withContext(main) {
        val tab = live[tabId] ?: return@withContext
        if (!tab.ownerControl) control(tab, true)
        tab.view.action()
    }

    suspend fun navigateFromUi(tabId: String, url: String) = fromUi(tabId) { loadUrl(validateHttpUrl(url)) }
    suspend fun goBackFromUi(tabId: String) = fromUi(tabId) { if (canGoBack()) goBack() }
    suspend fun goForwardFromUi(tabId: String) = fromUi(tabId) { if (canGoForward()) goForward() }
    suspend fun reloadFromUi(tabId: String) = fromUi(tabId) { reload() }

    suspend fun attachToUi(tabId: String, activityContext: Context, container: ViewGroup,
                           ownerChrome: WebChromeClient? = null) = withContext(main) {
        val tab = live[tabId] ?: return@withContext
        tab.used = System.nanoTime()
        display.reparentToForeground(tab.view, activityContext, container)
        tab.attachedContainer = container
        tab.ownerChrome = ownerChrome
    }

    suspend fun detachFromUi(tabId: String, container: ViewGroup) = withContext(main) {
        live[tabId]?.takeIf { ownsContainer(it.attachedContainer, it.view.parent, container) }?.let {
            it.attachedContainer = null
            it.ownerChrome = null
            if (!it.info.ephemeral) runCatching { host.flushCookies(it.profile) }
            display.returnToHeadless(it.view)
        }
        Unit
    }

    suspend fun openInSavedBrowserFromUi(tabId: String): String = withContext(main) {
        val current = checkNotNull(live[tabId])
        check(!clearing && current.owner.access == BrowserAccess.PERSISTENT)
        val url = validateHttpUrl(current.view.url ?: current.info.url)
        val owner = current.owner.copy(ownerKey = current.owner.chatId)
        val result = open(owner, json("url" to url, "ephemeral" to false)) as JSONObject
        val replacement = live.getValue(result.getString("tab"))
        control(replacement, true)
        replacement.id
    }

    suspend fun reopenFromUi(tabId: String): String = withContext(main) {
        val (owner, old) = checkNotNull(history[tabId])
        check(old.crashed && !clearing)
        val result = open(owner, json("url" to validateHttpUrl(old.url), "ephemeral" to old.ephemeral)) as JSONObject
        val replacement = live.getValue(result.getString("tab"))
        if (old.ownerControl) control(replacement, true, old.handoffReason)
        history.remove(tabId)
        publish()
        replacement.id
    }

    suspend fun closeTab(tabId: String) = withContext(main) {
        live[tabId]?.close(false)
        history.remove(tabId)
        publish()
    }

    suspend fun closeTabsForChat(chatId: String) = withContext(main) {
        lifecycle.withLock {
            live.values.filter { it.owner.chatId == chatId }.forEach { it.close(false) }
            history.entries.removeAll { it.value.first.chatId == chatId }
            publish()
        }
    }

    suspend fun releaseEphemeralLeasesForChat(chatId: String, runsOnly: Boolean = false) = withContext(main + NonCancellable) {
        lifecycle.withLock {
            fun matches(key: String) = matchesEphemeralLease(chatId, key, runsOnly)
            val profiles = leases.filterKeys(::matches)
            live.values.filter { it.info.ephemeral && matches(it.owner.ownerKey) }.forEach { it.close(false) }
            history.entries.removeAll { matches(it.value.first.ownerKey) && it.value.second.ephemeral }
            leases.keys.removeAll(profiles.keys)
            publish()
            for (profile in profiles.values) runCatching { host.clearProfileData(profile) }
        }
    }

    suspend fun clearAllBrowserData() = withContext(main + NonCancellable) {
        lifecycle.withLock {
            clearing = true
            try {
                live.values.toList().forEach { it.close(false) }
                history.clear()
                leases.clear()
                publish()
                for (profile in EPHEMERAL_PROFILES + PERSISTENT_PROFILE) host.clearProfileData(profile)
            } finally {
                clearing = false
            }
        }
    }

    fun onTrimMemory() {
        scope.launch {
            live.values.filter { canEvict(it.ownerControl, it.lock.isLocked, it.work, it.attachedToUi) }
                .minByOrNull { it.used }?.let { dispose(it, "Evicted for low memory") }
        }
    }
}
