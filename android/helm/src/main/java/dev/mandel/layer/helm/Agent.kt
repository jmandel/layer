package dev.mandel.layer.helm

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.Conversation
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.client.inference.ToolUse
import dev.mandel.layer.helm.server.IHelmServer
import dev.mandel.layer.helm.server.Light
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A chat being worked on. */
data class Run(
    val chatId: String,
    val startedAt: Long,
    val status: String,
    /** Its hidden screen, once it has opened something. */
    val screen: Int? = null,
    /** The owner has taken over the screen; the agent waits. */
    val driving: Boolean = false,
    /** The hidden screen's shape, fixed when it's made. */
    val shape: Shape = Shape.PHONE,
    /** Pixels of the screen per pixel of the last picture the model took. */
    val pictureScale: Float? = null,
    /** The screen as last read, and how it looked. */
    val read: String = "",
    val looked: Light? = null,
    /** How the last picture given of the whole screen looked. */
    val pictured: Light? = null,
    /** Whether the app from the last answer has been looked for. */
    val lookedForApp: Boolean = false,
    /** What the owner added meanwhile, given to the model after its current step. */
    val queued: List<Ask> = emptyList(),
)

/** What the owner said, and any files that came with it. */
data class Ask(val text: String, val files: List<Attached> = emptyList())

/** Whether a program already printed the screen as it still is. [saw]: how it last read it, if it did nothing since. */
internal fun printed(said: String, saw: String?, now: String) = saw != null && saw.trim() == now.trim() && saw.trim() in said

/** Runs chats: streams the model's answer, does what it calls for, and goes on until it's done talking. */
class Agent(private val app: Context) {
    val chats = Chats(app)
    val skills = Skills(app)
    private val sync = Sync(app, chats, skills)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inference = LayerInference(app)
    val linux = Linux(app)
    private val prefs = app.getSharedPreferences("helm", Context.MODE_PRIVATE)

    private val _list = MutableStateFlow<List<Chat>?>(null)
    /** Null until read from disk. */
    val list: StateFlow<List<Chat>?> = _list.asStateFlow()

    private val _runs = MutableStateFlow<Map<String, Run>>(emptyMap())
    val runs: StateFlow<Map<String, Run>> = _runs.asStateFlow()

    private val _models = MutableStateFlow<List<ModelChoice>>(emptyList())
    val models: StateFlow<List<ModelChoice>> = _models.asStateFlow()

    private val _model = MutableStateFlow(ModelChoice(prefs.getString("modelLabel", null) ?: "Auto", prefs.getString("modelAccount", null), prefs.getString("modelId", null)))
    /** For new chats: the last one chosen. */
    val model: StateFlow<ModelChoice> = _model.asStateFlow()

    /** Set when Layer hasn't given Helm access to its models yet. */
    val needsModelAccess = MutableStateFlow(false)
    /** Set when the Layer app is from before conversations with tools. */
    val needsLayerUpdate = MutableStateFlow(false)

    private val jobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    val drafts = Drafts(File(app.filesDir, "drafts.json"), scope, gone = { id -> _list.value?.none { it.id == id } == true }, delete = chats::delete)

    init {
        scope.launch {
            val waiting = drafts.files // before the chats, or one sent meanwhile would be in neither
            val disk = chats.all()
            chats.sweep(disk, waiting)
            // One may have been started already, by a share or the power button.
            _list.update { mine -> mine.orEmpty() + disk.filter { d -> mine.orEmpty().none { it.id == d.id } } }
            drafts.prune()
        }
    }

    // ---- sync ----

    /** Exchanges chats, notes and skills with the owner's other phone, through Layer. */
    fun syncNow() = scope.launch {
        _list.first { it != null }
        if (sync.run(_runs.value.keys)) {
            val disk = chats.all()
            _list.update { l ->
                val live = l.orEmpty().filter { it.id in _runs.value } // newer in memory
                (live + disk.filter { d -> live.none { it.id == d.id } }).sortedByDescending { it.updatedAt }
            }
            drafts.prune()
        }
        sync.describe()
    }

    fun forgetNote(note: String) {
        chats.setNotes(chats.notes() - note)
        sync.deleted(Sync.NOTE, Sync.hash(note))
        syncNow()
    }

    fun forgetSkill(name: String) {
        skills.delete(name)
        sync.deleted(Sync.SKILL, name)
        syncNow()
    }

    // ---- models ----

    /** Models that take only text. */
    @Volatile private var blind: Set<Pair<String?, String?>> = emptySet()

    fun refreshModels() = scope.launch {
        val caps: Capabilities = inference.capabilities() ?: return@launch
        needsLayerUpdate.value = caps.protocolVersion < InferenceWire.CONVERSATION_PROTOCOL_VERSION
        needsModelAccess.value = !caps.cloudGranted
        blind = caps.models.filter { InputModality.IMAGE !in it.inputs }.map { it.accountId to it.id }.toSet()
        _models.value = listOf(ModelChoice()) + caps.models.filter { !it.provider.local || it.availability == Availability.READY }
            .map { ModelChoice(if (it.provider.local) it.label + " · On this phone" else it.label, it.accountId, it.id) }
    }

    /** Uses [m] from here on in [chatId], and for new chats. */
    fun choose(m: ModelChoice, chatId: String?) {
        _model.value = m
        prefs.edit().putString("modelLabel", m.label).putString("modelAccount", m.accountId).putString("modelId", m.modelId).apply()
        if (chatId != null) edit(chatId) { it.copy(model = m) }
    }

    // ---- tools ----

    /** What this phone hasn't got. */
    private fun missing(): Set<Tools.Group> = if (linux.ready) emptySet() else setOf(Tools.Group.LINUX)

    private fun without(id: String) = chat(id)?.off.orEmpty() + missing()

    private val _off = MutableStateFlow(Tools.Group.entries.filter { it.name in prefs.getStringSet("off", emptySet()).orEmpty() }.toSet())
    /** What new chats start without. */
    val off: StateFlow<Set<Tools.Group>> = _off.asStateFlow()

    /** Turns a group of tools on or off, in [chatId] or, with none, for new chats. */
    fun allow(g: Tools.Group, on: Boolean, chatId: String?) {
        fun Set<Tools.Group>.with() = if (on) this - g else this + g
        if (chatId != null) return edit(chatId) { it.copy(off = it.off.with()) }
        _off.update { it.with() }
        prefs.edit().putStringSet("off", _off.value.map { it.name }.toSet()).apply()
    }

    fun accessIntent(): Intent = inference.requestAccessIntent()

    // ---- chats ----

    fun chat(id: String): Chat? = _list.value?.firstOrNull { it.id == id }

    /** Changes a chat in memory; [save] when it has settled. */
    private fun edit(id: String, save: Boolean = true, f: (Chat) -> Chat) {
        _list.update { l -> l?.map { if (it.id == id) f(it) else it } }
        if (save) chat(id)?.let(chats::save)
    }

