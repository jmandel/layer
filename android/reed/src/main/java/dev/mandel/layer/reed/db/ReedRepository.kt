package dev.mandel.layer.reed.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.mandel.layer.reed.model.ImageInsight
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.PostCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local SQLite WAL store + in-memory identity-preserving cache for Reed.
 *
 * SQLite is read once at cold-start `hydrate()`; incremental upserts merge into
 * an in-memory map, preserve existing `Post` object identity when unchanged (so
 * Compose skips unchanged rows with zero GC churn), and persist only the delta.
 */
class ReedRepository(context: Context) {
    private val helper = DbHelper(context.applicationContext)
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

    fun hydrate() {
        synchronized(writeLock) {
            trimOldCacheLocked()
            val loadedPosts = loadPosts(limit = MAX_TIMELINE_POSTS)
            postMap.clear()
            for (p in loadedPosts) postMap[p.postKey] = p
            val loadedSaved = loadSaved()
            val caughtUp = getMeta("caught_up_ms")?.toLongOrNull() ?: 0L
            val insights = loadImageInsights()
            _posts.value = loadedPosts
            _saved.value = loadedSaved
            _savedKeys.value = loadedSaved.mapTo(HashSet()) { it.postKey }
            _caughtUpMs.value = caughtUp
            _imageInsights.value = insights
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

            val db = helper.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                for (effective in changed) {
                    val cv = ContentValues().apply {
                        put("post_key", effective.postKey)
                        put("network", effective.network.wire)
                        put("sort_at_ms", effective.sortAtMs)
                        put("json", PostCodec.encode(effective))
                        put("seen_at_ms", nowMs)
                    }
                    db.insertWithOnConflict("posts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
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
            val db = helper.writableDatabase
            val cv = ContentValues().apply {
                put("json", PostCodec.encode(updated))
            }
            db.update("posts", cv, "post_key = ?", arrayOf(updated.postKey))
            db.update("saved", cv, "post_key = ?", arrayOf(updated.postKey))
        }
    }

    fun clearNetworkPosts(network: Network) {
        synchronized(writeLock) {
            helper.writableDatabase.delete("posts", "network = ?", arrayOf(network.wire))
            val it = postMap.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.network == network) it.remove()
            }
            publishSortedLocked()
        }
    }

    fun toggleSaved(post: Post, nowMs: Long = System.currentTimeMillis()): Boolean {
        val nowSaved: Boolean
        synchronized(writeLock) {
            val db = helper.writableDatabase
            val exists = _savedKeys.value.contains(post.postKey)
            if (exists) {
                db.delete("saved", "post_key = ?", arrayOf(post.postKey))
                nowSaved = false
            } else {
                val cv = ContentValues().apply {
                    put("post_key", post.postKey)
                    put("saved_at_ms", nowMs)
                    put("json", PostCodec.encode(post))
                }
                db.insertWithOnConflict("saved", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                nowSaved = true
            }
            val list = loadSaved()
            _saved.value = list
            _savedKeys.value = list.mapTo(HashSet()) { it.postKey }
        }
        return nowSaved
    }

    /** Reconciles local saved archive with the authoritative Layer collection snapshot. */
    fun syncRemoteSaved(entries: List<Pair<Post, Long>>) {
        synchronized(writeLock) {
            val db = helper.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                val remoteKeys = entries.mapTo(HashSet()) { it.first.postKey }
                val localKeys = _savedKeys.value
                for (removed in localKeys - remoteKeys) {
                    db.delete("saved", "post_key = ?", arrayOf(removed))
                }
                for ((post, savedAt) in entries) {
                    val cv = ContentValues().apply {
                        put("post_key", post.postKey)
                        put("saved_at_ms", savedAt)
                        put("json", PostCodec.encode(post))
                    }
                    db.insertWithOnConflict("saved", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            val list = loadSaved()
            _saved.value = list
            _savedKeys.value = list.mapTo(HashSet()) { it.postKey }
        }
    }

    fun setCaughtUpMs(ms: Long) {
        if (ms <= 0L) return
        setMeta("caught_up_ms", ms.toString())
        _caughtUpMs.value = ms
    }

    fun getMeta(key: String): String? {
        val db = helper.readableDatabase
        db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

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
            val db = helper.writableDatabase
            val cv = ContentValues().apply {
                put("url", merged.url)
                if (merged.ocrText != null) put("ocr_text", merged.ocrText) else putNull("ocr_text")
                if (merged.aiDescription != null) put("ai_desc", merged.aiDescription) else putNull("ai_desc")
                put("updated_at_ms", merged.updatedAtMs)
            }
            db.insertWithOnConflict("image_insights", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            val next = HashMap(_imageInsights.value)
            next[url] = merged
            _imageInsights.value = next
            return merged
        }
    }

    fun setMeta(key: String, value: String?) {
        synchronized(writeLock) {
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
    }

    private fun publishSortedLocked() {
        val sorted = postMap.values.sortedByDescending { it.sortAtMs }
        _posts.value = if (sorted.size > MAX_TIMELINE_POSTS) sorted.take(MAX_TIMELINE_POSTS) else sorted
    }

    /** Cold-start-only cache trim by `seen_at_ms` so active pagination never drops loaded pages. */
    private fun trimOldCacheLocked() {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for (net in Network.entries) {
                db.execSQL(
                    """
                    DELETE FROM posts WHERE network = ? AND post_key NOT IN (
                        SELECT post_key FROM posts WHERE network = ? ORDER BY seen_at_ms DESC LIMIT ?
                    )
                    """.trimIndent(),
                    arrayOf<Any>(net.wire, net.wire, MAX_PER_NETWORK_COLD_TRIM),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun loadPosts(limit: Int): List<Post> {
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

    private fun loadSaved(): List<Post> {
        val db = helper.readableDatabase
        val out = ArrayList<Post>()
        db.rawQuery("SELECT json FROM saved ORDER BY saved_at_ms DESC", null).use { c ->
            while (c.moveToNext()) {
                PostCodec.decode(c.getString(0))?.let(out::add)
            }
        }
        return out
    }

    private fun loadImageInsights(): Map<String, ImageInsight> {
        val db = helper.readableDatabase
        val out = HashMap<String, ImageInsight>()
        db.rawQuery(
            "SELECT url, ocr_text, ai_desc, updated_at_ms FROM image_insights ORDER BY updated_at_ms DESC LIMIT ?",
            arrayOf(MAX_IMAGE_INSIGHTS.toString()),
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
                    json TEXT NOT NULL
                )
                """.trimIndent(),
            )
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
    }

    companion object {
        private const val DB_NAME = "reed.db"
        private const val DB_VERSION = 2
        private const val MAX_TIMELINE_POSTS = 1200
        private const val MAX_PER_NETWORK_COLD_TRIM = 600
        private const val MAX_IMAGE_INSIGHTS = 1000
    }
}
