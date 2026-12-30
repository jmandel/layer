package dev.mandel.layer.helm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Only display copies belong here. Model inputs and exports keep their original pixels. */
internal object DisplayPictures {
    private val cache = object : LruCache<String, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.asAndroidBitmap().allocationByteCount
    }

    fun clear() = cache.evictAll()

    fun read(file: File, maxSide: Int): ImageBitmap? {
        if (!file.isFile) return null
        val key = "${file.path}:${file.lastModified()}:${file.length()}:$maxSide"
        cache.get(key)?.let { return it }
        val image = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                val w = info.size.width
                val h = info.size.height
                val longest = maxOf(w, h)
                if (longest > maxSide) {
                    fun scaled(side: Int) = (side.toLong() * maxSide / longest).toInt().coerceAtLeast(1)
                    decoder.setTargetSize(scaled(w), scaled(h))
                }
            }.asImageBitmap()
        }.getOrNull() ?: return null
        cache.put(key, image)
        return image
    }
}

enum class AgentKind { DIRECT, SWARM }

data class AgentLink(
    val rootId: String, val parentId: String, val name: String, val kind: AgentKind,
    val role: String, val forkEntryId: String? = null,
)

/** A tool call: what the model asked, and what came back. */
data class ToolRun(
    val callId: String,
    val name: String,
    /** JSON; incomplete while the model is still writing it. */
    val args: String,
    val output: String = "",
    val state: State = State.FORMING,
    /** What it looked at, in order: each is kept beside the chat as <id>.webp. */
    val pictures: List<String> = emptyList(),
    /** Frozen receipt for the model. The owner and db always have the original. */
    val shown: String? = null,
) {
    // Decode completed calls on the worker or disk reader, once per immutable tool result.
    internal val questionResult = if (name == Questions.NAME && state == State.DONE)
        runCatching { Questions.parse(args) } else null
    internal val questions get() = questionResult?.getOrNull()

    val result get() = if (state == State.DONE) shown ?: output else output

    /** STOPPED: the owner cut it off or it was never begun, as [output] says. */
    enum class State {
        FORMING, RUNNING, DONE, FAILED, STOPPED;

        /** As read from disk, where one still going was cut off by the app closing. */
        fun kept() = if (this == FORMING || this == RUNNING) FAILED else this
    }
}

/**
 * One piece of a chat. Pieces form a tree through [parent]: rerunning an
 * answer or editing a message adds a sibling, and nothing is ever replaced.
 */
data class Entry(
    val id: String = newId(),
    val parent: String?,
    val kind: Kind,
    val text: String = "",
    val tool: ToolRun? = null,
    /** Pieces the model produced in one go share this. */
    val turn: String = "",
    /** Which model, as shown to the owner. */
    val model: String = "",
    /** Provider data that goes back with the turn; see InferenceEvent.Carry. For a COMPACTION, what it does; see [Compaction]. */
    val carry: String? = null,
    /** What was on the owner's screen when they asked. */
    val seen: String = "",
    val files: List<Attached> = emptyList(),
    val at: Long = System.currentTimeMillis(),
    /** Its number in the chat, from 1, given by [Chat.with]. It never changes, and one that's dropped isn't given again. */
    val seq: Int = 0,
    val routineRunId: String? = null,
    val sender: String = "",
    val messageSeq: Int = 0,
    val channel: String = "",
) {
    enum class Kind { MESSAGE, OWNER, THINKING, SAY, TOOL, PROBLEM, COMPACTION }
}

internal fun List<Entry>.terminalQuestion(): Entry? {
    val last = lastOrNull() ?: return null
    if (last.turn.isEmpty()) return null
    var question: Entry? = null
    for (e in asReversed()) {
        if (e.turn != last.turn) break
        when (e.kind) {
            Entry.Kind.TOOL -> if (question == null && e.tool?.questions != null) question = e else return null
            Entry.Kind.SAY, Entry.Kind.THINKING -> continue
            else -> return null
        }
    }
    return question
}

/** A model to use. Null [modelId]: whatever Layer has as the default cloud model. */
data class ModelChoice(val label: String = "Auto", val accountId: String? = null, val modelId: String? = null) {
    /** Runs on the phone, with far less room to think in. */
    val onPhone get() = accountId == ON_PHONE

    companion object { const val ON_PHONE = "local" }
}