    /**
     * Sends [text]. In a chat that's working it's a change of direction, taken
     * up after the current step. Returns the chat's id.
     */
    fun send(chatId: String?, text: String, seen: String? = null, files: List<Attached> = emptyList()): String {
        if (chatId != null && jobs[chatId]?.isActive == true) {
            change(chatId) { it.copy(queued = it.queued + Ask(text, files)) }
            return chatId
        }
        val id = chatId ?: newId()
        if (chat(id) == null) {
            val c = Chat(id, text.lineSequence().first().ifBlank { files.firstOrNull()?.name.orEmpty() }.take(60), model = _model.value, updatedAt = System.currentTimeMillis(), off = _off.value)
            _list.update { listOf(c) + it.orEmpty() }
        }
        edit(id) { it.with(Entry(parent = it.leaf, kind = Entry.Kind.OWNER, text = text, seen = seen.orEmpty(), files = files)) }
        _list.update { l -> l?.sortedByDescending { it.updatedAt } }
        start(id)
        return id
    }

    /** Answers the same question again, beside the first answer. With [model], that model takes over the chat. */
    fun rerun(chatId: String, entryId: String, model: ModelChoice? = null) {
        if (jobs[chatId]?.isActive == true) return
        val q = chat(chatId)?.question(entryId) ?: return
        if (model != null) choose(model, chatId)
        edit(chatId) { it.copy(leaf = q.id) }
        start(chatId)
    }

    /** Asks [entryId] differently, on a branch of its own. */
    fun rewrite(chatId: String, entryId: String, text: String) {
        if (jobs[chatId]?.isActive == true) return
        val old = chat(chatId)?.entry(entryId) ?: return
        edit(chatId) { it.with(Entry(parent = old.parent, kind = Entry.Kind.OWNER, text = text, seen = old.seen, files = old.files)) }
        start(chatId)
    }

    /** Shows the branch through [entryId]. */
    fun show(chatId: String, entryId: String) {
        if (jobs[chatId]?.isActive == true) return
        edit(chatId) { it.copy(leaf = it.newestLeaf(entryId)) }
    }

    /** Copies the chat up to [entryId] into a new one. Returns its id. */
    fun branch(chatId: String, entryId: String): String? {
        val from = chat(chatId) ?: return null
        val c = from.branch(entryId)
        _list.update { listOf(c) + it.orEmpty() }
        chats.save(c)
        if (from.entries.any { it.tool?.name == "linux" }) scope.launch { linux.copy(chatId, c.id) }
        return c.id
    }

    fun delete(id: String) {
        stop(id)
        val c = chat(id)
        _list.update { l -> l?.filter { it.id != id } }
        drafts.drop(id)
        scope.launch {
            c?.let { chats.delete(it, _list.value.orEmpty()) }
            sync.deleted(Sync.CHAT, id)
            if (c?.entries?.any { it.tool?.name == "linux" } == true) linux.drop(id)
            syncNow()
        }
    }

