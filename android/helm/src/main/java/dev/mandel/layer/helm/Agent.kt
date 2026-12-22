package dev.mandel.layer.helm

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
    /** The last picture the model took, small, to tell whether anything has changed; and pixels of the screen per pixel of it. */
    val picture: Bitmap? = null,
    val pictureScale: Float? = null,
    /** The screen as last read. */
    val read: String = "",
    /** Whether the app from the last answer has been looked for. */
    val lookedForApp: Boolean = false,
    /** What the owner added meanwhile, given to the model after its current step. */
    val queued: List<Ask> = emptyList(),
)

/** What the owner said, and any files that came with it. */
data class Ask(val text: String, val files: List<Attached> = emptyList())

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

    init {
        scope.launch {
            val disk = chats.all().also(chats::sweep)
            // One may have been started already, by a share or the power button.
            _list.update { mine -> mine.orEmpty() + disk.filter { d -> mine.orEmpty().none { it.id == d.id } } }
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
        scope.launch {
            // A branch shares its pictures with the chat it came from.
            val elsewhere = _list.value.orEmpty().flatMap { o -> o.entries.map { it.id } }.toSet()
            c?.let { chats.delete(it.copy(entries = it.entries.filter { e -> e.id !in elsewhere })) }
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
        if (server != null) linux.refresh()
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

    private fun system(id: String) = Tools.system(
        skills = skills.index(if (Tools.Group.LINUX in without(id)) setOf("linux") else emptySet()),
        notes = chats.notes(),
        device = "${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
        off = chat(id)?.off.orEmpty(),
        missing = missing(),
    )

    /** Does one turn's calls, each with its result written into the chat. */
    private suspend fun steps(id: String, calls: List<Entry>, server: IHelmServer) {
        val lastScreen = calls.indexOfLast { it.tool!!.name in Tools.SCREEN }
        var failed = false
        var i = 0
        while (i < calls.size) {
            // Commands don't depend on the screen or, asked for together, on each other: run them side by side.
            val together = calls.drop(i).takeWhile { it.tool!!.name in Tools.PARALLEL }
            if (together.size > 1) {
                change(id) { it.copy(status = "Running ${together.size} commands") }
                coroutineScope { for (e in together) launch { settle(id, e.id, attempt(id, e, server)) } }
                i += together.size
                continue
            }
            val e = calls[i]
            val t = e.tool!!
            if (failed && t.name in Tools.SCREEN) {
                settle(id, e.id, "error: skipped, because the step before it failed")
            } else {
                waitWhileDriving(id)
                change(id) { it.copy(status = titleOf(chat(id), t)) }
                val r = attempt(id, e, server)
                val bad = r.startsWith("error")
                if (bad && t.name in Tools.SCREEN) failed = true
                val screen = _runs.value[id]?.screen
                settle(
                    id, e.id,
                    if (t.name in Tools.SCREEN && screen != null && (i == lastScreen || bad)) {
                        val before = _runs.value[id]?.read
                        var now = server.see(screen)
                        if (t.name in Tools.ACTS && !bad && now == before) { // a web page's list can lag behind what's drawn
                            delay(1_000)
                            now = server.see(screen)
                        }
                        val same = t.name in Tools.ACTS && !bad && now == before
                        change(id) { it.copy(read = now) }
                        (if (r.isEmpty()) "" else "$r\n\n") + (if (same) "(The list reads the same as before.)\n" else "") + now
                    }
                    else r.ifEmpty { "Done." },
                )
            }
            i++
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

    /** Does a guest's calls: [[name, args], …]. Returns each result, and the picture's id where there is one. */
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
            for (m in made) chat(id)?.entry(m.id)?.tool?.let { out.put(JSONObject().put("output", it.output).put("picture", if (it.picture) m.id else "")) }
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

    /** What to call a tool, naming the control it touched from the screen the model was looking at. */
    fun titleOf(c: Chat?, t: ToolRun): String {
        val before = c?.path?.takeWhile { it.tool?.callId != t.callId }?.lastOrNull { it.tool?.name in Tools.SCREEN }?.tool?.output.orEmpty()
        return Tools.title(t, before) { Apps.label(app, it) }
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
        val pictures = given + if (!sees) emptyList() else tools.filter { it.tool!!.picture && chats.pictureFile(it.id).exists() }.takeLast(if (small) 1 else PICTURES).map { it.id }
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
            val seen = calls.filter { it.id in pictures }
            if (seen.isNotEmpty()) out += ChatMessage.User("The picture you took of your screen:", seen.map { pictures.indexOf(it.id) })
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

    private suspend fun perform(id: String, e: Entry, server: IHelmServer): String {
        val t = e.tool!!
        chat(id)?.off?.firstOrNull { t.name in it.tools }?.let { return "error: the owner turned off ${it.label.lowercase()} for this chat" }
        val a = runCatching { JSONObject(t.args.ifBlank { "{}" }) }.getOrElse { return "error: the arguments weren't valid JSON" }
        fun make(): Int = (stage ?: Shape.PHONE).let { shape ->
            server.createScreen(shape.width, shape.height, Shape.DPI).also { s -> change(id) { it.copy(screen = s, shape = shape) } }
        }
        // After an answer the app went to the owner's recents. If this goes on from there, take it back as it was.
        fun existing(): Int? = _runs.value[id]?.screen ?: chat(id)?.lastApp?.takeIf { _runs.value[id]?.lookedForApp != true }?.let { app ->
            change(id) { it.copy(lookedForApp = true) }
            val s = make()
            if (server.takeBack(s, app)) s else { server.releaseScreen(s); change(id) { it.copy(screen = null) }; null }
        }
        fun screen(): Int = _runs.value[id]?.screen ?: make()
        val none = "error: nothing is open on your screen; use open"
        fun ok(r: String) = if (r == "ok" || r == "opened") "" else r
        val seconds = a.optInt("seconds", 60).coerceIn(1, 600)
        return when (t.name) {
            "shell" -> shell(id, e.id, server, a.optString("command"), seconds)
            "js" -> JsRunner(app, server, id).run(a.optString("code"), seconds * 1000L) { printed -> tool(id, e.id) { it.copy(output = printed.takeLast(LIVE_TAIL)) } }
            "open" -> {
                val target = a.optString("target").trim()
                val url = target.takeIf { Regex("^[a-z][a-z0-9+.-]*:").containsMatchIn(it) }
                val pkg = if (url == null) target else a.optString("app").ifEmpty { null }
                val component = pkg?.let { Apps.component(app, it) ?: return "error: no app is called $it. Closest:\n" + Apps.find(app, it).take(8).joinToString("\n") }
                val r = server.open(screen(), component, url)
                if (r == "opened" && component != null) edit(id, save = false) { it.copy(lastApp = component.substringBefore('/')) }
                ok(r)
            }
            "tap" -> existing()?.let { s ->
                if (a.has("item")) ok(server.tap(s, a.optInt("item"), a.optBoolean("long")))
                else if (a.has("x") && a.has("y")) {
                    val k = _runs.value[id]?.pictureScale ?: return "error: take a picture with look first; x and y are places in it"
                    ok(server.tapAt(s, a.optInt("x") * k, a.optInt("y") * k, a.optBoolean("long")))
                } else "error: give item, or x and y"
            } ?: none
            "type" -> existing()?.let { ok(server.type(it, a.optInt("item"), a.optString("text"), a.optBoolean("enter"))) } ?: none
            "scroll" -> existing()?.let { ok(server.scroll(it, a.optInt("item"), a.optString("direction"))) } ?: none
            "back" -> existing()?.let { ok(server.key(it, 4)) } ?: none
            "see" -> if (existing() == null) none else ""
            "wait" -> {
                val end = android.os.SystemClock.elapsedRealtime() + a.optInt("seconds", 20).coerceIn(1, 300) * 1000L
                val text = a.optString("text").trim()
                val s = existing()
                val before = _runs.value[id]?.read.orEmpty()
                while (s != null && android.os.SystemClock.elapsedRealtime() < end) {
                    val now = server.see(s)
                    if (if (text.isEmpty()) now != before else now.contains(text, ignoreCase = true)) return ""
                    delay(500)
                }
                if (s == null) none else if (text.isEmpty()) "The list reads the same as when you started waiting." else "It didn't come up in that time."
            }
            "look" -> existing()?.let { s ->
                delay(400)
                val b = server.picture(s, 1400) ?: return "error: no picture yet"
                val before = _runs.value[id]?.picture
                val now = Bitmap.createScaledBitmap(b, 64, 128, true)
                change(id) { it.copy(picture = now, pictureScale = it.shape.height.toFloat() / b.height) }
                chats.savePicture(e.id, b)
                tool(id, e.id) { it.copy(picture = true) }
                "The picture follows. It's ${b.width} by ${b.height}." + if (before?.sameAs(now) == true) " It looks the same as the last one." else ""
            } ?: none
            "linux" -> {
                handOverToLinux(id)
                val limit = a.optInt("seconds", 60).coerceIn(1, 3600)
                stream(id, e.id, linux.run(id, a.optString("command"), limit), limit)
            }
            "linux_copy" -> copyFile(id, server, a.optString("from").trim(), a.optString("to").trim())
            "apps" -> Apps.find(app, a.optString("query")).joinToString("\n").ifEmpty { "No app matches." }
            "skill" -> skills.read(a.optString("name")) ?: "error: there's no guide called ${a.optString("name")}"
            "save_skill" -> skills.save(a.optString("name"), a.optString("text"))
            "note" -> { chats.addNote(a.optString("text")); "Noted." }
            else -> "error: there's no tool called ${t.name}"
        }
    }

    /** Runs a script, showing its output as it comes. */
    private suspend fun shell(id: String, entry: String, server: IHelmServer, command: String, seconds: Int): String =
        // In a subshell, so a script that exits still reports how.
        stream(id, entry, server.shellStream(id, "(\n$command\n)\nprintf '\\036%d' $?", seconds * 1000), seconds)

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
        fun quoted(s: String) = "'" + s.replace("'", "'\\''") + "'"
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
        return "Copied."
    }

    /** Reads what a command prints, showing it as it comes. */
    private suspend fun stream(id: String, entry: String, fd: ParcelFileDescriptor, seconds: Int): String {
        val out = StringBuilder()
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
            val buf = ByteArray(16 * 1024)
            val bytes = java.io.ByteArrayOutputStream()
            var shownAt = 0L
            while (true) {
                val n = runInterruptible { input.read(buf) }
                if (n < 0) break
                if (bytes.size() < OUTPUT_READ) bytes.write(buf, 0, n)
                val now = System.currentTimeMillis()
                if (now - shownAt > 80) {
                    shownAt = now
                    val soFar = bytes.toString("UTF-8").substringBefore('\u001e')
                    tool(id, entry) { it.copy(output = soFar.takeLast(LIVE_TAIL)) }
                }
            }
            out.append(bytes.toString("UTF-8"))
        }
        val all = out.toString()
        val text = all.substringBefore('\u001e').trim()
        val code = all.substringAfter('\u001e', "").trim().toIntOrNull()
        val cut = if (text.length <= OUTPUT_GIVEN) text else
            text.take(OUTPUT_GIVEN / 2) + "\n… ${text.length - OUTPUT_GIVEN} characters left out …\n" + text.takeLast(OUTPUT_GIVEN / 2)
        return when (code) {
            0 -> cut.ifEmpty { "(no output)" }
            null -> "error: stopped after $seconds s, still running.\n$cut"
            else -> "$cut\n(exit $code)".trim()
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
        private const val LIVE_TAIL = 2_000
        private const val OUTPUT_READ = 2_000_000
        private const val OUTPUT_GIVEN = 12_000
        private const val RESULTS_MAX = 300_000 // characters, about 90,000 tokens
        private const val SMALL_RESULTS_MAX = 20_000 // for models on the phone
        private const val SMALL_RESULT = 6_000
        private const val OLD_RESULT = 400
        private const val GIVEN_PICTURES = 8 // of the owner's
        private const val INLINE_TEXT = 8_000L
        private const val PICTURES = 3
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

    fun component(ctx: Context, app: String): String? {
        val all = launchers(ctx)
        val hit = all.firstOrNull { it.activityInfo.packageName == app }
            ?: all.firstOrNull { it.loadLabel(ctx.packageManager).toString().equals(app, ignoreCase = true) }
        return hit?.activityInfo?.let { "${it.packageName}/${it.name}" }
    }
}
