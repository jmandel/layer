package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.FeedFilter
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.ProfileState
import dev.mandel.layer.scroll.model.ThreadState
import dev.mandel.layer.scroll.model.XBridgeState
import dev.mandel.layer.scroll.model.mergeX
import dev.mandel.layer.scroll.model.withXContext
import dev.mandel.layer.scroll.net.XDomBatch
import dev.mandel.layer.scroll.net.XDomParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

internal class XStore(
    private val scope: CoroutineScope,
    private val hydrated: CompletableDeferred<Unit>,
    private val repo: ScrollRepository,
    private val parseDispatcher: CoroutineDispatcher,
    private val _statusMessage: MutableStateFlow<String?>,
    private val _thread: MutableStateFlow<ThreadState?>,
    private val _profile: MutableStateFlow<ProfileState?>,
    private val settleMs: Long = 4_500,
) {
    sealed interface XRouteTarget {
        val url: String
        data class Profile(val handle: String) : XRouteTarget {
            override val url get() = "https://x.com/$handle"
        }
        data class Thread(val statusId: String, override val url: String) : XRouteTarget
    }

    private class Route(val target: XRouteTarget, val generation: Int) {
        @Volatile var batches = 0
        @Volatile var posts = 0
        var settle: Job? = null
        var finished = false
    }

    @Volatile private var route: Route? = null
    val activeXRouteTarget get() = route?.target
    val activeXRouteGen get() = route?.generation ?: 0
    val routeBatches get() = route?.batches ?: 0
    val routePosts get() = route?.posts ?: 0
    private val routeParser = parseDispatcher.limitedParallelism(1)

    fun bind(target: XRouteTarget, open: ((String) -> Int)?) {
        val gen = open?.invoke(target.url) ?: (activeXRouteGen + 1)
        install(target, gen)
    }

    // One source of truth for deferred navigation and activity recreation. Closing or
    // replacing a pane before Chromium attaches must not resurrect an old URL.
    fun attachRoute(open: (String) -> Int) {
        activeXRouteTarget?.let { bind(it, open) }
    }

    @Synchronized
    private fun install(target: XRouteTarget, gen: Int) {
        unbind()
        val next = Route(target, gen)
        route = next
        loading(next, true)
        // Also bound a stalled document that never produces onPageFinished.
        scheduleSettle(next, 20_000)
    }

    @Synchronized
    fun unbind() {
        route?.settle?.cancel()
        route = null
    }

    private fun loading(current: Route, busy: Boolean) {
        when (val target = current.target) {
            is XRouteTarget.Thread -> _thread.update {
                if (route === current && it?.focus?.network == Network.X && it.focus.nativeId == target.statusId)
                    it.copy(loading = busy) else it
            }
            is XRouteTarget.Profile -> _profile.update {
                if (route === current && it?.profile?.network == Network.X &&
                    it.profile.handle.equals(target.handle, true)) it.copy(loading = busy) else it
            }
        }
    }

    private fun scheduleSettle(current: Route, ms: Long) {
        current.settle?.cancel()
        current.settle = scope.launch {
            delay(ms)
            synchronized(this@XStore) {
                if (route === current) loading(current, false)
            }
        }
    }

    private val _xState = MutableStateFlow(XBridgeState.SIGNED_OUT)
    val xState: StateFlow<XBridgeState> = _xState.asStateFlow()

    private val _xLoadingMore = MutableStateFlow(false)
    val xLoadingMore: StateFlow<Boolean> = _xLoadingMore.asStateFlow()

    private val _xDriftWarning = MutableStateFlow(false)
    val xDriftWarning: StateFlow<Boolean> = _xDriftWarning.asStateFlow()

    private val _xOverlayOpen = MutableStateFlow(false)
    val xOverlayOpen: StateFlow<Boolean> = _xOverlayOpen.asStateFlow()

    private val _xOverlayRoute = MutableStateFlow(false)
    val xOverlayRoute: StateFlow<Boolean> = _xOverlayRoute.asStateFlow()

    private val _xOverlayTitle = MutableStateFlow("X")
    val xOverlayTitle: StateFlow<String> = _xOverlayTitle.asStateFlow()

    companion object {
        private val X_STATUS_ID_REGEX = Regex("""/status/(\d+)""")
        private val X_RESERVED_ROOTS = setOf(
            "home",
            "explore",
            "notifications",
            "messages",
            "search",
            "settings",
            "compose",
            "i",
            "login",
            "account",
        )

        internal fun extractXStatusId(path: String): String? =
            X_STATUS_ID_REGEX.find(path)?.groupValues?.getOrNull(1)

        internal fun extractXProfileHandle(path: String): String? {
            if (X_STATUS_ID_REGEX.containsMatchIn(path)) return null
            val first = path.trim().removePrefix("/").substringBefore('/').substringBefore('?')
            if (first.isBlank() || first.lowercase() in X_RESERVED_ROOTS) return null
            return first
        }

    }

    fun showXOverlay(title: String, useRoute: Boolean = false) {
        _xOverlayTitle.value = title
        _xOverlayRoute.value = useRoute
        _xOverlayOpen.value = true
    }

    fun hideXOverlay() {
        _xOverlayOpen.value = false
    }

    fun onXSessionDetected(signedIn: Boolean) {
        if (!signedIn) {
            _xState.value = XBridgeState.SIGNED_OUT
        } else if (_xState.value == XBridgeState.SIGNED_OUT) {
            _xState.value = XBridgeState.READY
            route?.takeIf { it.generation < 0 }?.let { loading(it, true) }
        }
    }

    fun onXHomePageLoading(loading: Boolean) {
        if (loading && _xState.value != XBridgeState.SIGNED_OUT) {
            _xState.value = XBridgeState.SYNCING
        } else if (!loading && _xState.value == XBridgeState.SYNCING) {
            _xState.value = XBridgeState.READY
        }
    }

    @Synchronized
    fun onXRoutePageLoading(gen: Int, loading: Boolean) {
        val current = route?.takeIf { it.generation == gen } ?: return
        // Only the first shell finish starts the grace period. SPA history events and
        // focus-only DOM updates must not shorten or perpetually extend it.
        if (!loading && !current.finished) {
            current.finished = true
            scheduleSettle(current, settleMs)
        }
    }

    fun onXHomePumpState(pumping: Boolean, yieldedNew: Boolean, manual: Boolean) {
        _xLoadingMore.value = pumping
        if (!pumping && manual && !yieldedNew) {
            _statusMessage.value = "No older X posts loaded right now"
        }
    }

    /** Parses home timeline DOM batches off the main thread before merging into the repository. */
    fun onXHomeRawBatch(raw: String, onNewPosts: (Int) -> Unit = {}) {
        scope.launch(parseDispatcher) {
            val batch = XDomParser.parseBatch(raw)
            handleXHomeBatch(batch, onNewPosts)
        }
    }

    /** Parses route (thread/profile) DOM batches off the main thread — never touches the home DB. */
    fun onXRouteRawBatch(gen: Int, raw: String) {
        val current = route?.takeIf { it.generation == gen } ?: return
        // Preserve delivery order even when a large GraphQL module precedes a tiny DOM delta.
        scope.launch(routeParser) {
            if (route !== current) return@launch
            val batch = XDomParser.parseBatch(raw)
            if (route !== current) return@launch
            current.batches++
            current.posts += batch.posts.size
            if (batch.loggedOut) {
                _xState.value = XBridgeState.SIGNED_OUT
                loading(current, false)
                return@launch
            }
            applyXRouteBatch(batch, current)
        }
    }

    private fun handleXHomeBatch(batch: XDomBatch, onNewPosts: (Int) -> Unit) {
        if (batch.loggedOut) {
            _xState.value = XBridgeState.SIGNED_OUT
            _xLoadingMore.value = false
            return
        }
        if (batch.parseMisses >= 5 && batch.posts.isEmpty()) {
            _xDriftWarning.value = true
        } else if (batch.posts.isNotEmpty()) {
            _xDriftWarning.value = false
            _xState.value = XBridgeState.READY
            scope.launch {
                hydrated.await()
                val inserted = repo.upsertPosts(batch.posts)
                if (inserted > 0) onNewPosts(inserted)
            }
        }
    }

    private fun applyXRouteBatch(batch: XDomBatch, current: Route) {
        when (val target = current.target) {
            is XRouteTarget.Profile -> {
                val curProfile = _profile.value ?: return
                if (curProfile.profile.network != Network.X) return
                if (curProfile.profile.handle.isNotBlank() &&
                    !curProfile.profile.handle.equals(target.handle, ignoreCase = true)
                ) {
                    return
                }
                if (batch.path.isNotBlank()) {
                    val pathHandle = extractXProfileHandle(batch.path) ?: return
                    if (target.handle.isNotBlank() && !pathHandle.equals(target.handle, ignoreCase = true)) {
                        return
                    }
                }
                val nextProf = batch.profile?.takeIf {
                    it.handle.equals(curProfile.profile.handle, ignoreCase = true) || curProfile.profile.handle.isBlank()
                } ?: curProfile.profile
                val mergedPosts = if (batch.posts.isNotEmpty()) {
                    val map = LinkedHashMap<String, Post>()
                    for (p in curProfile.posts) map[p.postKey] = p
                    for (p in batch.posts) map[p.postKey] = p.withXContext(map[p.postKey])
                    map.values.sortedByDescending { it.sortAtMs }
                } else curProfile.posts
                if (route !== current) return
                _profile.compareAndSet(curProfile, curProfile.copy(
                    profile = nextProf,
                    posts = mergedPosts,
                    loading = curProfile.loading && batch.posts.isEmpty(),
                    loadingMore = false,
                ))
            }

            is XRouteTarget.Thread -> {
                val curThread = _thread.value ?: return
                val focus = curThread.focus ?: return
                if (focus.network != Network.X || focus.nativeId != target.statusId) return
                if (batch.posts.isEmpty()) return

                // R4: Bind thread batches strictly to the open status route so profile/other-thread posts can never leak in.
                if (batch.path.isNotBlank()) {
                    val pathStatusId = extractXStatusId(batch.path)
                    if (pathStatusId != target.statusId) return
                } else if (batch.posts.none { it.nativeId == target.statusId }) {
                    return
                }

                _thread.update {
                    if (it?.focusKey == curThread.focusKey && route === current)
                        it.mergeX(batch.posts) else it
                }
            }
        }
    }

    fun clearXCache() {
        _xState.value = XBridgeState.SIGNED_OUT
        _xDriftWarning.value = false
        _xOverlayOpen.value = false
        unbind()
        if (_thread.value?.focus?.network == Network.X) _thread.value = null
        if (_profile.value?.profile?.network == Network.X) _profile.value = null
        scope.launch {
            hydrated.await()
            repo.clearFeedGaps(Network.X)
            repo.clearReadingAnchor(FeedFilter.X.name)
            repo.clearNetworkPosts(Network.X)
        }
    }

}
