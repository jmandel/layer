package dev.mandel.layer.reed.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.mandel.layer.reed.FeedGap
import dev.mandel.layer.reed.ReadingAnchor
import dev.mandel.layer.reed.model.ImageInsight
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.PostCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class PendingSavedEntry(
    val post: Post,
    val savedAtMs: Long,
)

data class PendingSavedDelete(
    val postKey: String,
    val deletedAtMs: Long,
)

internal data class StoredSavedRow(
    val post: Post,
    val savedAtMs: Long,
    val syncedToLayer: Boolean,
    val pendingPush: Boolean,
)

internal interface ReedStore {
    fun trimOldPosts(maxPerNetwork: Int)
    fun loadPosts(limit: Int): List<Post>
    fun upsertPosts(posts: List<Post>, nowMs: Long)
    fun updatePostJson(postKey: String, json: String)
    fun clearNetworkPosts(network: Network)
    fun loadSavedRows(): List<StoredSavedRow>
    fun upsertSavedRow(post: Post, savedAtMs: Long, syncedToLayer: Boolean, pendingPush: Boolean)
    fun deleteSavedRow(postKey: String)
    fun markSavedSynced(postKey: String, savedAtMs: Long)
    fun loadPendingSavedDeletes(): List<PendingSavedDelete>
    fun upsertPendingSavedDelete(postKey: String, deletedAtMs: Long)
    fun deletePendingSavedDelete(postKey: String, deletedAtMs: Long?)
    fun inTransaction(block: () -> Unit)
    fun getMeta(key: String): String?
    fun setMeta(key: String, value: String?)
    fun loadImageInsights(limit: Int): Map<String, ImageInsight>
    fun upsertImageInsight(insight: ImageInsight)
}

/**
 * Local SQLite WAL store + in-memory identity-preserving cache for Reed.
 *
 * SQLite is read once at cold-start `hydrate()`; incremental upserts merge into
 * an in-memory map, preserve existing `Post` object identity when unchanged (so
 * Compose skips unchanged rows with zero GC churn), and persist only the delta.
 */