data class Chat(
    val id: String,
    val title: String,
    val entries: List<Entry> = emptyList(),
    /** The end of the branch being shown. */
    val leaf: String? = null,
    val model: ModelChoice = ModelChoice(),
    val updatedAt: Long = 0,
    val lastApp: String? = null,
    /** The answer after which an app was left behind; its picture is kept as left-<id>.webp. */
    val pictureAt: String? = null,
    /** What its answers have cost, in millionths of a dollar, as far as the provider says; and tokens in, and out. */
    val spent: Long = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    /** Tools the owner turned off here. */
    val off: Set<Tools.Group> = emptySet(),
    /** The last [Entry.seq] given. */
    val seqs: Int = 0,
    val originRoutineId: String? = null, val originRunId: String? = null,
    val agent: AgentLink? = null,
    val pinnedAt: Long? = null,
    val archivedAt: Long? = null,
    /** When Helm last said something here, and when the owner last looked. Only this phone's, so neither is synced or exported. */
    val answeredAt: Long = 0L,
    val seenAt: Long = 0L,
) {
    private val byId by lazy { entries.associateBy { it.id } }
    private val children by lazy { entries.groupBy { it.parent } }

    /** The branch being shown, oldest first. */
    val path: List<Entry> by lazy { pathTo(leaf) }

    fun pathTo(id: String?): List<Entry> = generateSequence(byId[id]) { byId[it.parent] }.toList().asReversed()

    fun entry(id: String?): Entry? = byId[id]

    /** This entry and its alternatives, in the order they were made. */
    fun versions(e: Entry): List<Entry> = children[e.parent].orEmpty()

    /** The end of the newest branch through [id]. */
    fun newestLeaf(id: String): String {
        var at = id
        while (true) at = children[at]?.maxByOrNull { it.at }?.id ?: return at
    }

    /** The owner's message that [id] answers. */
    fun question(id: String): Entry? = pathTo(id).lastOrNull { it.kind == Entry.Kind.OWNER }

    /** Transcript state only. The worker also checks admission and the UI waits for leave(). */
    internal fun pendingQuestions(): Entry? = path.terminalQuestion()

    val unread: Boolean get() = answeredAt > seenAt

    /** Whether the branch shown has something for the owner after [leaf], or at all if that isn't on it. */
    internal fun saidSince(leaf: String?): Boolean =
        path.drop(path.indexOfLast { it.id == leaf } + 1).any {
            (it.kind == Entry.Kind.SAY || it.kind == Entry.Kind.PROBLEM) && it.text.isNotBlank()
        } || pendingQuestions() != null

    /** The line of the last answer that says most, for a list. */
    val summary: String by lazy {
        pendingQuestions()?.tool?.questions?.let { "Question · ${it.first}" }
            ?: plain(path.lastOrNull { it.kind == Entry.Kind.SAY || it.kind == Entry.Kind.PROBLEM }?.text.orEmpty()).let(::outcomeLine)
    }

    /** Everything kept beside the chats that this one needs: what the owner gave, what Helm saw, and how it left the app. */
    val uses: Set<String> by lazy { (entries.flatMap { e -> e.files.map { it.key } + e.tool?.pictures.orEmpty() } + listOfNotNull(pictureAt?.let { "left-$it" })).toSet() }

    fun with(e: Entry): Chat = copy(entries = entries + e.copy(seq = seqs + 1), seqs = seqs + 1, leaf = e.id, updatedAt = maxOf(updatedAt, e.at))

    /** Numbers entries that came from elsewhere. */
    fun numbered(): Chat {
        if (entries.none { it.seq == 0 }) return this
        var n = seqs
        return copy(entries = entries.map { if (it.seq == 0) it.copy(seq = ++n) else it }, seqs = n)
    }

    fun update(id: String, f: (Entry) -> Entry): Chat = copy(entries = entries.map { if (it.id == id) f(it) else it })

    /** A new chat holding this branch up to [id]. */
    fun branch(id: String): Chat = Chat(newId(), title, pathTo(id), id, model, System.currentTimeMillis(), off = off, seqs = seqs,
        originRoutineId = originRoutineId, originRunId = originRunId)

    internal fun triggerAnchor(id: String): Entry? = path.firstOrNull { it.routineRunId == id }

    val head get() = Head(
        id, title, summary, updatedAt, originRoutineId, originRunId,
        pinnedAt = pinnedAt, archivedAt = archivedAt,
        createdAt = entries.minOfOrNull { it.at } ?: updatedAt,
        tokensIn = tokensIn,
        tokensOut = tokensOut,
        modelLabel = model.label,
        modelId = model.modelId,
        onPhone = model.onPhone,
        turns = entries.count { it.kind == Entry.Kind.OWNER },
        tools = entries.count { it.kind == Entry.Kind.TOOL },
        hasPendingQuestion = pendingQuestions() != null || summary.startsWith("Question · "),
        answeredAt = answeredAt,
        seenAt = seenAt,
    )
}

