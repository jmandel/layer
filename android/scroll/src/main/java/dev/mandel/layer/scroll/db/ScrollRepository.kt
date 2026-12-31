package dev.mandel.layer.scroll.db

import android.content.Context
import dev.mandel.layer.scroll.FeedGap
import dev.mandel.layer.scroll.ReadingAnchor
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.PostCodec
import dev.mandel.layer.scroll.model.withXContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

class ScrollRepository internal constructor(private val store: ScrollStore) {
    constructor(context: Context) : this(SqliteScrollStore(context.applicationContext))

    private val writeLock = Any()
    private val _posts = MutableStateFlow<List<Post>>(emptyList())
    val posts = _posts.asStateFlow()
    private val _savedKeys = MutableStateFlow<Set<String>>(emptySet())
    val savedKeys = _savedKeys.asStateFlow()
    private val _archiveVersion = MutableStateFlow(0L)
    val archiveVersion = _archiveVersion.asStateFlow()
    private val _more = MutableStateFlow(false)
    val more = _more.asStateFlow()

    private val _caughtUpMs = MutableStateFlow(0L)
    val caughtUpMs: StateFlow<Long> = _caughtUpMs.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val _imageInsights = MutableStateFlow<Map<String, ImageInsight>>(emptyMap())
    val imageInsights: StateFlow<Map<String, ImageInsight>> = _imageInsights.asStateFlow()

    private val _feedGaps = MutableStateFlow<List<FeedGap>>(emptyList())
    val feedGaps: StateFlow<List<FeedGap>> = _feedGaps.asStateFlow()

    private val _savedReadingAnchors = MutableStateFlow<Map<String, ReadingAnchor>>(emptyMap())
    val savedReadingAnchors: StateFlow<Map<String, ReadingAnchor>> = _savedReadingAnchors.asStateFlow()

    fun hydrate() {
        val first = store.postsAfter(null, PAGE)
        _posts.value = first
        _more.value = first.size == PAGE
        _caughtUpMs.value = getMeta(META_CAUGHT_UP_MS)?.toLongOrNull() ?: 0
        _feedGaps.value = decodeFeedGaps(getMeta(META_FEED_GAPS))
        _savedReadingAnchors.value = decodeReadingAnchors(getMeta(META_READING_ANCHORS))
        _savedKeys.value = store.bookmarkKeys()
        _loaded.value = true
    }

    fun loadOlder() = synchronized(writeLock) {
        val page = store.postsAfter(_posts.value.lastOrNull(), PAGE)
        _more.value = page.size == PAGE
        merge(page)
    }

    fun upsertPosts(incoming: List<Post>, nowMs: Long = System.currentTimeMillis()): Int = synchronized(writeLock) {
        val known = posts.value.associateBy { it.postKey }
        val changed = incoming.distinctBy { it.postKey }.map { p ->
            val old = known[p.postKey]
            val merged = p.withXContext(old)
            if (p.network == Network.X && p.repostedBy != null && old != null) merged.copy(sortAtMs = old.sortAtMs)
            else merged
        }.filter { known[it.postKey] != it }
        if (changed.isEmpty()) return 0
        store.upsertPosts(changed, nowMs)
        // Keep a contiguous window. Older remote results remain accessible via keyset paging.
        val last = posts.value.lastOrNull()
        merge(changed.filter { !_more.value || last == null || order.compare(it, last) <= 0 })
        changed.count { it.postKey !in known }
    }

    private fun merge(delta: List<Post>) {
        _posts.update { current -> (delta + current).distinctBy { it.postKey }.sortedWith(order) }
    }

    fun transformPostInMemory(key: String, transform: (Post) -> Post): Post? {
        var result: Post? = null
        _posts.update { list ->
            val i = list.indexOfFirst { it.postKey == key }
            if (i < 0) list else list.toMutableList().apply {
                this[i] = transform(this[i]).also { result = it }
            }
        }
        return result
    }

    fun persistPost(updated: Post) = synchronized(writeLock) {
        store.updatePostJson(updated.postKey, PostCodec.encode(updated))
        if (updated.postKey in savedKeys.value) _archiveVersion.update { it + 1 }
    }

    fun clearNetworkPosts(network: Network) = synchronized(writeLock) {
        store.clearNetworkPosts(network)
        _posts.update { list -> list.filterNot { it.network == network } }
    }

    internal val archive = ArchiveStore(store, writeLock) { changed ->
        _savedKeys.update { keys -> keys.toMutableSet().apply {
            for (row in changed) if (row.post == null) remove(row.key) else add(row.key)
        } }
        _archiveVersion.update { it + 1 }
    }

    fun addFeedGap(gap: FeedGap) {
        synchronized(writeLock) {
            val next = _feedGaps.value.filterNot { it.afterPostId == gap.afterPostId } + gap
            persistFeedGapsLocked(next)
            _feedGaps.value = next
        }
    }

    fun replaceFeedGap(oldAfterPostId: String, replacement: FeedGap?) {
        synchronized(writeLock) {
            val filtered = _feedGaps.value.filterNot {
                it.afterPostId == oldAfterPostId || (replacement != null && it.afterPostId == replacement.afterPostId)
            }
            val next = if (replacement != null) filtered + replacement else filtered
            persistFeedGapsLocked(next)
            _feedGaps.value = next
        }
    }

    fun clearFeedGaps(source: Network) {
        synchronized(writeLock) {
            val next = _feedGaps.value.filterNot { it.source == source }
            if (next.size == _feedGaps.value.size) return
            persistFeedGapsLocked(next)
            _feedGaps.value = next
        }
    }

