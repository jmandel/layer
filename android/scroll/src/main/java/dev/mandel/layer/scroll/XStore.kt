package dev.mandel.layer.scroll

import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.FeedFilter
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.ProfileState
import dev.mandel.layer.scroll.model.ThreadState
import dev.mandel.layer.scroll.model.XBridgeState
import dev.mandel.layer.scroll.net.XDomBatch
import dev.mandel.layer.scroll.net.XDomParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class XStore(
    private val scope: CoroutineScope,
    private val hydrated: CompletableDeferred<Unit>,
    private val repo: ScrollRepository,
    private val parseDispatcher: CoroutineDispatcher,
    private val _statusMessage: MutableStateFlow<String?>,
    private val _thread: MutableStateFlow<ThreadState?>,
    private val _profile: MutableStateFlow<ProfileState?>,
) {
    sealed interface XRouteTarget {
        data class Profile(val handle: String) : XRouteTarget
        data class Thread(val statusId: String, val url: String) : XRouteTarget
    }
    @Volatile
    var activeXRouteGen = 0
    @Volatile
    var activeXRouteTarget: XRouteTarget? = null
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
        }
    }

    fun onXHomePageLoading(loading: Boolean) {
        if (loading && _xState.value != XBridgeState.SIGNED_OUT) {
            _xState.value = XBridgeState.SYNCING
        } else if (!loading && _xState.value == XBridgeState.SYNCING) {
            _xState.value = XBridgeState.READY
        }
    }

    fun onXRoutePageLoading(loading: Boolean) {
        if (!loading) {
            _thread.value?.let { t ->
                if (t.focus?.network == Network.X && t.loading) {
                    _thread.value = t.copy(loading = false)
                }
            }
            _profile.value?.let { p ->
                if (p.profile.network == Network.X && p.loading) {
                    _profile.value = p.copy(loading = false)
                }
            }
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
        val target = activeXRouteTarget ?: return
        if (gen != activeXRouteGen) return
        scope.launch(parseDispatcher) {
            val batch = XDomParser.parseBatch(raw)
            if (gen != activeXRouteGen || activeXRouteTarget != target) return@launch
            if (batch.loggedOut) {
                _xState.value = XBridgeState.SIGNED_OUT
                return@launch
            }
            applyXRouteBatch(batch, target)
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

    private fun applyXRouteBatch(batch: XDomBatch, target: XRouteTarget) {
        when (target) {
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
                    for (p in batch.posts) map[p.postKey] = p
                    map.values.sortedByDescending { it.sortAtMs }
                } else curProfile.posts
                _profile.value = curProfile.copy(
                    profile = nextProf,
                    posts = mergedPosts,
                    loading = false,
                    loadingMore = false,
                )
            }

            is XRouteTarget.Thread -> {
                val curThread = _thread.value ?: return
                val focus = curThread.focus ?: return
                if (focus.network != Network.X || focus.nativeId != target.statusId) return
                if (batch.profile != null || batch.posts.isEmpty()) return

                // R4: Bind thread batches strictly to the open status route so profile/other-thread posts can never leak in.
                if (batch.path.isNotBlank()) {
                    val pathStatusId = extractXStatusId(batch.path)
                    if (pathStatusId != target.statusId) return
                } else if (batch.posts.none { it.nativeId == target.statusId }) {
                    return
                }

                val focusId = focus.nativeId
                val focusIdx = batch.posts.indexOfFirst { it.nativeId == focusId }
                val existingParents = curThread.parents.associateBy { it.postKey }.toMutableMap()
                val existingReplies = curThread.replies.associateBy { it.postKey }.toMutableMap()
                var nextFocus = focus

                if (focusIdx >= 0) {
                    for (i in 0 until focusIdx) existingParents[batch.posts[i].postKey] = batch.posts[i]
                    nextFocus = batch.posts[focusIdx]
                    for (i in (focusIdx + 1) until batch.posts.size) {
                        val r = batch.posts[i]
                        if (r.postKey != curThread.focusKey && !existingParents.containsKey(r.postKey)) {
                            existingReplies[r.postKey] = r
                        }
                    }
                } else {
                    // Subsequent scrolled batch on the verified status page: treat new articles as additional replies.
                    for (p in batch.posts) {
                        if (p.postKey != curThread.focusKey && !existingParents.containsKey(p.postKey)) {
                            existingReplies[p.postKey] = p
                        }
                    }
                }
                _thread.value = curThread.copy(
                    parents = existingParents.values.toList(),
                    focus = nextFocus,
                    replies = existingReplies.values.toList(),
                    loading = false,
                )
            }
        }
    }

    fun clearXCache() {
        _xState.value = XBridgeState.SIGNED_OUT
        _xDriftWarning.value = false
        _xOverlayOpen.value = false
        activeXRouteGen++
        activeXRouteTarget = null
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
