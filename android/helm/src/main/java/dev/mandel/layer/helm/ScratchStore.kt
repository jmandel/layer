package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.StringReader

/** Local deltas, never part of the owner's searchable or shared transcript. Called on ChatDb's queue. */
internal class ScratchStore(file: File) : AutoCloseable {
    private val db by lazy {
        SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            execSQL("create table if not exists changes(chat text, entry text, k text, value text, primary key(chat,entry,k))")
        }
    }
    override fun close() = db.close()
    private val deleted = mutableSetOf<String>()

    fun clear(id: String) { db.delete("changes", "chat=?", arrayOf(id)) }
    fun delete(id: String) { deleted += id; clear(id) }

    fun branch(from: String, to: Chat) = db.transact {
        check(from !in deleted && to.id !in deleted)
        val path = to.path.map { it.id }.toSet()
        rawQuery("select distinct entry from changes where chat=?", arrayOf(from)).use {
            while (it.moveToNext()) {
                val entry = it.getString(0)
                if (entry in path) execSQL("insert into changes select ?,entry,k,value from changes where chat=? and entry=?", arrayOf(to.id, from, entry))
            }
        }
    }

    private data class Delta(val at: Int, val value: String?)

    fun call(c: Chat, entry: String, args: JSONObject): String {
        check(c.id !in deleted && c.entry(entry)?.tool?.name == "js") { "No working data for this step" }
        val action = args.getString("action")
        val key = if (action == "keys") "" else args.opt("key") as? String ?: error("Expected a key")
        require(action == "keys" || key.isNotBlank() && key.length <= 128 && key.none(Char::isISOControl) && key.sound() == key) { "Expected a short nonempty key" }
        val value = if (action == "put") {
            val json = args.opt("json") as? String ?: error("Expected encoded JSON")
            require(json.toByteArray().size <= 128 * 1024) { "Working value exceeds 128 KiB" }
            require(valid(json)) { "Expected plain finite JSON" }
            json
        } else null
        val order = c.pathTo(entry).mapIndexed { i, e -> e.id to i }.toMap()
        val latest = mutableMapOf<String, Delta>()
        db.rawQuery("select entry,k,value from changes where chat=?", arrayOf(c.id)).use {
            while (it.moveToNext()) {
                val at = order[it.getString(0)] ?: continue
                val k = it.getString(1)
                if (at > (latest[k]?.at ?: -1)) latest[k] = Delta(at, it.getString(2))
            }
        }
        when (action) {
            "keys" -> return JSONArray(latest.filterValues { it.value != null }.keys.sorted()).toString()
            "get" -> return latest[key]?.value.orEmpty()
            "remove" -> if (latest[key]?.value == null) return ""
            "put" -> Unit
            else -> error("Unknown scratch operation")
        }
        latest[key] = Delta(order.size, value)
        val live = latest.filterValues { it.value != null }
        require(live.size <= 64) { "Working data exceeds 64 keys" }
        require(live.values.sumOf { it.value!!.toByteArray().size } <= 512 * 1024) { "Working data exceeds 512 KiB" }
        db.transact {
            execSQL("insert or replace into changes values(?,?,?,?)", arrayOf(c.id, entry, key, value))
            val size = rawQuery("""select sum(length(cast(k as blob))+length(cast(entry as blob))+
                coalesce(length(cast(value as blob)),1)) from changes where chat=?""", arrayOf(c.id)).use { it.moveToFirst(); it.getLong(0) }
            require(size <= 4 * 1024 * 1024) { "Working history exceeds 4 MiB. Clear working data to reset." }
        }
        return ""
    }

    companion object {
        fun allowed(id: String, job: JobSpec?, guest: Boolean, script: Boolean) =
            !guest && !script && (job == null || job.waitHop > 0 && job.chatId == id)

        // JSONObject is lenient and coerces numbers. Keep the original encoding, including JSON null.
        private fun valid(json: String) = runCatching {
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
