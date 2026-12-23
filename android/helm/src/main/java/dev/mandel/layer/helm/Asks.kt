package dev.mandel.layer.helm

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** When Helm reads something said while it works: once it's done, before its next step, or this moment, cutting off the step it's on. */
enum class How { AFTER, NEXT, NOW }

/** What the owner said to a chat that's working, and any files that came with it. */
data class Ask(val id: String, val text: String, val files: List<Attached>, val how: How)

/** Puts [a] at [at] in reading order, as near as those read at another time allow; last of its kind with none. */
internal fun List<Ask>.put(a: Ask, at: Int? = null): List<Ask> {
    val next = count { it.how == How.NEXT }
    val i = if (a.how == How.NEXT) (at ?: next).coerceIn(0, next) else (at ?: size).coerceIn(next, size)
    return take(i) + a + drop(i)
}

/** Moves [id] to [to]. Among those read at another time, it's read when they are. */
internal fun List<Ask>.move(id: String, to: Int): List<Ask> {
    val a = firstOrNull { it.id == id } ?: return this
    val others = this - a
    val i = to.coerceIn(0, others.size)
    val how = if (others.getOrNull(i)?.how == How.NEXT) How.NEXT else if (others.getOrNull(i - 1)?.how == How.AFTER) How.AFTER else a.how
    return others.take(i) + a.copy(how = how) + others.drop(i)
}

/** Has [id] read [how] instead: after the others before the next step, or first of those once it's done. */
internal fun List<Ask>.hasten(id: String, how: How): List<Ask> {
    val a = firstOrNull { it.id == id }?.takeIf { it.how != how } ?: return this
    return (this - a).put(a.copy(how = how), if (how == How.AFTER) 0 else null)
}

/** What waits in each chat, and what was just read there, also in [file]: if Helm is killed before a chat on disk has it, it goes back to the owner's drafts when Helm next starts. */
class Unread(private val file: File) {
    private val now = HashMap<String, List<Ask>>()
    /** In their chats by now, but maybe not yet on disk there. */
    private val read = HashMap<String, List<Ask>>()
    /** From before Helm was last closed, until they're [recovered]. */
    var left: Map<String, List<Ask>> = runCatching {
        val o = JSONObject(file.readText())
        o.keys().asSequence().associateWith { k -> decode(o.getJSONArray(k)) }
    }.getOrDefault(emptyMap())
        private set

    /** Their files, named as in [Chat.uses]. */
    @get:Synchronized
    val files get() = (now.values + read.values + left.values).flatMap { l -> l.flatMap { a -> a.files.map { it.key } } }.toSet()

    @Synchronized
    fun hold(chat: String, asks: List<Ask>) {
        if (now[chat].orEmpty() == asks) return
        if (asks.isEmpty()) now.remove(chat) else now[chat] = asks
        save()
    }

    /** [asks] are being put in their chat. Until it's on disk with them they're kept here too, for a draft that's sent is gone at once. */
    @Synchronized
    fun read(chat: String, asks: List<Ask>) {
        val ids = asks.map { it.id }.toSet()
        read[chat] = read[chat].orEmpty() + asks
        now[chat]?.filter { it.id !in ids }?.let { if (it.isEmpty()) now.remove(chat) else now[chat] = it }
        save()
    }

    /** [c] is on disk. */
    @Synchronized
    fun saved(c: Chat) {
        val asks = read[c.id] ?: return
        val rest = asks.filter { c.entry(it.id) == null }
        if (rest.size == asks.size) return
        if (rest.isEmpty()) read.remove(c.id) else read[c.id] = rest
        save()
    }

    /** The chat was deleted, or what was said there is safe somewhere else. */
    @Synchronized
    fun forget(chat: String) { if (listOf(now.remove(chat), read.remove(chat)).any { it != null }) save() }

    @Synchronized
    fun recovered() {
        if (left.isEmpty()) return
        left = emptyMap()
        save()
    }

    @Synchronized
    private fun save() {
        val o = JSONObject()
        for (k in left.keys + read.keys + now.keys) o.put(k, JSONArray((left[k].orEmpty() + read[k].orEmpty() + now[k].orEmpty()).map(::encode)))
        val tmp = File(file.path + ".tmp")
        runCatching { tmp.writeText(o.toString()); tmp.renameTo(file) } // as for drafts
    }

    private fun encode(a: Ask) = JSONObject().put("id", a.id).put("text", a.text).put("files", JSONArray(a.files.map { it.encode() })).put("how", a.how.name)

    private fun decode(a: JSONArray) = List(a.length()) { i ->
        a.getJSONObject(i).let { Ask(it.getString("id"), it.optString("text"), Attached.decode(it.optJSONArray("files")), How.valueOf(it.getString("how"))) }
    }
}
