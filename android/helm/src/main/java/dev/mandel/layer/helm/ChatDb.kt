package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.*
import android.content.ContentValues
import android.database.AbstractWindowedCursor
import android.database.Cursor
import android.database.CursorWindow
import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import dev.mandel.layer.helm.web.BrowserTabStore
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The chats on disk, in [file]. Everything Helm itself does there happens on
 * one thread, so nothing sees or writes half of anything; programs read it by
 * a connection of their own (see [Lookup]). [old] is where each chat was once
 * a JSON file.
 *
 * What SQLite can't do ends here: a chat it can't read is in [lost], a damaged
 * file is replaced, and what can't be written is thrown for [Store] to try again.
 */
class ChatDb(val file: File, private val old: File) {
    @Volatile private var thread: Thread? = null
    private val queue = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "chats").apply { isDaemon = true; thread = this } }
        .apply { setKeepAliveTime(10, TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }

    /** Chats that couldn't be read when that was last tried. */
    val lost = MutableStateFlow<Set<String>>(emptySet())

    /** Old files that couldn't be read. They stay where they are, and are tried again when Helm next starts. */
    @Volatile var unread: Set<String> = emptySet()
        private set

    /** Damaged databases that were put aside. */
    @Volatile var aside: List<String> = emptyList()
        private set

    /** Whether some chat may use files that nobody here knows of, so that none may be deleted. */
    val unsure get() = !imported || unread.isNotEmpty() || aside.isNotEmpty() || lost.value.isNotEmpty()

    /** When the last of those was put aside. */
    @Volatile private var broke = 0L

    /** Told when a damaged one was replaced, so that those open can be written again. */
    var replaced: () -> Unit = {}

    private var opened: SQLiteDatabase? = null

    /**
     * The only way to the database, so that nothing meets damage unprepared: [f]
     * is done, and if the database turns out to be damaged, once more with a new
     * one. It mustn't be called from within itself.
     */
    internal fun <T> db(f: SQLiteDatabase.() -> T): T = on {
        try { f(opened ?: open()) } catch (e: SQLiteDatabaseCorruptException) {
            if (tried) throw e
            mend()
            f(open()).also { replaced() }
        }
    }

    private fun open(): SQLiteDatabase {
        swap()
        // Empty where there was one isn't new. SQLite would make a new one of it, and delete its log.
        if (made.exists() && file.length() == 0L) { putAside(System.currentTimeMillis()); made.delete() }
        // What follows damage in the log, SQLite leaves out without a word, and then writes over.
        val log = File(file.path + "-wal")
        val cut = cutShort(log)
        if (cut) log.copyTo(File("${file.path}.damaged-${System.currentTimeMillis()}-wal"), overwrite = true)
        val d = try { at(file) } catch (e: SQLiteDatabaseCorruptException) { mend(); swap(); at(file) }
        d.execSQL("CREATE TABLE IF NOT EXISTS agent_limits(root_id TEXT PRIMARY KEY,disabled TEXT NOT NULL,privateData INTEGER NOT NULL)")
        d.execSQL("DELETE FROM agent_limits")
        made.createNewFile()
        if (cut) runCatching { d.all("pragma wal_checkpoint(truncate)") {} } // or it would be found again
        aside = file.absoluteFile.parentFile!!.list { _, n -> n.startsWith("${file.name}.damaged") }.orEmpty().toList()
        broke = aside.maxOfOrNull { it.substringAfter("damaged-").substringBefore('-').toLongOrNull() ?: 0 } ?: 0
        opened = d
        return d
    }

    // ---- damage ----

    /** There once it has been made. */
    private val made = File(file.path + ".made")
    private val mended = File(file.path + ".mended")
    private var tried = false
    /** Chats written since then. What others were before may not be what's there now. */
    private val sure = HashSet<String>()

    /** Makes a new one of all that can still be read, for [swap] to put in place of the damaged one, which is kept: someone may get more out of it. If that fails for now, nothing has changed. */
    private fun mend() {
        opened?.close()
        opened = null
        val new = File(file.path + ".new")
        fun clear() { new.delete(); File(new.path + "-journal").delete() }
        clear()
        try {
            if (new.absoluteFile.parentFile!!.usableSpace < file.length()) throw SQLiteFullException("too little space to repair Helm's chats")
            Log.w("Helm", "chats were damaged: " + at(new, log = false).use { it.salvage(file) })
        } catch (e: Throwable) { clear(); throw e }
        // Those whose old files are still there come back from them.
        imported = false
        new.renameTo(mended)
        clear()
        tried = true
    }

    /** Puts a mended one in place. The other goes first, with its log, and if that's cut short it goes on from there. */
    private fun swap() {
        if (!mended.exists()) return
        putAside(mended.lastModified())
        mended.renameTo(file)
    }

    private fun putAside(at: Long) {
        val to = "${file.path}.damaged-$at"
        for (end in listOf("", "-wal", "-shm")) File(file.path + end).let { if (it.exists()) it.renameTo(File(to + end)) }
        File(to).createNewFile() // so it's known even if nothing was left
    }

    private fun at(f: File, log: Boolean = true, tables: List<String> = TABLES + BESIDE): SQLiteDatabase {
        val how = SQLiteDatabase.OpenParams.Builder().addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or if (log) SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING else 0)
            .setSynchronousMode("FULL")
            .setErrorHandler { } // Android's own deletes a database it finds damaged
        val d = SQLiteDatabase.openDatabase(f, how.build())
        try {
            if (d.version == 0 && f == file && made.exists()) throw SQLiteDatabaseCorruptException("the chats are gone from it")
            check(d.version in 0..20) { "Unsupported chat database" }
            if (d.version == 0) d.transact { tables.forEach(::execSQL); version = 20 }
            if (d.version < 3) d.transact {
                if ("shown" !in all("pragma table_info(entries)") { getString(1) }) execSQL("alter table entries add column shown text")
                for (column in listOf("origin_routine_id text", "origin_run_id text")) {
                    if (column.substringBefore(' ') !in all("pragma table_info(chats)") { getString(1) }) execSQL("alter table chats add column $column")
                }
                if ("routine_run_id" !in all("pragma table_info(entries)") { getString(1) }) execSQL("alter table entries add column routine_run_id text")
                execSQL("create index if not exists routine_chats on chats(origin_routine_id,updated_at desc)")
                version = 3
            }
            if (d.version < 4) d.transact {
                TRACE_SCHEMA.forEach(::execSQL)
                version = 4
            }
            if (d.version < 5) d.transact {
                val cols = all("pragma table_info(turn_traces)") { getString(1) }
                for (column in listOf("offer_id text", "upstream text", "served_tier text")) {
                    if (column.substringBefore(' ') !in cols) execSQL("alter table turn_traces add column $column")
                }
                version = 5
            }
            if (d.version < 6) d.transact {
                for ((table, columns) in ADDITIONS) {
                    val existing = all("pragma table_info($table)") { getString(1) }
                    for (column in columns) if (column.substringBefore(' ') !in existing)
                        execSQL("alter table $table add column $column")
                }
                version = 6
            }
            if (d.version < 7) d.transact {
                // Lookup.One copies the transcript schema alone. Older full databases
                // may predate coordination entirely, in which case create it below.
                if (tables !== TABLES) {
                    val columns = all("pragma table_info(agent_messages)") { getString(1) }
                    if (columns.isNotEmpty() && "root_unreported" !in columns)
                        execSQL("alter table agent_messages add column root_unreported integer not null default 0")
                    COORDINATION.forEach(::execSQL)
                }
                version = 7
            }
            if (d.version < 8) d.transact {
                if ("promoted_at" in all("pragma table_info(chats)") { getString(1) }) {
                    execSQL("drop index if exists routine_chats")
                    execSQL("alter table chats drop column promoted_at")
                    execSQL("create index routine_chats on chats(origin_routine_id,updated_at desc)")
                }
                version = 8
            }
            if (d.version < 9) d.transact {
                if (tables !== TABLES) SIDE_SCHEMA.forEach(::execSQL)
                version = 9
            }
            if (d.version < 10) d.transact {
                // Transcript-only lookup copies have no coordination tables.
                val columns = all("pragma table_info(agent_groups)") { getString(1) }
                if (columns.isNotEmpty() && "scheduled_claim" !in columns)
                    execSQL("alter table agent_groups add column scheduled_claim text")
                version = 10
            }
            if (d.version < 11) d.transact {
                // Earlier deliveries did not distinguish explicit recipients from any-post subscribers.
                // Preserve them as addressed without reinterpreting historical message text.
                val columns = all("pragma table_info(agent_deliveries)") { getString(1) }
                if (columns.isNotEmpty() && "addressed" !in columns)
                    execSQL("alter table agent_deliveries add column addressed integer not null default 1")
                version = 11
            }
            if (d.version < 12) d.transact {
                if (count("select count(*) from sqlite_master where type='table' and name='agent_members'") != 0L) {
                    execSQL("alter table agent_members rename to old_members")
                    execSQL(MEMBERS)
                    val columns = "root_id,chat_id,parent_id,name,kind,role,state,generation,wait_since,mentions_only,created_at,updated_at"
                    execSQL("insert into agent_members($columns) select $columns from old_members")
                    execSQL("drop table old_members")
                    execSQL("""update agent_members set state='killed' where generation <
                        (select generation from agent_groups where root_id=agent_members.root_id)""")
                    execSQL(LIVE_NAME)
                }
                version = 12
            }
            if (d.version < 13) d.transact {
                TRACE_SCHEMA.forEach(::execSQL)
                version = 13
            }
            if (d.version < 14) d.transact {
                if (tables !== TABLES) COMMENT_SCHEMA.forEach(::execSQL)
                version = 14
            }
            if (d.version < 15) d.transact {
                if (tables !== TABLES) VOICE_SCHEMA.forEach(::execSQL)
                version = 15
            }
            if (d.version < 16) d.transact {
                val existing = all("pragma table_info(chats)") { getString(1) }
                for (column in ADDITIONS.getValue("chats")) if (column.substringBefore(' ') !in existing)
                    execSQL("alter table chats add column $column")
                // What was answered before this was kept counts as read.
                execSQL("update chats set seen_at = ?", arrayOf(System.currentTimeMillis()))
                // Previews used to stop at "Here's what I found:". A copy for programs is filled anew anyway.
                if (tables !== TABLES) for (id in all("select id from chats where typeof(id) = 'text' and rtrim(cast(summary as text)) like '%:'") { getString(0) }) {
                    val better = runCatching { chat(id, whole = false)?.summary }.getOrNull() ?: continue
                    execSQL("update chats set summary = ? where id = ?", arrayOf(better.sound(), id))
                }
                version = 16
            }
            if (d.version < 17) d.transact {
                fun columns(table: String) = all("pragma table_info($table)") { getString(1) }
                val calls = columns("voice_calls")
                if (calls.isNotEmpty()) {
                    if ("connected_at" !in calls) execSQL("alter table voice_calls add column connected_at integer")
                    if ("origin_entry_id" !in calls) execSQL("alter table voice_calls add column origin_entry_id text")
                    if (columns("voice_call_entries").isNotEmpty()) {
                        // Whatever its state: one the update itself cut off is only marked as ended after this.
                        execSQL("""update voice_calls set connected_at = started_at
                            where connected_at is null and exists (
                                select 1 from voice_call_entries where call_id = voice_calls.id and speaker = 'REMOTE')""")
                    }
                }
                val members = columns("agent_members")
                if (members.isNotEmpty() && "origin_entry_id" !in members)
                    execSQL("alter table agent_members add column origin_entry_id text")
                version = 17
            }
            if (d.version < 18) d.transact {
                if (tables !== TABLES) TAB_SCHEMA.forEach(::execSQL)
                version = 18
            }
            if (d.version < 19) d.transact {
                val calls = all("pragma table_info(voice_calls)") { getString(1) }
                if (calls.isNotEmpty() && "attached" !in calls) {
                    execSQL("alter table voice_calls add column attached integer not null default 0")
                }
                version = 19
            }
            if (d.version < 20) d.transact {
                val traces = all("pragma table_info(turn_traces)") { getString(1) }
                if (traces.isNotEmpty() && "cost_micros_usd" !in traces) {
                    execSQL("alter table turn_traces add column cost_micros_usd integer")
                }
                version = 20
            }
            d.count("select count(*) from chats")
        } catch (e: Exception) { d.close(); throw e }
        return d
    }

    /** Runs [f] on the one thread, after all that's waiting, and gives what it gives. Not for the main thread: a long write may be going on. */
    fun <T> on(f: () -> T): T = if (Thread.currentThread() === thread) f() else
        try { queue.submit(f).get() } catch (e: ExecutionException) { throw e.cause!! }

    fun later(ms: Long = 0, f: () -> Unit) { queue.schedule(f, ms, TimeUnit.MILLISECONDS) }

    fun close() { on { opened?.close(); opened = null }; queue.shutdown() }

    // ---- chats ----

    private data class EntryStats(val createdAt: Long, val turns: Int, val tools: Int)

    /** Newest first. One odd row mustn't keep the others from Home, so whatever is in it is taken as text. */
    fun heads(): List<Head> = db {
        val stats = runCatching {
            all(
                "select chat_id, min(at), sum(case when kind = 'OWNER' then 1 else 0 end), sum(case when kind = 'TOOL' then 1 else 0 end) from entries group by chat_id",
            ) {
                getString(0) to EntryStats(getLong(1), getInt(2), getInt(3))
            }.toMap()
        }.getOrDefault(emptyMap())
        all(
            """select id, cast(title as text), cast(summary as text), cast(updated_at as integer),
               cast(origin_routine_id as text), cast(origin_run_id as text),
               coalesce(cast(tokens_in as integer), 0), coalesce(cast(tokens_out as integer), 0),
               coalesce(cast(model as text), ''), cast(account as text), cast(model_id as text), pinned_at, archived_at,
               coalesce(cast(answered_at as integer), 0), coalesce(cast(seen_at as integer), 0)
               from chats where agent_root_id is null and typeof(id) = 'text' order by updated_at desc""",
        ) {
            val id = getString(0)
            val summary = getString(2)
            val updatedAt = getLong(3)
            val st = stats[id]
            val account = getString(9)
            Head(
                id = id,
                title = getString(1),
                summary = summary,
                updatedAt = updatedAt,
                originRoutineId = getString(4),
                originRunId = getString(5),
                createdAt = st?.createdAt?.takeIf { it > 0 } ?: updatedAt,
                tokensIn = getLong(6),
                tokensOut = getLong(7),
                modelLabel = getString(8),
                modelId = getString(10),
                pinnedAt = if (isNull(11)) null else getLong(11),
                archivedAt = if (isNull(12)) null else getLong(12),
                onPhone = account == ModelChoice.ON_PHONE,
                turns = st?.turns ?: 0,
                tools = st?.tools ?: 0,
                hasPendingQuestion = summary.startsWith("Question · "),
                answeredAt = getLong(13),
                seenAt = getLong(14),
            )
        }
    }

    /** Keep Home's order and its newer, possibly unsaved titles and summaries. */
    internal suspend fun search(heads: List<Head>, query: String): List<Head> = withContext(Dispatchers.IO) {
        val term = query.trim()
        if (term.isEmpty() || heads.isEmpty()) return@withContext heads
        // A quoted phrase with a prefix on the word being typed. No user-supplied FTS syntax.
        val phrase = WORD.findAll(term).joinToString(" ") { it.value }
        val messages = if (phrase.isEmpty()) emptySet() else try {
            db {
                all(
                    """select distinct e.chat_id from entries_fts join entries e on e.n = entries_fts.docid
                       where entries_fts.text match ? and e.kind in ('OWNER', 'SAY')""",
                    "\"$phrase*\"",
                ) { getString(0) }.toSet()
            }
        } catch (_: SQLiteException) {
            // Titles and summaries are still useful while the database is unavailable.
            emptySet()
        }
        heads.filter { it.id in messages || it.title.contains(term, ignoreCase = true) || it.summary.contains(term, ignoreCase = true) }
    }

    /** Null if there's none, or it's [lost]. */
    fun read(id: String): Chat? = tryRead(id) {
        if (!imported) bring(File(old, "$id.json")) // wanted before its turn
        db { chat(id, whole = true) }
    }

    /** Reads a chat and its local per-turn traces in one serialized database turn. */
    fun readWithTraces(id: String): Pair<Chat, List<TurnTrace>>? = on {
        val chat = read(id) ?: return@on null
        val traces = runCatching { db { traces(id) } }.getOrDefault(emptyList())
        chat to traces
    }

    /** Local-only diagnostic traces for [id], oldest first. */
    fun traces(id: String): List<TurnTrace> = db { traces(id) }

    internal val artifactComments = ArtifactComments(this)
    internal val browserTabs = BrowserTabStore(this)

    private val revision = MutableStateFlow(0L)
    internal val traceRevision = revision.asStateFlow()

    internal fun activitySnapshot(now: Long) = db { readActivity(now) }

    /** Idempotently writes one or more diagnostic traces if the chat still exists or is being created. */
    fun recordTraces(traces: List<TurnTrace>) {
        if (traces.isEmpty()) return
        db {
            transact {
                for (t in traces) recordTrace(t)
            }
        }
        revision.update { it + 1 }
    }

    internal fun originChats(): Map<String,String> = db {
        all("""SELECT routine_run_id,chat_id FROM entries WHERE routine_run_id IS NOT NULL
            UNION ALL SELECT origin_run_id,id FROM chats WHERE origin_run_id IS NOT NULL""") {
            getString(0) to getString(1)
        }.groupBy({ it.first }, { it.second }).mapNotNull { (run,ids) -> ids.distinct().singleOrNull()?.let { run to it } }.toMap()
    }

    /** Whether a chat is there, readable or not. */
    fun has(id: String): Boolean = db { count("select count(*) from chats where id = ?", id) > 0 }

    /** One without what its tools returned or saw, for [Sync.shared]. Never to be written back. */
    fun skeleton(id: String): Chat? = tryRead(id) { db { chat(id, whole = false) } }

    private fun tryRead(id: String, f: () -> Chat?): Chat? = on {
        try { f().also { lost.update { it - id } } } catch (e: Throwable) { lost.update { it + id }; null }
    }

    /** Puts [new] where [was] is, or null for one that isn't there yet, touching only what's different, and does [also] with it. */
    fun write(was: Chat?, new: Chat, also: List<SQLiteDatabase.() -> Unit> = emptyList()) {
        db {
            val had = if (was != null && tried && new.id !in sure) chat(new.id, whole = true) else was
            transact {
                write(had, new)
                use(had, new)
                also.forEach { it() }
            }
        }
        if (tried) sure += new.id
    }

    internal fun children(root: String) = db { childIds(root) }

    private fun SQLiteDatabase.childIds(root: String) =
        all("select id from chats where agent_root_id = ?", root) { getString(0) }

    fun upsertCall(call: CallSummary) = db {
        execSQL("insert or replace into voice_calls($CALL_COLUMNS) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", with(call) {
            arrayOf<Any?>(id, chatId, number, normalizedNumber, displayLabel, goal, JSONArray(sharedFacts).toString(),
                driver.kind, driver.json(), state.name, driverState.name, phase.name, control.json(),
                startedAt, endedAt, endReason, maxDurationSec ?: 0, connectedAt, originEntryId, if (attached) 1 else 0)
        })
    }

    private fun Cursor.voiceCall(): CallSummary {
        val facts = JSONArray(getString(6))
        return CallSummary(getString(0), getString(1), getString(2), getString(3), getString(4), getString(5),
            List(facts.length()) { facts.getString(it) }, decodeDriver(getString(7), getString(8)),
            CallState.valueOf(getString(9)), DriverState.valueOf(getString(10)), CallPhase.valueOf(getString(11)),
            decodeControl(getString(12)), getLong(13), if (isNull(14)) null else getLong(14), getString(15),
            getInt(16).takeIf { it > 0 },
            if (isNull(17)) null else getLong(17), getString(18), getInt(19) != 0)
    }

    fun listCalls(chatId: String? = null) = db {
        if (chatId == null) all("select $CALL_COLUMNS from voice_calls order by started_at desc") { voiceCall() }
        else all("select $CALL_COLUMNS from voice_calls where chat_id=? order by started_at desc", chatId) { voiceCall() }
    }

    fun getCall(callId: String) = db {
        all("select $CALL_COLUMNS from voice_calls where id=?", callId) { voiceCall() }.singleOrNull()
    }

    fun upsertCallEntry(callId: String, entry: TranscriptEntry) = db {
        execSQL("""insert into voice_call_entries values(?,?,?,?,?,?,?,?)
            on conflict(call_id,utterance_id) do update set rev=excluded.rev, speaker=excluded.speaker,
            text=excluded.text, status=excluded.status, at_ms=excluded.at_ms, meta_json=excluded.meta_json
            where excluded.rev >= voice_call_entries.rev""", with(entry) {
            arrayOf<Any?>(callId, utteranceId, rev, speaker.name, text, status.name, atMs, metaJson)
        })
    }

    fun listCallEntries(callId: String, sinceRev: Int? = null) = db {
        all("""select utterance_id,rev,speaker,text,status,at_ms,meta_json from voice_call_entries
            where call_id=? and rev>? order by at_ms,rowid""", callId, (sinceRev ?: -1).toString()) {
            TranscriptEntry(getString(0), getInt(1), TranscriptSpeaker.valueOf(getString(2)), getString(3),
                TranscriptStatus.valueOf(getString(4)), getLong(5), getString(6))
        }
    }

    private fun SQLiteDatabase.removeVoiceRows(chatId: String) {
        delete("voice_call_entries", "call_id in (select id from voice_calls where chat_id=?)", arrayOf(chatId))
        delete("voice_calls", "chat_id=?", arrayOf(chatId))
    }

    fun deleteCallsForChat(chatId: String) = db { transact { removeVoiceRows(chatId) } }

    /** A chat that's deleted goes from the old files too, and never comes back from there. */
    fun delete(id: String) = on {
        val f = File(old, "$id.json")
        f.delete()
        db {
            transact {
                for (chat in childIds(id) + id) {
                    for (t in listOf("artifact_comments", "browser_tabs", "tab_cards", "side_messages", "side_threads", "turn_traces", "entries", "uses")) delete(t, "chat_id = ?", arrayOf(chat))
                    removeVoiceRows(chat)
                    delete("chats", "id = ?", arrayOf(chat))
                }
                for (t in listOf("agent_limits", "agent_deliveries", "agent_messages", "agent_members", "agent_groups"))
                    delete(t, "root_id = ?", arrayOf(id))
                if (f.exists()) record(f, f.length(), f.lastModified()) else execSQL("delete from imports where file = ?", arrayOf(f.name))
            }
        }
        artifactComments.changed()
        browserTabs.changed()
        unread -= f.name
        lost.update { it - id }
        revision.update { it + 1 }
    }

    /** Rebuilds the FTS index from remaining rows, zeroes freed pages, truncates the WAL, and compacts the file. */
    fun scrub() = on {
        db {
            pragma("PRAGMA secure_delete = ON")
            execSQL("insert into entries_fts(entries_fts) values('rebuild')")
            scrub()
        }
    }

    /** Those of [files], by their names in [Chat.uses], that surely no chat uses. */
    fun unused(files: Set<String>): Set<String> = on {
        val free = try { db { files.filter { count("select count(*) from uses where file = ?", it) == 0L }.toSet() } } catch (e: SQLiteException) { emptySet() }
        if (unsure) emptySet() else free // it may have found damage just now
    }

    /** Each chat as a line: id, when it last changed, how many entries, title. */
    fun listing(): String = db {
        all("select id, cast(updated_at as integer), (select count(*) from entries where chat_id = chats.id), cast(title as text) from chats where typeof(id) = 'text' order by updated_at desc") {
            "${getString(0)}\t${getLong(1)}\t${getInt(2)}\t${getString(3)}\n"
        }.joinToString("")
    }

    /**
     * Makes [to] a database of chat [id] and nothing else, or brings it up to date.
     * So no query there has a way to the others.
     */
    fun only(id: String, to: File) = db {
        try { copy(id, to) } catch (e: SQLiteDatabaseCorruptException) { // maybe only the copy is damaged
            to.delete()
            File(to.path + "-journal").delete()
            copy(id, to)
        }
    }

    private fun copy(id: String, to: File) = at(to, log = false, TABLES + SIDE_SCHEMA).use { o ->
        o.execSQL("attach ? as h", arrayOf(file.path))
        o.transact {
            execSQL("delete from main.chats")
            execSQL("insert into main.chats(id,title,summary,updated_at,leaf,model,account,model_id,last_app,picture_at,spent,tokens_in,tokens_out,tools_off,seqs,origin_routine_id,origin_run_id,agent_root_id, agent_parent_id, agent_name, agent_kind, agent_role, agent_fork_entry_id, pinned_at, archived_at) select id,title,summary,updated_at,leaf,model,account,model_id,last_app,picture_at,spent,tokens_in,tokens_out,tools_off,seqs,origin_routine_id,origin_run_id,agent_root_id, agent_parent_id, agent_name, agent_kind, agent_role, agent_fork_entry_id, pinned_at, archived_at from h.chats where id = ?", arrayOf(id))
            execSQL("create temp table changed as select seq from (select seq, $REST from h.entries where chat_id = ? except select n, $REST from main.entries)", arrayOf(id))
            execSQL("delete from main.entries where n in changed or n not in (select seq from h.entries where chat_id = ?)", arrayOf(id))
            execSQL("insert into main.entries(n, $REST) select seq, $REST from h.entries where chat_id = ? and seq in changed", arrayOf(id)) // numbered by itself, not by its place among all
            execSQL("drop table temp.changed")
            execSQL("delete from main.side_messages")
            execSQL("delete from main.side_threads")
            execSQL("insert into main.side_threads select * from h.side_threads where chat_id = ?", arrayOf(id))
            execSQL("insert into main.side_messages select * from h.side_messages where chat_id = ?", arrayOf(id))
        }
    }

    // ---- chats from when each was a file ----

    /** Whether each of them was brought over, or couldn't be. */
    @Volatile private var imported = false

    /**
     * Brings over those that aren't here yet as they now are, newest first, and
     * hands each to [came]. Each goes in whole or not at all, so it can be stopped
     * anywhere and goes on from there. An older Helm may add to them or change
     * them later. What it did is put with what's here.
     */
    fun import(came: (Head) -> Unit) {
        for (f in old.listFiles { f -> f.extension == "json" }.orEmpty().sortedByDescending { it.lastModified() }) bring(f, came)
        on { imported = true }
        revision.update { it + 1 }
        tidy()
    }

    private fun SQLiteDatabase.has(name: String, size: Long, at: Long) = count("select count(*) from imports where file = ? and size = ? and modified = ?", name, "$size", "$at") > 0

    private fun SQLiteDatabase.record(f: File, size: Long, at: Long) = execSQL("insert or replace into imports(file, size, modified, days, at) values(?, ?, ?, 0, ?)", arrayOf(f.name, size, at, System.currentTimeMillis()))

    private fun bring(f: File, came: (Head) -> Unit = {}) {
        val size = f.length()
        val at = f.lastModified()
        if (f.name in unread || !f.exists() || db { has(f.name, size, at) }) return
        val head = try {
            val c = decode(f.readText())
            db {
                if (!f.exists() || has(f.name, size, at)) null // deleted meanwhile, or had its turn
                else transact {
                    val had = chat(c.id, whole = true)
                    val now = if (had == null) back(c) else both(had, c)
                    if (now != had) {
                        write(had, now)
                        use(had, now)
                        check(chat(c.id, whole = true) == now) { "it read back different" }
                    }
                    record(f, size, at)
                    now.head
                }
            }
        } catch (e: Throwable) {
            if (e is SQLiteFullException || e is SQLiteDiskIOException) throw e // it would be so for all of them
            on { unread += f.name }
            null
        }
        if (head != null) came(head)
    }

    private fun decode(s: String): Chat {
        val c = Chats.decode(JSONObject(s))
        // Half a character can be written in JSON but not in a database. As a file it was lost the next time it was saved.
        return if (HALF.containsMatchIn(s)) Chats.decode(JSONObject(String(Chats.encode(c).toString().toByteArray()))) else c
    }

    /** One that comes from somewhere else, but may have been among what was damaged. Whether it was to keep off memory isn't known then, so it does. */
    fun back(c: Chat): Chat = if ((c.entries.minOfOrNull { it.at } ?: c.updatedAt) < broke) c.copy(off = c.off + Tools.Group.MEMORY) else c

    /** Every entry of either, and of one that's in both, the fuller. */
    private fun both(here: Chat, there: Chat): Chat {
        fun Entry.size() = text.length + (tool?.let { it.args.length + it.output.length } ?: 0)
        val theirs = there.entries.associateByTo(LinkedHashMap()) { it.id }
        val mine = here.entries.map { e -> theirs.remove(e.id)?.takeIf { e.standsIn || it.size() > e.size() }?.copy(seq = e.seq) ?: e }
        return (if (there.updatedAt > here.updatedAt) there else here).copy(
            originRoutineId = here.originRoutineId ?: there.originRoutineId, originRunId = here.originRunId ?: there.originRunId,
            entries = if (theirs.isEmpty()) mine else (mine + theirs.values.map { it.copy(seq = 0) }).sortedBy { it.at }, seqs = here.seqs, off = here.off + there.off,
            answeredAt = here.answeredAt, seenAt = here.seenAt,
            spent = maxOf(here.spent, there.spent), tokensIn = maxOf(here.tokensIn, there.tokensIn), tokensOut = maxOf(here.tokensOut, there.tokensOut),
        ).numbered()
    }

    /** The old files go once Helm has started on two weeks' worth of days since each came over. Time gone by won't do: the clock may have been wrong. */
    private fun tidy() = db {
        val now = "${System.currentTimeMillis()}"
        execSQL("update imports set days = days + 1, at = ? where abs(? - at) >= $DAY_MS", arrayOf(now, now))
        val files = all("select file, cast(size as integer), cast(modified as integer) from imports where days >= $KEPT_DAYS and typeof(file) = 'text'") { Triple(getString(0), getLong(1), getLong(2)) }
        if (files.isEmpty() || all("pragma quick_check(1)") { getString(0) } != listOf("ok")) return@db
        for ((name, size, at) in files) File(old, name).let { f -> if (f.length() == size && f.lastModified() == at) f.delete() }
        execSQL("delete from imports where days >= $KEPT_DAYS")
    }

    companion object {
        private const val DAY_MS = 24 * 3600_000L
        private const val KEPT_DAYS = 14
        private val WORD = Regex("""[\p{L}\p{N}][\p{L}\p{M}\p{N}]*""")
        private val HALF = Regex("\\\\u[dD][89a-fA-F]")

        /** What programs see too: assets/skills/chat-history.md describes it. [Entry.seq] is what to point at an entry by; place is only its order in memory, where the other phone's go in between. */
        internal val V5_TABLES = listOf(
            """create table chats(id text primary key not null, title text not null, summary text not null, updated_at integer not null, leaf text,
                model text not null, account text, model_id text, last_app text, picture_at text, spent integer not null, tokens_in integer not null,
                tokens_out integer not null, tools_off text not null, seqs integer not null, origin_routine_id text, origin_run_id text)""",
            """create table entries(n integer primary key, chat_id text not null, seq integer not null, place integer not null, id text not null, parent text,
                kind text not null, turn text not null, model text not null, at integer not null, tool text, call_id text, state text, files text, pictures text,
                text text not null, thought text, args text, seen text not null, carry text, output text, printed text, shown text, routine_run_id text, unique(chat_id, seq))""",
            "create index routine_chats on chats(origin_routine_id,updated_at desc)",
            "create index entries_id on entries(chat_id, id)",
            // It keeps only where the words are, and reads the text out of entries. So a row has to leave it before it changes there.
            "create virtual table entries_fts using fts4(content=\"entries\", text, output, printed, tokenize=unicode61)",
            "create trigger words_new after insert on entries begin insert into entries_fts(docid, text, output, printed) values(new.n, new.text, new.output, new.printed); end",
            "create trigger words_old before update of text, output, printed on entries begin delete from entries_fts where docid = old.n; end",
            "create trigger words_now after update of text, output, printed on entries begin insert into entries_fts(docid, text, output, printed) values(new.n, new.text, new.output, new.printed); end",
            "create trigger words_gone before delete on entries begin delete from entries_fts where docid = old.n; end",
        )

        /** The columns of entries after n. */
        private val ADDITIONS = mapOf(
            "chats" to listOf("agent_root_id text", "agent_parent_id text", "agent_name text", "agent_kind text",
                "agent_role text", "agent_fork_entry_id text", "pinned_at integer", "archived_at integer",
                "answered_at integer not null default 0", "seen_at integer not null default 0"),
            "entries" to listOf("sender text", "message_seq integer", "channel text"),
        )
        val TABLES = V5_TABLES + ADDITIONS.flatMap { (table, columns) ->
            columns.map { "alter table $table add column $it" }
        }
        private const val MEMBERS = """create table if not exists agent_members(root_id text not null, chat_id text primary key not null,
                parent_id text not null, name text not null, kind text not null, role text not null,
                state text not null, generation integer not null, wait_since integer,
                mentions_only integer not null default 1, created_at integer not null, updated_at integer not null,
                origin_entry_id text)"""
        private const val LIVE_NAME = """create unique index if not exists live_agent_name
            on agent_members(root_id,name) where state != 'killed'"""
        private val COORDINATION = listOf(
            """create table if not exists agent_groups(root_id text primary key, title text, scheduled_claim text,
                generation integer not null default 1, updated_at integer not null)""",
            MEMBERS, LIVE_NAME,
            """create table if not exists agent_messages(root_id text not null, seq integer not null,
                sender_id text not null, channel text not null, recipient_id text, body text not null,
                created_at integer not null, root_unreported integer not null default 0, primary key(root_id, seq))""",
            "create index if not exists unreported_board on agent_messages(root_id, seq) where root_unreported = 1",
            """create table if not exists agent_deliveries(root_id text not null, seq integer not null,
                recipient_id text not null, delivered_entry_id text, addressed integer not null default 1, primary key(root_id, seq, recipient_id))""",
            "create index if not exists pending_messages on agent_deliveries(recipient_id, seq) where delivered_entry_id is null",
            "create index if not exists child_chats on chats(agent_root_id)",
        )

        private const val REST = "chat_id, seq, place, id, parent, kind, turn, model, at, tool, call_id, state, files, pictures, text, thought, args, seen, carry, output, printed, shown, routine_run_id, sender, message_seq, channel"

        private val TRACE_SCHEMA = listOf(
            """create table if not exists turn_traces(
                chat_id text not null, turn_id text not null, attempt integer not null, kind text not null,
                entry_id text not null default '', started_at integer not null, duration_ms integer,
                outcome text not null, provider text, model_id text, finish_reason text,
                input_tokens integer, output_tokens integer, cached_tokens integer,
                load_ms integer, prefill_ms integer, ttft_ms integer, total_ms integer,
                prefill_tokens integer, prefill_tps real, decode_tps real, backend text,
                kv_cache_hit integer, context_tokens_after integer, cache_miss_reason text,
                offer_id text, upstream text, served_tier text, cost_micros_usd integer,
                primary key(chat_id, turn_id, attempt, kind, entry_id)
            ) without rowid""",
            "create index if not exists turn_traces_time on turn_traces(chat_id, started_at)",
            "create index if not exists turn_traces_started on turn_traces(started_at)",
        )

        private val COMMENT_SCHEMA = listOf(
            """create table if not exists artifact_comments(
                id text primary key, chat_id text not null, target text not null, fingerprint text not null,
                block integer not null, occurrence integer not null, quote text not null, comment text not null,
                created_at integer not null)""",
            "create index if not exists artifact_comments_target on artifact_comments(chat_id, target, created_at)",
        )

        // A partially upgraded database may have the last two columns in either order.
        private const val CALL_COLUMNS = """id,chat_id,number,normalized_number,display_label,goal,shared_facts,
            driver_kind,driver_config,state,driver_state,phase,control_json,started_at,ended_at,end_reason,
            max_duration_sec,connected_at,origin_entry_id,attached"""
        private val VOICE_SCHEMA = listOf(
            """create table if not exists voice_calls(id text primary key, chat_id text not null, number text not null,
                normalized_number text not null, display_label text not null, goal text not null, shared_facts text not null,
                driver_kind text not null, driver_config text not null, state text not null, driver_state text not null,
                phase text not null, control_json text not null, started_at integer not null, ended_at integer,
                end_reason text, max_duration_sec integer not null, connected_at integer, origin_entry_id text,
                attached integer not null default 0)""",
            "create index if not exists voice_calls_chat on voice_calls(chat_id, started_at desc)",
            """create table if not exists voice_call_entries(call_id text not null, utterance_id text not null,
                rev integer not null, speaker text not null, text text not null, status text not null, at_ms integer not null,
                meta_json text, primary key(call_id, utterance_id))""",
            "create index if not exists voice_entries_time on voice_call_entries(call_id, at_ms asc)",
        )

        /** The saved browser's tabs, and the pages put in a thread. */
        private val TAB_SCHEMA = listOf(
            """create table if not exists browser_tabs(tab_id text primary key not null, chat_id text not null,
                url text not null, title text not null, position integer not null, used_at integer not null,
                viewed_at integer not null default 0, owner_control integer not null default 0,
                handoff_reason text, handoff_at integer not null default 0)""",
            "create index if not exists browser_tabs_chat on browser_tabs(chat_id, position)",
            """create table if not exists tab_cards(id text primary key not null, chat_id text not null,
                entry_id text not null, tab_id text not null, kind text not null, note text not null,
                url text not null, title text not null, guest integer not null default 0, created_at integer not null)""",
            "create index if not exists tab_cards_chat on tab_cards(chat_id, created_at)",
        )

        /** The files each chat uses, from [Chat.uses]; and those that chats came from, as each was then, with the days since and when one was last counted. */
        private val BESIDE = listOf(
            "create table uses(chat_id text not null, file text not null, primary key(chat_id, file)) without rowid",
            "create index uses_file on uses(file)",
            "create table imports(file text primary key not null, size integer not null, modified integer not null, days integer not null, at integer not null)",
        ) + TRACE_SCHEMA + COORDINATION + SIDE_SCHEMA + COMMENT_SCHEMA + VOICE_SCHEMA + TAB_SCHEMA
    }
}