    fun saveReadingAnchor(
        tabKey: String,
        topPostId: String,
        offsetPx: Int,
        topPostCreatedAtMs: Long,
        updatePosition: Boolean = true,
    ): ReadingAnchor {
        synchronized(writeLock) {
            val prev = _savedReadingAnchors.value[tabKey]
            val nextCaughtUp = maxOf(prev?.caughtUpMs ?: 0L, topPostCreatedAtMs.coerceAtLeast(0L))
            val anchor = if (updatePosition || prev == null) {
                ReadingAnchor(
                    tabKey = tabKey,
                    topPostId = topPostId,
                    offsetPx = offsetPx.coerceAtLeast(0),
                    caughtUpMs = nextCaughtUp,
                )
            } else {
                prev.copy(caughtUpMs = nextCaughtUp)
            }
            val nextMap = LinkedHashMap(_savedReadingAnchors.value)
            nextMap[tabKey] = anchor
            persistReadingAnchorsLocked(nextMap)
            _savedReadingAnchors.value = nextMap
            return anchor
        }
    }

    fun clearReadingAnchor(tabKey: String) {
        synchronized(writeLock) {
            if (!_savedReadingAnchors.value.containsKey(tabKey)) return
            val nextMap = LinkedHashMap(_savedReadingAnchors.value)
            nextMap.remove(tabKey)
            persistReadingAnchorsLocked(nextMap)
            _savedReadingAnchors.value = nextMap
        }
    }

    fun setCaughtUpMs(ms: Long) = synchronized(writeLock) {
        if (ms > _caughtUpMs.value) {
            store.setMeta(META_CAUGHT_UP_MS, ms.toString())
            _caughtUpMs.value = ms
        }
    }

    internal fun warmInsights(urls: List<String>) {
        val hits = urls.mapNotNull { store.loadInsight(it) }.associateBy { it.url }
        if (hits.isNotEmpty()) _imageInsights.update { it + hits }
    }

    fun getMeta(key: String): String? = store.getMeta(key)

    fun getImageInsight(url: String): ImageInsight? = _imageInsights.value[url]

    /** Merges non-null fields into the cached [ImageInsight] for [url] and persists to SQLite. */
    fun saveImageInsight(
        url: String,
        ocrText: String? = null,
        aiDescription: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ImageInsight {
        synchronized(writeLock) {
            val prev = store.loadInsight(url)
            val merged = ImageInsight(
                url = url,
                ocrText = ocrText ?: prev?.ocrText,
                aiDescription = aiDescription ?: prev?.aiDescription,
                updatedAtMs = nowMs,
            )
            store.upsertImageInsight(merged)
            val next = HashMap(_imageInsights.value)
            next[url] = merged
            _imageInsights.value = next
            _archiveVersion.update { it + 1 }
            return merged
        }
    }

    fun setMeta(key: String, value: String?) {
        synchronized(writeLock) {
            store.setMeta(key, value)
        }
    }

    private fun persistFeedGapsLocked(gaps: List<FeedGap>) {
        if (gaps.isEmpty()) {
            store.setMeta(META_FEED_GAPS, null)
            return
        }
        val arr = JSONArray()
        for (g in gaps) {
            arr.put(
                JSONObject()
                    .put("afterPostId", g.afterPostId)
                    .put("cursor", g.cursor)
                    .put("source", g.source.wire),
            )
        }
        store.setMeta(META_FEED_GAPS, arr.toString())
    }

    private fun decodeFeedGaps(raw: String?): List<FeedGap> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val after = o.optString("afterPostId")
                    val cursor = o.optString("cursor")
                    if (after.isBlank() || cursor.isBlank()) continue
                    add(
                        FeedGap(
                            afterPostId = after,
                            cursor = cursor,
                            source = Network.fromWire(o.optString("source")),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistReadingAnchorsLocked(anchors: Map<String, ReadingAnchor>) {
        if (anchors.isEmpty()) {
            store.setMeta(META_READING_ANCHORS, null)
            return
        }
        val root = JSONObject()
        for ((tabKey, anchor) in anchors) {
            root.put(
                tabKey,
                JSONObject()
                    .put("topPostId", anchor.topPostId)
                    .put("offsetPx", anchor.offsetPx)
                    .put("caughtUpMs", anchor.caughtUpMs),
            )
        }
        store.setMeta(META_READING_ANCHORS, root.toString())
    }

    private fun decodeReadingAnchors(raw: String?): Map<String, ReadingAnchor> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val out = LinkedHashMap<String, ReadingAnchor>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val tabKey = keys.next()
                val o = root.optJSONObject(tabKey) ?: continue
                val topPostId = o.optString("topPostId")
                if (topPostId.isBlank()) continue
                out[tabKey] = ReadingAnchor(
                    tabKey = tabKey,
                    topPostId = topPostId,
                    offsetPx = o.optInt("offsetPx", 0).coerceAtLeast(0),
                    caughtUpMs = o.optLong("caughtUpMs", 0L).coerceAtLeast(0L),
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    companion object {
        private const val PAGE = 100
        private val order = compareByDescending<Post> { it.sortAtMs }.thenByDescending { it.postKey }
        private const val META_CAUGHT_UP_MS = "caught_up_ms"
        private const val META_FEED_GAPS = "feed_gaps"
        private const val META_READING_ANCHORS = "reading_anchors"
    }
}
