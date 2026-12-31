package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.ai.ImageReaderEngine
import dev.mandel.layer.scroll.db.Bookmark
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.ProfileState
import dev.mandel.layer.scroll.model.ThreadState
import dev.mandel.layer.scroll.net.BlueskyClient
import dev.mandel.layer.scroll.sync.LayerSyncMode
import dev.mandel.layer.scroll.sync.ScrollLayerSync
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ScrollController internal constructor(
    val repo: ScrollRepository,
    private val bsky: BlueskyClient,
    val layerSync: ScrollLayerSync,
    private val imageReader: AiReaderBackend?,
    private val ioDispatcher: CoroutineDispatcher,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    constructor(
        repo: ScrollRepository,
        bsky: BlueskyClient,
        layerSync: ScrollLayerSync,
        imageReader: ImageReaderEngine? = null,
    ) : this(
        repo = repo,
        bsky = bsky,
        layerSync = layerSync,
        imageReader = imageReader?.let(::EngineAiReaderBackend),
        ioDispatcher = Dispatchers.IO,
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val hydrated = CompletableDeferred<Unit>()
    private val readingPosMutex = Mutex()
    private val readingPosSeqByTab = ConcurrentHashMap<String, AtomicLong>()

    private val _thread = MutableStateFlow<ThreadState?>(null)
    val thread: StateFlow<ThreadState?> = _thread.asStateFlow()

    private val _profile = MutableStateFlow<ProfileState?>(null)
    val profile: StateFlow<ProfileState?> = _profile.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    /** Active UI tab & feed filter mirrored via `SideEffect` for Shake-to-Feedback debug state. */
    @Volatile
    var debugTab: String = "Feed"

    @Volatile
    var debugFilter: String = "All"

    val posts: StateFlow<List<Post>> = repo.posts
    val savedKeys: StateFlow<Set<String>> = repo.savedKeys
    val caughtUpMs: StateFlow<Long> = repo.caughtUpMs
    val loaded: StateFlow<Boolean> = repo.loaded
    val imageInsights: StateFlow<Map<String, ImageInsight>> = repo.imageInsights
    val feedGaps: StateFlow<List<FeedGap>> = repo.feedGaps
    val savedReadingAnchors: StateFlow<Map<String, ReadingAnchor>> = repo.savedReadingAnchors
    val layerMode: StateFlow<LayerSyncMode> = layerSync.mode

    val reader = ReaderStore(scope, hydrated, repo, imageReader)
    val x = XStore(scope, hydrated, repo, parseDispatcher, _statusMessage, _thread, _profile)
    val feed = FeedStore(scope, hydrated, repo, bsky, _statusMessage, ::closeBluesky)
    val detail = DetailStore(scope, repo, bsky, feed.bskySession, _statusMessage, _thread, _profile, x, feed.threads)
    val mutations = MutationStore(scope, repo, bsky, feed.bskySession, _statusMessage, _thread, _profile,
        detail::refreshOpenBlueskyThread)
    private val syncRequests = Channel<Unit>(Channel.CONFLATED)
    private val saves = Channel<Post>(Channel.UNLIMITED)
    val pending = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val undo = MutableStateFlow<Pair<Bookmark, Long>?>(null)
    val loadFailed = MutableStateFlow(false)

    fun start() {
        scope.launch {
            for (request in syncRequests) {
                hydrated.await()
                delay(250)
                for (backoff in listOf(0L, 2_000L, 10_000L)) {
                    if (backoff > 0) {
                        kotlinx.coroutines.withTimeoutOrNull(backoff) { syncRequests.receive() }
                    }
                    layerSync.pullFromLayer()
                    if (layerSync.status.value.unresolved == 0) break
                }
            }
        }
        scope.launch {
            hydrated.await()
            for (post in saves) {
                val key = post.postKey
                try {
                    val prev = repo.archive.find(key)
                    val save = prev?.post == null
                    val row = repo.archive.save(key, post.takeIf { save }, System.currentTimeMillis())!!
                    if (prev != null && !save) undo.value = prev to row.revision
                    _statusMessage.value = if (save) "Saved" else "Removed from Saved"
                    if (save) reader.requestOcr(post.media.filterNot { it.isVideo }.map { it.url })
                    sync()
                } catch (_: Exception) {
                    _statusMessage.value = "Couldn’t update Saved. Try again."
                } finally {
                    pending.update { it - key }
                }
            }
        }
        retryHydration()
    }

    fun retryHydration() {
        loadFailed.value = false
        scope.launch {
            try {
                repo.hydrate()
                reader.restore()
                feed.restore()
                hydrated.complete(Unit)
                feed.refreshBluesky()
                sync()
            } catch (_: Exception) {
                loadFailed.value = true
            }
        }
    }

    fun toggleSaved(post: Post) {
        if (post.postKey in pending.value) return
        pending.update { it + (post.postKey to (post.postKey !in savedKeys.value)) }
        saves.trySend(post)
    }

    fun restoreBookmark(previous: Bookmark, revision: Long) {
        scope.launch {
            repo.archive.save(previous.key, previous.post, previous.at, revision)
            sync()
        }
    }

    private fun closeBluesky() {
        if (_profile.value?.profile?.network == Network.BLUESKY) detail.closeProfile()
        if (_thread.value?.focusKey?.startsWith("bsky:") == true) detail.closeThread()
    }

    fun sync() { syncRequests.trySend(Unit) }

    internal suspend fun awaitHydrated() {
        hydrated.await()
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
                    sync()
                }
            }
        }
    }

    fun consumeStatus() {
        _statusMessage.value = null
    }

}