    private fun start(id: String, work: suspend () -> Unit = { run(id) }) {
        _runs.update { it + (id to Run(id, System.currentTimeMillis(), "Thinking")) }
        RunService.start(app)
        jobs[id] = scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                withContext(NonCancellable) { problem(id, STOPPED) }
                throw e
            } catch (e: Exception) {
                problem(id, e.message ?: "Something went wrong")
            } finally {
                withContext(NonCancellable) { finish(id) }
            }
        }
    }

    fun stop(id: String) {
        val job = jobs[id] ?: return
        scope.launch { runCatching { Phone.server.value?.stopRun(id) } }
        scope.launch { linux.stop(id) }
        job.cancel()
    }

    /** The room the owner has to watch a screen in, when there's a pane for it. New screens are made to fill it. */
    @Volatile var stage: Shape? = null

    /** The owner turned to something else: every screen is Helm's again, now. */
    fun handBack() {
        for (r in _runs.value.values) if (r.driving && r.screen != null) setDriving(r.screen, false)
    }

    init {
        // They opened the app Helm is using. It's shown to them in Helm, and Helm waits until they hand it back or leave.
        scope.launch { Phone.ownerTook.collect { setDriving(it, true) } }
    }

    fun setDriving(screen: Int, driving: Boolean) {
        val run = _runs.value.values.firstOrNull { it.screen == screen } ?: return
        if (run.driving == driving) return
        change(run.chatId) { it.copy(driving = driving) }
    }

    private fun change(id: String, f: (Run) -> Run) = _runs.update { m -> m[id]?.let { m + (id to f(it)) } ?: m }

    private fun problem(id: String, text: String) = edit(id) { c ->
        // Nothing is left looking as if it were still going.
        c.copy(
            entries = c.entries.map {
                val t = it.tool
                if (t != null && (t.state == ToolRun.State.FORMING || t.state == ToolRun.State.RUNNING)) it.copy(tool = t.copy(state = ToolRun.State.FAILED)) else it
            },
        ).with(Entry(parent = c.leaf, kind = Entry.Kind.PROBLEM, text = text))
    }

    /** Leaves the app behind as if the owner had used it and switched away. */
    private fun finish(id: String) {
        val run = _runs.value[id]
        val server = Phone.server.value
        if (run?.screen != null && server != null) {
            runCatching { server.picture(run.screen, 900) }.getOrNull()?.let { b ->
                val at = chat(id)?.leaf ?: return@let
                runCatching { chats.savePicture("left-$at", b) }
                edit(id) { it.copy(pictureAt = at) }
            }
            runCatching { server.releaseScreen(run.screen) }
        }
        desks.remove(id)?.let { d -> scope.launch { d.session.close() } }
        jobs.remove(id)
        _runs.update { it - id }
        val left = run?.queued.orEmpty()
        val stopped = chat(id)?.let { it.entry(it.leaf)?.text } == STOPPED
        if (left.isNotEmpty() && !stopped) {
            send(id, left.joinToString("\n") { it.text }.trim(), files = left.flatMap { it.files })
        } else if (!guests.containsKey(id)) {
            RunService.finished(app, chat(id))
            syncNow()
        }
    }

    // ---- one run ----

    private suspend fun run(id: String) {
        val server = if (Phone.connect(app)) Phone.server.value else null
        if (server != null) { linux.refresh(); findFunctions(server) }
        // Asked for each turn, since the owner can change the model or the tools midway.
        fun system() = system(id) + (if (chat(id)?.model?.onPhone == true) Tools.SMALL_MODEL else "") + if (server == null) "\n\nPhone control is off right now, so you have no tools. If the goal needs the phone, say that control needs starting." else ""

        var lastDid = ""
        var repeats = 0
        var nudge: String? = null
        while (true) {
            change(id) { it.copy(status = "Thinking") }
            if (server != null) handOver(id, server)
            val calls = answer(id, system(), tools = server != null, nudge)
            nudge = null
            if (calls.isEmpty()) {
                if (!takeQueued(id)) return
                continue
            }
            steps(id, calls, server!!)
            // The same calls giving the same results, over and over: say so once, then give up.
            val did = calls.joinToString("\n") { c -> chat(id)?.entry(c.id)?.tool.let { "${it?.name}${it?.args}${it?.output}" } }
            repeats = if (did == lastDid) repeats + 1 else 0
            lastDid = did
            if (repeats == 2) nudge = "That has now given the same result three times. Stop repeating it: find out why, or take a different route."
            if (repeats >= 5) throw IllegalStateException("Stuck: the same step kept giving the same result.")
            takeQueued(id)
        }
    }

    /** Which apps publish functions of their own, so that looking takes no step. */
    @Volatile private var functions = ""
    private var functionsAt = 0L

    private fun findFunctions(server: IHelmServer) {
        if (functionsAt != 0L && SystemClock.elapsedRealtime() - functionsAt < 6 * 60 * 60_000L) return
        val all = ParcelFileDescriptor.AutoCloseInputStream(server.shellStream(null, "cmd app_function list-app-functions", 20_000)).use { String(it.readAllBytes()) }.substringBefore('\u001e')
        val o = runCatching { JSONObject(all) }.getOrNull() ?: return
        functions = o.keys().asSequence().filter { p -> (o.optJSONArray(p)?.length() ?: 0) > 0 }.map { "${Apps.label(app, it)} = $it" }.sorted().joinToString("; ")
        functionsAt = SystemClock.elapsedRealtime()
    }

    private fun system(id: String) = Tools.system(
        skills = skills.index(if (Tools.Group.LINUX in without(id)) setOf("linux") else emptySet()),
        notes = chats.notes(),
        device = "${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
        functions = functions,
        off = chat(id)?.off.orEmpty(),
        missing = missing(),
    )

    /** Does one turn's calls, each with its result written into the chat. */
    private suspend fun steps(id: String, calls: List<Entry>, server: IHelmServer) {
        for (e in calls) {
            change(id) { it.copy(status = Tools.title(e.tool!!)) }
            try { settle(id, e.id, attempt(id, e, server)) } finally { keepWholes(id) }
        }
    }

    // ---- guests ----

    /** Chats a model outside the phone works in, by the same tools as Helm's own (tools/helm-try). */
    private val guests = java.util.concurrent.ConcurrentHashMap<String, Guest>()

    private class Guest {
        val over = CompletableDeferred<Unit>()
        val one = Mutex()
        @Volatile var usedAt = SystemClock.elapsedRealtime()
    }

    /** Opens a chat for a guest: what it's told, and the tools it gets. */
    suspend fun admit(text: String, name: String, off: Set<Tools.Group>): JSONObject {
        val server = (if (Phone.connect(app)) Phone.server.value else null) ?: return JSONObject().put("error", "phone control is off")
        linux.refresh()
        findFunctions(server)
        val id = newId()
        val c = Chat(id, text.lineSequence().first().take(60), model = ModelChoice(name), updatedAt = System.currentTimeMillis(), off = off)
        _list.update { listOf(c) + it.orEmpty() }
        edit(id) { it.with(Entry(parent = null, kind = Entry.Kind.OWNER, text = text)) }
        val g = Guest()
        guests[id] = g
        start(id) { while (withTimeoutOrNull(30_000) { g.over.await() } == null) if (SystemClock.elapsedRealtime() - g.usedAt > GUEST_IDLE_MS) throw IllegalStateException("$name went away.") }
        val tools = JSONArray()
        for (t in Tools.offered(without(id))) tools.put(JSONObject().put("name", t.name).put("description", t.description).put("inputSchema", JSONObject(t.parameters)))
        return JSONObject().put("chat", id).put("system", system(id)).put("tools", tools).put("server", server.version())
    }

    /** Does a guest's calls: [[name, args], …]. Returns each result, and the ids of its pictures. */
    suspend fun serve(id: String, calls: JSONArray): JSONObject {
        val g = guests[id]?.takeIf { jobs[id]?.isActive == true } ?: return JSONObject().put("error", "this chat is over: the owner stopped it")
        val server = Phone.server.value ?: return JSONObject().put("error", "phone control is off")
        return g.one.withLock {
            g.usedAt = SystemClock.elapsedRealtime()
            val turn = newId()
            val made = List(calls.length()) { i ->
                val (name, args) = calls.getJSONArray(i).let { it.getString(0) to it.getJSONObject(1).toString() }
                Entry(parent = chat(id)?.leaf, kind = Entry.Kind.TOOL, turn = turn, model = chat(id)!!.model.label, tool = ToolRun(newId(), name, args))
                    .also { e -> edit(id, save = false) { it.with(e) } }
            }
            // Ends with the chat, if the owner stops it.
            withContext(jobs.getValue(id)) { steps(id, made, server) }
            g.usedAt = SystemClock.elapsedRealtime()
            val said = _runs.value[id]?.queued.orEmpty().joinToString("\n") { it.text }
            takeQueued(id)
            val out = JSONArray()
            for (m in made) chat(id)?.entry(m.id)?.tool?.let { out.put(JSONObject().put("output", it.output).put("pictures", JSONArray(it.pictures))) }
            JSONObject().put("results", out).put("owner", said)
        }
    }

    /** A guest is done. Its chat stays only if asked to. */
    suspend fun dismiss(id: String, answer: String, keep: Boolean) {
        val g = guests[id] ?: return
        if (answer.isNotBlank()) edit(id) { it.with(Entry(parent = it.leaf, kind = Entry.Kind.SAY, text = answer, turn = newId(), model = it.model.label)) }
        val job = jobs[id]
        g.over.complete(Unit)
        job?.join()
        guests.remove(id)
        if (keep) syncNow() else delete(id)
    }

    private val handedOver = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Puts the chat's files where the shell can reach them. */
    private fun handOver(id: String, server: IHelmServer) {
        for (a in chat(id)?.path.orEmpty().flatMap { it.files }) {
            val f = chats.attachment(a.id)
            if (a.id in handedOver || !f.exists()) continue
            val r = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { server.writeFile(a.inShell, it) }
            if (r == "ok") handedOver += a.id
        }
    }

    /** What the model is told about the files with a message. */
    private fun about(files: List<Attached>, sees: Boolean): String = files.joinToString("") { a ->
        val f = chats.attachment(a.id)
        if (!f.exists()) return@joinToString "\n\n(Attached: ${a.name}. It's on the owner's other phone, not this one.)"
        val shown = when {
            a.pictures == 0 -> ""
            !sees -> ". You can't see pictures with this model"
            a.pages > a.pictures -> ". The first ${a.pictures} of its ${a.pages} pages are shown"
            else -> ". Shown here"
        }
        val text = if (a.isText && a.size <= INLINE_TEXT) runCatching { ":\n" + f.readText() }.getOrDefault("") else ""
        val places = a.path + if (linux.ready) ", in Linux ${a.inShell}" else ""
        "\n\n(Attached: ${a.name}, ${a.mime}, ${Attached.sizeText(a.size)}, saved for your tools as $places$shown)$text"
    }

    /** Adds what the owner said meanwhile. False if there was nothing. */
    private fun takeQueued(id: String): Boolean {
        val q = _runs.value[id]?.queued.orEmpty()
        if (q.isEmpty()) return false
        change(id) { it.copy(queued = it.queued.drop(q.size)) }
        edit(id) { it.with(Entry(parent = it.leaf, kind = Entry.Kind.OWNER, text = q.joinToString("\n") { it.text }.trim(), files = q.flatMap { it.files })) }
        return true
    }

    private fun tool(id: String, entry: String, save: Boolean = false, f: (ToolRun) -> ToolRun) =
        edit(id, save) { c -> c.update(entry) { e -> e.copy(tool = e.tool?.let(f)) } }

    private fun settle(id: String, entry: String, output: String) =
        tool(id, entry, save = true) { it.copy(output = output, state = if (output.startsWith("error")) ToolRun.State.FAILED else ToolRun.State.DONE) }

    /** Runs a call. Whatever goes wrong becomes its result, for the model to deal with. */
    private suspend fun attempt(id: String, e: Entry, server: IHelmServer): String {
        tool(id, e.id) { it.copy(state = ToolRun.State.RUNNING) }
        return try {
            perform(id, e, server)
        } catch (x: CancellationException) {
            throw x
        } catch (x: Exception) {
            "error: ${x.message ?: x}"
        }
    }

    private suspend fun waitWhileDriving(id: String) {
        if (_runs.value[id]?.driving == true) _runs.first { it[id]?.driving != true }
    }

    /** One turn of the model, written into the chat as it arrives. Returns its tool calls. */
    private suspend fun answer(id: String, system: String, tools: Boolean, nudge: String?): List<Entry> {
        val turn = newId()
        val model = chat(id)?.model ?: ModelChoice()
        val modelName = model.label
        var tries = 0
        var failingSince = 0L
        var offlineSince = 0L
        while (true) {
            val before = chat(id) ?: return emptyList()
            val (messages, pictures) = messages(before)
            val asked = Conversation(system, messages + listOfNotNull(nudge?.let { ChatMessage.User(it) }), if (tools) Tools.offered(without(id)) else emptyList())
            val open = LinkedHashMap<String, String>() // call id → entry id
            var talking: String? = null
            var talkingAs: Entry.Kind? = null
            var carry: String? = null
            var name = modelName
            var failure: InferenceEvent.Failed? = null

            fun say(kind: Entry.Kind, text: String) {
                val at = talking
                if (at != null && talkingAs == kind) {
                    edit(id, save = false) { c -> c.update(at) { it.copy(text = it.text + text) } }
                } else if (text.isNotBlank()) {
                    val e = Entry(parent = chat(id)?.leaf, kind = kind, text = text.trimStart(), turn = turn, model = name)
                    edit(id, save = false) { it.with(e) }
                    talking = e.id
                    talkingAs = kind
                    change(id) { it.copy(status = if (kind == Entry.Kind.SAY) "Answering" else "Thinking") }
                }
            }
            fun call(u: ToolUse, state: ToolRun.State, more: Boolean) {
                talking = null
                talkingAs = null
                val at = open[u.id]
                if (at == null) {
                    val e = Entry(parent = chat(id)?.leaf, kind = Entry.Kind.TOOL, turn = turn, model = name, tool = ToolRun(u.id, u.name, u.arguments, state = state))
                    open[u.id] = e.id
                    edit(id, save = false) { it.with(e) }
                } else tool(id, at) { it.copy(args = if (more) it.args + u.arguments else u.arguments, state = state) }
            }

            val request = InferenceRequest(
                target = model.modelId?.let { Target.Model(model.accountId.orEmpty(), it) } ?: Target.TierTarget(Tier.SMART_CLOUD),
                parts = listOf(textPart(asked.encode())) + pictures.mapNotNull { chats.picture(it)?.let(::imagePart) },
                privacy = if (model.onPhone) Privacy.LOCAL_ONLY else Privacy.ALLOW_CLOUD,
                maxOutputTokens = if (model.onPhone) 2_048 else 16_000,
                conversation = true,
            )
            (scripted() ?: inference.generate(request)).collect { ev ->
                when (ev) {
                    is InferenceEvent.Started -> name = ev.route.displayName.substringBefore(" · ").substringAfter(": ")
                    is InferenceEvent.Queued -> if (ev.ahead > 0) change(id) { it.copy(status = "Waiting for the model") }
                    is InferenceEvent.Delta -> say(Entry.Kind.SAY, ev.text)
                    is InferenceEvent.Thinking -> say(Entry.Kind.THINKING, ev.text)
                    is InferenceEvent.ToolDelta -> call(ToolUse(ev.id, ev.name, ev.arguments), ToolRun.State.FORMING, more = true)
                    is InferenceEvent.ToolCall -> call(ev.call, ToolRun.State.FORMING, more = false)
                    is InferenceEvent.Carry -> carry = ev.json
                    is InferenceEvent.Failed -> failure = ev
                    is InferenceEvent.Completed -> edit(id, save = false) {
                        it.copy(spent = it.spent + (ev.usage.costMicrosUsd ?: 0), tokensIn = it.tokensIn + (ev.usage.inputTokens ?: 0), tokensOut = it.tokensOut + (ev.usage.outputTokens ?: 0))
                    }
                    is InferenceEvent.Progress, InferenceEvent.Cancelled -> {}
                }
            }

            val f = failure
            if (f == null) {
                val made = chat(id)?.path.orEmpty().filter { it.turn == turn }
                if (made.isEmpty()) throw IllegalStateException("$name sent an empty answer.")
                carry?.let { j -> edit(id, save = false) { c -> c.update(made.first().id) { it.copy(carry = j) } } }
                chat(id)?.let(chats::save)
                return chat(id)?.path.orEmpty().filter { it.turn == turn && it.kind == Entry.Kind.TOOL }
            }
            if (f.error.code == InferenceErrorCode.ACCESS_REQUIRED) needsModelAccess.value = true
            val at = SystemClock.elapsedRealtime()
            if (tries++ == 0) failingSince = at
            val offline = f.error.code == InferenceErrorCode.NETWORK && !online()
            if (offline && offlineSince == 0L) offlineSince = at
            if (f.error.code !in RETRY || (if (offline) at - offlineSince > OFFLINE_MS else at - failingSince > FAILING_MS)) throw IllegalStateException(f.error.message)
            // Start the turn over; what arrived of it is dropped.
            edit(id, save = false) { c -> c.copy(entries = c.entries.filter { it.turn != turn }, leaf = before.leaf) }
            change(id) { it.copy(status = if (offline) "Waiting for a connection" else "Trying again") }
            if (offline) {
                withTimeoutOrNull(30_000) { while (!online()) delay(1_000) }
                tries = 0
            } else delay(minOf(30_000L, 1_000L shl minOf(tries, 5)))
        }
    }

    private fun online(): Boolean {
        val c = app.getSystemService(ConnectivityManager::class.java)
        return c.getNetworkCapabilities(c.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    /**
     * Debug builds: files/script.jsonl answers instead of a model, one JSON array
     * of [type, payload] events per turn, for tests without an account.
     */
    private fun scripted(): Flow<InferenceEvent>? {
        if (!BuildConfig.DEBUG) return null
        val f = File(app.filesDir, "script.jsonl")
        val lines = f.takeIf { it.exists() }?.readLines().orEmpty().filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        f.writeText(lines.drop(1).joinToString("\n"))
        val a = org.json.JSONArray(lines[0])
        return flow {
            for (i in 0 until a.length()) {
                val e = a.getJSONArray(i)
                val text = e.getString(1)
                if (e.getString(0) == InferenceWire.TYPE_DELTA || e.getString(0) == InferenceWire.TYPE_THINKING) {
                    for (w in Regex("\\S+\\s*").findAll(text)) { emit(InferenceWire.decodeEventPayload(e.getString(0), w.value)!!); delay(40) }
                } else { emit(InferenceWire.decodeEventPayload(e.getString(0), text)!!); delay(120) }
            }
        }
    }

    /** The branch as the model gets it, and the ids of the pictures it refers to, in order. */
    internal fun messages(c: Chat): Pair<List<ChatMessage>, List<String>> {
        val path = c.path
        val tools = path.filter { it.kind == Entry.Kind.TOOL }
        // Results stay whole, so each request begins exactly like the last and the provider's cache holds.
        // Only when they'd outgrow the model are the older half cleared, in one go.
        val small = c.model.onPhone
        val cleared = cleared(tools, if (small) SMALL_RESULTS_MAX else RESULTS_MAX)
        val sees = (c.model.accountId to c.model.modelId) !in blind
        val given = if (!sees) emptyList() else path.flatMap { e -> e.files.flatMap { a -> List(a.pictures) { a.picture(it) } } }
            .filter { chats.pictureFile(it).exists() }.takeLast(if (small) 1 else GIVEN_PICTURES)
        val pictures = given + if (!sees) emptyList() else tools.flatMap { it.tool!!.pictures }.filter { chats.pictureFile(it).exists() }.takeLast(if (small) 1 else PICTURES)
        val out = ArrayList<ChatMessage>()
        var i = 0
        while (i < path.size) {
            val e = path[i]
            if (e.kind == Entry.Kind.OWNER) {
                val at = "(" + SimpleDateFormat("EEE d MMM yyyy, HH:mm zzz", Locale.US).format(Date(e.at)) + ") "
                out += ChatMessage.User(
                    at + e.text + about(e.files, sees) + if (e.seen.isEmpty()) "" else "\n\n(On the owner's own screen when they asked this:\n" + e.seen + ")",
                    e.files.flatMap { a -> List(a.pictures) { a.picture(it) } }.map(pictures::indexOf).filter { it >= 0 },
                )
                i++
                continue
            }
            if (e.turn.isEmpty()) { i++; continue } // a problem: shown to the owner only
            var j = i
            while (j < path.size && path[j].turn == e.turn) j++
            val turn = path.subList(i, j)
            val calls = turn.filter { it.kind == Entry.Kind.TOOL }
            out += ChatMessage.Assistant(
                turn.filter { it.kind == Entry.Kind.SAY }.joinToString("\n\n") { it.text },
                calls.map { ToolUse(it.tool!!.callId, it.tool.name, it.tool.args.takeIf(::isJson) ?: "{}") },
                e.carry?.takeIf { e.model.isNotEmpty() && lastModel(path) == e.model },
            )
            for (k in calls) {
                val whole = k.tool!!.output.ifEmpty { "Stopped by the owner before it finished." }
                val o = if (small && whole.length > SMALL_RESULT) whole.take(SMALL_RESULT) + "\n(the rest is left out)" else whole
                out += ChatMessage.ToolResult(k.tool.callId, k.tool.name, if (k.id !in cleared || o.length <= OLD_RESULT) o else o.take(OLD_RESULT) + "\n(cleared to save space; run it again if you need the rest)")
            }
            val seen = calls.flatMap { it.tool!!.pictures }.map(pictures::indexOf).filter { it >= 0 }
            if (seen.isNotEmpty()) out += ChatMessage.User(if (seen.size == 1) "The picture you took:" else "The pictures you took, in order:", seen)
            i = j
        }
        return out.filterNot { it is ChatMessage.Assistant && it.text.isEmpty() && it.calls.isEmpty() } to pictures
    }

    private fun cleared(tools: List<Entry>, max: Int): Set<String> {
        var size = 0
        var from = 0 // everything before this is cleared
        for (i in tools.indices) {
            size += tools[i].tool!!.output.length
            if (size > max) {
                val keep = (i - from) / 2
                from = i - keep
                size = tools.subList(from, i + 1).sumOf { it.tool!!.output.length }
            }
        }
        return tools.take(from).map { it.id }.toSet()
    }

    private fun lastModel(path: List<Entry>) = path.lastOrNull { it.model.isNotEmpty() }?.model

    private fun isJson(s: String) = runCatching { JSONObject(s) }.isSuccess

    // ---- tools ----

    /** Where a chat's programs run, and what the one running now has done to the screen. */
    private class Desk(val session: JsSession) {
        var entry = ""
        var usedScreen = false
        /** The screen as the program last read it, if it did nothing since. */
        var saw: String? = null
        /** Pictures to keep for the owner as they were before the model's copy was made. */
        val wholes = java.util.concurrent.ConcurrentLinkedQueue<Whole>()
        /** What they're read from, which can go after that. */
        val fetched = java.util.concurrent.ConcurrentLinkedQueue<File>()
    }

    /** [read] gives picture [id] at its full size, if that's more than [than]. */
    private class Whole(val id: String, val than: Int, val read: () -> Bitmap?)

    /** Saves the full pictures of the step that just ended, out of its way. Losing one only loses detail. */
    private fun keepWholes(id: String) {
        val desk = desks[id] ?: return
        val wholes = generateSequence { desk.wholes.poll() }.toList()
        val fetched = generateSequence { desk.fetched.poll() }.toList()
        if (wholes.isNotEmpty() || fetched.isNotEmpty()) scope.launch {
            for (w in wholes) {
                runCatching { w.read()?.let { if (maxOf(it.width, it.height) > w.than) chats.saveWhole(w.id, it) } }.onFailure { chats.wholeFile(w.id).delete() }
                if (chat(id) == null) chats.wholeFile(w.id).delete()
            }
            for (f in fetched) f.delete()
        }
    }

    private val desks = java.util.concurrent.ConcurrentHashMap<String, Desk>()

    private suspend fun perform(id: String, e: Entry, server: IHelmServer): String {
        val t = e.tool!!
        if (t.name != "js") return "error: there's no tool called ${t.name}; use js"
        val a = runCatching { JSONObject(t.args.ifBlank { "{}" }) }.getOrElse { return "error: the arguments weren't valid JSON" }
        val desk = desks.getOrPut(id) { Desk(JsSession(app) { what, args -> call(id, server, what, args) }) }
        desk.entry = e.id
        desk.usedScreen = false
        desk.saw = null
        val said = desk.session.run(a.optString("code"), a.optInt("seconds", 120).coerceIn(1, 3600) * 1000L) { printed ->
            tool(id, e.id) { it.copy(output = printed.takeLast(LIVE_TAIL)) }
        }
        val screen = _runs.value[id]?.screen?.takeIf { desk.usedScreen } ?: return said.ifEmpty { "(It printed nothing.)" }
        val now = server.see(screen)
        // A picture is the only way to know a screen without words, so one may be shown; the rest only say whether anything changed.
        val wordless = server.wordless(screen)
        val whole = if (wordless) server.picture(screen, 10_000) else null
        val b = if (wordless) whole?.let(::forModel) else server.picture(screen, MODEL_SIDE)
        val looks = b?.let(Light::of)
        val run = _runs.value[id]
        val same = now == run?.read
        val still = same && looks != null && run?.looked?.let(looks::differs) == false
        if (whole != null && b != null && run?.pictured?.let(looks!!::differs) != false && chat(id)?.entry(e.id)?.tool?.pictures.orEmpty().size < PER_PROGRAM) give(id, desk, b, whole)
        change(id) { it.copy(read = now, looked = looks) }
        val popped = server.messages(screen).lines().filter { it.isNotBlank() }.joinToString("") { "\nA message popped up: $it" }
        if (printed(said, desk.saw, now)) return (said + popped).trim()
        return (said + popped + "\n\n" + (if (still) "Your screen reads the same as before:\n" else if (same) "The words are the same as before, but the picture changed.\n" else "Your screen now:\n") + now).trim()
    }

    /** One call from a chat's program (assets/prelude.js). */
    private suspend fun call(id: String, server: IHelmServer, what: String, a: JSONObject): String {
        chat(id)?.off?.firstOrNull { what in it.calls }?.let { return "error: the owner turned off ${it.label.lowercase()} for this chat" }
        val desk = desks.getValue(id)
        if (what in Tools.Group.SCREENS.calls) {
            waitWhileDriving(id)
            desk.usedScreen = true
            if (what !in setOf("nodes", "item", "again", "look", "ocr", "scale")) desk.saw = null
        }
        fun ok(r: String) = if (r == "ok" || r == "opened") "" else r
        fun output(command: String) = ParcelFileDescriptor.AutoCloseInputStream(server.shellStream(id, "(\n$command\n) 2>&1", 3_600_000)).use { String(it.readAllBytes()) }
        val path = a.optString("path")
        return when (what) {
            "sh" -> runInterruptible(Dispatchers.IO) { output(a.optString("command")) }.trimEnd()
            "shs" -> coroutineScope {
                val c = a.getJSONArray("commands")
                JSONArray(List(c.length()) { async(Dispatchers.IO) { runInterruptible { output(c.getString(it)) }.trimEnd() } }.awaitAll()).toString()
            }
            "read" -> if (server.shell(null, "[ -r ${quoted(path)} ] && echo yes", 10_000).trim() == "yes") output("cat ${quoted(path)}") else "error: can't read $path"
            "write" -> {
                val f = File.createTempFile("write", null, app.cacheDir)
                try {
                    f.writeText(a.optString("text"))
                    val r = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { server.writeFile(path, it) }
                    if (r == "ok" && path.startsWith("/sdcard/")) index(server, path)
                    ok(r)
                } finally { f.delete() }
            }
            "http" -> runInterruptible(Dispatchers.IO) { http(a) }
            "apps" -> Apps.find(app, a.optString("query")).joinToString("\n")
            "guide" -> skills.read(a.optString("name")) ?: "error: there's no guide called ${a.optString("name")}"
            "learn" -> skills.save(a.optString("name"), a.optString("text")).let { if (it == "saved") "" else it }
            "note" -> { chats.addNote(a.optString("text")); "" }
            "linux" -> {
                handOverToLinux(id)
                val limit = a.optInt("seconds", 60).coerceIn(1, 3600)
                stream(linux.run(id, a.optString("command"), limit), limit)
            }
            "copy" -> copyFile(id, server, a.optString("from").trim(), a.optString("to").trim())
            "lookAt" -> {
                val f = fetch(id, desk, server, path)
                val page = a.optInt("page", 1)
                show(id, desk, fileAsPicture(f, page, MODEL_SIDE) ?: return "error: can't show $path as a picture") { fileAsPicture(f, page, 2 * MODEL_SIDE) }
            }
            "open" -> open(id, server, a)
            else -> {
                val s = existing(id, server) ?: return "error: nothing is open on your screen; use ui.open"
                when (what) {
                    "see" -> server.see(s).also { desk.saw = it }
                    "nodes" -> ParcelFileDescriptor.AutoCloseInputStream(server.nodes(s)).use { String(it.readAllBytes()) }
                    "act" -> server.act(s, a.optInt("ref"), a.optString("action"), a.optString("arg")).let { if (it == "end") it else ok(it) }
                    "item" -> server.item(s, a.optInt("item"))
                    "again" -> server.again(s, a.optInt("ref"))
                    "tapAt" -> {
                        val k = _runs.value[id]?.pictureScale ?: return "error: take a picture with ui.look() first; x and y are places in it"
                        ok(server.tapAt(s, (a.optDouble("x") * k).toFloat(), (a.optDouble("y") * k).toFloat(), false))
                    }
                    "point" -> ok(server.tapAt(s, a.optDouble("x").toFloat(), a.optDouble("y").toFloat(), a.optBoolean("hold")))
                    "drag" -> {
                        fun at(name: String) = a.getDouble(name).toFloat()
                        ok(server.drag(s, at("x1"), at("y1"), at("x2"), at("y2"), (a.optDouble("seconds", 0.5) * 1000).toInt()))
                    }
                    "scale" -> _runs.value[id]?.pictureScale?.toString() ?: "error: take a picture with ui.look() first"
                    "scroll" -> ok(server.scroll(s, a.optString("direction")))
                    "keys" -> ok(server.keys(s, a.optString("text")))
                    "key" -> ok(server.key(s, a.optString("name")))
                    "back" -> ok(server.key(s, "back"))
                    "ocr" -> {
                        val b = server.picture(s, 10_000) ?: return "error: no picture yet"
                        val at = a.optJSONArray("at")
                        // The recognizer takes nothing smaller than 32 across.
                        val part = if (at == null) Rect(0, 0, b.width, b.height) else part(at, b, 0, 32)
                        val lines = try { sight.read(Bitmap.createBitmap(b, part.left, part.top, part.width(), part.height())) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { return "error: can't read text off the picture: ${e.message}" }
                        JSONArray(lines.map { (text, r) -> JSONObject().put("text", text).put("at", JSONArray(listOf(r.left + part.left, r.top + part.top, r.right + part.left, r.bottom + part.top))) }).toString()
                    }
                    "look" -> {
                        delay(400)
                        val at = a.optJSONArray("at")
                        if (at == null) {
                            val whole = server.picture(s, 10_000) ?: return "error: no picture yet"
                            give(id, desk, forModel(whole), whole)
                        } else {
                            val b = server.picture(s, 10_000) ?: return "error: no picture yet"
                            val r = part(at, b, 24, 1)
                            show(id, desk, Bitmap.createBitmap(b, r.left, r.top, r.width(), r.height()))
                        }
                    }
                    else -> "error: there's no $what"
                }
            }
        }
    }

    private val sight = Sight()

    /** An area of a picture with some room around it, and no smaller than [least] either way where the picture isn't. */
    private fun part(at: JSONArray, b: Bitmap, room: Int, least: Int): Rect {
        fun side(from: Int, to: Int, max: Int): Pair<Int, Int> {
            val size = (to - from + 2 * room).coerceIn(minOf(least, max), max)
            return (from - room).coerceIn(0, max - size).let { it to it + size }
        }
        val (left, right) = side(at.getInt(0), at.getInt(2), b.width)
        val (top, bottom) = side(at.getInt(1), at.getInt(3), b.height)
        return Rect(left, top, right, bottom)
    }

    private fun quoted(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Shows the model its whole screen. Places it gives next are in this picture. */
    private fun give(id: String, desk: Desk, b: Bitmap, whole: Bitmap): String {
        val r = show(id, desk, b) { whole }
        if (r.isEmpty()) change(id) { it.copy(pictureScale = it.shape.height.toFloat() / b.height, pictured = Light.of(b)) }
        return r
    }

    /** A screen as the model gets it. */
    private fun forModel(b: Bitmap): Bitmap {
        val k = minOf(1f, MODEL_SIDE.toFloat() / maxOf(b.width, b.height))
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { setScale(k, k) }, true)
    }

    /** Puts a picture with a call's result. [whole] is it at full size, where [b] had to be made smaller. */
    private fun show(id: String, desk: Desk, b: Bitmap, whole: (() -> Bitmap?)? = null): String {
        val entry = desk.entry
        val n = chat(id)?.entry(entry)?.tool?.pictures?.size ?: return ""
        if (n >= PER_PROGRAM) return "error: $PER_PROGRAM pictures are the most for one program"
        chats.savePicture("$entry.$n", b)
        // Most guests' chats aren't kept, and which will be isn't known until they leave.
        if (whole != null && !guests.containsKey(id)) desk.wholes += Whole("$entry.$n", maxOf(b.width, b.height), whole)
        tool(id, entry) { it.copy(pictures = it.pictures + "$entry.$n") }
        return ""
    }

    private fun screen(id: String, server: IHelmServer): Int = _runs.value[id]?.screen ?: (stage ?: Shape.PHONE).let { shape ->
        server.createScreen(shape.width, shape.height, Shape.DPI).also { s -> change(id) { it.copy(screen = s, shape = shape) } }
    }

    /** After an answer the app went to the owner's recents. If this goes on from there, take it back as it was. */
    private fun existing(id: String, server: IHelmServer): Int? = _runs.value[id]?.screen ?: chat(id)?.lastApp?.takeIf { _runs.value[id]?.lookedForApp != true }?.let { last ->
        change(id) { it.copy(lookedForApp = true) }
        val s = screen(id, server)
        if (server.takeBack(s, last)) s else { server.releaseScreen(s); change(id) { it.copy(screen = null) }; null }
    }

    /** Opens an app, link, file, settings page or exact intent on the chat's screen. */
    private fun open(id: String, server: IHelmServer, a: JSONObject): String {
        val target = a.optString("target").trim()
        val app0 = a.optString("app").trim()
        val named = app0.takeIf { it.isNotEmpty() }?.let { Apps.component(app, it) ?: return "error: no app is called $it. Closest:\n" + Apps.find(app, it).take(8).joinToString("\n") }
        var pkg = named?.substringBefore('/')
        val args = ArrayList<String>()
        var action = a.optString("action")
        when {
            target.startsWith("/") -> {
                val (uri, mime) = index(server, target) ?: return "error: there's no file $target, or it can't be shared with an app"
                if (action.isEmpty()) action = Intent.ACTION_VIEW
                args += listOf("-d", uri, "-t", a.optString("type").ifEmpty { mime }, "--grant-read-uri-permission")
            }
            Regex("^[a-z][a-z0-9+.-]*:.*", RegexOption.DOT_MATCHES_ALL).matches(target) -> {
                // A web link goes to Helm's own browser unless told otherwise, never by default to the owner's.
                if (named == null && action.isEmpty() && Regex("^https?:", RegexOption.IGNORE_CASE).containsMatchIn(target) && Apps.has(app, BROWSER)) {
                    pkg = BROWSER
                    args += listOf("-p", BROWSER)
                }
                if (action.isEmpty()) action = Intent.ACTION_VIEW
                args += listOf("-d", target)
            }
            Regex("^[\\w.]+/[\\w.$]+$").matches(target) -> { pkg = target.substringBefore('/'); args += listOf("-n", target) }
            Regex("^\\w+(\\.\\w+)*\\.[A-Z0-9_]{3,}$").matches(target) -> action = target
            target.isNotEmpty() -> {
                val c = Apps.component(app, target) ?: return "error: no app is called $target. Closest:\n" + Apps.find(app, target).take(8).joinToString("\n")
                pkg = c.substringBefore('/')
                args += if (action.isEmpty()) listOf("-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-n", c) else listOf("-p", pkg)
            }
        }
        if (action.isNotEmpty()) args.addAll(0, listOf("-a", action))
        if ("-t" !in args) a.optString("type").takeIf { it.isNotEmpty() }?.let { args += listOf("-t", it) }
        if (named != null && "-n" !in args && "-p" !in args) args += listOf("-p", pkg!!)
        a.optJSONObject("extras")?.let { x ->
            for (k in x.keys()) when (val v = x.get(k)) {
                is Boolean -> args += listOf("--ez", k, "$v")
                is Int -> args += listOf("--ei", k, "$v")
                is Long -> args += listOf("--el", k, "$v")
                is Number -> args += listOf("--ef", k, "$v")
                is JSONArray -> args += listOf(if (v.opt(0) is Int) "--eial" else "--esal", k, List(v.length()) { v.get(it).toString().replace(",", "\\,") }.joinToString(","))
                else -> args += listOf("--es", k, "$v")
            }
        }
        val r = server.open(screen(id, server), args.toTypedArray(), pkg)
        if (r == "opened" && pkg != null) edit(id, save = false) { it.copy(lastApp = pkg) }
        return if (r == "opened") "" else r
    }

    /** Lets the phone's media index know of a file. Returns its shareable address and type. */
    private fun index(server: IHelmServer, path: String): Pair<String, String>? {
        val real = path.replaceFirst(Regex("^/sdcard/"), "/storage/emulated/0/")
        val out = server.shell(
            null,
            "[ -r ${quoted(path)} ] || exit 1; content call --uri content://media --method scan_file --arg ${quoted(real)} >/dev/null 2>&1; " +
                "content query --uri content://media/external/file --projection _id:mime_type --where ${quoted("_data='" + real.replace("'", "''") + "'")}",
            15_000,
        )
        val m = Regex("_id=(\\d+), mime_type=(\\S+)").find(out) ?: return null
        return "content://media/external/file/${m.groupValues[1]}" to m.groupValues[2].takeIf { it != "NULL" }.orEmpty().ifEmpty { "*/*" }
    }

    /** A picture, or a page of a PDF, no longer than [side] either way. */
    private fun fileAsPicture(f: File, page: Int, side: Int): Bitmap? {
        if (f.inputStream().use { String(it.readNBytes(5)) } == "%PDF-") {
            android.graphics.pdf.PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                pdf.openPage((page - 1).coerceIn(0, pdf.pageCount - 1)).use { p ->
                    val k = side.toFloat() / maxOf(p.width, p.height)
                    val b = Bitmap.createBitmap((p.width * k).toInt(), (p.height * k).toInt(), Bitmap.Config.ARGB_8888)
                    b.eraseColor(android.graphics.Color.WHITE)
                    p.render(b, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return b
                }
            }
        }
        val size = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, size)
        if (size.outWidth <= 0) return null
        val b = android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(size.outWidth, size.outHeight) / side) }) ?: return null
        val k = minOf(1f, side.toFloat() / maxOf(b.width, b.height))
        return Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true)
    }

    /** A copy of one of the phone's files, for as long as this step takes. */
    private fun fetch(id: String, desk: Desk, server: IHelmServer, path: String): File = File.createTempFile("look", null, app.cacheDir).also { f ->
        desk.fetched += f
        ParcelFileDescriptor.AutoCloseInputStream(server.shellStream(id, "cat ${quoted(path)}", 60_000)).use { i -> f.outputStream().use { i.copyTo(it) } }
    }

    private fun http(a: JSONObject): String {
        val c = java.net.URL(a.getString("url")).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Helm")
        a.optJSONObject("headers")?.let { h -> for (k in h.keys()) c.setRequestProperty(k, h.getString(k)) }
        a.optString("method").takeIf { it.isNotEmpty() }?.let { c.requestMethod = it.uppercase(Locale.ROOT) }
        try {
            if (a.has("body")) {
                if (c.requestMethod == "GET") c.requestMethod = "POST"
                c.doOutput = true
                c.outputStream.use { it.write(a.getString("body").toByteArray()) }
            }
            val body = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.use { String(it.readNBytes(HTTP_MAX)) }.orEmpty()
            return if (c.responseCode >= 400) "error: HTTP ${c.responseCode} ${body.take(300)}" else body
        } finally {
            c.disconnect()
        }
    }

    private val inLinux = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Puts the chat's files where its Linux can reach them, the first time it's used. */
    private suspend fun handOverToLinux(id: String) {
        for (a in chat(id)?.path.orEmpty().flatMap { it.files }) {
            val f = chats.attachment(a.id)
            if ("$id ${a.id}" in inLinux || !f.exists()) continue
            linux.put(id, f, a.inShell)
            inLinux += "$id ${a.id}"
        }
    }

    private suspend fun copyFile(id: String, server: IHelmServer, from: String, to: String): String {
        fun String.inLinux() = removePrefix("linux:").takeIf { it != this }
        val source = from.inLinux()
        val target = to.inLinux()
        if ((source == null) == (target == null)) return "error: write exactly one side as linux:path"
        if (target != null) {
            val size = server.shell(null, "stat -Lc %s " + quoted(from), 10_000).trim().toLongOrNull() ?: return "error: can't read $from"
            linux.put(id, server.shellStream(id, "cat " + quoted(from), 600_000), size, if (target.endsWith("/")) target + from.substringAfterLast('/') else target)
        } else {
            val path = if (to.endsWith("/")) to + source!!.substringAfterLast('/') else to
            val r = linux.get(id, source!!).use { server.writeFile(path, it) }
            if (r != "ok") return r
            server.shell(null, "content call --uri content://media --method scan_file --arg " + quoted(path) + " >/dev/null 2>&1", 10_000)
        }
        return ""
    }

    /** What a command prints, once it's done. */
    private suspend fun stream(fd: ParcelFileDescriptor, seconds: Int): String {
        val all = ParcelFileDescriptor.AutoCloseInputStream(fd).use { runInterruptible(Dispatchers.IO) { String(it.readNBytes(OUTPUT_READ)) } }
        val text = all.substringBefore('\u001e').trim()
        val code = all.substringAfter('\u001e', "").trim().toIntOrNull()
        return when (code) {
            0 -> text
            null -> "error: stopped after $seconds s, still running.\n$text"
            else -> "$text\n(exit $code)".trim()
        }
    }

    private fun textPart(s: String): Part.TextFile {
        val f = File.createTempFile("chat", ".json", app.cacheDir)
        f.writeText(s)
        val size = f.length()
        val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        f.delete() // the descriptor keeps it readable
        return Part.TextFile(fd, size)
    }

    private fun imagePart(b: Bitmap): Part.Image {
        val f = File.createTempFile("look", ".jpg", app.cacheDir)
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        val size = f.length()
        val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        f.delete() // the descriptor keeps it readable
        return Part.Image(fd, "image/jpeg", size)
    }

    companion object {
        const val STOPPED = "Stopped"
        private const val BROWSER = "com.chrome.canary" // signed in only where the owner chose to
        private const val LIVE_TAIL = 2_000
        private const val OUTPUT_READ = 2_000_000
        private const val HTTP_MAX = 5_000_000
        private const val RESULTS_MAX = 300_000 // characters, about 90,000 tokens
        private const val SMALL_RESULTS_MAX = 20_000 // for models on the phone
        private const val SMALL_RESULT = 6_000
        private const val OLD_RESULT = 400
        private const val GIVEN_PICTURES = 8 // of the owner's
        private const val INLINE_TEXT = 8_000L
        private const val MODEL_SIDE = 1400 // of a picture, at most
        private const val PER_PROGRAM = 4 // pictures
        private const val PICTURES = PER_PROGRAM
        private const val GUEST_IDLE_MS = 10 * 60_000L
        private const val OFFLINE_MS = 30 * 60_000L // how long to wait for a connection to come back
        private const val FAILING_MS = 2 * 60_000L // and for a model that can't be reached though there is one
        private val RETRY = setOf(
            InferenceErrorCode.NETWORK, InferenceErrorCode.RATE_LIMITED, InferenceErrorCode.INTERRUPTED, InferenceErrorCode.BUSY,
        )
    }
}