class ReedRepository internal constructor(
    private val store: ReedStore,
) {
    constructor(context: Context) : this(SqliteReedStore(context.applicationContext))

    private val writeLock = Any()
    private val postMap = LinkedHashMap<String, Post>()

    private val _posts = MutableStateFlow<List<Post>>(emptyList())
    val posts: StateFlow<List<Post>> = _posts.asStateFlow()

    private val _saved = MutableStateFlow<List<Post>>(emptyList())
    val saved: StateFlow<List<Post>> = _saved.asStateFlow()

    private val _savedKeys = MutableStateFlow<Set<String>>(emptySet())
    val savedKeys: StateFlow<Set<String>> = _savedKeys.asStateFlow()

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
        synchronized(writeLock) {
            store.trimOldPosts(MAX_PER_NETWORK_COLD_TRIM)
            val loadedPosts = store.loadPosts(limit = MAX_TIMELINE_POSTS)
            postMap.clear()
            for (p in loadedPosts) postMap[p.postKey] = p
            val loadedSaved = store.loadSavedRows().map { it.post }
            val caughtUp = store.getMeta(META_CAUGHT_UP_MS)?.toLongOrNull() ?: 0L
            val insights = store.loadImageInsights(MAX_IMAGE_INSIGHTS)
            val storedGaps = decodeFeedGaps(store.getMeta(META_FEED_GAPS))
            val liveGaps = storedGaps.filter { postMap.containsKey(it.afterPostId) }
            if (liveGaps.size != storedGaps.size) {
                persistFeedGapsLocked(liveGaps)
            }
            val anchors = decodeReadingAnchors(store.getMeta(META_READING_ANCHORS))
            _posts.value = loadedPosts
            _saved.value = loadedSaved
            _savedKeys.value = loadedSaved.mapTo(HashSet()) { it.postKey }
            _caughtUpMs.value = caughtUp
            _imageInsights.value = insights
            _feedGaps.value = liveGaps
            _savedReadingAnchors.value = anchors
            _loaded.value = true
        }
    }

    fun upsertPosts(incoming: List<Post>, nowMs: Long = System.currentTimeMillis()): Int {
        if (incoming.isEmpty()) return 0
        var inserted = 0
        val changed = ArrayList<Post>()
        synchronized(writeLock) {
            for (post in incoming) {
                val existing = postMap[post.postKey]
                if (existing == null) inserted++
                // Preserve original first-seen sortAtMs for X reposts so refreshing doesn't shuffle the feed.
                val effective = if (post.network == Network.X && post.repostedBy != null && existing != null) {
                    post.copy(sortAtMs = existing.sortAtMs)
                } else {
                    post
                }
                // Preserve exact object identity when unchanged so Compose skips recomposition.
                if (existing == effective) continue
                postMap[effective.postKey] = effective
                changed += effective
            }
            if (changed.isEmpty()) return 0

            store.upsertPosts(changed, nowMs)
            publishSortedLocked()
        }
        return inserted
    }

    /** Instant lock-free in-memory patch for <16ms optimistic UI updates (never touches SQLite on main thread). */
    fun transformPostInMemory(postKey: String, transform: (Post) -> Post): Post? {
        var result: Post? = null
        val curPosts = _posts.value
        val idx = curPosts.indexOfFirst { it.postKey == postKey }
        if (idx >= 0) {
            val next = transform(curPosts[idx])
            result = next
            val copy = curPosts.toMutableList()
            copy[idx] = next
            _posts.value = copy
        }
        if (_savedKeys.value.contains(postKey)) {
            val curSaved = _saved.value
            val sIdx = curSaved.indexOfFirst { it.postKey == postKey }
            if (sIdx >= 0) {
                val next = result ?: transform(curSaved[sIdx])
                result = next
                val copy = curSaved.toMutableList()
                copy[sIdx] = next
                _saved.value = copy
            }
        }
        return result
    }

    /** Persists a patched post on Dispatchers.IO and updates the authoritative in-memory map. */
    fun persistPost(updated: Post) {
        synchronized(writeLock) {
            if (postMap.containsKey(updated.postKey)) {
                postMap[updated.postKey] = updated
            }
            store.updatePostJson(updated.postKey, PostCodec.encode(updated))
        }
    }

    fun clearNetworkPosts(network: Network) {
        synchronized(writeLock) {
            store.clearNetworkPosts(network)
            val it = postMap.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.network == network) it.remove()
            }
            publishSortedLocked()
        }
    }

    fun toggleSaved(post: Post, nowMs: Long = System.currentTimeMillis()): Boolean {
        var nowSaved = false
        synchronized(writeLock) {
            val exists = _savedKeys.value.contains(post.postKey)
            nowSaved = !exists
            store.inTransaction {
                if (exists) {
                    store.deleteSavedRow(post.postKey)
                    store.upsertPendingSavedDelete(post.postKey, nowMs)
                } else {
                    store.deletePendingSavedDelete(post.postKey, deletedAtMs = null)
                    store.upsertSavedRow(
                        post = post,
                        savedAtMs = nowMs,
                        syncedToLayer = false,
                        pendingPush = true,
                    )
                }
            }
            publishSavedLocked()
        }
        return nowSaved
    }

    fun pendingSavedPushes(): List<PendingSavedEntry> = synchronized(writeLock) {
        store.loadSavedRows()
            .filter { it.pendingPush }
            .map { PendingSavedEntry(post = it.post, savedAtMs = it.savedAtMs) }
    }

    fun pendingSavedDeletes(): List<PendingSavedDelete> = synchronized(writeLock) {
        store.loadPendingSavedDeletes()
    }

    fun markSavedSynced(postKey: String, savedAtMs: Long) {
        synchronized(writeLock) {
            store.markSavedSynced(postKey, savedAtMs)
        }
    }

    fun clearPendingSavedDelete(postKey: String, deletedAtMs: Long) {
        synchronized(writeLock) {
            store.deletePendingSavedDelete(postKey, deletedAtMs)
        }
    }

    /**
     * Reconciles local saved archive with the authoritative Layer collection snapshot.
     *
     * Safety invariants (R1):
     * - Never deletes a local bookmark unless Layer previously confirmed it (`syncedToLayer && !pendingPush`).
     * - Never revives a bookmark that has a pending local delete queued for Layer.
     */
    fun syncRemoteSaved(entries: List<Pair<Post, Long>>) {
        synchronized(writeLock) {
            store.inTransaction {
                val pendingDeletes = store.loadPendingSavedDeletes().mapTo(HashSet()) { it.postKey }
                val localRows = store.loadSavedRows().associateBy { it.post.postKey }
                val remoteKeys = entries.mapTo(HashSet()) { it.first.postKey }

                for ((key, row) in localRows) {
                    if (key !in remoteKeys && row.syncedToLayer && !row.pendingPush) {
                        store.deleteSavedRow(key)
                    }
                }
                for ((post, savedAt) in entries) {
                    if (post.postKey in pendingDeletes) continue
                    val existing = localRows[post.postKey]
                    if (existing != null && existing.pendingPush) continue
                    store.upsertSavedRow(
                        post = post,
                        savedAtMs = savedAt,
                        syncedToLayer = true,
                        pendingPush = false,
                    )
                }
            }
            publishSavedLocked()
        }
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

    fun setCaughtUpMs(ms: Long) {
        if (ms <= 0L) return
        setMeta(META_CAUGHT_UP_MS, ms.toString())
        _caughtUpMs.value = ms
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
            val prev = _imageInsights.value[url]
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
            return merged
        }
    }

    fun setMeta(key: String, value: String?) {
        synchronized(writeLock) {
            store.setMeta(key, value)
        }
    }

    private fun publishSortedLocked() {
        val sorted = postMap.values.sortedByDescending { it.sortAtMs }
        _posts.value = if (sorted.size > MAX_TIMELINE_POSTS) sorted.take(MAX_TIMELINE_POSTS) else sorted
    }

    private fun publishSavedLocked() {
        val list = store.loadSavedRows().map { it.post }
        _saved.value = list
        _savedKeys.value = list.mapTo(HashSet()) { it.postKey }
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

    private class SqliteReedStore(context: Context) : ReedStore {
        private val helper = DbHelper(context)

        override fun trimOldPosts(maxPerNetwork: Int) {
            inTransaction {
                val db = helper.writableDatabase
                for (net in Network.entries) {
                    db.execSQL(
                        """
                        DELETE FROM posts WHERE network = ? AND post_key NOT IN (
                            SELECT post_key FROM posts WHERE network = ? ORDER BY seen_at_ms DESC LIMIT ?
                        )
                        """.trimIndent(),
                        arrayOf<Any>(net.wire, net.wire, maxPerNetwork),
                    )
                }
            }
        }

        override fun loadPosts(limit: Int): List<Post> {
            val db = helper.readableDatabase
            val out = ArrayList<Post>()
            db.rawQuery(
                "SELECT json FROM posts ORDER BY sort_at_ms DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    PostCodec.decode(c.getString(0))?.let(out::add)
                }
            }
            return out
        }

        override fun upsertPosts(posts: List<Post>, nowMs: Long) {
            inTransaction {
                val db = helper.writableDatabase
                for (effective in posts) {
                    val cv = ContentValues().apply {
                        put("post_key", effective.postKey)
                        put("network", effective.network.wire)
                        put("sort_at_ms", effective.sortAtMs)
                        put("json", PostCodec.encode(effective))
                        put("seen_at_ms", nowMs)
                    }
                    db.insertWithOnConflict("posts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
        }

        override fun updatePostJson(postKey: String, json: String) {
            val db = helper.writableDatabase
            val cv = ContentValues().apply { put("json", json) }
            db.update("posts", cv, "post_key = ?", arrayOf(postKey))
            db.update("saved", cv, "post_key = ?", arrayOf(postKey))
        }

        override fun clearNetworkPosts(network: Network) {
            helper.writableDatabase.delete("posts", "network = ?", arrayOf(network.wire))
        }

        override fun loadSavedRows(): List<StoredSavedRow> {
            val db = helper.readableDatabase
            val out = ArrayList<StoredSavedRow>()
            db.rawQuery(
                "SELECT json, saved_at_ms, synced_to_layer, pending_push FROM saved ORDER BY saved_at_ms DESC",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val post = PostCodec.decode(c.getString(0)) ?: continue
                    out += StoredSavedRow(
                        post = post,
                        savedAtMs = c.getLong(1),
                        syncedToLayer = c.getInt(2) != 0,
                        pendingPush = c.getInt(3) != 0,
                    )
                }
            }
            return out
        }

        override fun upsertSavedRow(post: Post, savedAtMs: Long, syncedToLayer: Boolean, pendingPush: Boolean) {
            val db = helper.writableDatabase
            val cv = ContentValues().apply {
                put("post_key", post.postKey)
                put("saved_at_ms", savedAtMs)
                put("json", PostCodec.encode(post))
                put("synced_to_layer", if (syncedToLayer) 1 else 0)
                put("pending_push", if (pendingPush) 1 else 0)
            }
            db.insertWithOnConflict("saved", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }

        override fun deleteSavedRow(postKey: String) {
            helper.writableDatabase.delete("saved", "post_key = ?", arrayOf(postKey))
        }

        override fun markSavedSynced(postKey: String, savedAtMs: Long) {
            val db = helper.writableDatabase
            val cv = ContentValues().apply {
                put("synced_to_layer", 1)
                put("pending_push", 0)
            }
            db.update(
                "saved",
                cv,
                "post_key = ? AND saved_at_ms = ?",
                arrayOf(postKey, savedAtMs.toString()),
            )
        }

        override fun loadPendingSavedDeletes(): List<PendingSavedDelete> {
            val db = helper.readableDatabase
            val out = ArrayList<PendingSavedDelete>()
            db.rawQuery(
                "SELECT post_key, deleted_at_ms FROM saved_pending_deletes ORDER BY deleted_at_ms ASC",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    out += PendingSavedDelete(
                        postKey = c.getString(0),
                        deletedAtMs = c.getLong(1),
                    )
                }
            }
            return out
        }

        override fun upsertPendingSavedDelete(postKey: String, deletedAtMs: Long) {
            val db = helper.writableDatabase
            val cv = ContentValues().apply {
                put("post_key", postKey)
                put("deleted_at_ms", deletedAtMs)
            }
            db.insertWithOnConflict("saved_pending_deletes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }

        override fun deletePendingSavedDelete(postKey: String, deletedAtMs: Long?) {
            val db = helper.writableDatabase
            if (deletedAtMs == null) {
                db.delete("saved_pending_deletes", "post_key = ?", arrayOf(postKey))
            } else {
                db.delete(
                    "saved_pending_deletes",
                    "post_key = ? AND deleted_at_ms = ?",
                    arrayOf(postKey, deletedAtMs.toString()),
                )
            }
        }

        override fun inTransaction(block: () -> Unit) {
            val db = helper.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                block()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        override fun getMeta(key: String): String? {
            val db = helper.readableDatabase
            db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { c ->
                return if (c.moveToFirst()) c.getString(0) else null
            }
        }

        override fun setMeta(key: String, value: String?) {
            val db = helper.writableDatabase
            if (value == null) {
                db.delete("meta", "key = ?", arrayOf(key))
            } else {
                val cv = ContentValues().apply {
                    put("key", key)
                    put("value", value)
                }
                db.insertWithOnConflict("meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }

        override fun loadImageInsights(limit: Int): Map<String, ImageInsight> {
            val db = helper.readableDatabase
            val out = HashMap<String, ImageInsight>()
            db.rawQuery(
                "SELECT url, ocr_text, ai_desc, updated_at_ms FROM image_insights ORDER BY updated_at_ms DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val url = c.getString(0)
                    val ocr = if (c.isNull(1)) null else c.getString(1)
                    val ai = if (c.isNull(2)) null else c.getString(2)
                    val ts = c.getLong(3)
                    out[url] = ImageInsight(url = url, ocrText = ocr, aiDescription = ai, updatedAtMs = ts)
                }
            }
            return out
        }

        override fun upsertImageInsight(insight: ImageInsight) {
            val db = helper.writableDatabase
            val cv = ContentValues().apply {
                put("url", insight.url)
                if (insight.ocrText != null) put("ocr_text", insight.ocrText) else putNull("ocr_text")
                if (insight.aiDescription != null) put("ai_desc", insight.aiDescription) else putNull("ai_desc")
                put("updated_at_ms", insight.updatedAtMs)
            }
            db.insertWithOnConflict("image_insights", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private class DbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE posts (
                    post_key TEXT PRIMARY KEY,
                    network TEXT NOT NULL,
                    sort_at_ms INTEGER NOT NULL,
                    json TEXT NOT NULL,
                    seen_at_ms INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX idx_posts_sort ON posts(sort_at_ms DESC)")
            db.execSQL("CREATE INDEX idx_posts_net_sort ON posts(network, sort_at_ms DESC)")
            db.execSQL(
                """
                CREATE TABLE saved (
                    post_key TEXT PRIMARY KEY,
                    saved_at_ms INTEGER NOT NULL,
                    json TEXT NOT NULL,
                    synced_to_layer INTEGER NOT NULL DEFAULT 0,
                    pending_push INTEGER NOT NULL DEFAULT 1
                )
                """.trimIndent(),
            )
            createSavedPendingDeletesTable(db)
            db.execSQL(
                """
                CREATE TABLE meta (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
                """.trimIndent(),
            )
            createImageInsightsTable(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                createImageInsightsTable(db)
            }
            if (oldVersion < 3) {
                db.execSQL("ALTER TABLE saved ADD COLUMN synced_to_layer INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE saved ADD COLUMN pending_push INTEGER NOT NULL DEFAULT 1")
                createSavedPendingDeletesTable(db)
            }
        }

        private fun createImageInsightsTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS image_insights (
                    url TEXT PRIMARY KEY,
                    ocr_text TEXT,
                    ai_desc TEXT,
                    updated_at_ms INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_image_insights_ts ON image_insights(updated_at_ms DESC)")
        }

        private fun createSavedPendingDeletesTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS saved_pending_deletes (
                    post_key TEXT PRIMARY KEY,
                    deleted_at_ms INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    companion object {
        private const val DB_NAME = "reed.db"
        private const val DB_VERSION = 3
        private const val MAX_TIMELINE_POSTS = 1200
        private const val MAX_PER_NETWORK_COLD_TRIM = 600
        private const val MAX_IMAGE_INSIGHTS = 1000
        private const val META_CAUGHT_UP_MS = "caught_up_ms"
        private const val META_FEED_GAPS = "feed_gaps"
        private const val META_READING_ANCHORS = "reading_anchors"
    }
}
