package dev.mandel.layer.helm

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Where something of a chat couldn't be read. */
private const val UNREADABLE = "Part of this chat was damaged and couldn't be read."

/** Whether this is there only for one that couldn't be read, by its id, so that what followed it is still reached. */
val Entry.standsIn get() = kind == Entry.Kind.PROBLEM && text == UNREADABLE

/**
 * Copies into this new database every row that can be read in the damaged one,
 * [from], and says how that went. Only what's damaged is passed over: anything
 * else that goes wrong is thrown, since another time it may not.
 */
internal fun SQLiteDatabase.salvage(from: File): String {
    val tables = readable { execSQL("attach ? as h", arrayOf(from.path)); count("select count(*) from h.sqlite_master where name in ('chats', 'entries', 'imports')") } ?: return "nothing can be read"
    if (tables < 3) return "it was empty"
    val lengths = from.length()
    val all = copy("chats", "rowid", "id", listOf("h.chats not indexed", "h.chats indexed by sqlite_autoindex_chats_1"), minOf(lengths / 40, 100_000))
    copy("entries", "n", "chat_id", listOf("h.entries not indexed", "h.entries indexed by entries_id", "h.entries indexed by sqlite_autoindex_entries_1"), lengths / 80)

    val odd = retyped()

    // The indexes tell of some that can't be read.
    val listed = readable { all("select id from h.chats indexed by sqlite_autoindex_chats_1 where typeof(id) = 'text'") { getString(0) } }
    val ids = all("select id from chats union select chat_id from entries") { getString(0) }.toSet()
    val lost = listed.orEmpty() + readable { all("select distinct chat_id from h.entries indexed by entries_id where typeof(chat_id) = 'text'") { getString(0) } }.orEmpty() - ids
    val partly = ArrayList<String>()
    var kept = 0
    var gone = 0
    for (id in ids) {
        var cut = id in odd
        val names = readable { all("select n, cast(id as text) from h.entries indexed by entries_id where chat_id = ?", id) { getLong(0) to getString(1) }.toMap() }
        val numbers = readable { all("select n, cast(seq as integer) from h.entries indexed by sqlite_autoindex_entries_1 where chat_id = ?", id) { getLong(0) to getInt(1) }.toMap() }
        transact {
            if (rebuilt(id)) partly += id
            fun here() = all("select n from entries where chat_id = ?", id) { getLong(0) }.toSet()
            val said = try { chat(id, whole = false)!! } catch (e: Exception) {
                val not = here().filter { !legible(it) }
                if (not.isEmpty()) throw e
                for (n in not) {
                    execSQL("update entries set files = null, pictures = case when tool is null then null else '[]' end where n = $n")
                    if (!legible(n)) execSQL("delete from entries where n = $n")
                }
                cut = true
                chat(id, whole = false)!!
            }
            val now = here()
            val missing = names.orEmpty().keys + numbers.orEmpty().keys - now
            kept += now.size
            gone += missing.size
            // Places have no gaps, so one there now shows that something is missing too.
            val places = all("select n from entries where chat_id = ? and place >= (select count(*) from entries where chat_id = ?)", id, id) { 0 }
            val end = said.leaf != null && said.entry(said.leaf) == null || names == null && numbers == null && said.seqs > 0 && said.entries.none { it.seq == said.seqs }
            if (missing.isNotEmpty() || places.isNotEmpty() || end) cut = true
            if (cut) {
                partly += id
                said.entries.forEachIndexed { i, e -> execSQL("update entries set place = $i where chat_id = ? and seq = ${e.seq}", arrayOf(id)) }
                val whole = said.copy(seqs = maxOf(said.seqs, said.entries.maxOfOrNull { it.seq } ?: 0, numbers.orEmpty().values.maxOrNull() ?: 0))
                    .joined(names.orEmpty().mapNotNull { (n, name) -> numbers.orEmpty()[n]?.let { name to it } }.toMap())
                write(said, whole)
                use(null, whole)
            } else {
                if (id in partly) write(said, said) // for its summary
                use(null, said)
            }
        }
    }

    // One whose old file is there gets from it what's missing, unless it was brought over already. If it isn't here because it was deleted, it's not to come back.
    val sound = ids - partly.toSet()
    copy("imports", "rowid", "file", listOf("h.imports not indexed", "h.imports indexed by sqlite_autoindex_imports_1"), minOf(lengths / 40, 100_000))
    val again = all("select file from imports") { getString(0) }.filter { f -> f.removeSuffix(".json").let { it !in sound && (!all && listed == null || it in ids || it in lost) } }
    for (f in again) execSQL("delete from imports where file = ?", arrayOf(f))
    return "kept ${ids.size} chats of ${ids.size + lost.size} and $kept entries of ${kept + gone} listed; parts are missing in ${partly.distinct()}, all of $lost" + if (listed == null) "; the list of chats was damaged too" else ""
}