/** Installed apps the owner can launch. */
/** A hidden screen's size in its own pixels. */
data class Shape(val width: Int, val height: Int) {
    val ratio get() = width.toFloat() / height

    companion object {
        const val DPI = 400
        val PHONE = Shape(1080, 2340)

        /** To fill [w] by [h] dp, within what apps still lay out as a phone. */
        fun filling(w: Float, h: Float): Shape {
            val width = w.coerceIn(360f, 590f)
            val height = (width * h / w).coerceIn(640f, 1000f)
            return Shape((width * DPI / 160).toInt() / 2 * 2, (height * DPI / 160).toInt() / 2 * 2)
        }
    }
}

object Apps {
    private fun launchers(ctx: Context) = ctx.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0,
    )

    /** Installed apps matching [query], best first, as "name = package". Everything for an empty one. */
    fun find(ctx: Context, query: String): List<String> = rank(
        launchers(ctx).filter { it.activityInfo.packageName != ctx.packageName }.map { it.loadLabel(ctx.packageManager).toString() to it.activityInfo.packageName }.distinct(), query,
    ).map { (name, pkg) -> "$name = $pkg" }

    fun rank(apps: List<Pair<String, String>>, query: String): List<Pair<String, String>> {
        val words = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return apps.sortedBy { it.first.lowercase() }
        return apps.map { a ->
            val name = a.first.lowercase()
            a to words.sumOf { w -> (if (name == w) 5 else if (name.startsWith(w)) 4 else if (w in name) 3 else if (w in a.second.lowercase()) 1 else 0).toInt() }
        }.filter { it.second > 0 }.sortedWith(compareBy({ -it.second }, { it.first.first.length })).map { it.first }
    }

    fun label(ctx: Context, pkg: String): String = runCatching {
        ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg.substringAfterLast('.'))

    fun has(ctx: Context, pkg: String) = ctx.packageManager.getLaunchIntentForPackage(pkg) != null

    private fun plain(name: String) = name.lowercase().replace(Regex("\\b(google|app|the)\\b"), "").replace(Regex("[^\\p{L}\\p{N}]"), "")

    fun component(ctx: Context, app: String): String? {
        val all = launchers(ctx)
        val hit = all.firstOrNull { it.activityInfo.packageName == app }
            ?: all.firstOrNull { it.loadLabel(ctx.packageManager).toString().equals(app, ignoreCase = true) }
            ?: all.filter { plain(it.loadLabel(ctx.packageManager).toString()) == plain(app) }.singleOrNull() // "Google Translate" is just Translate on the phone
        return hit?.activityInfo?.let { "${it.packageName}/${it.name}" }
    }
}
