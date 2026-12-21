package dev.mandel.layer.reed

import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.reed.ai.AiDescribeState
import dev.mandel.layer.reed.ai.ImageReaderEngine
import dev.mandel.layer.reed.db.ReedRepository
import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.AuthorProfile
import dev.mandel.layer.reed.model.BlueskySession
import dev.mandel.layer.reed.model.Counts
import dev.mandel.layer.reed.model.ImageInsight
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.ProfileState
import dev.mandel.layer.reed.model.ThreadState
import dev.mandel.layer.reed.model.XBridgeState
import dev.mandel.layer.reed.net.BlueskyClient
import dev.mandel.layer.reed.net.SessionStore
import dev.mandel.layer.reed.net.XDomBatch
import dev.mandel.layer.reed.net.XDomParser
import dev.mandel.layer.reed.sync.LayerSyncMode
import dev.mandel.layer.reed.sync.ReedLayerSync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Coordinates Reed's unified timeline across Bluesky (official ATProto API) and
 * X (dual passive WebView DOM observer: home timeline + route thread/profile),
 * local SQLite WAL cache, on-device OCR + Gemini Nano image understanding, and optional Layer sync.
 */
class ReedController(
    val repo: ReedRepository,
    private val bsky: BlueskyClient,
    private val layerSync: ReedLayerSync,
    private val imageReader: ImageReaderEngine? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hydrated = CompletableDeferred<Unit>()

    private var bskyRefreshJob: Job? = null
    private var bskyLoadMoreJob: Job? = null
    private var profileJob: Job? = null
    @Volatile
    private var activeXRouteGen = 0

    private val inFlightLikes = Collections.synchronizedSet(HashSet<String>())
    private val inFlightReposts = Collections.synchronizedSet(HashSet<String>())
    private val inFlightFollows = Collections.synchronizedSet(HashSet<String>())

    private val _bskySession = MutableStateFlow<BlueskySession?>(null)
    val bskySession: StateFlow<BlueskySession?> = _bskySession.asStateFlow()

    private val _bskyRefreshing = MutableStateFlow(false)
    val bskyRefreshing: StateFlow<Boolean> = _bskyRefreshing.asStateFlow()

    private val _bskyLoadingMore = MutableStateFlow(false)
    val bskyLoadingMore: StateFlow<Boolean> = _bskyLoadingMore.asStateFlow()

    private val _bskyCursor = MutableStateFlow<String?>(null)
    val bskyCursor: StateFlow<String?> = _bskyCursor.asStateFlow()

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

    private val _thread = MutableStateFlow<ThreadState?>(null)
    val thread: StateFlow<ThreadState?> = _thread.asStateFlow()

    private val _profile = MutableStateFlow<ProfileState?>(null)
    val profile: StateFlow<ProfileState?> = _profile.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _ocrInFlight = MutableStateFlow<Set<String>>(emptySet())
    val ocrInFlight: StateFlow<Set<String>> = _ocrInFlight.asStateFlow()

    private val _ocrErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val ocrErrors: StateFlow<Map<String, String>> = _ocrErrors.asStateFlow()

    private val _aiDescribeStates = MutableStateFlow<Map<String, AiDescribeState>>(emptyMap())
    val aiDescribeStates: StateFlow<Map<String, AiDescribeState>> = _aiDescribeStates.asStateFlow()

    private val _layerAiCaps = MutableStateFlow<Capabilities?>(null)
    val layerAiCaps: StateFlow<Capabilities?> = _layerAiCaps.asStateFlow()

    private val _selectedAiProfileId = MutableStateFlow<String?>(null) // null = auto (Layer local Gemma -> Gemini Nano)
    val selectedAiProfileId: StateFlow<String?> = _selectedAiProfileId.asStateFlow()

    private val _readerFontStep = MutableStateFlow(1)
    val readerFontStep: StateFlow<Int> = _readerFontStep.asStateFlow()

    private val ocrJobs = Collections.synchronizedMap(HashMap<String, Job>())
    private val aiJobs = Collections.synchronizedMap(HashMap<String, Job>())

    val posts: StateFlow<List<Post>> = repo.posts
    val saved: StateFlow<List<Post>> = repo.saved
    val savedKeys: StateFlow<Set<String>> = repo.savedKeys
    val caughtUpMs: StateFlow<Long> = repo.caughtUpMs
    val loaded: StateFlow<Boolean> = repo.loaded
    val imageInsights: StateFlow<Map<String, ImageInsight>> = repo.imageInsights
    val layerMode: StateFlow<LayerSyncMode> = layerSync.mode

    fun start() {
        scope.launch {
            repo.hydrate()
            _bskyCursor.value = repo.getMeta("bsky_cursor")
            _readerFontStep.value = repo.getMeta("reader_font_step")?.toIntOrNull()?.coerceIn(0, 3) ?: 1
            val session = bsky.hydrateSession()
            _bskySession.value = session
            hydrated.complete(Unit)
            if (session != null) {
                refreshBluesky()
            }
            layerSync.pullFromLayer()
        }
    }

    fun cycleReaderFontStep() {
        val next = (_readerFontStep.value + 1) % 4
        _readerFontStep.value = next
        scope.launch {
            hydrated.await()
            repo.setMeta("reader_font_step", next.toString())
        }
    }

    fun requestOcr(urls: List<String>, force: Boolean = false) {
        val engine = imageReader ?: return
        val targets = urls.filter { it.isNotBlank() }.distinct()
        if (targets.isEmpty()) return
        scope.launch {
            hydrated.await()
            for (url in targets) {
                if (!force && repo.getImageInsight(url)?.ocrText != null) continue
                if (ocrJobs[url]?.isActive == true) continue
                val job = scope.launch {
                    _ocrInFlight.update { it + url }
                    _ocrErrors.update { it - url }
                    try {
                        val res = engine.transcribeUrl(url)
                        res.onSuccess { text ->
                            repo.saveImageInsight(url = url, ocrText = text)
                        }.onFailure { err ->
                            val msg = err.message?.takeIf { it.isNotBlank() }
                                ?: "Text recognition unavailable right now"
                            _ocrErrors.update { it + (url to msg) }
                        }
                    } finally {
                        _ocrInFlight.update { it - url }
                        ocrJobs.remove(url)
                    }
                }
                ocrJobs[url] = job
                job.join()
            }
        }
    }

    fun refreshLayerAiCapabilities() {
        val engine = imageReader ?: return
        scope.launch {
            _layerAiCaps.value = engine.probeLayerCapabilities()
        }
    }

    fun selectAiProfile(profileId: String?) {
        // Never persist a cloud profile as sticky auto-selection across images (design §2 & §5).
        if (profileId == null || profileId == GEMINI_NANO_PROFILE_ID) {
            _selectedAiProfileId.value = profileId
            return
        }
        val match = _layerAiCaps.value?.profiles?.firstOrNull { it.id == profileId }
        if (match != null && match.local) {
            _selectedAiProfileId.value = profileId
        }
    }

    fun requestAiDescription(
        url: String,
        postContext: String? = null,
        allowDownload: Boolean = false,
        force: Boolean = false,
        explicitProfileId: String? = null,
    ) {
        val engine = imageReader ?: return
        if (url.isBlank()) return
        if (!force && explicitProfileId == null && !repo.getImageInsight(url)?.aiDescription.isNullOrBlank()) return
        if (force || explicitProfileId != null) {
            aiJobs.remove(url)?.cancel()
        } else if (aiJobs[url]?.isActive == true) {
            return
        }
        val job = scope.launch {
            hydrated.await()
            try {
                // If OCR is already running for this image, wait briefly so the vision model receives extracted text.
                ocrJobs[url]?.join()
                val ocrText = repo.getImageInsight(url)?.ocrText

                // Refresh Layer capabilities if not yet known (or when user explicitly switched).
                val caps = if (_layerAiCaps.value == null || explicitProfileId != null) {
                    engine.probeLayerCapabilities().also { _layerAiCaps.value = it }
                } else {
                    _layerAiCaps.value
                }

                val route = resolveAiRoute(
                    caps = caps,
                    selectedLocalProfileId = _selectedAiProfileId.value,
                    explicitProfileId = explicitProfileId,
                )

                val flow = if (route.profile != null) {
                    engine.describeViaLayer(
                        imageUrl = url,
                        profile = route.profile,
                        ocrText = ocrText,
                        postContext = postContext,
                        allowCloud = route.allowCloud,
                    )
                } else {
                    engine.describeUrl(
                        imageUrl = url,
                        ocrText = ocrText,
                        postContext = postContext,
                        allowDownload = allowDownload,
                    )
                }

                flow.collect { state ->
                    _aiDescribeStates.update { it + (url to state) }
                    if (state is AiDescribeState.Ready) {
                        repo.saveImageInsight(url = url, aiDescription = state.text)
                    }
                }
            } finally {
                aiJobs.remove(url)
            }
        }
        aiJobs[url] = job
    }

    fun cancelAiDescription(url: String) {
        aiJobs.remove(url)?.cancel()
        val prev = _aiDescribeStates.value[url]
        when {
            prev is AiDescribeState.Downloading && prev.backend != dev.mandel.layer.reed.ai.AiBackend.LAYER -> {
                _aiDescribeStates.update { it + (url to AiDescribeState.Downloadable(prev.backend)) }
            }
            prev is AiDescribeState.Downloadable && prev.backend != dev.mandel.layer.reed.ai.AiBackend.LAYER -> Unit
            prev is AiDescribeState.Ready -> Unit
            else -> {
                // For Layer inference or active generation cancellation, clear cleanly without resetting to Gemini Nano Downloadable.
                _aiDescribeStates.update { it - url }
            }
        }
    }

    internal data class ResolvedAiRoute(
        val profile: Profile?,
        val allowCloud: Boolean,
    )

    companion object {
        const val GEMINI_NANO_PROFILE_ID = "builtin:gemini-nano"

        /**
         * Resolves the AI profile for an image explanation request.
         *
         * - When [explicitProfileId] is null (automatic trigger on opening an image), selection
         *   MUST stay strictly on-device (`profile.local == true`, `allowCloud = false`) or fall
         *   back to standalone Gemini Nano (`profile == null`).
         * - Only an explicit user tap ([explicitProfileId] pointing to a cloud profile) may use
         *   `allowCloud = true`.
         */
        internal fun resolveAiRoute(
            caps: Capabilities?,
            selectedLocalProfileId: String?,
            explicitProfileId: String?,
        ): ResolvedAiRoute {
            if (explicitProfileId != null) {
                if (explicitProfileId == GEMINI_NANO_PROFILE_ID) {
                    return ResolvedAiRoute(profile = null, allowCloud = false)
                }
                val match = caps?.profiles?.firstOrNull { it.id == explicitProfileId }
                return if (match != null) {
                    ResolvedAiRoute(profile = match, allowCloud = !match.local)
                } else {
                    ResolvedAiRoute(profile = null, allowCloud = false)
                }
            }

            // Auto-selection: strictly local-only.
            if (selectedLocalProfileId == GEMINI_NANO_PROFILE_ID) {
                return ResolvedAiRoute(profile = null, allowCloud = false)
            }
            if (caps != null && caps.localGranted) {
                val preferredLocal = selectedLocalProfileId?.let { id ->
                    caps.profiles.firstOrNull { it.id == id && it.local }
                }
                val fallbackLocal = caps.profiles.firstOrNull { it.local }
                return ResolvedAiRoute(profile = preferredLocal ?: fallbackLocal, allowCloud = false)
            }
            return ResolvedAiRoute(profile = null, allowCloud = false)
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

    fun consumeStatus() {
        _statusMessage.value = null
    }

    fun loginBluesky(
        identifier: String,
        appPassword: String,
        pds: String = SessionStore.DEFAULT_PDS,
        onResult: (Result<BlueskySession>) -> Unit,
    ) {
        scope.launch {
            hydrated.await()
            val res = runCatching { bsky.login(identifier, appPassword, pds) }
            res.onSuccess { session ->
                _bskySession.value = session
                refreshBluesky()
            }
            withContext(Dispatchers.Main) { onResult(res) }
        }
    }

    fun logoutBluesky() {
        bskyRefreshJob?.cancel()
        bskyLoadMoreJob?.cancel()
        bskyRefreshJob = null
        bskyLoadMoreJob = null
        _bskyRefreshing.value = false
        _bskyLoadingMore.value = false
        bsky.logout()
        _bskySession.value = null
        _bskyCursor.value = null
        if (_profile.value?.profile?.network == Network.BLUESKY) {
            closeProfile()
        }
        scope.launch {
            hydrated.await()
            repo.setMeta("bsky_cursor", null)
            repo.clearNetworkPosts(Network.BLUESKY)
        }
    }

    fun refreshBluesky() {
        if (_bskySession.value == null || _bskyRefreshing.value) return
        _bskyRefreshing.value = true
        bskyRefreshJob = scope.launch {
            try {
                hydrated.await()
                if (_bskySession.value == null) return@launch
                val prevTop = repo.posts.value.firstOrNull()?.sortAtMs ?: 0L
                val page = bsky.getTimeline(cursor = null, limit = 50)
                if (_bskySession.value == null) return@launch
                val inserted = repo.upsertPosts(page.posts)
                _bskyCursor.value = page.cursor
                repo.setMeta("bsky_cursor", page.cursor)
                if (prevTop > 0L && inserted > 0) {
                    repo.setCaughtUpMs(prevTop)
                    layerSync.pushCaughtUp(prevTop)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _bskySession.value = bsky.currentSession()
                _statusMessage.value = e.message ?: "Bluesky refresh failed"
            } finally {
                _bskyRefreshing.value = false
            }
        }
    }

    fun loadMoreBluesky() {
        val cursor = _bskyCursor.value ?: return
        if (_bskySession.value == null || _bskyLoadingMore.value) return
        _bskyLoadingMore.value = true
        bskyLoadMoreJob = scope.launch {
            try {
                hydrated.await()
                if (_bskySession.value == null) return@launch
                val page = bsky.getTimeline(cursor = cursor, limit = 50)
                if (_bskySession.value == null) return@launch
                repo.upsertPosts(page.posts)
                _bskyCursor.value = page.cursor
                repo.setMeta("bsky_cursor", page.cursor)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _statusMessage.value = e.message ?: "Couldn't load older Bluesky posts"
            } finally {
                _bskyLoadingMore.value = false
            }
        }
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
        scope.launch(Dispatchers.Default) {
            val batch = XDomParser.parseBatch(raw)
            handleXHomeBatch(batch, onNewPosts)
        }
    }

    /** Parses route (thread/profile) DOM batches off the main thread — never touches the home DB. */
    fun onXRouteRawBatch(gen: Int, raw: String) {
        if (gen != activeXRouteGen) return
        scope.launch(Dispatchers.Default) {
            val batch = XDomParser.parseBatch(raw)
            if (gen != activeXRouteGen) return@launch
            if (batch.loggedOut) {
                _xState.value = XBridgeState.SIGNED_OUT
                return@launch
            }
            applyXRouteBatch(batch)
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
                val prevTop = repo.posts.value.firstOrNull()?.sortAtMs ?: 0L
                val inserted = repo.upsertPosts(batch.posts)
                if (inserted > 0) onNewPosts(inserted)
                if (prevTop > 0L && inserted > 0 && repo.caughtUpMs.value == 0L) {
                    repo.setCaughtUpMs(prevTop)
                    layerSync.pushCaughtUp(prevTop)
                }
            }
        }
    }

    private fun applyXRouteBatch(batch: XDomBatch) {
        val curProfile = _profile.value
        if (curProfile != null && curProfile.profile.network == Network.X) {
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
            return
        }

        val curThread = _thread.value
        if (curThread != null && curThread.focus?.network == Network.X && batch.posts.isNotEmpty()) {
            val focusId = curThread.focus.nativeId
            val focusIdx = batch.posts.indexOfFirst { it.nativeId == focusId }
            val existingParents = curThread.parents.associateBy { it.postKey }.toMutableMap()
            val existingReplies = curThread.replies.associateBy { it.postKey }.toMutableMap()
            var nextFocus = curThread.focus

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
                // Subsequent scrolled batch on a status page: treat new articles as additional replies.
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

    fun clearXCache() {
        _xState.value = XBridgeState.SIGNED_OUT
        _xDriftWarning.value = false
        _xOverlayOpen.value = false
        activeXRouteGen++
        if (_thread.value?.focus?.network == Network.X) _thread.value = null
        if (_profile.value?.profile?.network == Network.X) _profile.value = null
        scope.launch {
            hydrated.await()
            repo.clearNetworkPosts(Network.X)
        }
    }

    fun openThread(post: Post, openXRoute: ((String) -> Int)? = null) {
        // Seed Frame 0 immediately from the cached post (UX_MANIFESTO.md §2).
        _thread.value = ThreadState(
            focusKey = post.postKey,
            focus = post,
            loading = when (post.network) {
                Network.BLUESKY -> _bskySession.value != null
                Network.X -> _xState.value != XBridgeState.SIGNED_OUT
            },
        )
        if (post.network == Network.X) {
            if (openXRoute != null && post.url.isNotBlank()) {
                activeXRouteGen = openXRoute(post.url)
            }
            return
        }
        refreshOpenBlueskyThread(post)
    }

    private fun refreshOpenBlueskyThread(target: Post) {
        if (target.network != Network.BLUESKY || _bskySession.value == null) return
        val focusKey = _thread.value?.focusKey ?: target.postKey
        scope.launch {
            try {
                val parsed = bsky.getPostThread(target.nativeId)
                if (_thread.value?.focusKey == focusKey) {
                    _thread.value = ThreadState(
                        focusKey = focusKey,
                        parents = parsed.parents,
                        focus = parsed.focus ?: _thread.value?.focus ?: target,
                        replies = parsed.replies,
                        loading = false,
                    )
                }
            } catch (e: Exception) {
                if (_thread.value?.focusKey == focusKey) {
                    _thread.value = _thread.value?.copy(loading = false, error = e.message ?: "Couldn't load thread")
                }
            }
        }
    }

    fun closeThread(onCloseXRoute: (() -> Unit)? = null) {
        val wasX = _thread.value?.focus?.network == Network.X
        _thread.value = null
        if (wasX && _profile.value?.profile?.network != Network.X) {
            activeXRouteGen++
            onCloseXRoute?.invoke()
        }
    }

    fun openProfile(author: Author, openXRoute: ((String) -> Int)? = null) {
        val handle = author.handle.trim().removePrefix("@")
        val actor = author.id.ifBlank { handle }.trim().removePrefix("@")
        if (actor.isBlank()) return
        val key = "${author.network.wire}:$actor"
        val cachedPosts = repo.posts.value.filter {
            it.network == author.network &&
                (it.author.id.equals(author.id, ignoreCase = true) ||
                    it.author.handle.equals(handle, ignoreCase = true))
        }
        val selfDid = _bskySession.value?.did
        val seed = AuthorProfile(
            network = author.network,
            id = author.id.ifBlank { handle.lowercase() },
            handle = handle,
            name = author.name.ifBlank { handle },
            avatarUrl = author.avatarUrl,
        )
        _profile.value = ProfileState(
            actorKey = key,
            profile = seed,
            posts = cachedPosts,
            loading = when (author.network) {
                Network.BLUESKY -> _bskySession.value != null
                Network.X -> _xState.value != XBridgeState.SIGNED_OUT
            },
            isSelf = author.network == Network.BLUESKY && !selfDid.isNullOrBlank() && author.id == selfDid,
        )
        if (author.network == Network.X) {
            if (openXRoute != null && handle.isNotBlank()) {
                activeXRouteGen = openXRoute("https://x.com/$handle")
            }
            return
        }
        if (_bskySession.value == null) return
        profileJob?.cancel()
        profileJob = scope.launch {
            try {
                val prof = bsky.getProfile(actor)
                val feed = runCatching { bsky.getAuthorFeed(prof.id.ifBlank { actor }, cursor = null, limit = 30) }.getOrNull()
                if (_profile.value?.actorKey == key) {
                    _profile.value = ProfileState(
                        actorKey = key,
                        profile = prof,
                        posts = feed?.posts ?: cachedPosts,
                        cursor = feed?.cursor,
                        loading = false,
                        isSelf = prof.id == _bskySession.value?.did,
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (_profile.value?.actorKey == key) {
                    _profile.value = _profile.value?.copy(loading = false, error = e.message ?: "Couldn't load profile")
                }
            }
        }
    }

    fun openActorMention(network: Network, actorOrHandle: String, openXRoute: ((String) -> Int)? = null) {
        val clean = actorOrHandle.trim()
            .removePrefix("https://x.com/")
            .removePrefix("https://twitter.com/")
            .substringBefore('/')
            .substringBefore('?')
            .removePrefix("@")
        if (clean.isBlank()) return
        openProfile(
            Author(
                network = network,
                id = if (clean.startsWith("did:")) clean else clean.lowercase(),
                handle = if (clean.startsWith("did:")) "" else clean,
                name = clean,
            ),
            openXRoute = openXRoute,
        )
    }

    fun closeProfile(onCloseXRoute: (() -> Unit)? = null) {
        profileJob?.cancel()
        val wasX = _profile.value?.profile?.network == Network.X
        _profile.value = null
        if (wasX && _thread.value?.focus?.network != Network.X) {
            activeXRouteGen++
            onCloseXRoute?.invoke()
        }
    }

    fun loadMoreProfilePosts(onScrollXRoute: (() -> Unit)? = null) {
        val cur = _profile.value ?: return
        if (cur.profile.network == Network.X) {
            onScrollXRoute?.invoke()
            return
        }
        val cursor = cur.cursor ?: return
        if (cur.loadingMore || _bskySession.value == null) return
        val key = cur.actorKey
        _profile.value = cur.copy(loadingMore = true)
        scope.launch {
            try {
                val actor = cur.profile.id.ifBlank { cur.profile.handle }
                val page = bsky.getAuthorFeed(actor, cursor = cursor, limit = 30)
                val latest = _profile.value
                if (latest?.actorKey == key) {
                    val seen = latest.posts.mapTo(HashSet()) { it.postKey }
                    val merged = latest.posts + page.posts.filter { seen.add(it.postKey) }
                    _profile.value = latest.copy(posts = merged, cursor = page.cursor, loadingMore = false)
                }
            } catch (e: Exception) {
                val latest = _profile.value
                if (latest?.actorKey == key) {
                    _profile.value = latest.copy(loadingMore = false)
                }
                _statusMessage.value = e.message ?: "Couldn't load older posts"
            }
        }
    }

    fun toggleFollow() {
        val cur = _profile.value ?: return
        if (cur.profile.network != Network.BLUESKY || cur.isSelf || _bskySession.value == null) return
        val did = cur.profile.id.takeIf { it.startsWith("did:") } ?: return
        if (!inFlightFollows.add(did)) return
        val wasFollowing = cur.profile.isFollowing
        val prevUri = cur.profile.followUri
        val key = cur.actorKey

        _profile.value = cur.copy(
            followBusy = true,
            profile = cur.profile.copy(
                followUri = if (wasFollowing) null else "pending",
                followersCount = (cur.profile.followersCount + if (wasFollowing) -1 else 1).coerceAtLeast(0),
            ),
        )
        scope.launch {
            try {
                if (wasFollowing) {
                    prevUri?.let { bsky.unfollow(it) }
                    val latest = _profile.value
                    if (latest?.actorKey == key) {
                        _profile.value = latest.copy(
                            followBusy = false,
                            profile = latest.profile.copy(followUri = null),
                        )
                    }
                    _statusMessage.value = "Unfollowed @${cur.profile.handle}"
                } else {
                    val uri = bsky.follow(did)
                    val latest = _profile.value
                    if (latest?.actorKey == key) {
                        _profile.value = latest.copy(
                            followBusy = false,
                            profile = latest.profile.copy(followUri = uri),
                        )
                    }
                    _statusMessage.value = "Following @${cur.profile.handle}"
                }
            } catch (e: Exception) {
                val latest = _profile.value
                if (latest?.actorKey == key) {
                    _profile.value = latest.copy(
                        followBusy = false,
                        profile = latest.profile.copy(
                            followUri = prevUri,
                            followersCount = (latest.profile.followersCount + if (wasFollowing) 1 else -1).coerceAtLeast(0),
                        ),
                    )
                }
                _statusMessage.value = e.message ?: "Follow update failed"
            } finally {
                inFlightFollows.remove(did)
            }
        }
    }

    fun toggleSaved(post: Post) {
        scope.launch {
            hydrated.await()
            val nowSaved = repo.toggleSaved(post)
            layerSync.pushSaved(post, nowSaved)
            _statusMessage.value = if (nowSaved) "Saved to Reed" else "Removed from Saved"
            if (nowSaved) {
                val stillUrls = post.media.filter { !it.isVideo }.map { it.url }
                if (stillUrls.isNotEmpty()) requestOcr(stillUrls)
            }
        }
    }

    fun toggleLike(post: Post) {
        if (post.network != Network.BLUESKY || _bskySession.value == null) return
        val viewer = post.viewer ?: return
        if (!inFlightLikes.add(post.postKey)) return
        val wasLiked = viewer.isLiked
        val prevLikeUri = viewer.likeUri

        val patched = patchPostInMemory(post.postKey) { cur ->
            val v = cur.viewer ?: viewer
            val c = cur.counts ?: Counts()
            cur.copy(
                viewer = v.copy(likeUri = if (wasLiked) null else "pending"),
                counts = c.copy(likes = (c.likes + if (wasLiked) -1 else 1).coerceAtLeast(0)),
            )
        }
        scope.launch {
            try {
                patched?.let { repo.persistPost(it) }
                if (wasLiked) {
                    prevLikeUri?.let { bsky.unlike(it) }
                    val settled = patchPostInMemory(post.postKey) { cur ->
                        cur.copy(viewer = (cur.viewer ?: viewer).copy(likeUri = null))
                    }
                    settled?.let { repo.persistPost(it) }
                } else {
                    val uri = bsky.like(post)
                    val settled = patchPostInMemory(post.postKey) { cur ->
                        cur.copy(viewer = (cur.viewer ?: viewer).copy(likeUri = uri))
                    }
                    settled?.let { repo.persistPost(it) }
                }
            } catch (e: Exception) {
                val reverted = patchPostInMemory(post.postKey) { cur ->
                    val v = cur.viewer ?: viewer
                    val c = cur.counts ?: Counts()
                    cur.copy(
                        viewer = v.copy(likeUri = prevLikeUri),
                        counts = c.copy(likes = (c.likes + if (wasLiked) 1 else -1).coerceAtLeast(0)),
                    )
                }
                reverted?.let { repo.persistPost(it) }
                _statusMessage.value = e.message ?: "Like failed"
            } finally {
                inFlightLikes.remove(post.postKey)
            }
        }
    }

    fun toggleRepost(post: Post) {
        if (post.network != Network.BLUESKY || _bskySession.value == null) return
        val viewer = post.viewer ?: return
        if (!inFlightReposts.add(post.postKey)) return
        val wasReposted = viewer.isReposted
        val prevRepostUri = viewer.repostUri

        val patched = patchPostInMemory(post.postKey) { cur ->
            val v = cur.viewer ?: viewer
            val c = cur.counts ?: Counts()
            cur.copy(
                viewer = v.copy(repostUri = if (wasReposted) null else "pending"),
                counts = c.copy(reposts = (c.reposts + if (wasReposted) -1 else 1).coerceAtLeast(0)),
            )
        }
        scope.launch {
            try {
                patched?.let { repo.persistPost(it) }
                if (wasReposted) {
                    prevRepostUri?.let { bsky.unrepost(it) }
                    val settled = patchPostInMemory(post.postKey) { cur ->
                        cur.copy(viewer = (cur.viewer ?: viewer).copy(repostUri = null))
                    }
                    settled?.let { repo.persistPost(it) }
                } else {
                    val uri = bsky.repost(post)
                    val settled = patchPostInMemory(post.postKey) { cur ->
                        cur.copy(viewer = (cur.viewer ?: viewer).copy(repostUri = uri))
                    }
                    settled?.let { repo.persistPost(it) }
                }
            } catch (e: Exception) {
                val reverted = patchPostInMemory(post.postKey) { cur ->
                    val v = cur.viewer ?: viewer
                    val c = cur.counts ?: Counts()
                    cur.copy(
                        viewer = v.copy(repostUri = prevRepostUri),
                        counts = c.copy(reposts = (c.reposts + if (wasReposted) 1 else -1).coerceAtLeast(0)),
                    )
                }
                reverted?.let { repo.persistPost(it) }
                _statusMessage.value = e.message ?: "Repost failed"
            } finally {
                inFlightReposts.remove(post.postKey)
            }
        }
    }

    fun sendReply(parent: Post, text: String, onDone: (Result<Unit>) -> Unit) {
        if (parent.network != Network.BLUESKY || text.isBlank()) return
        scope.launch {
            val res = runCatching {
                bsky.reply(parent, text)
                val patched = patchPostInMemory(parent.postKey) { cur ->
                    val c = cur.counts ?: Counts()
                    cur.copy(counts = c.copy(replies = c.replies + 1))
                }
                patched?.let { repo.persistPost(it) }
                val openFocus = _thread.value?.focus
                if (openFocus != null && openFocus.network == Network.BLUESKY) {
                    refreshOpenBlueskyThread(openFocus)
                }
            }
            if (res.isSuccess) _statusMessage.value = "Reply sent"
            withContext(Dispatchers.Main) { onDone(res) }
        }
    }

    private fun patchPostInMemory(postKey: String, transform: (Post) -> Post): Post? {
        val updated = repo.transformPostInMemory(postKey, transform)
        val curThread = _thread.value
        if (curThread != null) {
            _thread.value = curThread.copy(
                parents = curThread.parents.map { if (it.postKey == postKey) (updated ?: transform(it)) else it },
                focus = curThread.focus?.let { if (it.postKey == postKey) (updated ?: transform(it)) else it },
                replies = curThread.replies.map { if (it.postKey == postKey) (updated ?: transform(it)) else it },
            )
        }
        val curProfile = _profile.value
        if (curProfile != null && curProfile.posts.any { it.postKey == postKey }) {
            _profile.value = curProfile.copy(
                posts = curProfile.posts.map { if (it.postKey == postKey) (updated ?: transform(it)) else it },
            )
        }
        return updated
    }
}