internal fun <T> SQLiteDatabase.transact(f: SQLiteDatabase.() -> T): T {
    beginTransactionNonExclusive()
    try { return f().also { setTransactionSuccessful() } } finally { endTransaction() }
}

private fun <T> Cursor.map(f: Cursor.() -> T): List<T> = buildList { while (moveToNext()) add(f()) }

internal fun <T> SQLiteDatabase.all(sql: String, vararg args: String, f: Cursor.() -> T): List<T> = rawQuery(sql, args).use { it.map(f) }

internal fun SQLiteDatabase.count(sql: String, vararg args: String) = rawQuery(sql, args).use { it.moveToFirst(); it.getLong(0) }

/** Rows go through a window that has to hold a whole one. It's made larger for a chat that needs it. */
internal fun <T> SQLiteDatabase.large(sql: String, vararg args: String, f: Cursor.() -> T): List<T> {
    var size = 4L shl 20
    while (true) {
        try {
            return rawQuery(sql, args).use { c -> (c as AbstractWindowedCursor).window = CursorWindow("chat", size); c.map(f) }
        } catch (e: SQLiteBlobTooBigException) {
            if (size >= 1L shl 30) throw e
            size *= 4
        }
    }
}

/** The chat [id] as [write] put it, or if not [whole], without what's large. */
internal fun SQLiteDatabase.chat(id: String, whole: Boolean): Chat? {
    val c = rawQuery("select title, updated_at, leaf, model, account, model_id, last_app, picture_at, spent, tokens_in, tokens_out, tools_off, seqs, origin_routine_id, origin_run_id, agent_root_id, agent_parent_id, agent_name, agent_kind, agent_role, agent_fork_entry_id, pinned_at, archived_at, answered_at, seen_at from chats where id = ?", arrayOf(id)).use {
        if (!it.moveToFirst()) return null
        val off = it.getString(11).split(',')
        Chat(
            id, it.getString(0), updatedAt = it.getLong(1), leaf = it.getString(2), model = ModelChoice(it.getString(3), it.getString(4), it.getString(5)),
            lastApp = it.getString(6), pictureAt = it.getString(7), spent = it.getLong(8), tokensIn = it.getLong(9), tokensOut = it.getLong(10),
            agent = if (it.isNull(15)) null else AgentLink(it.getString(15), it.getString(16), it.getString(17),
                AgentKind.valueOf(it.getString(18)), it.getString(19), it.getString(20)),
            pinnedAt = if (it.isNull(21)) null else it.getLong(21),
            archivedAt = if (it.isNull(22)) null else it.getLong(22),
            answeredAt = it.getLong(23), seenAt = it.getLong(24),
            off = Tools.Group.parse(off), seqs = it.getInt(12),
            originRoutineId = it.getString(13), originRunId = it.getString(14),
        )
    }
    // Sorted here, for there it would drag every output along.
    val entries = large("select ${entry(whole)}, place from entries where chat_id = ? order by seq", id) { getInt(columnCount - 1) to entry() }
    return c.copy(entries = entries.sortedBy { it.first }.map { it.second })
}

