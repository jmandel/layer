package dev.mandel.layer.reed.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.PostCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local SQLite WAL store for Reed's unified timeline, saved archive, and reading
 * boundary. Uses `beginTransactionNonExclusive()` for writes and publishes snapshots
 * monotonically under `writeLock` so concurrent refreshes can never regress state.
 */
class ReedRepository(context: Context) {
    private val helper = DbHelper(context.applicationContext)
    private val writeLock = Any()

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

    fun hydrate() {
        synchronized(writeLock) {
            trimOldCacheLocked()
            val loadedPosts = loadPosts(limit = MAX_TIMELINE_POSTS)
            val loadedSaved = loadSaved()
            val caughtUp = getMeta("caught_up_ms")?.toLongOrNull() ?: 0L
            _posts.value = loadedPosts
            _saved.value = loadedSaved
            _savedKeys.value = loadedSaved.mapTo(HashSet()) { it.postKey }
            _caughtUpMs.value = caughtUp
            _loaded.value = true
        }
    }

    fun upsertPosts(incoming: List<Post>, nowMs: Long = System.currentTimeMillis()): Int {
        if (incoming.isEmpty()) return 0
        var inserted = 0
        synchronized(writeLock) {
            val db = helper.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                for (post in incoming) {
                    val existingSort = existingSortAtMs(db, post.postKey)
                    if (existingSort == null) inserted++
                    // Preserve original first-seen sortAtMs for X reposts so refreshing doesn't shuffle the feed.
                    val effective = if (post.network == Network.X && post.repostedBy != null && existingSort != null) {
                        post.copy(sortAtMs = existingSort)
                    } else {
                        post
                    }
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
            _posts.value = loadPosts(limit = MAX_TIMELINE_POSTS)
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

    /** Persists a patched post on Dispatchers.IO without replacing newer concurrent state. */
    fun persistPost(updated: Post) {
        synchronized(writeLock) {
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
            _posts.value = loadPosts(limit = MAX_TIMELINE_POSTS)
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

    private fun existingSortAtMs(db: SQLiteDatabase, postKey: String): Long? {
        db.rawQuery("SELECT sort_at_ms FROM posts WHERE post_key = ?", arrayOf(postKey)).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else null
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
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        private const val DB_NAME = "reed.db"
        private const val DB_VERSION = 1
        private const val MAX_TIMELINE_POSTS = 1200
        private const val MAX_PER_NETWORK_COLD_TRIM = 600
    }
}
