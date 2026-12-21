package dev.mandel.layer.reed

import dev.mandel.layer.reed.db.ReedRepository
import dev.mandel.layer.reed.model.BlueskySession
import dev.mandel.layer.reed.model.Counts
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Coordinates Reed's unified timeline across Bluesky (official ATProto API) and
 * X (passive WebView DOM observer), local SQLite WAL cache, and optional Layer sync.
 */
class ReedController(
    val repo: ReedRepository,
    private val bsky: BlueskyClient,
    private val layerSync: ReedLayerSync,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hydrated = CompletableDeferred<Unit>()

    private var bskyRefreshJob: Job? = null
    private var bskyLoadMoreJob: Job? = null
    private val inFlightLikes = Collections.synchronizedSet(HashSet<String>())
    private val inFlightReposts = Collections.synchronizedSet(HashSet<String>())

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

    private val _xDriftWarning = MutableStateFlow(false)
    val xDriftWarning: StateFlow<Boolean> = _xDriftWarning.asStateFlow()

    private val _xOverlayOpen = MutableStateFlow(false)
    val xOverlayOpen: StateFlow<Boolean> = _xOverlayOpen.asStateFlow()

    private val _xOverlayTitle = MutableStateFlow("X")
    val xOverlayTitle: StateFlow<String> = _xOverlayTitle.asStateFlow()

    private val _thread = MutableStateFlow<ThreadState?>(null)
    val thread: StateFlow<ThreadState?> = _thread.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    val posts: StateFlow<List<Post>> = repo.posts
    val saved: StateFlow<List<Post>> = repo.saved
    val savedKeys: StateFlow<Set<String>> = repo.savedKeys
    val caughtUpMs: StateFlow<Long> = repo.caughtUpMs
    val loaded: StateFlow<Boolean> = repo.loaded
    val layerMode: StateFlow<LayerSyncMode> = layerSync.mode

    fun start() {
        scope.launch {
            repo.hydrate()
            _bskyCursor.value = repo.getMeta("bsky_cursor")
            val session = bsky.hydrateSession()
            _bskySession.value = session
            hydrated.complete(Unit)
            if (session != null) {
                refreshBluesky()
            }
            layerSync.pullFromLayer()
        }
    }

    fun showXOverlay(title: String) {
        _xOverlayTitle.value = title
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

    fun onXPageLoading(loading: Boolean) {
        if (loading && _xState.value != XBridgeState.SIGNED_OUT) {
            _xState.value = XBridgeState.SYNCING
        } else if (!loading && _xState.value == XBridgeState.SYNCING) {
            _xState.value = XBridgeState.READY
        }
    }

    /** Parses raw DOM observer JSON off the main thread before applying to the repository. */
    fun onXRawBatch(raw: String) {
        scope.launch(Dispatchers.Default) {
            val batch = XDomParser.parseBatch(raw)
            onXBatch(batch)
        }
    }

    private fun onXBatch(batch: XDomBatch) {
        if (batch.loggedOut) {
            _xState.value = XBridgeState.SIGNED_OUT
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
                if (prevTop > 0L && inserted > 0 && repo.caughtUpMs.value == 0L) {
                    repo.setCaughtUpMs(prevTop)
                    layerSync.pushCaughtUp(prevTop)
                }
            }
        }
    }

    fun clearXCache() {
        _xState.value = XBridgeState.SIGNED_OUT
        _xDriftWarning.value = false
        _xOverlayOpen.value = false
        scope.launch {
            hydrated.await()
            repo.clearNetworkPosts(Network.X)
        }
    }

    fun openThread(post: Post) {
        // Seed Frame 0 immediately from the cached post (UX_MANIFESTO.md §2).
        _thread.value = ThreadState(
            focusKey = post.postKey,
            focus = post,
            loading = post.network == Network.BLUESKY && _bskySession.value != null,
        )
        refreshOpenThread(post)
    }

    private fun refreshOpenThread(target: Post) {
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

    fun closeThread() {
        _thread.value = null
    }

    fun toggleSaved(post: Post) {
        scope.launch {
            hydrated.await()
            val nowSaved = repo.toggleSaved(post)
            layerSync.pushSaved(post, nowSaved)
            _statusMessage.value = if (nowSaved) "Saved to Reed" else "Removed from Saved"
        }
    }

    fun toggleLike(post: Post) {
        if (post.network != Network.BLUESKY || _bskySession.value == null) return
        val viewer = post.viewer ?: return
        if (!inFlightLikes.add(post.postKey)) return
        val wasLiked = viewer.isLiked
        val prevLikeUri = viewer.likeUri

        // <16ms lock-free in-memory patch (never blocks main thread on SQLite).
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
                // Refresh currently open thread in place without wiping its visible posts.
                val openFocus = _thread.value?.focus
                if (openFocus != null) {
                    refreshOpenThread(openFocus)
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
        return updated
    }
}
