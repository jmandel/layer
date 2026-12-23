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

/** What waits in each chat, also in [file]: if Helm is killed, it goes back to the owner's drafts when Helm next starts. */
class Unread(private val file: File) {
    private val now = HashMap<String, List<Ask>>()
    /** From before Helm was last closed. */
    private var left: Map<String, List<Ask>> = runCatching {
        val o = JSONObject(file.readText())
        o.keys().asSequence().associateWith { k -> decode(o.getJSONArray(k)) }
    }.getOrDefault(emptyMap())

    /** Their files, named as in [Chat.uses]. */
    @get:Synchronized
    val files get() = (now.values + left.values).flatMap { l -> l.flatMap { a -> a.files.map { it.key } } }.toSet()

    @Synchronized
    fun hold(chat: String, asks: List<Ask>) {
        if (now[chat].orEmpty() == asks) return
        if (asks.isEmpty()) now.remove(chat) else now[chat] = asks
        save()
    }

    /** Hands over what was left, once. It's forgotten when [take] has it safe. */
    @Synchronized
    fun recover(take: (chat: String, List<Ask>) -> Unit) {
        if (left.isEmpty()) return
        left.forEach(take)
        left = emptyMap()
        save()
    }

    @Synchronized
    private fun save() {
        val o = JSONObject()
        for (k in left.keys + now.keys) o.put(k, JSONArray((left[k].orEmpty() + now[k].orEmpty()).map(::encode)))
        val tmp = File(file.path + ".tmp")
        runCatching { tmp.writeText(o.toString()); tmp.renameTo(file) } // as for drafts
    }

    private fun encode(a: Ask) = JSONObject().put("id", a.id).put("text", a.text).put("files", JSONArray(a.files.map { it.encode() })).put("how", a.how.name)

    private fun decode(a: JSONArray) = List(a.length()) { i ->
        a.getJSONObject(i).let { Ask(it.getString("id"), it.optString("text"), Attached.decode(it.optJSONArray("files")), How.valueOf(it.getString("how"))) }
    }
}