/** Null where that's damaged. A row that can't be one of ours is too. */
private fun <T> readable(f: () -> T): T? = try { f() } catch (e: SQLiteDatabaseCorruptException) { null } catch (e: SQLiteConstraintException) { null }

/** Copies the rows of [table], going round those that can't be read, or whose [name] isn't one. False if there were any. [ways] are those to its last [key]; without any it's at [most]. */
private fun SQLiteDatabase.copy(table: String, key: String, name: String, ways: List<String>, most: Long): Boolean {
    val available = readable { all("pragma h.table_info($table)") { getString(1) } } ?: return false
    // One that an older database didn't have yet gets what it would have in a new row.
    val columns = all("pragma main.table_info($table)") { getString(1) to getString(4) }
        .joinToString { (name, usual) -> if (name in available) name else usual ?: "null" }
    var whole = true
    fun some(from: Long, to: Long) {
        // To see the end of a range it looks at the row after it, which for one row alone mustn't matter.
        val which = if (from == to) "$key = ?1" else "$key between ?1 and ?2"
        if (readable { transact { execSQL("insert into main.$table select $columns from h.$table not indexed where $which and typeof($name) = 'text'", if (from == to) arrayOf(from) else arrayOf(from, to)) } } != null) return
        whole = false
        if (from == to) return
        val half = (from + to) / 2
        some(from, half)
        some(half + 1, to)
    }
    val last = ways.firstNotNullOfOrNull { w -> readable { count("select coalesce(max($key), 0) from $w") } } ?: most
    for (i in 1..last step 512) some(i, minOf(i + 511, last))
    return whole
}

/** Makes text and numbers of what in entries should be, so that no row makes it fail to read another. Gives the chats they were in. */
private fun SQLiteDatabase.retyped(): Set<String> {
    val words = "id parent kind turn model tool call_id state files pictures text thought args seen carry output printed shown routine_run_id".split(' ')
    val numbers = listOf("seq", "place", "at")
    execSQL("update entries set output = '' where output is null and tool is not null")
    val odd = all("select n, chat_id from entries where " + (words.map { "typeof($it) = 'blob'" } + numbers.map { "typeof($it) <> 'integer'" }).joinToString(" or ")) { getLong(0) to getString(1) }
    for ((n, chat) in odd) transact {
        // Its own number, or another if that's not to be had.
        execSQL("update entries set seq = (select max(cast(seq as integer)) + 1 from entries where chat_id = ?) where n = $n and typeof(seq) <> 'integer'", arrayOf(chat))
        execSQL("update entries set " + (words.map { "$it = case when typeof($it) = 'blob' then cast($it as text) else $it end" } + listOf("place", "at").map { "$it = cast($it as integer)" }).joinToString() + " where n = $n")
    }
    return odd.map { it.second }.toSet()
}

/** Makes the row of [id] in chats anew if there's none or it makes no sense, with what in it does. Memory is off then. False if it was sound. */
private fun SQLiteDatabase.rebuilt(id: String): Boolean {
    val types = "title text summary text updated_at integer leaf text? model text account text? model_id text? last_app text? picture_at text? spent integer tokens_in integer tokens_out integer seqs integer origin_routine_id text? origin_run_id text? agent_root_id text? agent_parent_id text? agent_name text? agent_kind text? agent_role text? agent_fork_entry_id text? pinned_at integer? archived_at integer? answered_at integer seen_at integer"
        .split(' ').chunked(2).associate { (c, t) -> c to t }
    val sound = all("select ${types.keys.joinToString { "typeof($it)" }} from chats where id = ?", id) {
        types.entries.filterIndexed { i, (_, t) -> getString(i) == t.removeSuffix("?") || t.endsWith("?") && getString(i) == "null" }.map { it.key }
    }.firstOrNull()
    val groups = Tools.Group.entries.map { it.name }
    val off = all("select tools_off from chats where id = ? and typeof(tools_off) = 'text'", id) { getString(0) }.firstOrNull()?.takeIf { o -> o.isEmpty() || o.split(',').all { it in groups } }
    if (sound?.size == types.size && off != null) return false
    execSQL("create temp table was as select * from chats where id = ?", arrayOf(id))
    execSQL("delete from chats where id = ?", arrayOf(id))
    execSQL(WITHOUT, arrayOf(id))
    for (c in sound.orEmpty()) execSQL("update chats set $c = (select $c from temp.was) where id = ?", arrayOf(id))
    val all = off.orEmpty().split(',').filter { it.isNotEmpty() }.toSet() + Tools.Group.MEMORY.name
    execSQL("update chats set tools_off = ? where id = ?", arrayOf(all.joinToString(","), id))
    execSQL("drop table temp.was")
    return true
}

