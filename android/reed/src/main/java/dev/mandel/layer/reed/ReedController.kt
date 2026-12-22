package dev.mandel.layer.reed

import androidx.compose.runtime.Immutable
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.reed.ai.AiDescribeState
import dev.mandel.layer.reed.ai.ImageReaderEngine
import dev.mandel.layer.reed.db.ReedRepository
import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.AuthorProfile
import dev.mandel.layer.reed.model.BlueskySession
import dev.mandel.layer.reed.model.Counts
import dev.mandel.layer.reed.model.FeedFilter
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Persisted gap boundary when a refresh hit the page cap before bridging to a known post (R2). */
@Immutable
data class FeedGap(
    val afterPostId: String,
    val cursor: String,
    val source: Network = Network.BLUESKY,
)

/** Persisted per-tab reading position and high-water "Caught up" timestamp (R3). */
@Immutable
data class ReadingAnchor(
    val tabKey: String,
    val topPostId: String,
    val offsetPx: Int,
    val caughtUpMs: Long,
)

internal interface AiReaderBackend {
    suspend fun transcribeUrl(imageUrl: String): Result<String>
    suspend fun probeLayerCapabilities(): Capabilities?
    fun describeViaLayer(
        imageUrl: String,
        profile: Profile,
        ocrText: String?,
        postContext: String?,
        allowCloud: Boolean,
    ): Flow<AiDescribeState>
    fun describeUrl(
        imageUrl: String,
        ocrText: String?,
        postContext: String?,
        allowDownload: Boolean,
    ): Flow<AiDescribeState>
}

private class EngineAiReaderBackend(private val engine: ImageReaderEngine) : AiReaderBackend {
    override suspend fun transcribeUrl(imageUrl: String): Result<String> = engine.transcribeUrl(imageUrl)
    override suspend fun probeLayerCapabilities(): Capabilities? = engine.probeLayerCapabilities()
    override fun describeViaLayer(
        imageUrl: String,
        profile: Profile,
        ocrText: String?,
        postContext: String?,
        allowCloud: Boolean,
    ): Flow<AiDescribeState> = engine.describeViaLayer(imageUrl, profile, ocrText, postContext, allowCloud)

    override fun describeUrl(
        imageUrl: String,
        ocrText: String?,
        postContext: String?,
        allowDownload: Boolean,
    ): Flow<AiDescribeState> = engine.describeUrl(imageUrl, ocrText, postContext, allowDownload)
}

/**
 * Coordinates Reed's unified timeline across Bluesky (official ATProto API) and
 * X (dual passive WebView DOM observer: home timeline + route thread/profile),
 * local SQLite WAL cache, on-device OCR + Gemini Nano image understanding, and optional Layer sync.
 */
