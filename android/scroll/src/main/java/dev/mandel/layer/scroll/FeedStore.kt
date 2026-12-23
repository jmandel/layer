package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.BlueskySession
import dev.mandel.layer.scroll.model.FeedFilter
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.ThreadIndex
import dev.mandel.layer.scroll.net.BlueskyClient
import dev.mandel.layer.scroll.net.SessionStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class FeedStore(
    private val scope: CoroutineScope,
    private val hydrated: CompletableDeferred<Unit>,
    private val repo: ScrollRepository,
    private val bsky: BlueskyClient,
    private val _statusMessage: MutableStateFlow<String?>,
    private val closeDetails: () -> Unit,
) {
    companion object {
        const val MAX_REFRESH_PAGES = 5
        const val BSKY_PAGE_LIMIT = 50
    }

    // Build once per cache revision off the UI thread. All filters share the index.
    val threads = repo.posts.map(::ThreadIndex)
        .stateIn(scope, SharingStarted.Eagerly, ThreadIndex(emptyList()))

    suspend fun restore() {
        _bskyCursor.value = repo.getMeta("bsky_cursor")
        _bskySession.value = bsky.hydrateSession()
    }

    private var bskyRefreshJob: Job? = null
    private var bskyLoadMoreJob: Job? = null
    private val gapFillJobs = ConcurrentHashMap<String, Job>()
    private val gapFillLock = Any()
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
        scope.launch { bsky.logout() }
        _bskySession.value = null
        _bskyCursor.value = null
        closeDetails()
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
                _statusMessage.value = "Bluesky refresh failed"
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
                _statusMessage.value = "Couldn't load missed posts"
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
                _statusMessage.value = "Couldn't load older Bluesky posts"
            } finally {
                _bskyLoadingMore.value = false
            }
        }
    }

}