private fun entry(whole: Boolean) = "seq, id, parent, kind, turn, model, at, tool, call_id, state, files, pictures, coalesce(thought, text), args, " + if (whole) "seen, carry, output, shown, routine_run_id, sender, message_seq, channel" else "'', null, '', null, routine_run_id, sender, message_seq, channel"

/** The state of a problem that is really one of those. An older Helm, gone back to, doesn't know the kind, and couldn't open the chat. */
private const val COMPACTION = "COMPACTION"

private fun Cursor.entry() = Entry(
    id = getString(1), parent = getString(2), kind = if (getString(9) == COMPACTION) Entry.Kind.COMPACTION else Entry.Kind.valueOf(getString(3)), text = getString(12), turn = getString(4), model = getString(5), at = getLong(6),
    tool = getString(7)?.let { name ->
        ToolRun(getString(8), name, getString(13), getString(16), ToolRun.State.valueOf(getString(9)).kept(), JSONArray(getString(11)).let { p -> List(p.length()) { p.getString(it) } }, getString(17))
    },
    sender = getString(19).orEmpty(), messageSeq = getInt(20), channel = getString(21).orEmpty(),
    routineRunId = getString(18), seen = getString(14), carry = getString(15), files = Attached.decode(getString(10)?.let(::JSONArray)), seq = getInt(0),
)

