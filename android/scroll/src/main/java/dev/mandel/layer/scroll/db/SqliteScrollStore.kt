package dev.mandel.layer.scroll.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.PostCodec

internal class SqliteScrollStore(context: Context) : ScrollStore {
    private val helper = ScrollDb(context)

    override fun postsAfter(post: Post?, limit: Int): List<Post> {
        val where = if (post == null) "" else "WHERE (sort_at_ms,post_key) < (?,?)"
        val args = post?.let { arrayOf(it.sortAtMs.toString(), it.postKey) }
        return helper.readableDatabase.rawQuery(
            "SELECT json FROM posts $where ORDER BY sort_at_ms DESC, post_key DESC LIMIT $limit", args
        ).use { c -> buildList {
            while (c.moveToNext()) PostCodec.decode(c.getString(0))?.let(::add)
        } }
    }

    override fun putBookmark(row: Bookmark) {
        val db = helper.writableDatabase
        val cv = ContentValues().apply {
            put("post_key", row.key)
            put("saved_at_ms", row.at)
            put("json", row.post?.let(PostCodec::encode))
            put("revision", row.revision)
            put("pending", if (row.pending) 1 else 0)
            put("legacy", row.legacyJson)
            put("search", row.post?.searchText())
        }
        db.replaceOrThrow("saved", null, cv)
        db.delete("saved_media", "post_key=?", arrayOf(row.key))
        row.post?.media?.map { it.url }?.distinct()?.forEach { url ->
            db.execSQL("INSERT INTO saved_media VALUES(?,?)", arrayOf(row.key, url))
        }
    }

    override fun bookmarkKeys(): Set<String> = helper.readableDatabase.rawQuery(
        "SELECT post_key FROM saved WHERE json IS NOT NULL", null
    ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    override fun bookmark(key: String) = records("post_key=?", arrayOf(key)).singleOrNull()
    override fun pending(after: String, limit: Int) =
        records("pending=1 AND post_key>? ORDER BY post_key LIMIT $limit", arrayOf(after))

    override fun savedAfter(after: Bookmark?, limit: Int, query: String): List<Bookmark> {
        val args = mutableListOf<String>()
        val where = buildString {
            append("saved.json IS NOT NULL")
            if (after != null) {
                append(" AND (saved_at_ms, post_key) < (?,?)")
                args += after.at.toString()
                args += after.key
            }
            if (query.isNotEmpty()) {
                // instr preserves substring, punctuation and literal %/_ semantics.
                append(""" AND (instr(saved.search, ?) OR EXISTS (
                    SELECT 1 FROM saved_media m JOIN image_insights i ON m.url=i.url
                    WHERE m.post_key=saved.post_key AND instr(i.search, ?)))""")
                args += query.lowercase()
                args += query.lowercase()
            }
            append(" ORDER BY saved_at_ms DESC,post_key DESC LIMIT $limit")
        }
        return records(where, args.toTypedArray())
    }

    private fun records(where: String, args: Array<String>): List<Bookmark> =
        helper.readableDatabase.rawQuery(
            "SELECT post_key,json,saved_at_ms,revision,pending,legacy FROM saved WHERE $where", args
        ).use { c -> buildList {
            while (c.moveToNext()) {
                val post = if (c.isNull(1)) null else requireNotNull(PostCodec.decode(c.getString(1)))
                add(Bookmark(c.getString(0), post, c.getLong(2), c.getLong(3), c.getInt(4) != 0, c.getString(5)))
            }
        } }

    override fun loadInsight(url: String): ImageInsight? = helper.readableDatabase.rawQuery(
        "SELECT ocr_text,ai_desc,updated_at_ms FROM image_insights WHERE url=?", arrayOf(url)
    ).use { c ->
        if (c.moveToFirst()) ImageInsight(url, c.getString(0), c.getString(1), c.getLong(2)) else null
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
        db.update("saved", cv, "json IS NOT NULL AND post_key = ?", arrayOf(postKey))
    }

    override fun clearNetworkPosts(network: Network) {
        helper.writableDatabase.delete("posts", "network = ?", arrayOf(network.wire))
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

    override fun upsertImageInsight(insight: ImageInsight) {
        val db = helper.writableDatabase
        val cv = ContentValues().apply {
            put("url", insight.url)
            if (insight.ocrText != null) put("ocr_text", insight.ocrText) else putNull("ocr_text")
            if (insight.aiDescription != null) put("ai_desc", insight.aiDescription) else putNull("ai_desc")
            put("updated_at_ms", insight.updatedAtMs)
            put("search", listOfNotNull(insight.ocrText, insight.aiDescription).joinToString("\n").lowercase())
        }
        db.insertWithOnConflict("image_insights", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }
}

private class ScrollDb(context: Context) : SQLiteOpenHelper(context, "scroll.db", null, 1) {
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE posts(post_key TEXT PRIMARY KEY, network TEXT, sort_at_ms INTEGER, json TEXT, seen_at_ms INTEGER)")
        db.execSQL("CREATE INDEX timeline ON posts(sort_at_ms DESC,post_key DESC)")
        db.execSQL("CREATE INDEX source ON posts(network,sort_at_ms DESC,post_key DESC)")
        db.execSQL("""CREATE TABLE saved(post_key TEXT PRIMARY KEY, saved_at_ms INTEGER, json TEXT,
            revision INTEGER, pending INTEGER, legacy TEXT, search TEXT)""")
        db.execSQL("CREATE INDEX archive ON saved(saved_at_ms DESC,post_key DESC)")
        db.execSQL("CREATE INDEX outbox ON saved(post_key) WHERE pending=1")
        db.execSQL("CREATE TABLE saved_media(post_key TEXT,url TEXT, PRIMARY KEY(post_key,url))")
        db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY,value TEXT)")
        db.execSQL("CREATE TABLE image_insights(url TEXT PRIMARY KEY,ocr_text TEXT,ai_desc TEXT,updated_at_ms INTEGER,search TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Missing Scroll schema migration")
}
