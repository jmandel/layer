package dev.mandel.layer.helm

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What the owner has begun to say, and the files that go with it. */
data class Draft(val text: String = "", val files: List<Attached> = emptyList())

/**
 * One draft for each chat, and with no chat Home's. They're kept in [file], on
 * this phone only, until they're sent or their chat is deleted. [gone] says
 * whether a chat has been; [delete] removes a file nobody will send now.
 */
class Drafts(private val file: File, private val scope: CoroutineScope, private val gone: (String) -> Boolean, private val delete: (Attached) -> Unit) {
    private val all = mutableStateMapOf<String, Draft>()
    private val changed = Channel<Unit>(Channel.CONFLATED)

    init {
        runCatching {
            val o = JSONObject(file.readText())
            for (k in o.keys()) all[k] = o.getJSONObject(k).let { Draft(it.optString("text"), Attached.decode(it.optJSONArray("files"))) }
        }
        scope.launch { for (c in changed) { delay(300); save() } }
    }

    operator fun get(chat: String?): Draft = all[chat ?: HOME] ?: Draft()

    /** The files waiting to be sent, named as in [Chat.uses]. */
    val files get() = all.toMap().values.flatMap { d -> d.files.map { it.key } }.toSet()

    @Synchronized
    private fun put(chat: String?, d: Draft) {
        if (d == Draft()) all.remove(chat ?: HOME) else all[chat ?: HOME] = d
        changed.trySend(Unit)
    }

    @Synchronized
    fun write(chat: String?, text: String) = put(chat, this[chat].copy(text = text))

    /** Puts [text] under what's already there. */
    @Synchronized
    fun add(chat: String?, text: String) = write(chat, listOf(this[chat].text, text).filter { it.isNotBlank() }.joinToString("\n"))

    /** Copies files in, one after another. They go where they were added, even if the owner has since gone elsewhere. */
    fun attach(chat: String?, copies: List<() -> Attached>, problem: (String) -> Unit) = scope.launch {
        for (copy in copies) {
            if (this@Drafts[chat].files.size >= FILES_MAX) return@launch problem("$FILES_MAX files at most")
            runCatching(copy).onSuccess { land(chat, it) }
                .onFailure { problem(if (it is IllegalArgumentException) it.message.orEmpty() else "Couldn't read that file") }
        }
    }

    @Synchronized
    private fun land(chat: String?, a: Attached) {
        if (chat != null && chat != SHEET && gone(chat)) delete(a) else put(chat, this[chat].let { it.copy(files = it.files + a) })
    }

    @Synchronized
    fun remove(chat: String?, a: Attached) {
        put(chat, this[chat].let { it.copy(files = it.files - a) })
        delete(a)
    }

    /** Hands over a draft that's being sent. Its files belong to the message now. */
    @Synchronized
    fun take(chat: String?): Draft = this[chat].also { put(chat, Draft()) }

    @Synchronized
    fun drop(chat: String?) = take(chat).files.forEach(delete)

    /** Drops the drafts of chats that were deleted, here or on the owner's other phone. */
    @Synchronized
    fun prune() = all.keys.toList().filter { it != HOME && it != SHEET && gone(it) }.forEach(::drop)

    fun save() = synchronized(file) {
        val o = JSONObject()
        for ((k, d) in all.toMap()) o.put(k, JSONObject().put("text", d.text).put("files", JSONArray(d.files.map { it.encode() })))
        val tmp = File(file.path + ".tmp")
        runCatching { tmp.writeText(o.toString()); tmp.renameTo(file) } // a full disk mustn't stop them typing
        Unit
    }

    companion object {
        const val FILES_MAX = 8
        /** The power-button sheet's. It lasts as long as the sheet. */
        const val SHEET = "sheet"
        private const val HOME = ""
    }
}