/** Whether the row [n] of entries has in it what one should. */
internal fun SQLiteDatabase.legible(n: Long): Boolean = try { large("select ${entry(whole = false)} from entries where n = ?", "$n") { entry() }; true }
    catch (e: JSONException) { false } catch (e: IllegalArgumentException) { false } catch (e: NullPointerException) { false }

/** Notes the files [new] uses. */
internal fun SQLiteDatabase.use(was: Chat?, new: Chat) {
    val before = was?.uses.orEmpty()
    for (f in new.uses - before) execSQL("insert into uses(chat_id, file) values(?, ?)", arrayOf(new.id, f))
    for (f in before - new.uses) execSQL("delete from uses where chat_id = ? and file = ?", arrayOf(new.id, f))
}

/** Keeps all that a program printed, where [ToolRun.output] has only the ends of it. */
internal fun SQLiteDatabase.printed(id: String, entry: String, text: String) = execSQL("update entries set printed = ? where chat_id = ? and id = ?", arrayOf(text.sound(), id, entry))

/** Has the entries [to] got from [from] keep that too. */
internal fun SQLiteDatabase.branched(from: String, to: String) =
    execSQL("update entries set printed = (select o.printed from entries o where o.chat_id = ? and o.id = entries.id) where chat_id = ? and kind = 'TOOL'", arrayOf(from, to))