class ReedController internal constructor(
    val repo: ReedRepository,
    private val bsky: BlueskyClient,
    private val layerSync: ReedLayerSync,
    private val imageReader: AiReaderBackend?,
    private val ioDispatcher: CoroutineDispatcher,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    constructor(
        repo: ReedRepository,
        bsky: BlueskyClient,
        layerSync: ReedLayerSync,
        imageReader: ImageReaderEngine? = null,
    ) : this(
        repo = repo,
        bsky = bsky,
        layerSync = layerSync,
        imageReader = imageReader?.let(::EngineAiReaderBackend),
        ioDispatcher = Dispatchers.IO,
    )

    private sealed interface XRouteTarget {
        data class Profile(val handle: String) : XRouteTarget
        data class Thread(val statusId: String, val url: String) : XRouteTarget
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val hydrated = CompletableDeferred<Unit>()
    private val readingPosMutex = Mutex()
    private val readingPosSeqByTab = ConcurrentHashMap<String, AtomicLong>()

    private var bskyRefreshJob: Job? = null
    private var bskyLoadMoreJob: Job? = null
    private var profileJob: Job? = null
    private val gapFillJobs = ConcurrentHashMap<String, Job>()
    private val gapFillLock = Any()

    @Volatile
    private var activeXRouteGen = 0
    @Volatile
    private var activeXRouteTarget: XRouteTarget? = null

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

    private val _fillingGapIds = MutableStateFlow<Set<String>>(emptySet())
    val fillingGapIds: StateFlow<Set<String>> = _fillingGapIds.asStateFlow()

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

    /** Active UI tab & feed filter mirrored via `SideEffect` for Shake-to-Feedback debug state. */
    @Volatile
    var debugTab: String = "Feed"

    @Volatile
    var debugFilter: String = "All"

    private val ocrJobs = ConcurrentHashMap<String, Job>()
    private val aiJobs = ConcurrentHashMap<String, Job>()
    private val aiJobsLock = Any()

    val posts: StateFlow<List<Post>> = repo.posts
    val saved: StateFlow<List<Post>> = repo.saved
    val savedKeys: StateFlow<Set<String>> = repo.savedKeys
    val caughtUpMs: StateFlow<Long> = repo.caughtUpMs
    val loaded: StateFlow<Boolean> = repo.loaded
    val imageInsights: StateFlow<Map<String, ImageInsight>> = repo.imageInsights
    val feedGaps: StateFlow<List<FeedGap>> = repo.feedGaps
    val savedReadingAnchors: StateFlow<Map<String, ReadingAnchor>> = repo.savedReadingAnchors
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

    internal suspend fun awaitHydrated() {
        hydrated.await()
    }

    fun cycleReaderFontStep() {
        val next = (_readerFontStep.value + 1) % 4
        _readerFontStep.value = next
        scope.launch {
            hydrated.await()
            repo.setMeta("reader_font_step", next.toString())
        }
    }

    /**
     * Persists the user's current reading anchor for [tabKey] (`topPostId`, `offsetPx`, and monotonic `caughtUpMs`)
     * so scroll position survives process death and "Caught up" advances only as the user actually reads (R3).
     */
    fun recordReadingPosition(
        tabKey: String,
        topPostId: String,
        offsetPx: Int,
        topPostCreatedAtMs: Long,
    ) {
        if (tabKey.isBlank() || topPostId.isBlank()) return
        val seq = readingPosSeqByTab.computeIfAbsent(tabKey) { AtomicLong(0L) }.incrementAndGet()
        scope.launch {
            hydrated.await()
            readingPosMutex.withLock {
                val isLatest = seq == readingPosSeqByTab[tabKey]?.get()
                val prevGlobal = repo.caughtUpMs.value
                repo.saveReadingAnchor(
                    tabKey = tabKey,
                    topPostId = topPostId,
                    offsetPx = offsetPx,
                    topPostCreatedAtMs = topPostCreatedAtMs,
                    updatePosition = isLatest,
                )
                if (topPostCreatedAtMs > prevGlobal) {
                    repo.setCaughtUpMs(topPostCreatedAtMs)
                    layerSync.pushCaughtUp(topPostCreatedAtMs)
                }
            }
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
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    val self = coroutineContext[Job]!!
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
                        if (ocrJobs.remove(url, self)) {
                            _ocrInFlight.update { it - url }
                        }
                    }
                }
                ocrJobs[url] = job
                job.start()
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

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]!!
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
                    if (aiJobs[url] !== self) return@collect
                    if (state is AiDescribeState.Ready) {
                        repo.saveImageInsight(url = url, aiDescription = state.text)
                    }
                    if (aiJobs[url] !== self) return@collect
                    _aiDescribeStates.update { it + (url to state) }
                }
            } finally {
                // A6: Only remove if this exact Job instance is still the active job for [url].
                aiJobs.remove(url, self)
            }
        }

        synchronized(aiJobsLock) {
            val existing = aiJobs[url]
            if (force || explicitProfileId != null) {
                if (existing != null) {
                    aiJobs.remove(url, existing)
                    existing.cancel()
                }
            } else if (existing?.isActive == true) {
                job.cancel()
                return
            }
            aiJobs[url] = job
        }
        job.start()
    }

    fun cancelAiDescription(url: String) {
        val cancelled = synchronized(aiJobsLock) {
            aiJobs.remove(url)
        }
        cancelled?.cancel()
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
        const val MAX_REFRESH_PAGES = 5
        const val BSKY_PAGE_LIMIT = 50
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
        synchronized(gapFillLock) {
            gapFillJobs.values.forEach { it.cancel() }
            gapFillJobs.clear()
        }
        _fillingGapIds.value = emptySet()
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
            repo.clearFeedGaps(Network.BLUESKY)
            repo.clearReadingAnchor(FeedFilter.BLUESKY.name)
            repo.clearNetworkPosts(Network.BLUESKY)
        }
    }

    fun refreshBluesky() {
        if (_bskySession.value == null || _bskyRefreshing.value) return
        _bskyRefreshing.value = true
        bskyRefreshJob = scope.launch {
            val fetchedPosts = ArrayList<Post>()
            var lastCursor: String? = null
            var reachedKnown = false
            var reachedEnd = false
            var isInitialLoad = true
            try {
                hydrated.await()
                if (_bskySession.value == null) return@launch
                val knownBskyKeys = repo.posts.value
                    .asSequence()
                    .filter { it.network == Network.BLUESKY }
                    .mapTo(HashSet()) { it.postKey }
                isInitialLoad = knownBskyKeys.isEmpty()
                val maxPages = if (isInitialLoad) 1 else MAX_REFRESH_PAGES

                var nextCursor: String? = null
                for (pageIdx in 0 until maxPages) {
                    val page = bsky.getTimeline(cursor = nextCursor, limit = BSKY_PAGE_LIMIT)
                    if (_bskySession.value == null) return@launch
                    fetchedPosts += page.posts
                    lastCursor = page.cursor
                    if (!isInitialLoad && page.posts.any { it.postKey in knownBskyKeys }) {
                        reachedKnown = true
                        break
                    }
                    if (page.posts.isEmpty() || page.cursor.isNullOrBlank() || page.cursor == nextCursor) {
                        reachedEnd = true
                        break
                    }
                    nextCursor = page.cursor
                }

                if (fetchedPosts.isNotEmpty()) {
                    repo.upsertPosts(fetchedPosts)
                }
                if (isInitialLoad || _bskyCursor.value == null) {
                    _bskyCursor.value = lastCursor
                    repo.setMeta("bsky_cursor", lastCursor)
                }
                if (!isInitialLoad && !reachedKnown && !reachedEnd && !lastCursor.isNullOrBlank() && fetchedPosts.isNotEmpty()) {
                    val afterPostId = fetchedPosts.minByOrNull { it.sortAtMs }?.postKey ?: fetchedPosts.last().postKey
                    repo.addFeedGap(
                        FeedGap(
                            afterPostId = afterPostId,
                            cursor = lastCursor,
                            source = Network.BLUESKY,
                        ),
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Preserve any pages already fetched before a mid-pagination failure.
                if (_bskySession.value != null && fetchedPosts.isNotEmpty()) {
                    repo.upsertPosts(fetchedPosts)
                    if (isInitialLoad || _bskyCursor.value == null) {
                        _bskyCursor.value = lastCursor
                        repo.setMeta("bsky_cursor", lastCursor)
                    }
                    if (!isInitialLoad && !reachedKnown && !lastCursor.isNullOrBlank()) {
                        val afterPostId = fetchedPosts.minByOrNull { it.sortAtMs }?.postKey ?: fetchedPosts.last().postKey
                        repo.addFeedGap(
                            FeedGap(
                                afterPostId = afterPostId,
                                cursor = lastCursor,
                                source = Network.BLUESKY,
                            ),
                        )
                    }
                }
                _bskySession.value = bsky.currentSession()
                _statusMessage.value = e.message ?: "Bluesky refresh failed"
            } finally {
                _bskyRefreshing.value = false
            }
        }
    }

    /**
     * Pages through [gap.cursor] (up to [MAX_REFRESH_PAGES]) to bridge a persisted timeline gap (R2).
     * Removes [gap] once a known older post or end-of-feed is reached; otherwise advances [gap] to the new cursor.
     */
    fun fillGap(gap: FeedGap) {
        if (gap.source != Network.BLUESKY || _bskySession.value == null || gap.cursor.isBlank()) return
        val gapKey = gap.afterPostId
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]!!
            val fetchedPosts = ArrayList<Post>()
            var lastCursor: String? = null
            var reachedKnown = false
            var reachedEnd = false
            try {
                hydrated.await()
                if (_bskySession.value == null) return@launch
                val anchorSortAtMs = repo.posts.value.firstOrNull { it.postKey == gap.afterPostId }?.sortAtMs
                val knownOlderKeys = repo.posts.value
                    .asSequence()
                    .filter {
                        it.network == Network.BLUESKY &&
                            it.postKey != gap.afterPostId &&
                            (anchorSortAtMs == null || it.sortAtMs <= anchorSortAtMs)
                    }
                    .mapTo(HashSet()) { it.postKey }

                var nextCursor: String? = gap.cursor
                for (pageIdx in 0 until MAX_REFRESH_PAGES) {
                    val page = bsky.getTimeline(cursor = nextCursor, limit = BSKY_PAGE_LIMIT)
                    if (_bskySession.value == null) return@launch
                    fetchedPosts += page.posts
                    lastCursor = page.cursor
                    if (page.posts.any { it.postKey in knownOlderKeys }) {
                        reachedKnown = true
                        break
                    }
                    if (page.posts.isEmpty() || page.cursor.isNullOrBlank() || page.cursor == nextCursor) {
                        reachedEnd = true
                        break
                    }
                    nextCursor = page.cursor
                }

                if (fetchedPosts.isNotEmpty()) {
                    repo.upsertPosts(fetchedPosts)
                }
                if (reachedKnown || reachedEnd || lastCursor.isNullOrBlank()) {
                    repo.replaceFeedGap(gap.afterPostId, replacement = null)
                } else if (fetchedPosts.isNotEmpty()) {
                    val nextAfter = fetchedPosts.minByOrNull { it.sortAtMs }?.postKey ?: fetchedPosts.last().postKey
                    repo.replaceFeedGap(
                        gap.afterPostId,
                        replacement = FeedGap(
                            afterPostId = nextAfter,
                            cursor = lastCursor,
                            source = gap.source,
                        ),
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (_bskySession.value != null && fetchedPosts.isNotEmpty()) {
                    repo.upsertPosts(fetchedPosts)
                    if (!lastCursor.isNullOrBlank()) {
                        val nextAfter = fetchedPosts.minByOrNull { it.sortAtMs }?.postKey ?: fetchedPosts.last().postKey
                        repo.replaceFeedGap(
                            gap.afterPostId,
                            replacement = FeedGap(
                                afterPostId = nextAfter,
                                cursor = lastCursor,
                                source = gap.source,
                            ),
                        )
                    }
                }
                _bskySession.value = bsky.currentSession()
                _statusMessage.value = e.message ?: "Couldn't load missed posts"
            } finally {
                if (gapFillJobs.remove(gapKey, self)) {
                    _fillingGapIds.update { it - gapKey }
                }
            }
        }

        synchronized(gapFillLock) {
            if (gapFillJobs[gapKey]?.isActive == true) {
                job.cancel()
                return
            }
            gapFillJobs[gapKey] = job
            _fillingGapIds.update { it + gapKey }
        }
        job.start()
    }

    fun loadMoreBluesky() {
        val cursor = _bskyCursor.value ?: return
        if (_bskySession.value == null || _bskyLoadingMore.value) return
        _bskyLoadingMore.value = true
        bskyLoadMoreJob = scope.launch {
            try {
                hydrated.await()
                if (_bskySession.value == null) return@launch
                val page = bsky.getTimeline(cursor = cursor, limit = BSKY_PAGE_LIMIT)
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
            activeXRouteTarget = XRouteTarget.Thread(statusId = post.nativeId, url = post.url)
            if (openXRoute != null && post.url.isNotBlank()) {
                activeXRouteGen = openXRoute(post.url)
            } else {
                activeXRouteGen++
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
            activeXRouteTarget = null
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
            activeXRouteTarget = XRouteTarget.Profile(handle = handle)
            if (openXRoute != null && handle.isNotBlank()) {
                activeXRouteGen = openXRoute("https://x.com/$handle")
            } else {
                activeXRouteGen++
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

    fun closeProfile(
        openXRoute: ((String) -> Int)? = null,
        onCloseXRoute: (() -> Unit)? = null,
    ) {
        profileJob?.cancel()
        val wasX = _profile.value?.profile?.network == Network.X
        _profile.value = null
        if (wasX) {
            // R4: Always invalidate the previous X profile route generation & target on close.
            activeXRouteGen++
            activeXRouteTarget = null
            val underlyingThread = _thread.value?.focus?.takeIf { it.network == Network.X }
            if (underlyingThread != null && openXRoute != null && underlyingThread.url.isNotBlank()) {
                activeXRouteTarget = XRouteTarget.Thread(
                    statusId = underlyingThread.nativeId,
                    url = underlyingThread.url,
                )
                activeXRouteGen = openXRoute(underlyingThread.url)
            } else {
                onCloseXRoute?.invoke()
            }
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
            val nowMs = System.currentTimeMillis()
            val nowSaved = repo.toggleSaved(post, nowMs = nowMs)
            layerSync.pushSaved(post, nowSaved, nowMs = nowMs)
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
