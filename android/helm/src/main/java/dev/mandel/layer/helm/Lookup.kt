package dev.mandel.layer.helm

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.database.AbstractWindowedCursor
import android.database.Cursor
import android.database.CursorWindow
import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOutOfMemoryException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Answers a program's db(sql, ...): what a query gives, and nothing changed by it.
 * They run one at a time in a process of their own. SQLite can be in a single
 * step for minutes, and nothing but the end of its process stops that.
 */
class Lookup(private val app: Context) {
    private val lock = Mutex()
    private var bound: ServiceConnection? = null
    private var service: ILookup? = null
    private var pid = 0

    /** {rows, note}, from the database [file]. */
    suspend fun ask(file: File, sql: String, params: JSONArray): String = lock.withLock {
        coroutineScope {
            val s = connect()
            val (from, to) = ParcelFileDescriptor.createPipe()
            var done = false
            var late = false
            // When the program is cut off too.
            val end = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { try { delay(LIMIT_MS); late = true } finally { if (!done) kill() } }
            val said = try {
                withContext(Dispatchers.IO) {
                    try { to.use { s.ask(file.path, sql, params.toString(), it) } } catch (e: RemoteException) { throw IllegalStateException("the query is too long, or couldn't be asked: ${e.message}") }
                    ParcelFileDescriptor.AutoCloseInputStream(from).use { String(it.readAllBytes()) }.also { done = it.isNotEmpty() }
                }
            } finally { end.cancel() }
            if (!done) throw IllegalStateException(if (late) "the query was stopped after ${LIMIT_MS / 1000} s; narrow it, by chat_id or with entries_fts match" else "the query was ended, maybe for the memory it took; narrow it")
            JSONObject(said).optString("error").let { if (it.isNotEmpty()) throw IllegalStateException(it) }
            said
        }
    }