/** Makes the rows of [was] those of [new]. */
internal fun SQLiteDatabase.write(was: Chat?, new: Chat) {
    val c = ContentValues().apply {
        put("agent_root_id", new.agent?.rootId); put("agent_parent_id", new.agent?.parentId)
        put("agent_name", new.agent?.name); put("agent_kind", new.agent?.kind?.name)
        put("agent_role", new.agent?.role); put("agent_fork_entry_id", new.agent?.forkEntryId)
        put("pinned_at", new.pinnedAt); put("archived_at", new.archivedAt)
        put("answered_at", new.answeredAt); put("seen_at", new.seenAt)
        put("origin_routine_id", new.originRoutineId); put("origin_run_id", new.originRunId)
        put("id", new.id); put("title", new.title.sound()); put("summary", new.summary.sound()); put("updated_at", new.updatedAt); put("leaf", new.leaf)
        put("model", new.model.label); put("account", new.model.accountId); put("model_id", new.model.modelId); put("last_app", new.lastApp); put("picture_at", new.pictureAt)
        put("spent", new.spent); put("tokens_in", new.tokensIn); put("tokens_out", new.tokensOut); put("tools_off", new.off.joinToString(",") { it.name }); put("seqs", new.seqs)
    }
    if (was == null) insertOrThrow("chats", null, c) else check(update("chats", c, "id = ?", arrayOf(new.id)) == 1) { "the chat isn't there" }
    val before = was?.entries.orEmpty()
    var same = 0
    while (same < before.size && same < new.entries.size && before[same] === new.entries[same]) same++
    val left = HashMap<Int, IndexedValue<Entry>>()
    for (i in same until before.size) left[before[i].seq] = IndexedValue(i, before[i])
    for (i in same until new.entries.size) {
        val e = new.entries[i]
        val had = left.remove(e.seq)
        val at = arrayOf(new.id, "${e.seq}")
        if (had == null) insertOrThrow("entries", null, e.row(new.id, i))
        else if (had.value != e) update("entries", e.row(new.id, i), "chat_id = ? and seq = ?", at)
        else if (had.index != i) update("entries", ContentValues().apply { put("place", i) }, "chat_id = ? and seq = ?", at)
    }
    for (seq in left.keys) delete("entries", "chat_id = ? and seq = ?", arrayOf(new.id, "$seq"))
}