/** A chat as Home lists it, without what was said. */
data class Head(
    val id: String,
    val title: String,
    val summary: String,
    val updatedAt: Long,
    val originRoutineId: String? = null,
    val originRunId: String? = null,
    val createdAt: Long = updatedAt,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val modelLabel: String = "",
    val modelId: String? = null,
    val onPhone: Boolean = false,
    val turns: Int = 0,
    val tools: Int = 0,
    val hasPendingQuestion: Boolean = false,
    val pinnedAt: Long? = null,
    val archivedAt: Long? = null,
    val answeredAt: Long = 0L,
    val seenAt: Long = 0L,
) {
    val totalTokens get() = tokensIn + tokensOut
    val unread: Boolean get() = answeredAt > seenAt
}

fun newId(): String = UUID.randomUUID().toString().take(13)

/** The chats, the files kept beside them, and the notes the agent keeps about the owner. */
class Chats(ctx: Context) {
    // It once held the chats too, as a JSON file each.
    private val dir = File(ctx.filesDir, "chats2").apply { mkdirs() }
    private val notesFile = File(ctx.filesDir, "notes.json")
    val db = ChatDb(File(ctx.filesDir, "helm.db"), dir)

    /** Deletes those of [files], named as in [Chat.uses], that surely no chat uses: a branch shares them with the chat it came from. */
    fun delete(files: Set<String>) {
        val gone = db.unused(files)
        if (gone.isNotEmpty()) kept { it in gone }.forEach(File::delete)
    }

    fun attachment(id: String) = File(dir, "att-$id")

    /** Clears out files the owner gave, and full pictures, that belong to no chat and aren't [waiting] to be sent. */
    fun sweep(waiting: Set<String>) {
        val old = System.currentTimeMillis() - 24 * 3600_000L
        val lone = kept { it !in waiting }.filter { (it.name.startsWith("att-") || it.name.endsWith(WHOLE)) && it.lastModified() < old }
        val gone = db.unused(lone.map(::key).toSet())
        for (f in lone) if (key(f) in gone) f.delete()
    }

    /** The files beside the chats whose names, as [Chat.uses] has them, are [which]. */
    private fun kept(which: (String) -> Boolean) = dir.listFiles().orEmpty().filter { f ->
        !f.name.endsWith(".json") && !f.name.endsWith(".tmp") && which(key(f))
    }

    private fun key(f: File) = if (f.name.startsWith("att-")) f.name.substringBefore('.') else f.name.removeSuffix(".webp").removeSuffix(".full")

