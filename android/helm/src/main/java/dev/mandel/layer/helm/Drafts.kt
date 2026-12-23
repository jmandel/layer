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
data class Draft(
    val text: String = "", val files: List<Attached> = emptyList(),
    /** Set while it's a message taken back from those waiting, to change. */
    val editing: Editing? = null,
)

/** The message as it was, its place among those waiting, and the draft it put aside, which comes back once it's sent. */
data class Editing(val ask: Ask, val at: Int, val under: Draft)

/**
 * One draft for each chat, and with no chat Home's. They're kept in [file], on
 * this phone only, until they're sent or their chat is deleted. [gone] says
 * whether a chat has been; [delete] removes a file nobody will send now.
 */
class Drafts(private val file: File, private val scope: CoroutineScope, private val gone: (String) -> Boolean, private val delete: (Attached) -> Unit) {
    private val all = mutableStateMapOf<String, Draft>()
    private val changed = Channel<Unit>(Channel.CONFLATED)

    /** The last messages taken back from those waiting, by id, oldest first. They're saved along with the drafts they went to. */
    private val taken = LinkedHashSet<String>()

    init {
        runCatching {
            val o = JSONObject(file.readText())
            for (k in o.keys()) if (k != TAKEN) all[k] = decode(o.getJSONObject(k)).whole()
            o.optJSONArray(TAKEN)?.let { a -> for (i in 0 until a.length()) taken += a.getString(i) }
        }
        scope.launch { for (c in changed) { delay(300); save() } }
    }

    operator fun get(chat: String?): Draft = all[chat ?: HOME] ?: Draft()

    /** The files waiting to be sent, named as in [Chat.uses]. */
    val files get() = all.toMap().values.flatMap { d -> d.every().map { it.key } }.toSet()

    @Synchronized
    private fun put(chat: String?, d: Draft) {
        if (d == Draft()) all.remove(chat ?: HOME) else all[chat ?: HOME] = d
        changed.trySend(Unit)
    }

    @Synchronized
    fun write(chat: String?, text: String) = put(chat, this[chat].copy(text = text))

    /** Puts [text] under what's already there, and [files] after its files. With [id], it's a message that was waiting. If one was being changed that ends, so that everything shows. The files were the owner's already, so all are kept, however many. */
    @Synchronized
    fun add(chat: String?, text: String, files: List<Attached> = emptyList(), id: String? = null) {
        if (id != null) took(id)
        val d = this[chat]
        val all = d.whole().plus(text, files)
        put(chat, all)
        (d.every() - all.files.toSet()).forEach(delete)
    }

    /** Has the owner change [ask], which waited at [at]. What they'd begun is put aside until it's sent. */
    @Synchronized
    fun edit(chat: String, ask: Ask, at: Int) {
        took(ask.id)
        put(chat, Draft(ask.text, ask.files, Editing(ask, at, this[chat])))
    }

    private fun took(id: String) {
        taken.remove(id)
        taken += id
        while (taken.size > TAKEN_MAX) taken.remove(taken.first())
    }

    /** Whether a draft took back the message [id], which so isn't waiting any more. */
    @Synchronized
    fun has(id: String) = id in taken

    /** Gives up changing a message, and hands it back as it was. */
    @Synchronized
    fun cancel(chat: String): Editing? {
        val d = this[chat]
        val e = d.editing ?: return null
        put(chat, e.under)
        (d.files - e.ask.files.toSet()).forEach(delete)
        return e
    }

    /** Copies files in, one after another. They go where they were added, even if the owner has since gone elsewhere. */
    fun attach(chat: String?, copies: List<() -> Attached>, problem: (String) -> Unit) = scope.launch {
        for (copy in copies) {
            if (this@Drafts[chat].files.size >= FILES_MAX) return@launch problem("$FILES_MAX files at most")
            runCatching(copy).onSuccess { land(chat, it) }
                .onFailure { problem(if (it is IllegalArgumentException) it.message.orEmpty() else "Couldn't read that file") }
        }
    }