private fun Entry.row(chat: String, place: Int) = ContentValues().also { v ->
    v.put("sender", sender); v.put("message_seq", messageSeq); v.put("channel", channel)
    v.put("routine_run_id", routineRunId)
    v.put("chat_id", chat); v.put("seq", seq); v.put("place", place); v.put("id", id); v.put("parent", parent); v.put("kind", (if (kind == Entry.Kind.COMPACTION) Entry.Kind.PROBLEM else kind).name); v.put("turn", turn); v.put("model", model); v.put("at", at)
    // Apart from what was said, since looking for words is for that.
    v.put("text", if (kind == Entry.Kind.THINKING) "" else text.sound()); v.put("thought", if (kind == Entry.Kind.THINKING) text.sound() else null)
    v.put("seen", seen.sound()); v.put("carry", carry?.sound())
    v.put("files", if (files.isEmpty()) null else JSONArray(files.map { it.encode() }).toString().sound())
    v.put("tool", tool?.name); v.put("call_id", tool?.callId); v.put("state", if (kind == Entry.Kind.COMPACTION) COMPACTION else tool?.state?.name); v.put("args", tool?.args?.sound()); v.put("output", tool?.output?.sound()); v.put("shown", tool?.shown?.sound())
    v.put("pictures", tool?.let { JSONArray(it.pictures).toString() })
}

