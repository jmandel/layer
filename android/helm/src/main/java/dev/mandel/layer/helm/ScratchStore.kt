package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.StringReader

/** Local deltas, never part of the owner's searchable or shared transcript. Called on ChatDb's queue. */
internal class ScratchStore(file: File, private val currentChat: (String) -> Chat? = { null }) : AutoCloseable {
    private val db by lazy {
        SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            check(version in 0..2)
            enableWriteAheadLogging()
            transact {
                execSQL("create table if not exists routine_values(job text,k text,value text,primary key(job,k))")
                execSQL("create table if not exists changes(chat text, entry text, k text, value text, primary key(chat,entry,k))")
                execSQL("create index if not exists changes_by_key on changes(chat,k)")
                execSQL("create table if not exists plan_clears(chat text, entry text, primary key(chat,entry))")
                version = 2
            }
        }
    }
    override fun close() = db.close()
    private val deleted = mutableSetOf<String>()

    private val revisions = MutableStateFlow(0L)
    val revision = revisions.asStateFlow()

    private fun changed() { revisions.value++ }

    fun routine(id: String, args: JSONObject) = db.transact { scoped("routine_values","job",id,args) }.also {
        if (args.optString("action") in listOf("put", "remove")) changed()
    }
    fun routineKeys(id: String): List<String> = db.all("SELECT k FROM routine_values WHERE job=? ORDER BY k", id) { getString(0) }
    fun routineEntries(id: String): List<Pair<String, String>> =
        db.all("SELECT k, value FROM routine_values WHERE job=? ORDER BY k", id) { getString(0) to getString(1) }
    fun clearRoutine(id: String) { if (db.delete("routine_values","job=?", arrayOf(id)) > 0) changed() }
    fun sweep(live: Set<String>) {
        db.all("SELECT DISTINCT job FROM routine_values") { getString(0) }.filterNot(live::contains).forEach(::clearRoutine)
    }

    fun clear(id: String) {
        db.transact {
            delete("changes", "chat=?", arrayOf(id))
            delete("plan_clears", "chat=?", arrayOf(id))
        }
        changed()
    }
    fun delete(id: String) { deleted += id; clear(id) }
    fun purge(id: String) {
        db.pragma("PRAGMA secure_delete = ON")
        delete(id)
        db.scrub()
    }

    fun branch(from: String, to: Chat) = db.transact {
        check(from !in deleted && to.id !in deleted)
        val path = to.path.map { it.id }.toSet()
        rawQuery("select entry from changes where chat=? union select entry from plan_clears where chat=?", arrayOf(from, from)).use {
            while (it.moveToNext()) {
                val entry = it.getString(0)
                if (entry !in path) continue
                val args = arrayOf<Any?>(to.id, from, entry)
                execSQL("insert into changes(chat,entry,k,value) select ?,entry,k,value from changes where chat=? and entry=?", args)
                execSQL("insert into plan_clears(chat,entry) select ?,entry from plan_clears where chat=? and entry=?", args)
            }
        }
    }.also { changed() }

    private data class Delta(val at: Int, val value: String?)

    private fun latest(id: String, path: List<Entry>, key: String? = null): Map<String, Delta> {
        val order = path.mapIndexed { i, e -> e.id to i }.toMap()
        val latest = mutableMapOf<String, Delta>()
        val filter = if (key == null) "" else " and k=?"
        val args = if (key == null) arrayOf(id) else arrayOf(id, key)
        db.rawQuery("select entry,k,value from changes where chat=?$filter", args).use {
            while (it.moveToNext()) {
                val at = order[it.getString(0)] ?: continue
                val k = it.getString(1)
                if (at > (latest[k]?.at ?: -1)) latest[k] = Delta(at, it.getString(2))
            }
        }
        // A clear follows even a JS write on the very same leaf.
        val plan = latest[Checklist.KEY]
        if (plan != null && plan.value != null) {
            db.rawQuery("select entry from plan_clears where chat=?", arrayOf(id)).use {
                while (it.moveToNext()) {
                    val at = order[it.getString(0)] ?: continue
                    if (at >= plan.at) {
                        latest.remove(Checklist.KEY)
                        break
                    }
                }
            }
        }
        return latest
    }

    fun chatKey(c: Chat, key: String): String? = latest(c.id, c.path, key)[key]?.value

    // Legacy values remain visible in Workspace. JSONArray alone accepts malformed JSON.
    fun checklist(c: Chat): Checklist? {
        val json = chatKey(c, Checklist.KEY) ?: return null
        if (!valid(json)) return null
        return runCatching { Checklist.parse(json) }.getOrNull()
    }

    /** Called under the worker's idle guard. Never mark a shared ancestor. */
    fun clearPlan(chatId: String, expectedLeaf: String): Boolean {
        val chat = currentChat(chatId) ?: return false
        if (chatId in deleted || chat.id != chatId || chat.leaf != expectedLeaf || chat.entry(expectedLeaf) == null ||
            chat.newestLeaf(expectedLeaf) != expectedLeaf) return false
        db.execSQL("insert or ignore into plan_clears(chat,entry) values(?,?)", arrayOf(chatId, expectedLeaf))
        changed()
        return true
    }

    fun chatEntries(c: Chat): List<Pair<String, String>> =
        latest(c.id, c.path).mapNotNull { (key, delta) -> delta.value?.let { key to it } }.sortedBy { it.first }

    fun deleteChatKey(chatId: String, key: String) {
        db.transact {
            delete("changes", "chat=? AND k=?", arrayOf(chatId, key))
            if (key == Checklist.KEY) delete("plan_clears", "chat=?", arrayOf(chatId))
        }
        changed()
    }

    fun call(c: Chat, entry: String, args: JSONObject): String {
        check(c.id !in deleted && c.entry(entry)?.tool?.name == "js") { "No working data for this step" }
        val action = args.getString("action")
        val key = if (action == "keys") "" else args.opt("key") as? String ?: error("Expected a key")
        require(action == "keys" || key.isNotBlank() && key.length <= 128 && key.none(Char::isISOControl) && key.sound() == key) { "Expected a short nonempty key" }
        val value = if (action == "put") {
            val json = args.opt("json") as? String ?: error("Expected encoded JSON")
            require(json.toByteArray().size <= 128 * 1024) { "Working value exceeds 128 KiB" }
            require(valid(json)) { "Expected plain finite JSON" }
            if (key == Checklist.KEY) Checklist.parse(json)
            json
        } else null
        val path = c.pathTo(entry)
        when (action) {
            "keys" -> return JSONArray(latest(c.id, path).filterValues { it.value != null }.keys.sorted()).toString()
            "get" -> return latest(c.id, path, key)[key]?.value.orEmpty()
            "remove" -> if (latest(c.id, path, key)[key]?.value == null) return ""
            "put" -> Unit
            else -> error("Unknown scratch operation")
        }
        db.transact {
            execSQL("insert or replace into changes(chat,entry,k,value) values(?,?,?,?)", arrayOf<Any?>(c.id, entry, key, value))
            // Resolve the proposed write with the same marker precedence as every reader.
            val live = latest(c.id, path).values.mapNotNull { it.value }
            require(live.size <= 64) { "Working data exceeds 64 keys" }
            require(live.sumOf { it.toByteArray().size } <= 512 * 1024) { "Working data exceeds 512 KiB" }
            val size = rawQuery("""select sum(length(cast(k as blob))+length(cast(entry as blob))+
                coalesce(length(cast(value as blob)),1)) from changes where chat=?""", arrayOf(c.id)).use { it.moveToFirst(); it.getLong(0) }
            require(size <= 4 * 1024 * 1024) { "Working history exceeds 4 MiB. Clear working data to reset." }
        }
        changed()
        return ""
    }

    companion object {
        fun allowed(id: String, job: JobSpec?, guest: Boolean, script: Boolean) =
            !guest && (job != null || !script)

        // JSONObject is lenient and coerces numbers. Keep the original encoding, including JSON null.
        fun valid(json: String) = runCatching {
            require(json.sound() == json && json.none { it < ' ' && it !in "\r\n\t" })
            JsonReader(StringReader("[$json]")).use { r ->
                fun value(depth: Int) {
                    require(depth <= 64)
                    when (r.peek()) {
                        JsonToken.BEGIN_ARRAY -> { r.beginArray(); while (r.hasNext()) value(depth + 1); r.endArray() }
                        JsonToken.BEGIN_OBJECT -> {
                            val seen = hashSetOf<String>()
                            r.beginObject()
                            while (r.hasNext()) { require(seen.add(r.nextName())); value(depth + 1) }
                            r.endObject()
                        }
                        JsonToken.NUMBER -> require(r.nextDouble().isFinite())
                        JsonToken.STRING -> r.nextString()
                        JsonToken.BOOLEAN -> r.nextBoolean()
                        JsonToken.NULL -> r.nextNull()
                        else -> error("Missing value")
                    }
                }
                r.beginArray(); value(0); r.endArray()
                r.peek() == JsonToken.END_DOCUMENT
            }
        }.getOrDefault(false)
    }
}

internal fun SQLiteDatabase.scoped(table: String, column: String, id: String, args: JSONObject): String {
    val action = args.text("action")
    if (action == "keys") return JSONArray(all("SELECT k FROM $table WHERE $column=? ORDER BY k",id) { getString(0) }).toString()
    val key = args.text("key")
    require(key.length <= 128 && key.none(Char::isISOControl) && key.sound() == key)
    when (action) {
        "get" -> return all("SELECT value FROM $table WHERE $column=? AND k=?",id,key) { getString(0) }.singleOrNull().orEmpty()
        "remove" -> delete(table,"$column=? AND k=?",arrayOf(id,key))
        "put" -> {
            val json = args.text("json")
            require(json.toByteArray().size <= 131072 && ScratchStore.valid(json))
            execSQL("INSERT OR REPLACE INTO $table($column,k,value) VALUES(?,?,?)",arrayOf(id,key,json))
            require(count("SELECT count(*) FROM $table WHERE $column=?",id) <= 64 &&
                count("SELECT sum(length(cast(value as blob))) FROM $table WHERE $column=?",id) <= 524288)
        }
        else -> error("Unknown scratch operation")
    }
    return ""
}