/** A row of chats made from what was said, where that's all there is. */
private const val WITHOUT = """insert into chats(id, title, summary, updated_at, leaf, model, account, model_id, last_app, picture_at, spent, tokens_in, tokens_out, tools_off, seqs, origin_routine_id, origin_run_id) select ?1, coalesce((select substr(text, 1, 60) from entries where chat_id = ?1 and kind = 'OWNER' order by seq limit 1), ''), '', coalesce(max(at), 0),
    (select id from entries where chat_id = ?1 order by seq desc limit 1), 'Auto', null, null, null, null, 0, 0, 0, 'MEMORY', coalesce(max(seq), 0), null, null from entries where chat_id = ?1"""

/** Has every entry reachable again: what each missing one was followed by now comes after the nearest one from before it, and it says so there, or else at the end. [seqs] are their numbers, as far as they're known. */
internal fun Chat.joined(seqs: Map<String, Int> = emptyMap()): Chat {
    var c = this
    for (gone in (entries.map { it.parent } + leaf).filterNotNull().distinct().filter { entry(it) == null }) {
        val i = c.entries.indexOfFirst { it.parent == gone }.let { if (it < 0) c.entries.size else it }
        val before = c.entries.take(i).lastOrNull { c.pathTo(it.id).first().parent != gone } // not one that comes after it
        val e = Entry(gone, before?.id, Entry.Kind.PROBLEM, UNREADABLE, at = c.entries.getOrNull(i)?.at ?: c.updatedAt, seq = seqs[gone]?.takeIf { n -> c.entries.none { it.seq == n } } ?: 0)
        c = c.copy(entries = c.entries.take(i) + e + c.entries.drop(i)).numbered()
    }
    return if (c.path.any { it.standsIn }) c else c.with(Entry(parent = c.leaf, kind = Entry.Kind.PROBLEM, text = UNREADABLE, at = c.updatedAt))
}

/**
 * Whether [log], as SQLite writes them, is damaged. Each page in it has a sum over
 * all until then. Being killed can leave the last change unfinished, and that's no
 * damage. What doesn't add up is, if a whole change comes after it.
 */
internal fun cutShort(log: File): Boolean {
    if (log.length() <= 32) return false
    log.inputStream().buffered(1 shl 16).use { s ->
        val head = ByteBuffer.wrap(s.readNBytes(32))
        val magic = head.getInt(0)
        if (magic or 1 != 0x377f0683) return true
        val order = if (magic and 1 == 1) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        var a = 0
        var b = 0
        fun sum(from: ByteBuffer, bytes: Int) { from.order(order); for (i in 0 until bytes step 8) { a += from.getInt(i) + b; b += from.getInt(i + 4) + a }; from.order(ByteOrder.BIG_ENDIAN) }
        sum(head, 24)
        if (a != head.getInt(24) || b != head.getInt(28)) return true
        val size = head.getInt(8).let { if (it == 1) 65536 else it }
        val page = ByteArray(24 + size)
        var sound = true
        while (s.readNBytes(page, 0, page.size) == page.size) {
            val h = ByteBuffer.wrap(page, 0, 24)
            val ours = h.getLong(8) == head.getLong(16)
            if (!sound && ours && h.getInt(4) != 0) return true // the end of a change
            if (!sound) continue
            sum(h, 8)
            sum(ByteBuffer.wrap(page, 24, size).slice(), size)
            sound = ours && a == h.getInt(16) && b == h.getInt(20)
        }
        return false
    }
}