/** Without halves of characters, which a cut can leave and a database can't hold. */
internal fun String.sound(): String {
    var i = 0
    while (i < length) {
        if (this[i].isSurrogate() && !(this[i].isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate())) return String(toByteArray())
        i += if (this[i].isSurrogate()) 2 else 1
    }
    return this
}

internal fun SQLiteDatabase.pragma(sql: String) {
    rawQuery(sql, null).use { it.moveToFirst() }
}

internal fun SQLiteDatabase.recordTrace(t: TurnTrace) {
    val v = ContentValues().apply {
        put("chat_id", t.chatId)
        put("turn_id", t.turnId)
        put("attempt", t.attempt)
        put("kind", t.kind)
        put("entry_id", t.entryId)
        put("started_at", t.startedAt)
        if (t.durationMs != null) put("duration_ms", t.durationMs) else putNull("duration_ms")
        put("outcome", t.outcome)
        put("provider", t.provider)
        put("model_id", t.modelId)
        put("finish_reason", t.finishReason)
        if (t.inputTokens != null) put("input_tokens", t.inputTokens) else putNull("input_tokens")
        if (t.outputTokens != null) put("output_tokens", t.outputTokens) else putNull("output_tokens")
        if (t.cachedTokens != null) put("cached_tokens", t.cachedTokens) else putNull("cached_tokens")
        if (t.loadMs != null) put("load_ms", t.loadMs) else putNull("load_ms")
        if (t.prefillMs != null) put("prefill_ms", t.prefillMs) else putNull("prefill_ms")
        if (t.ttftMs != null) put("ttft_ms", t.ttftMs) else putNull("ttft_ms")
        if (t.totalMs != null) put("total_ms", t.totalMs) else putNull("total_ms")
        if (t.prefillTokens != null) put("prefill_tokens", t.prefillTokens) else putNull("prefill_tokens")
        val pTps = t.prefillTokPerSec?.takeIf { it.isFinite() }
        val dTps = t.decodeTokPerSec?.takeIf { it.isFinite() }
        if (pTps != null) put("prefill_tps", pTps) else putNull("prefill_tps")
        if (dTps != null) put("decode_tps", dTps) else putNull("decode_tps")
        put("backend", t.backend)
        if (t.kvCacheHit != null) put("kv_cache_hit", if (t.kvCacheHit) 1 else 0) else putNull("kv_cache_hit")
        if (t.contextTokensAfter != null) put("context_tokens_after", t.contextTokensAfter) else putNull("context_tokens_after")
        put("cache_miss_reason", t.cacheMissReason)
        put("offer_id", t.offerId)
        put("upstream", t.upstream)
        put("served_tier", t.servedTier)
        if (t.costMicrosUsd != null) put("cost_micros_usd", t.costMicrosUsd) else putNull("cost_micros_usd")
    }
    insertWithOnConflict("turn_traces", null, v, SQLiteDatabase.CONFLICT_REPLACE)
}

