package dev.mandel.layer.helm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One line of a chat. A step has what was asked of the phone and what came back. */
data class Entry(
    val kind: Kind,
    val text: String,
    val detail: String = "",
    val result: String = "",
    val at: Long = System.currentTimeMillis(),
) {
    enum class Kind { OWNER, STEP, REPLY, PROBLEM }
}

data class Chat(
    val id: String,
    val title: String,
    val entries: List<Entry>,
    val updatedAt: Long,
    /** App left behind when the last run finished, and whether there's a picture of it. */
    val lastApp: String? = null,
    val hasPicture: Boolean = false,
) {
    val summary: String
        get() = entries.lastOrNull { it.kind != Entry.Kind.OWNER }?.text ?: entries.lastOrNull()?.text.orEmpty()
}

/** Chats as one JSON file each, plus the notes the agent keeps about the owner. */
class Chats(ctx: Context) {
    private val dir = File(ctx.filesDir, "chats").apply { mkdirs() }
    private val notesFile = File(ctx.filesDir, "notes.json")

    fun all(): List<Chat> = dir.listFiles { f -> f.extension == "json" }.orEmpty()
        .mapNotNull { runCatching { decode(JSONObject(it.readText())) }.getOrNull() }
        .sortedByDescending { it.updatedAt }

    fun save(c: Chat) = write(File(dir, "${c.id}.json"), encode(c).toString())

    fun delete(id: String) {
        File(dir, "$id.json").delete()
        File(dir, "$id.webp").delete()
    }

    fun savePicture(id: String, b: Bitmap) =
        File(dir, "$id.webp").outputStream().use { b.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, it) }

    fun picture(id: String): Bitmap? = BitmapFactory.decodeFile(File(dir, "$id.webp").path)

    @Synchronized
    fun notes(): List<String> = runCatching {
        JSONArray(notesFile.readText()).let { a -> List(a.length()) { a.getString(it) } }
    }.getOrDefault(emptyList())

    @Synchronized
    fun addNote(text: String) {
        val t = text.trim()
        if (t.isNotEmpty() && t !in notes()) setNotes((notes() + t).takeLast(NOTES_MAX))
    }

    @Synchronized
    fun setNotes(notes: List<String>) = write(notesFile, JSONArray(notes).toString())

    private fun write(f: File, s: String) {
        val tmp = File(f.path + ".tmp")
        tmp.writeText(s)
        tmp.renameTo(f)
    }

    companion object {
        const val NOTES_MAX = 100

        fun encode(c: Chat): JSONObject = JSONObject()
            .put("id", c.id).put("title", c.title).put("updatedAt", c.updatedAt)
            .put("lastApp", c.lastApp ?: "").put("hasPicture", c.hasPicture)
            .put("entries", JSONArray().apply {
                for (e in c.entries) put(
                    JSONObject().put("kind", e.kind.name).put("text", e.text).put("detail", e.detail)
                        .put("result", e.result.take(4_000)).put("at", e.at),
                )
            })

        fun decode(o: JSONObject): Chat {
            val a = o.getJSONArray("entries")
            return Chat(
                id = o.getString("id"),
                title = o.optString("title"),
                updatedAt = o.optLong("updatedAt"),
                lastApp = o.optString("lastApp").ifEmpty { null },
                hasPicture = o.optBoolean("hasPicture"),
                entries = List(a.length()) { i ->
                    val e = a.getJSONObject(i)
                    Entry(Entry.Kind.valueOf(e.getString("kind")), e.getString("text"), e.optString("detail"), e.optString("result"), e.optLong("at"))
                },
            )
        }
    }
}
