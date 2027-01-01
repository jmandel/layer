package dev.mandel.layer.helm.web

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

internal data class BrowserTabSummary(
    val id: String, val chatId: String, val url: String = "", val title: String = "",
    val loading: Boolean = true, val error: String? = null, val crashed: Boolean = false,
    val ownerControl: Boolean = false, val handoffReason: String? = null,
    val ephemeral: Boolean = false, val openerId: String? = null,
    val canGoBack: Boolean = false, val canGoForward: Boolean = false,
    val usedAt: Long = System.currentTimeMillis(),
    /** Remembered, with no page in memory. It loads again when someone needs it. */
    val asleep: Boolean = false,
    val viewedAt: Long = 0, val handoffAt: Long = 0, val reviewAt: Long = 0,
    /** The owner has it only while it's on screen. It goes back to Helm by itself. */
    val onLoan: Boolean = false,
    /** A card brought it back, without what was typed in it. */
    val reopened: Boolean = false,
    val position: Int = 0,
) {
    val hostOrTitle: String
        get() = runCatching { URI(url).host }.getOrNull() ?: title.ifBlank { "New tab" }

    /** The owner has it until they give it back. */
    val taken get() = ownerControl && !onLoan
    /** Helm asked for a look at it, and what's filled in there hasn't been seen. */
    val awaitsReview get() = reviewAt > viewedAt

    fun toJson(redactForAgent: Boolean = false) = json("tab" to id, "loading" to loading,
        "ephemeral" to ephemeral, "openerId" to (openerId ?: JSONObject.NULL),
        "ownerControl" to ownerControl, "handoffReason" to handoffReason).apply {
        if (asleep) put("asleep", true)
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

internal fun canEvict(ownerControl: Boolean, locked: Boolean, work: Job?, attachedToUi: Boolean, opening: Boolean = false,
                      watched: Boolean = false) =
    !ownerControl && !locked && work == null && !attachedToUi && !opening && !watched

internal suspend fun <T> openBatch(
    items: List<Pair<T, String>>,
    multiUrl: Boolean,
    permits: Semaphore,
    isOwnerControlled: (T) -> Boolean,
    closeTab: (T) -> Unit,
    releaseReservation: (T) -> Unit,
    openOne: suspend (T, String) -> JSONObject,
): JSONArray {
    val unfinished = items.map { it.first }.toMutableSet()
    return try {
        openParallel(items, onFailure = { (tab, url), e ->
            if (!multiUrl) throw e
            if (!isOwnerControlled(tab)) closeTab(tab)
            unfinished.remove(tab)
            json("url" to url, "error" to (e.message ?: "Unable to open tab"))
        }) { (tab, url) ->
            permits.withPermit {
                val summary = openOne(tab, url)
                unfinished.remove(tab)
                summary
            }
        }
    } catch (e: Throwable) {
        unfinished.filterNot(isOwnerControlled).forEach(closeTab)
        throw e
    } finally {
        items.forEach { (tab, _) -> releaseReservation(tab) }
    }
}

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

internal fun orphanProfiles(names: Collection<String>, leased: Collection<String>) =
    names.filter { it.startsWith(EPHEMERAL_PREFIX) && it !in leased }

internal fun canOpenPopup(opener: BrowserTabSummary, tabs: Collection<BrowserTabSummary>): Boolean {
    val byId = tabs.associateBy { it.id }
    fun root(tab: BrowserTabSummary): String {
        var current = tab
        while (true) current = byId[current.openerId] ?: return current.id
    }
    val rootId = root(opener)
    return tabs.count { it.id != rootId && root(it) == rootId } < 2
}

/** One process-wide host. Tab state and WebViews are confined to Main. */
internal class Browser private constructor(app: Context) : WebBrowserBackend, CdpWatchSource {
    companion object {
        private var instance: Browser? = null
        @Synchronized fun get(context: Context) = instance ?: Browser(context.applicationContext).also { instance = it }
    }

    private val main = Dispatchers.Main.immediate
    private val scope = CoroutineScope(SupervisorJob() + main)
    /** The one in front, for the views made while it's there. It's let go when it's destroyed. */
    @Volatile private var activity = WeakReference<Activity>(null)
    private val host = WebHost(app) { activity.get()?.takeUnless { it.isDestroyed } }
    val isSupported get() = host.isMultiProfileSupported
    private val display = WebDisplay(app)
    private val live = linkedMapOf<String, Tab>()
    private val history = linkedMapOf<String, Pair<BrowserOwner, BrowserTabSummary>>()
    private val leases = mutableMapOf<String, String>()
    private val lifecycle = Mutex()
    private var sweptOrphanProfiles = false
    private val openPermits = Semaphore(2)
    private val summaries = MutableStateFlow<List<BrowserTabSummary>>(emptyList())
    val tabs = summaries.asStateFlow()
    private var clearing = false
    private var idleSweeper: Job? = null
    /** Tabs of the saved browser that have no WebView now. */
    private val asleep = linkedMapOf<String, Pair<BrowserOwner, BrowserTabSummary>>()
    private var nextPosition = 0
    /** Where the event count of a tab without a page left off, so old cursors stay good when it wakes. */
    private val cdpSeqs = linkedMapOf<String, Long>()
    private val chosen = MutableStateFlow<Map<String, String>>(emptyMap())
    /** The tab showing in each chat whose browser is open. */
    val selected = chosen.asStateFlow()
    /** How many panes show each chat's browser. Two for a moment, while the screen is laid out anew. */
    private val panes = mutableMapOf<String, Int>()
    @Volatile private var store: BrowserTabStore? = null
    @Volatile private var loading: Job? = null
    /** What the store has. Null until it was read, and nothing is written before that. */
    private var saved: List<BrowserTabSummary>? = null

    fun foreground(front: Activity) { activity = WeakReference(front) }
    fun gone(front: Activity) { if (activity.get() === front) activity = WeakReference(null) }

    /** Brings back the tabs of the last time, asleep. */
    fun remember(kept: BrowserTabStore, access: (String) -> BrowserAccess) {
        store = kept
        loading = scope.launch {
            // Without them there's nothing to compare with, so what can't be read isn't written over.
            val rows = runCatching { withContext(Dispatchers.IO) { kept.load() } }.getOrElse {
                currentCoroutineContext().ensureActive()
                return@launch
            }
            for (row in rows) if (row.id !in live) asleep[row.id] =
                BrowserOwner(row.chatId, row.chatId, BrowserAccess.PERSISTENT) { access(row.chatId) } to row
            nextPosition = maxOf(nextPosition, (rows.maxOfOrNull { it.position } ?: -1) + 1)
            saved = rows
            publish()
        }
    }

    /** Waits until the tabs of the last time are known. */
    suspend fun remembered() { loading?.join() }

    private fun ensureIdleSweeper() {
        if (idleSweeper?.isActive == true || live.isEmpty()) return
        idleSweeper = scope.launch {
            while (live.isNotEmpty()) {
                delay(5 * 60_000L)
                val cutoff = System.nanoTime() - 20L * 60 * 1_000_000_000L
                live.values.filter {
                    it.used < cutoff && !it.info.awaitsReview && it.evictable
                }.toList().forEach { sleep(it, "Closed after 20 min idle") }
            }
            idleSweeper = null
        }
    }

    private fun publish() {
        summaries.value = (live.values.map { it.info } + asleep.values.map { it.second } +
            history.values.map { it.second }.filter { it.crashed }).sortedBy { it.position }
        val was = saved ?: return
        val now = summaries.value.filter { !it.ephemeral && it.url.isNotBlank() }.map { it.kept() }
        if (now == was) return
        saved = now
        store?.save(now)
    }

    /** Changes what's known of a tab, awake or asleep. */
    private fun amend(id: String, change: (BrowserTabSummary) -> BrowserTabSummary) {
        live[id]?.let { it.info = change(it.info); it.autofill() }
        asleep[id]?.let { (owner, info) -> asleep[id] = owner to change(info) }
    }

    private inner class Tab(val owner: BrowserOwner, val profile: String, val bootstrap: String?, openerId: String?,
                            kept: BrowserTabSummary?) : WebHost.Client {
        val id = kept?.id ?: UUID.randomUUID().toString()
        val lock = Mutex()
        var info = kept?.copy(asleep = false, loading = true, error = null, crashed = false)
            ?: BrowserTabSummary(id, owner.chatId, ephemeral = profile != PERSISTENT_PROFILE, openerId = openerId, position = nextPosition++)
        var used = System.nanoTime()
        lateinit var view: WebView
        var connection: CdpConnection? = null
        var page: WebPage? = null
        var targetId: String? = null
        var targetWsPath: String? = null
        var rawCdp: RawCdpSession? = null
        var nextCdpSeq = cdpSeqs.remove(id) ?: 1L
        val cdpWatches = mutableMapOf<String, CdpWatch>()
        /** Watches that need the page to keep running. They stay through the turn a match wakes. */
        val watchPins = mutableSetOf<String>()
        var work: Job? = null
        var opening = true
        private var parkJob: Job? = null
        var attachedContainer: ViewGroup? = null
        val attachedToUi get() = attachedContainer != null
        override val isAttachedToActivity get() = attachedToUi && view.isAttachedToWindow && view.parent === attachedContainer
        override val ownerControl get() = info.ownerControl
        override var ownerChrome: WebChromeClient? = null
        val evictable get() = canEvict(ownerControl, lock.isLocked, work, attachedToUi, opening, watchPins.isNotEmpty())

        fun cancelPark() {
            parkJob?.cancel()
            parkJob = null
        }

        private fun idleHeadless() = live[id] === this && !attachedToUi && work == null && !opening &&
            watchPins.isEmpty()

        fun schedulePark() {
            if (!idleHeadless()) return
            cancelPark()
            parkJob = scope.launch {
                delay(5_000) // Let click-triggered navigation settle between operations.
                parkJob = null
                if (idleHeadless()) display.park(view)
            }
        }

        fun finishOpening() {
            opening = false
            schedulePark()
        }

        fun summary(): JSONObject {
            update(view.url, view.title, info.loading)
            return info.toJson(redactForAgent = true)
        }

        /** Filling in is for the owner. While Helm has the page, the phone isn't to offer anything there. */
        fun autofill() {
            view.importantForAutofill = if (ownerControl) View.IMPORTANT_FOR_AUTOFILL_YES
                else View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }

        override fun update(url: String?, title: String?, loading: Boolean, error: String?) {
            if (live[id] !== this) return
            // The page it's found by isn't where it is.
            val starting = bootstrap != null && url == bootstrap
            info = info.copy(url = url?.takeUnless { starting } ?: info.url, title = title?.takeUnless { starting } ?: info.title, loading = loading,
                canGoBack = view.canGoBack(), canGoForward = view.canGoForward(),
                error = if (loading) null else error ?: info.error)
            publish()
        }

        override fun popup(): WebView? {
            if (clearing || live[id] !== this) return null
            if (!canOpenPopup(info, live.values.map { it.info })) return null
            val popup = runCatching { create(owner, profile, openerId = id) }.getOrNull() ?: return null
            if (ownerControl) {
                amend(popup.id) { it.copy(ownerControl = true, onLoan = info.onLoan) }
                publish()
            }
            scope.launch {
                yield() // Let WebViewTransport install the new WebContents first.
                try {
                    popup.lock.withLock { popup.connect(null) }
                } catch (_: Exception) {
                    if (!popup.ownerControl) popup.close(false)
                } finally {
                    popup.finishOpening()
                }
            }
            return popup.view
        }

        override fun close(crashed: Boolean) = dispose(this, if (crashed) "Renderer crashed" else null, crashed)

        /** Closed on purpose, by the owner or a program. */
        fun shut() = dispose(this, end = CdpWatchEnd.Closed)

        fun endWatches(end: CdpWatchEnd) {
            val ended = cdpWatches.values.toList()
            cdpWatches.clear()
            for (watch in ended) {
                watch.subscription.close()
                watch.onEnded(end)
            }
        }

        suspend fun <T> operate(block: suspend () -> T) = lock.withLock {
            check(live[id] === this) { "Tab closed" }
            check(!ownerControl) { "Owner took control of tab $id" }
            used = System.nanoTime()
            info = info.copy(usedAt = System.currentTimeMillis())
            publish()
            browserOperation(id, { ownerControl }, { live[id] === this }) {
                work = coroutineContext.job
                cancelPark()
                try {
                    display.wake(view)
                    block()
                } finally {
                    work = null
                    schedulePark()
                }
            }
        }

        fun closeRawCdp() {
            val existing = rawCdp ?: return
            rawCdp = null
            existing.retire()
            nextCdpSeq = maxOf(nextCdpSeq, existing.currentSeq)
            endWatches(CdpWatchEnd.Unavailable)
            scope.launch(Dispatchers.IO) { existing.close() }
        }

        private fun disconnected() {
            closeRawCdp()
            connection = null
            page = null
            targetId = null
            targetWsPath = null
        }

        suspend fun connectRaw(): RawCdpSession {
            connect(null)
            rawCdp?.takeIf { it.isOpen }?.let { return it }
            closeRawCdp()
            val wsPath = checkNotNull(targetWsPath) { "CDP target path unavailable" }
            val ref = java.util.concurrent.atomic.AtomicReference<RawCdpSession>()
            val socket = withContext(Dispatchers.IO) {
                CdpConnection(LocalSocketCdpTransport, wsPath, allEvents = true, onClosed = {
                    scope.launch {
                        val s = ref.get()
                        if (s != null && rawCdp === s) closeRawCdp()
                    }
                }) { name, params ->
                    ref.get()?.onEvent(name, params)
                }
            }
            val raw = RawCdpSession(socket, nextCdpSeq)
            ref.set(raw)
            check(live[id] === this@Tab && !ownerControl) { raw.close(); "Owner took control of tab $id" }
            rawCdp = raw
            return raw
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
                            targetWsPath = target.wsPath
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

    private class CdpWatch(val subscription: CdpSubscription, val onEnded: (CdpWatchEnd) -> Unit)

    /** With [kept], that tab again, and as much the owner's as it was before anything loads. */
    private fun create(owner: BrowserOwner, profile: String, bootstrap: String? = null, openerId: String? = null,
                       kept: BrowserTabSummary? = null): Tab {
        val tab = Tab(owner, profile, bootstrap, openerId, kept)
        if (live.isEmpty()) WebView.setWebContentsDebuggingEnabled(true)
        try {
            tab.view = host.create(profile, tab, bootstrap)
            tab.autofill()
            try {
                display.returnToHeadless(tab.view)
            } catch (e: Throwable) {
                display.detach(tab.view)
                tab.view.destroy()
                throw e
            }
            live[tab.id] = tab
            asleep.remove(tab.id)
            history.remove(tab.id)
            ensureIdleSweeper()
            publish()
            return tab
        } finally {
            if (live.isEmpty()) WebView.setWebContentsDebuggingEnabled(false)
        }
    }

    private fun dispose(tab: Tab, reason: String? = null, crashed: Boolean = false,
                        end: CdpWatchEnd = CdpWatchEnd.Unavailable) {
        if (live.remove(tab.id) == null) return
        tab.cancelPark()
        if (reason != null) {
            history[tab.id] = tab.owner to tab.info.copy(loading = false, crashed = crashed, error = reason,
                ownerControl = tab.info.taken, onLoan = false)
            if (history.size > 32) history.remove(history.keys.first())
        }
        tab.attachedContainer = null
        tab.ownerChrome = null
        tab.work?.cancel()
        tab.endWatches(end)
        tab.watchPins.clear()
        tab.closeRawCdp()
        if (tab.nextCdpSeq > 1) {
            cdpSeqs[tab.id] = tab.nextCdpSeq
            if (cdpSeqs.size > 64) cdpSeqs.remove(cdpSeqs.keys.first())
        }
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
        if (tab.info.ephemeral) releaseProfileIfIdle(tab.owner.ownerKey)
    }

    /** Lets the page go and keeps the tab. A guest's sign-ins end with its page, so it can only be closed, with [reason]. */
    private fun sleep(tab: Tab, reason: String, kept: BrowserTabSummary = tab.info) {
        if (tab.info.ephemeral || runCatching { validateHttpUrl(kept.url) }.isFailure) return dispose(tab, reason)
        asleep[tab.id] = tab.owner to kept.kept().copy(openerId = kept.openerId, reviewAt = kept.reviewAt)
        dispose(tab)
    }

    /** Loads a tab again for the owner. CDP can wait until Helm needs it. */
    private fun rise(owner: BrowserOwner, kept: BrowserTabSummary, profile: String): Tab {
        check(!clearing && owner.accessCheck() != BrowserAccess.NONE) { "Browser access revoked" }
        val url = validateHttpUrl(kept.url)
        val tab = create(owner, profile, kept = kept)
        tab.view.loadUrl(url)
        tab.finishOpening()
        return tab
    }

    /** Loads a sleeping tab again for [requester]. If that fails it sleeps on. */
    private suspend fun rouse(id: String, load: Boolean, requester: BrowserOwner) {
        val (tab, kept) = lifecycle.withLock {
            val (owner, kept) = asleep[id] ?: return
            val access = owner.accessCheck()
            check(!clearing && (access == BrowserAccess.PERSISTENT ||
                access != BrowserAccess.NONE && id == requester.watchedTab)) { "Browser access revoked" }
            create(owner, PERSISTENT_PROFILE, "https://${UUID.randomUUID()}.invalid/", kept = kept) to kept
        }
        try {
            tab.operate {
                val bootstrap = checkNotNull(tab.bootstrap)
                tab.view.loadUrl(bootstrap)
                val page = tab.connect(bootstrap)
                if (load) withContext(Dispatchers.Default) { page.navigate(kept.url) }
                tab.view.clearHistory()
            }
        } catch (e: Throwable) {
            if (live[id] === tab) {
                if (tab.ownerControl || tab.attachedToUi) tab.view.loadUrl(kept.url) else sleep(tab, "Couldn’t reopen", kept)
            }
            throw e
        } finally {
            tab.finishOpening()
        }
    }

    /** Under [lifecycle]. */
    private suspend fun profileFor(ephemeral: Boolean, key: String): String {
        if (!ephemeral) return PERSISTENT_PROFILE
        if (!sweptOrphanProfiles) {
            host.sweepOrphans(leases.values)
            sweptOrphanProfiles = true
        }
        return leases.getOrPut(key) { "$EPHEMERAL_PREFIX${UUID.randomUUID()}" }
    }

    private fun releaseProfileIfIdle(key: String) {
        scope.launch {
            lifecycle.withLock {
                val profile = leases[key] ?: return@withLock
                if (live.values.none { it.profile == profile }) {
                    leases.remove(key)
                    runCatching { host.deleteEphemeral(profile) }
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
                check(owner.accessCheck() == owner.access && !clearing) { "Browser access revoked" }
                val profile = profileFor(ephemeral, owner.ownerKey)
                // Reserve the entire batch before suspending for discovery or navigation, and protect
                // queued tabs from eviction until the batch finishes or cancels.
                try {
                    repeat(urls.size) {
                        val tab = create(owner, profile, "https://${UUID.randomUUID()}.invalid/")
                        batch += tab
                    }
                } catch (e: Throwable) {
                    batch.forEach { tab ->
                        if (tab.ownerControl) tab.finishOpening() else tab.close(false)
                    }
                    batch.clear()
                    throw e
                }
            }
            val results = openBatch(
                items = batch.zip(urls),
                multiUrl = args.has("urls"),
                permits = openPermits,
                isOwnerControlled = { it.ownerControl },
                closeTab = { it.close(false) },
                releaseReservation = { it.finishOpening() },
            ) { tab, url ->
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
            if (batch.isEmpty() && ephemeral)
                releaseProfileIfIdle(owner.ownerKey)
            throw e
        }
    }

    override suspend fun execute(owner: BrowserOwner, action: WebAction, args: JSONObject): Any = withContext(main) {
        check(owner.access != BrowserAccess.NONE && !clearing)
        if (action == WebAction.OPEN) return@withContext open(owner, args)
        if (action == WebAction.TABS) return@withContext JSONArray(
            (live.values.map { it.owner to it.info } + asleep.values)
                .filter { (original, info) -> owner.canAccess(original, info.ephemeral, info.id) }
                .map { it.second }.sortedBy { it.position }.map { it.toJson(redactForAgent = true) }
        )
        val id = args.getString("tab")
        asleep[id]?.takeIf { owner.canAccess(it.first, false, id) }?.let { (_, info) ->
            check(!info.ownerControl) { "Owner took control of tab $id" }
            when (action) {
                WebAction.CLOSE -> {
                    asleep.remove(id)
                    publish()
                    return@withContext true
                }
                WebAction.HANDOFF -> {
                    control(id, true, args.optString("reason"), handoff = true)
                    return@withContext asleep.getValue(id).second.toJson(redactForAgent = true)
                }
                // Where it was doesn't matter to a program that's going elsewhere.
                else -> rouse(id, load = action != WebAction.GOTO || !args.getString("url").startsWith("http", ignoreCase = true),
                    requester = owner)
            }
        }
        val tab = live[id]?.takeIf { owner.canAccess(it.owner, it.info.ephemeral, id) } ?: run {
            val old = history[id]?.takeIf { owner.canAccess(it.first, it.second.ephemeral, id) }?.second
            if (old == null) error("Unknown browser tab")
            if (old.ownerControl) error("Owner-controlled tab closed")
            error("${old.error} — reopen ${old.url}")
        }
        tab.operate {
            if (action == WebAction.HANDOFF) {
                tab.work = null
                control(id, true, args.optString("reason"), handoff = true)
                return@operate tab.info.toJson(redactForAgent = true)
            }
            if (action == WebAction.CLOSE) {
                tab.work = null
                tab.shut()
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
                    WebAction.CDP -> {
                        val raw = withContext(main) { tab.connectRaw() }
                        val method = args.getString("method").trim()
                        val params = args.optJSONObject("params") ?: JSONObject()
                        if (method == "Page.navigate") page.navigationStarted()
                        raw.call(method, params, args.optLong("timeoutMs", RawCdpSession.DEFAULT_TIMEOUT_MS),
                            args.optInt("maxBytes", RawCdpSession.DEFAULT_MAX_BYTES))
                    }
                    WebAction.CDP_EVENTS -> {
                        val raw = withContext(main) { tab.connectRaw() }
                        val methods = when (val rawMethods = args.opt("methods")) {
                            is JSONArray -> List(rawMethods.length()) { rawMethods.getString(it) }.filter { it.isNotBlank() }
                            is String -> listOf(rawMethods).filter { it.isNotBlank() }
                            else -> emptyList()
                        }
                        raw.events(
                            methods = methods,
                            since = args.optLong("since", 0L),
                            match = args.optString("match").ifEmpty { null },
                            seconds = args.optDouble("seconds", 0.0),
                            limit = args.optInt("limit", RawCdpSession.DEFAULT_EVENT_LIMIT),
                        )
                    }
                    WebAction.LOOK -> page.screenshot(args.optBoolean("fullPage"))
                }
            }
        }
    }

    // ---- browser-event watches ----

    override suspend fun hasOpenRawCdp(owner: BrowserOwner, tabId: String): Boolean = withContext(main) {
        live[tabId]?.takeIf { owner.canAccess(it.owner, it.info.ephemeral, tabId) && !it.ownerControl }?.rawCdp?.isOpen == true
    }

    override suspend fun tabLabel(tabId: String): String = withContext(main) {
        (live[tabId]?.info ?: asleep[tabId]?.second)?.hostOrTitle?.removePrefix("www.").orEmpty().take(80)
    }

    override suspend fun subscribeCdp(
        owner: BrowserOwner, tabId: String, watchId: String, since: Long, methods: List<String>, match: String?,
        onMatch: (CdpMatchEvent) -> Unit, onEnded: (CdpWatchEnd) -> Unit,
    ): CdpSubscription = withContext(main) {
        val tab = live[tabId]?.takeIf { owner.canAccess(it.owner, it.info.ephemeral, tabId) } ?: error("Unknown browser tab")
        check(!tab.ownerControl) { "Owner took control of tab $tabId" }
        // If the socket is closing now, its callback waits for Main and still finds this watch.
        val subscription = checkNotNull(tab.rawCdp) { "CDP session closed" }.subscribe(since, methods, match, onMatch)
        tab.cdpWatches[watchId] = CdpWatch(subscription, onEnded)
        pinWatch(tab, watchId)
        subscription
    }

    override fun unsubscribeCdp(tabId: String, watchId: String) {
        scope.launch { live[tabId]?.cdpWatches?.remove(watchId)?.subscription?.close() }
    }

    /** Keeps the page running with no one looking: no parking, sleep or eviction. */
    private fun pinWatch(tab: Tab, watchId: String) {
        tab.watchPins += watchId
        tab.cancelPark()
        if (!tab.attachedToUi) display.wake(tab.view)
    }

    override fun unpinWatch(tabId: String, watchId: String) {
        scope.launch {
            val tab = live[tabId] ?: return@launch
            if (!tab.watchPins.remove(watchId)) return@launch
            tab.used = System.nanoTime()
            tab.schedulePark()
        }
    }

    private fun openTabs() = live.values.map { it.info } + asleep.values.map { it.second }

    /** Hands over [id] with what belongs to it, and says whether Helm had asked the owner for any of it. */
    private fun control(id: String, enabled: Boolean, reason: String? = null, handoff: Boolean = false, loan: Boolean = false): Boolean {
        val open = openTabs()
        val group = controlGroup(open, id)
        val asked = open.any { it.id in group && it.handoffAt > 0 }
        val now = System.currentTimeMillis()
        for (member in group) {
            amend(member) {
                it.copy(ownerControl = enabled, onLoan = loan, handoffReason = reason?.ifBlank { null },
                    // Taking the page doesn't answer the request. Giving it back does.
                    handoffAt = if (!enabled) 0 else if (handoff && member == id) now else it.handoffAt)
            }
            if (enabled) live[member]?.let {
                it.endWatches(CdpWatchEnd.OwnerControl)
                it.watchPins.clear()
                it.work?.cancel()
                it.closeRawCdp()
            }
        }
        publish()
        return asked
    }

    suspend fun takeControl(tabId: String) = withContext(main) {
        control(tabId, true)
        Unit
    }

    /** True if that's the answer to a handoff. */
    suspend fun returnToAgent(tabId: String): Boolean = withContext(main) {
        val asked = control(tabId, false)
        live[tabId]?.let { tab -> runCatching { host.flushCookies(tab.profile) } }
        asked
    }

    private suspend fun fromUi(tabId: String, action: WebView.() -> Unit) = withContext(main) {
        val tab = live[tabId] ?: return@withContext
        if (!tab.ownerControl) control(tabId, true)
        tab.view.action()
    }

    // ---- what's on screen ----

    /** A tab of [owner]'s, for a card. */
    suspend fun find(owner: BrowserOwner, tabId: String): BrowserTabSummary? = withContext(main) {
        live[tabId]?.takeIf { owner.canAccess(it.owner, it.info.ephemeral, tabId) }?.info
            ?: asleep[tabId]?.takeIf { owner.canAccess(it.first, false, tabId) }?.second
    }

    /** What's in it stays until the owner has seen it. */
    suspend fun awaitReview(tabId: String) = withContext(main) {
        amend(tabId) { it.copy(reviewAt = System.currentTimeMillis()) }
        publish()
    }

    private fun viewed(tabId: String) {
        amend(tabId) { it.copy(viewedAt = System.currentTimeMillis()) }
        publish()
    }

    /** Shows [tabId] in the browser of [chatId], and loads it if it sleeps. */
    suspend fun select(chatId: String, tabId: String) = withContext(main) {
        chosen.update { it + (chatId to tabId) }
        viewed(tabId)
    }

    fun paneOpened(chatId: String) { panes[chatId] = (panes[chatId] ?: 0) + 1 }

    /** The page being shown stays. Only when there's none, or it's gone, is one picked from [tabIds]. */
    fun settle(chatId: String, tabIds: Collection<String>) {
        val current = chosen.value[chatId]
        if (current in tabIds) return viewed(checkNotNull(current))
        val picked = pickTab(tabs.value.filter { it.id in tabIds })
        chosen.update { if (picked == null) it - chatId else it + (chatId to picked) }
        if (picked != null) viewed(picked)
    }

    fun paneClosed(chatId: String) {
        val left = (panes[chatId] ?: 1) - 1
        if (left > 0) { panes[chatId] = left; return }
        panes.remove(chatId)
        scope.launch {
            delay(300) // Folding the phone closes it and opens it again.
            if (chatId in panes) return@launch
            chosen.value[chatId]?.let(::viewed)
            chosen.update { it - chatId }
            for (tab in openTabs()) if (tab.chatId == chatId && tab.reopened) amend(tab.id) { it.copy(reopened = false) }
            publish()
            returnLoans(chatId)
        }
    }

    /** What the owner was only looking at is Helm's again. */
    suspend fun returnLoans(chatId: String) = withContext(main) {
        for (tab in openTabs()) if (tab.onLoan && tab.chatId == chatId) {
            control(tab.id, false)
            live[tab.id]?.let { runCatching { host.flushCookies(it.profile) } }
        }
    }

    /** Wakes the tab on screen. */
    suspend fun wakeFromUi(tabId: String) = withContext(main) {
        lifecycle.withLock { asleep[tabId]?.let { (owner, kept) -> rise(owner, kept, PERSISTENT_PROFILE) } }
        Unit
    }

    /**
     * Shows a card's page: as it is, or loaded again under the same id. Unless Helm is [busy] with it or it's the owner's
     * already, they have it on loan. A crashed one waits for the owner to reopen it.
     */
    suspend fun openCard(card: TabCard, owner: BrowserOwner, busy: Boolean) = withContext(main) {
        val id = card.tabId
        lifecycle.withLock {
            val kept = asleep[id]
            if (kept != null) rise(kept.first, kept.second.copy(reopened = true), PERSISTENT_PROFILE)
            else if (id !in live && history[id]?.second?.crashed != true) {
                check(!clearing && owner.accessCheck() != BrowserAccess.NONE) { "Browser access revoked" }
                val guest = card.guest || owner.access == BrowserAccess.EPHEMERAL
                val profile = profileFor(guest, owner.ownerKey)
                rise(owner, BrowserTabSummary(id, card.chatId, card.url, card.title, ephemeral = guest, reopened = true,
                    position = nextPosition++), profile)
            }
            Unit
        }
        if (!busy && live[id]?.ownerControl == false) control(id, true, loan = true)
        select(card.chatId, id)
    }

    suspend fun navigateFromUi(tabId: String, url: String) = fromUi(tabId) { loadUrl(validateHttpUrl(url)) }
    suspend fun goBackFromUi(tabId: String) = fromUi(tabId) { if (canGoBack()) goBack() }
    suspend fun goForwardFromUi(tabId: String) = fromUi(tabId) { if (canGoForward()) goForward() }
    suspend fun reloadFromUi(tabId: String) = fromUi(tabId) { reload() }

    suspend fun attachToUi(tabId: String, activityContext: Context, container: ViewGroup,
                           ownerChrome: WebChromeClient? = null) = withContext(main) {
        val tab = live[tabId] ?: return@withContext
        tab.used = System.nanoTime()
        tab.cancelPark()
        display.reparentToForeground(tab.view, activityContext, container)
        tab.attachedContainer = container
        tab.ownerChrome = ownerChrome
    }

    suspend fun detachFromUi(tabId: String, container: ViewGroup) = withContext(main) {
        live[tabId]?.takeIf { ownsContainer(it.attachedContainer, it.view.parent, container) }?.let {
            it.attachedContainer = null
            it.ownerChrome = null
            it.used = System.nanoTime()
            if (!it.info.ephemeral) runCatching { host.flushCookies(it.profile) }
            display.returnToHeadless(it.view)
            it.schedulePark()
        }
        Unit
    }

    suspend fun openInSavedBrowserFromUi(tabId: String): String = withContext(main) {
        val current = checkNotNull(live[tabId])
        check(!clearing && current.owner.access == BrowserAccess.PERSISTENT)
        val url = validateHttpUrl(current.view.url ?: current.info.url)
        val owner = current.owner.copy(ownerKey = current.owner.chatId)
        val result = open(owner, json("url" to url, "ephemeral" to false)) as JSONObject
        val replacement = result.getString("tab")
        control(replacement, true)
        replacement
    }

    /** The same tab again, with whoever had it. */
    suspend fun reopenFromUi(tabId: String) = withContext(main) {
        lifecycle.withLock {
            val (owner, old) = checkNotNull(history[tabId])
            check(old.crashed && !clearing)
            rise(owner, old, profileFor(old.ephemeral, owner.ownerKey))
        }
        Unit
    }

    suspend fun closeTab(tabId: String) = closeTabs(listOf(tabId))

    suspend fun closeTabs(ids: Collection<String>) = withContext(main) {
        for (id in ids) {
            live[id]?.shut()
            asleep.remove(id)
            history.remove(id)
        }
        publish()
    }

    suspend fun closeTabsForChat(chatId: String) = withContext(main) {
        lifecycle.withLock {
            live.values.filter { it.owner.chatId == chatId }.forEach { it.shut() }
            asleep.entries.removeAll { it.value.first.chatId == chatId }
            history.entries.removeAll { it.value.first.chatId == chatId }
            publish()
        }
    }

    suspend fun releaseEphemeralLeasesForChat(chatId: String, runsOnly: Boolean = false) = withContext(main + NonCancellable) {
        lifecycle.withLock {
            fun matches(key: String) = matchesEphemeralLease(chatId, key, runsOnly)
            val profiles = leases.filterKeys(::matches)
            live.values.filter { it.info.ephemeral && matches(it.owner.ownerKey) }.forEach { it.shut() }
            history.entries.removeAll { matches(it.value.first.ownerKey) && it.value.second.ephemeral }
            leases.keys.removeAll(profiles.keys)
            publish()
            for (profile in profiles.values) runCatching { host.deleteEphemeral(profile) }
        }
    }

    suspend fun clearAllBrowserData() = withContext(main + NonCancellable) {
        remembered()
        lifecycle.withLock {
            clearing = true
            try {
                live.values.toList().forEach { it.shut() }
                asleep.clear()
                history.clear()
                leases.clear()
                chosen.value = emptyMap()
                publish()
                store?.let { kept -> withContext(Dispatchers.IO) { kept.clear() } }
                host.clearAllProfiles()
            } finally {
                clearing = false
            }
        }
    }

    fun onTrimMemory() {
        scope.launch {
            live.values.filter { it.evictable }
                // A form the owner hasn't seen yet goes last.
                .minWithOrNull(compareBy({ it.info.awaitsReview }, { it.used }))?.let { sleep(it, "Evicted for low memory") }
        }
    }
}