    // [gone] may have to wait for the database, so a draft's lock isn't held then.
    private fun land(chat: String?, a: Attached) {
        if (chat != null && chat != SHEET && gone(chat)) delete(a) else synchronized(this) { put(chat, this[chat].let { it.copy(files = it.files + a) }) }
    }

    @Synchronized
    fun remove(chat: String?, a: Attached) {
        val d = this[chat]
        put(chat, d.copy(files = d.files - a))
        if (a !in d.editing?.ask?.files.orEmpty()) delete(a) // they may yet want the message as it was
    }

    /** Hands over a draft that's being sent. Its files belong to the message now. What it had put aside is back. */
    @Synchronized
    fun take(chat: String?): Draft {
        val d = this[chat]
        put(chat, d.editing?.under ?: Draft())
        (d.editing?.ask?.files.orEmpty() - d.files.toSet()).forEach(delete)
        return d
    }

    @Synchronized
    fun drop(chat: String?) {
        val d = this[chat]
        put(chat, Draft())
        d.every().forEach(delete)
    }

    /** Drafts of chats that are [lost] go under Home's, where the owner finds them. */
    fun rescue(lost: (String) -> Boolean) = all.keys.toList().filter { it != HOME && it != SHEET && lost(it) }.forEach { k ->
        synchronized(this) {
            val d = this[k].whole()
            put(k, Draft())
            add(null, d.text, d.files)
        }
    }

    /** Drops the drafts of chats that were deleted, here or on the owner's other phone. */
    fun prune() = all.keys.toList().filter { it != HOME && it != SHEET && gone(it) }.forEach(::drop)

    /** Any thread may call it. Whoever holds a draft's lock mustn't, or two could wait for each other. */
    fun save() = synchronized(file) {
        val o = JSONObject()
        synchronized(this) {
            for ((k, d) in all.toMap()) o.put(k, encode(d))
            if (taken.isNotEmpty()) o.put(TAKEN, JSONArray(taken.toList()))
        }
        val tmp = File(file.path + ".tmp")
        runCatching { tmp.writeText(o.toString()); tmp.renameTo(file) } // a full disk mustn't stop them typing
        Unit
    }

    companion object {
        const val FILES_MAX = 8
        /** The power-button sheet's. It lasts as long as the sheet. */
        const val SHEET = "sheet"
        private const val HOME = ""
        /** In the file, beside the chats'. */
        private const val TAKEN = "taken"
        private const val TAKEN_MAX = 50

        private fun Draft.plus(t: String, f: List<Attached>) = copy(text = listOf(text, t).filter { it.isNotBlank() }.joinToString("\n"), files = (files + f).distinct())

        /** Every file it holds on to. */
        private fun Draft.every(): List<Attached> = (files + editing?.let { it.ask.files + it.under.every() }.orEmpty()).distinct()

        /** With nothing waiting any more, a message being changed goes under the draft it had put aside. */
        private fun Draft.whole(): Draft {
            val e = editing ?: return this
            val left = if (text.isBlank() && files.isEmpty()) e.ask.text to e.ask.files else text to files
            return e.under.plus(left.first, left.second)
        }

        private fun encode(d: Draft): JSONObject = JSONObject().put("text", d.text).put("files", encode(d.files)).apply {
            d.editing?.let { e ->
                put("editing", JSONObject().put("id", e.ask.id).put("text", e.ask.text).put("files", encode(e.ask.files)).put("how", e.ask.how.name).put("at", e.at).put("under", encode(e.under)))
            }
        }

        private fun encode(files: List<Attached>) = JSONArray(files.map { it.encode() })

        private fun decode(o: JSONObject): Draft = Draft(
            o.optString("text"), Attached.decode(o.optJSONArray("files")),
            o.optJSONObject("editing")?.let {
                Editing(Ask(it.getString("id"), it.optString("text"), Attached.decode(it.optJSONArray("files")), How.valueOf(it.getString("how"))), it.optInt("at"), decode(it.getJSONObject("under")))
            },
        )
    }
}