    private suspend fun connect(): ILookup {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        kill()
        val got = CompletableDeferred<ILookup>()
        val c = object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName, b: IBinder) { got.complete(ILookup.Stub.asInterface(b)) }
            override fun onServiceDisconnected(n: ComponentName) {}
        }
        bound = c
        app.bindService(Intent(app, LookupService::class.java), Context.BIND_AUTO_CREATE, Runnable::run, c)
        val s = withTimeoutOrNull(10_000) { got.await() } ?: run { kill(); throw IllegalStateException("the database can't be reached now; try again") }
        pid = s.pid()
        service = s
        return s
    }

    /** Let go first, or Android would start it again. */
    @Synchronized
    private fun kill() {
        bound?.let { runCatching { app.unbindService(it) } }
        if (pid != 0) Process.killProcess(pid)
        bound = null
        service = null
        pid = 0
    }

    /** Nobody works, so its process can go. */
    suspend fun rest() = lock.withLock { kill() }

    /** A database of one chat only, so no query has a way to the others. It lasts as long as its chat's session. */
    class One(private val db: ChatDb, private val id: String, private val file: File) : AutoCloseable {
        private var was = emptyList<Long>()

        /** The file, with what's new in it. */
        fun fresh(): File {
            val now = listOf(db.file, File(db.file.path + "-wal")).flatMap { listOf(it.length(), it.lastModified()) }
            if (now != was || !file.exists()) { file.parentFile!!.mkdirs(); db.only(id, file) }
            was = now
            return file
        }

        override fun close() { file.delete(); File(file.path + "-journal").delete() }
    }

    companion object {
        /** Answers in the process it's called in. {error} says what's wrong with the query. */
        fun answer(file: File, sql: String, params: JSONArray): String = try {
            SQLiteDatabase.openDatabase(file, SQLiteDatabase.OpenParams.Builder().addOpenFlags(SQLiteDatabase.OPEN_READONLY).setErrorHandler { }.build()).use { it.ask(sql, params) }
        } catch (e: SQLiteBlobTooBigException) {
            wrong("a row is too large; take slices with substr(output, 1, 5000)")
        } catch (e: SQLiteOutOfMemoryException) {
            wrong("the query took too much memory; take slices with substr(output, 1, 5000), or narrow it")
        } catch (e: SQLiteException) {
            wrong(e.message.orEmpty().substringBefore(", while compiling"))
        } catch (e: IllegalArgumentException) {
            wrong(e.message.orEmpty())
        }

        private fun wrong(why: String) = JSONObject().put("error", why).toString()

        private fun SQLiteDatabase.ask(sql: String, params: JSONArray): String {
            // Memory-enabled lookups use the full database. Side conversations are owner-only.
            require(!Regex("side_threads|side_messages", RegexOption.IGNORE_CASE).containsMatchIn(sql)) {
                "Side chats are private"
            }
            // Where the owner went in a page they took over isn't for programs. web.tabs() says what is.
            require(!Regex("browser_tabs|tab_cards", RegexOption.IGNORE_CASE).containsMatchIn(sql)) {
                "Browser tabs are private; use web.tabs()"
            }
            val no = refused().firstOrNull { Regex("(?<![\\w$])${Regex.escape(it)}(?![\\w$])", RegexOption.IGNORE_CASE).containsMatchIn(sql) } ?: Regex("pragma_\\w*", RegexOption.IGNORE_CASE).find(sql)?.value
            require(no == null) { "$no can't be used here; to look for the word, pass it as a parameter" }
            rawQuery("pragma query_only = 1", null).use { it.moveToFirst() }
            // Only a query can stand between brackets, so it's SQLite itself that refuses all else, and whatever comes after.
            val (explain, query) = Regex("^\\s*(explain(?:\\s+query\\s+plan)?)\\s", RegexOption.IGNORE_CASE).find(sql).let { m -> (m?.groupValues?.get(1) ?: "") to sql.drop(m?.value?.length ?: 0) }
            return rawQueryWithFactory({ _, driver, table, q ->
                for (i in 0 until params.length()) when (val v = params.get(i)) {
                    JSONObject.NULL -> q.bindNull(i + 1)
                    is Boolean -> q.bindLong(i + 1, if (v) 1 else 0)
                    is Int, is Long -> q.bindLong(i + 1, (v as Number).toLong())
                    is Number -> q.bindDouble(i + 1, v.toDouble())
                    else -> q.bindString(i + 1, "$v")
                }
                SQLiteCursor(driver, table, q)
            }, "$explain select * from (${query.trim().trimEnd(';')}\n) limit ${ROWS + 1}", null, "").use(::rows)
        }

        /** What this SQLite has that can do or tell more than a query should: functions it doesn't itself call harmless, and tables that aren't in the file. */
        private fun SQLiteDatabase.refused(): List<String> =
            names("select distinct name from pragma_function_list where not flags & $INNOCUOUS") - SEARCH + (names("select name from pragma_module_list") - READ)

        private fun SQLiteDatabase.names(sql: String) = rawQuery(sql, null).use { c -> List(c.count) { c.moveToNext(); c.getString(0) } }

        /** {rows, note}: the rows as objects, and what was left out. */
        private fun rows(c: Cursor): String {
            (c as AbstractWindowedCursor).window = CursorWindow("lookup", 16L shl 20)
            val rows = JSONArray()
            var room = CHARS
            var note: String? = null
            while (c.moveToNext()) {
                if (rows.length() == ROWS) { note = "(Only the first $ROWS rows. Use limit and offset, or count in the query.)"; break }
                val o = JSONObject()
                for (i in 0 until c.columnCount) {
                    room -= c.getColumnName(i).length + 8
                    o.put(c.getColumnName(i), when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i).let { if (it.isFinite()) it else "$it" }
                        Cursor.FIELD_TYPE_BLOB -> "(${c.getBlob(i).size} bytes)"
                        else -> c.getString(i).let { s -> if (s.length <= room) s else s.take(room.coerceAtLeast(0)).also { room = 0 } }.also { room -= it.length }
                    })
                }
                rows.put(o)
                if (room <= 0) { note = "(Cut after $CHARS characters, in row ${rows.length()}. Take slices with substr(output, 1, 5000).)"; break }
            }
            return JSONObject().put("rows", rows).put("note", note).toString()
        }

        /** SQLITE_INNOCUOUS */
        private const val INNOCUOUS = 0x200000
        private val SEARCH = setOf("match", "matchinfo", "offsets", "snippet")
        private val READ = setOf("json_each", "json_tree")
        private const val ROWS = 1000
        private const val CHARS = 1_000_000
        private const val LIMIT_MS = 10_000L
    }
}

/** The other end of [Lookup], in the other process. */
class LookupService : Service() {
    /** The most SQLite may take, in all of this process. */
    override fun onCreate() = SQLiteDatabase.create(null).use { d -> d.rawQuery("pragma hard_heap_limit = ${64 shl 20}", null).use { it.moveToFirst() }; Unit }

    override fun onBind(i: Intent): IBinder = object : ILookup.Stub() {
        override fun pid() = Process.myPid()
        override fun ask(file: String, sql: String, params: String, to: ParcelFileDescriptor) {
            val said = Lookup.answer(File(file), sql, JSONArray(params)).toByteArray()
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(to).use { it.write(said) } } // whoever asked may have gone
        }
    }
}