internal fun SQLiteDatabase.traces(chatId: String): List<TurnTrace> = all(
    """select chat_id, turn_id, attempt, kind, entry_id, started_at, duration_ms, outcome, provider, model_id, finish_reason,
              input_tokens, output_tokens, cached_tokens, load_ms, prefill_ms, ttft_ms, total_ms, prefill_tokens,
              prefill_tps, decode_tps, backend, kv_cache_hit, context_tokens_after, cache_miss_reason,
              offer_id, upstream, served_tier, cost_micros_usd
       from turn_traces where chat_id = ? order by started_at asc, attempt asc, kind asc, entry_id asc""",
    chatId,
) {
    TurnTrace(
        chatId = getString(0),
        turnId = getString(1),
        attempt = getInt(2),
        kind = getString(3),
        entryId = getString(4),
        startedAt = getLong(5),
        durationMs = if (isNull(6)) null else getLong(6),
        outcome = getString(7),
        provider = getString(8),
        modelId = getString(9),
        finishReason = getString(10),
        inputTokens = if (isNull(11)) null else getLong(11),
        outputTokens = if (isNull(12)) null else getLong(12),
        cachedTokens = if (isNull(13)) null else getLong(13),
        loadMs = if (isNull(14)) null else getLong(14),
        prefillMs = if (isNull(15)) null else getLong(15),
        ttftMs = if (isNull(16)) null else getLong(16),
        totalMs = if (isNull(17)) null else getLong(17),
        prefillTokens = if (isNull(18)) null else getLong(18),
        prefillTokPerSec = if (isNull(19)) null else getDouble(19),
        decodeTokPerSec = if (isNull(20)) null else getDouble(20),
        backend = getString(21),
        kvCacheHit = if (isNull(22)) null else getInt(22) != 0,
        contextTokensAfter = if (isNull(23)) null else getLong(23),
        cacheMissReason = getString(24),
        offerId = getString(25),
        upstream = getString(26),
        servedTier = getString(27),
        costMicrosUsd = if (isNull(28)) null else getLong(28),
    )
}

/** Overwrites freed pages, truncates the WAL, and compacts the database file so purged bytes do not linger on disk. */
internal fun SQLiteDatabase.scrub() {
    pragma("PRAGMA secure_delete = ON")
    pragma("PRAGMA wal_checkpoint(TRUNCATE)")
    execSQL("VACUUM")
    pragma("PRAGMA wal_checkpoint(TRUNCATE)")
}