    /** [id] is one of a tool call's (what it looked at), or left-<entry> (how the app was left after it). */
    fun savePicture(id: String, b: Bitmap) = File(dir, "$id.webp").outputStream().use { b.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, it) }

    /** The same picture before it was made smaller for the model, for the owner to zoom into. Not every one has it. */
    fun saveWhole(id: String, b: Bitmap) = savePicture(id + WHOLE.removeSuffix(".webp"), b)
    fun wholeFile(id: String) = File(dir, id + WHOLE)
    fun sharpest(id: String) = wholeFile(id).takeIf { it.exists() } ?: pictureFile(id)

    fun pictureFile(id: String) = File(dir, "$id.webp")
    internal fun picture(id: String, maxSide: Int) = DisplayPictures.read(pictureFile(id), maxSide)
    fun picture(id: String): Bitmap? = BitmapFactory.decodeFile(pictureFile(id).path)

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
        private const val WHOLE = ".full.webp"

        fun encode(c: Chat): JSONObject = JSONObject()
            .put("pinnedAt", c.pinnedAt).put("archivedAt", c.archivedAt)
            .put("agent", c.agent?.let {
                JSONObject().put("rootId", it.rootId).put("parentId", it.parentId).put("name", it.name)
                    .put("kind", it.kind.name).put("role", it.role).put("forkEntryId", it.forkEntryId)
            })
            .put("originRoutineId", c.originRoutineId).put("originRunId", c.originRunId)
            .put("id", c.id).put("title", c.title).put("updatedAt", c.updatedAt).put("leaf", c.leaf ?: "")
            .put("model", JSONObject().put("label", c.model.label).put("account", c.model.accountId ?: "").put("id", c.model.modelId ?: ""))
            .put("lastApp", c.lastApp ?: "").put("pictureAt", c.pictureAt ?: "").put("spent", c.spent).put("tokensIn", c.tokensIn).put("tokensOut", c.tokensOut).put("off", JSONArray(c.off.map { it.name }))
            .put("entries", JSONArray().apply { for (e in c.entries) put(encode(e)) })

        fun encode(e: Entry): JSONObject = JSONObject().put("routineRunId", e.routineRunId)
            .put("id", e.id).put("parent", e.parent ?: "").put("kind", e.kind.name).put("text", e.text).put("turn", e.turn)
            .put("model", e.model).put("at", e.at).put("seen", e.seen).put("carry", e.carry ?: "")
            .apply {
                if (e.sender.isNotEmpty()) put("sender", e.sender)
                if (e.messageSeq != 0) put("messageSeq", e.messageSeq)
                if (e.channel.isNotEmpty()) put("channel", e.channel)
                if (e.files.isNotEmpty()) put("files", JSONArray().apply { for (f in e.files) put(f.encode()) })
                e.tool?.let {
                    val stopped = it.state == ToolRun.State.STOPPED
                    put(
                        "tool",
                        JSONObject().put("callId", it.callId).put("name", it.name).put("args", it.args)
                            .put("output", it.output).put("shown", it.shown).put("pictures", JSONArray(it.pictures))
                            // An older Helm, on the owner's other phone, doesn't know STOPPED.
                            .put("state", (if (stopped) ToolRun.State.DONE else it.state).name).apply { if (stopped) put("stopped", true) },
                    )
                }
            }

        fun decode(o: JSONObject): Chat {
            val a = o.getJSONArray("entries")
            val m = o.optJSONObject("model") ?: JSONObject()
            return Chat(
                originRoutineId = o.opt("originRoutineId") as? String, originRunId = o.opt("originRunId") as? String,
                pinnedAt = (o.opt("pinnedAt") as? Number)?.toLong(),
                archivedAt = (o.opt("archivedAt") as? Number)?.toLong(),
                agent = o.optJSONObject("agent")?.let {
                    AgentLink(it.getString("rootId"), it.getString("parentId"), it.getString("name"),
                        AgentKind.valueOf(it.getString("kind")), it.getString("role"), it.opt("forkEntryId") as? String)
                },
                id = o.getString("id"), title = o.optString("title"), updatedAt = o.optLong("updatedAt"),
                leaf = o.optString("leaf").ifEmpty { null },
                model = ModelChoice(m.optString("label").ifEmpty { "Auto" }, m.optString("account").ifEmpty { null }, m.optString("id").ifEmpty { null }),
                lastApp = o.optString("lastApp").ifEmpty { null }, pictureAt = o.optString("pictureAt").ifEmpty { null },
                spent = o.optLong("spent"), tokensIn = o.optLong("tokensIn"), tokensOut = o.optLong("tokensOut"),
                off = Tools.Group.parse(o.optJSONArray("off")?.let { x -> List(x.length()) { x.getString(it) } }.orEmpty()),
                entries = List(a.length()) { entry(a.getJSONObject(it)) },
            ).numbered()
        }

        fun entry(o: JSONObject): Entry = Entry(
            id = o.getString("id"), parent = o.optString("parent").ifEmpty { null }, kind = Entry.Kind.valueOf(o.getString("kind")),
            text = o.optString("text"), turn = o.optString("turn"), model = o.optString("model"), at = o.optLong("at"),
            sender = o.optString("sender"), messageSeq = o.optInt("messageSeq"), channel = o.optString("channel"),
            routineRunId = o.opt("routineRunId") as? String, seen = o.optString("seen"), files = Attached.decode(o.optJSONArray("files")), carry = o.optString("carry").ifEmpty { null },
            tool = o.optJSONObject("tool")?.let {
                val state = ToolRun.State.valueOf(it.getString("state"))
                ToolRun(
                    it.getString("callId"), it.getString("name"), it.optString("args"), it.optString("output"),
                    if (it.optBoolean("stopped")) ToolRun.State.STOPPED else state.kept(),
                    // Chats from when a call could take only one named it after the entry.
                    it.optJSONArray("pictures")?.let { p -> List(p.length()) { i -> p.getString(i) } } ?: if (it.optBoolean("picture")) listOf(o.getString("id")) else emptyList(),
                    it.opt("shown") as? String,
                )
            },
        )
    }
}
