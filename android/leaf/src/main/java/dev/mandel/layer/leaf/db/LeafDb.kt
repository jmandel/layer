package dev.mandel.layer.leaf.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.mandel.layer.leaf.core.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

const val BOOK = "leaf.book"
const val POSITION = "leaf.position"
const val MARK = "leaf.mark"
const val MEMBER = "leaf.member"
const val CATALOG = "leaf.catalog"
val collections = listOf(BOOK, POSITION, MEMBER, MARK, CATALOG)

data class Key(val collection: String, val id: String)
data class Row(val key: Key, val fields: Fields, val base: Fields?, val removed: Boolean,
               val dirty: Boolean, val revision: Long, val eligible: Long)

fun JSONObject.strings(): Fields = keys().asSequence().associateWith { getString(it) }
fun Branch.encode() = JSONObject().put("value", value).put("time", time).put("progress", progress)
    .put("clock", JSONObject(vector)).toString()
fun branch(writer: String, raw: String): Branch? = runCatching {
    val json = JSONObject(raw)
    val vector = json.getJSONObject("clock").strings().mapValues { it.value.toLong() }
    Branch(writer, json.getString("value"), json.getLong("time"), vector, json.optDouble("progress", 0.0))
}.getOrNull()

// Each row owns a revisioned outbox entry and three-way base. Local files are never records.
class LeafDb(context: Context) : SQLiteOpenHelper(context, "leaf.db", null, 1) {
    val dir = File(context.filesDir, "books")
    val changes = MutableStateFlow(0L)
    val libraryChanges = MutableStateFlow(0L)
    val markChanges = MutableStateFlow(0L)
    val writer by lazy {
        val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
        prefs.getString("writer", null) ?: UUID.randomUUID().toString().also {
            check(prefs.edit().putString("writer", it).commit())
        }
    }
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE record(coll TEXT, id TEXT, owner TEXT, fields TEXT NOT NULL,
            base TEXT, removed INTEGER, dirty INTEGER, revision INTEGER, eligible INTEGER, PRIMARY KEY(coll,id))""")
        db.execSQL("CREATE INDEX byBook ON record(coll,owner,removed)")
        db.execSQL("CREATE INDEX pending ON record(dirty,eligible)")
        db.execSQL("CREATE TABLE copy(book TEXT PRIMARY KEY, bytes INTEGER)")
        db.execSQL("CREATE TABLE draft(coll TEXT,id TEXT,fields TEXT,PRIMARY KEY(coll,id))")
        db.execSQL("""CREATE TABLE block(id INTEGER PRIMARY KEY,book TEXT,unit INTEGER,ordinal INTEGER,
            body TEXT NOT NULL, UNIQUE(book,unit,ordinal))""")
        db.execSQL("CREATE VIRTUAL TABLE terms USING fts4(body,tokenize=unicode61)")
        db.execSQL("CREATE TRIGGER prune AFTER DELETE ON block BEGIN DELETE FROM terms WHERE docid=old.id; END")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = error("Unsupported Leaf database version")

    // Library metadata can paint immediately. Refresh it if a stale copy disappeared.
    fun reconcileCopies() = write(notify = false) {
        val known = mutableSetOf<String>()
        rawQuery("SELECT book FROM copy", null).use {
            while (it.moveToNext()) known.add(it.getString(0))
        }
        var missing = false
        for (id in known) if (!file(id).isFile) {
            missing = true
            delete("copy", "book=?", arrayOf(id))
            delete("block", "book=?", arrayOf(id))
            cover(id).delete()
        }
        val orphan = Regex("[0-9a-f]{64}(\\.jpg)?")
        val expired = System.currentTimeMillis() - 60_000
        for (item in dir.listFiles().orEmpty()) {
            if (item.name.startsWith("import-") && item.lastModified() < expired) item.delete()
            if (item.name.matches(orphan) && item.name.removeSuffix(".jpg") !in known) item.delete()
        }
        execSQL("DELETE FROM block WHERE book NOT IN (SELECT book FROM copy)")
        missing
    }.also { if (it) libraryChanges.update { n -> n + 1 } }

    fun file(id: String) = File(dir, id.also { require(it.matches(Regex("[0-9a-f]{64}"))) })
    fun cover(id: String) = File(dir, file(id).name + ".jpg")

    fun <T> write(notify: Boolean = true, collection: String? = BOOK, block: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        val result = try { db.block().also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
        if (notify) {
            when (collection) {
                BOOK, MEMBER, POSITION -> libraryChanges.update { it + 1 }
                MARK -> markChanges.update { it + 1 }
            }
            changes.update { it + 1 }
        }
        return result
    }

    fun rows(coll: String, id: String? = null, owner: String? = null, deleted: Boolean = false, pending: Boolean = false): List<Row> {
        val args = listOfNotNull(coll, id, owner)
        val sql = "SELECT id,fields,base,removed,dirty,revision,eligible FROM record WHERE coll=?" +
            (if (id == null) "" else " AND id=?") + (if (owner == null) "" else " AND owner=?") +
            (if (deleted) "" else " AND removed=0") + (if (pending) " AND dirty=1" else "")
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) with(cursor) {
                    add(Row(Key(coll, getString(0)), JSONObject(getString(1)).strings(),
                        getString(2)?.let { JSONObject(it).strings() }, getInt(3) != 0, getInt(4) != 0,
                        getLong(5), getLong(6)))
                }
            }
        }
    }

    fun get(key: Key) = rows(key.collection, key.id, deleted = true).firstOrNull()

    fun put(row: Row) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO record VALUES(?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(
            row.key.collection, row.key.id, row.fields["book"] ?: row.key.id, JSONObject(row.fields).toString(),
            row.base?.let { JSONObject(it).toString() }, if (row.removed) 1 else 0, if (row.dirty) 1 else 0,
            row.revision, row.eligible))
    }

    // Called only from a write transaction.
    fun change(key: Key, patch: Fields = emptyMap(), remove: Boolean = false, delay: Long = 0) {
        val old = get(key)
        val data = old?.fields.orEmpty() + patch
        if (old?.fields == data && old.removed == remove) return
        put(Row(key, data, if (old?.removed == true && !remove) mapOf("_deleted" to "1") else old?.base, remove, true, (old?.revision ?: 0) + 1, System.currentTimeMillis() + delay))
    }

    fun library(): List<Book> {
        val copies = readableDatabase.rawQuery("SELECT book FROM copy", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        val labels = rows(MEMBER).groupBy { it.fields["book"] }
        val places = rows(POSITION).groupBy { it.fields["book"] }
        return rows(BOOK).mapNotNull { row ->
            val f = row.fields
            val id = row.key.id
            if (!id.matches(Regex("[0-9a-f]{64}"))) return@mapNotNull null
            val versions = places[id].orEmpty().mapNotNull { branch(it.key.id.substringAfter('~'), it.fields["state"].orEmpty()) }
            Book(id, f["title"] ?: return@mapNotNull null, f["author"].orEmpty(), f["format"].orEmpty(),
                f["added"]?.toLongOrNull() ?: 0, id in copies, f["finished"].toBoolean(),
                labels[id].orEmpty().mapNotNull { it.fields["label"] }.toSet(), heads(versions, writer), f["source"].orEmpty())
        }
    }

    fun metadata(book: Book, title: String, author: String, labels: Set<String>, finished: Boolean) = write {
        val patch = buildMap {
            if (title != book.title) put("title", title)
            if (author != book.author) put("author", author)
            if (finished != book.finished) put("finished", finished.toString())
        }
        if (patch.isNotEmpty()) change(Key(BOOK, book.id), patch)
        for (label in labels + book.labels) {
            if ((label in labels) == (label in book.labels)) continue
            change(Key(MEMBER, book.id + "~" + digest(label)), mapOf("book" to book.id, "label" to label), label !in labels)
        }
    }

    // Local progress wakes the outbox. The controller refreshes Recents on close.
    fun savePlace(book: String, place: Branch) = write(collection = null) {
        change(Key(POSITION, "$book~$writer"), mapOf("book" to book, "state" to place.encode()), delay = 2000)
    }

    fun marks(book: String): List<Mark> = rows(MARK, owner = book).mapNotNull { row ->
        val f = row.fields
        val anchor = runCatching { JSONObject(f.getValue("anchor")) }.getOrNull() ?: return@mapNotNull null
        if (!anchor.has("locator")) return@mapNotNull null
        val notes = f.filterKeys { it.startsWith("note_") }.mapNotNull { branch(it.key.removePrefix("note_"), it.value) }
        val quote = anchor.optString("quote")
        val unit = anchor.optInt("unit")
        Mark(row.key.id, book, anchor.getString("locator"), unit, f["label"].orEmpty(), quote,
            f["ink"]?.toIntOrNull()?.takeIf { it in inks.indices } ?: -1,
            if (anchor.has("start") && anchor.has("end")) Passage(unit, anchor.optInt("start"), anchor.optInt("end"), quote) else null,
            heads(notes, writer))
    }.sortedWith(compareBy({ it.unit }, { it.passage?.start ?: 0 }))

    fun saveMark(mark: Mark, note: String, resolve: Boolean = false, originalInk: Int? = null) = write(collection = MARK) {
        val key = Key(MARK, mark.id)
        val old = get(key)
        val anchor = JSONObject().put("unit", mark.unit).put("locator", mark.locator).put("quote", mark.quote)
            .put("start", mark.passage?.start).put("end", mark.passage?.end)
        val fields = mutableMapOf("book" to mark.book, "ink" to mark.ink.toString(),
            "anchor" to anchor.toString(), "label" to mark.label)
        if (old != null) {
            // The annotation may have changed on another device while this sheet was open.
            fields.keys.retainAll(if (originalInk != mark.ink) setOf("ink") else emptySet())
        }
        if (resolve || note != mark.notes.firstOrNull()?.value.orEmpty()) {
            val clock = emptyMap<String, Long>().advance(writer, mark.notes.map { it.vector })
            fields["note_$writer"] = Branch(writer, note, System.currentTimeMillis(), clock).encode()
        }
        if (old?.removed != true) change(key, fields)
    }
}
