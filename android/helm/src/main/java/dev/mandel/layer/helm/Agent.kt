package dev.mandel.layer.helm

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.helm.server.IHelmServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** A run in progress. */
data class Run(
    val chatId: String,
    val startedAt: Long,
    val status: String,
    /** Its hidden screen, once it has opened something. */
    val screen: Int? = null,
    /** The owner has taken over the screen; the agent waits. */
    val driving: Boolean = false,
)

/** Model to use: null accountId and modelId means Layer's default cloud model. */
data class ModelChoice(val label: String, val profileId: String?, val local: Boolean)

/** Runs chats: asks the model what to do next, does it, and repeats until there's a reply. */
class Agent(private val app: Context) {
    val chats = Chats(app)
    val skills = Skills(app)
    private val sync = Sync(app, chats, skills)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inference = LayerInference(app)
    private val prefs = app.getSharedPreferences("helm", Context.MODE_PRIVATE)

    private val _list = MutableStateFlow<List<Chat>?>(null)
    /** Null until read from disk. */
    val list: StateFlow<List<Chat>?> = _list.asStateFlow()

    private val _runs = MutableStateFlow<Map<String, Run>>(emptyMap())
    val runs: StateFlow<Map<String, Run>> = _runs.asStateFlow()

    private val _models = MutableStateFlow<List<ModelChoice>>(emptyList())
    val models: StateFlow<List<ModelChoice>> = _models.asStateFlow()

    private val _model = MutableStateFlow(
        ModelChoice(prefs.getString("modelLabel", null) ?: "Auto", prefs.getString("model", null), prefs.getBoolean("modelLocal", false)),
    )
    val model: StateFlow<ModelChoice> = _model.asStateFlow()

    /** Set when Layer hasn't given Helm access to its models yet. */
    val needsModelAccess = MutableStateFlow(false)

    private val jobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    init {
        scope.launch { _list.value = chats.all() }
    }

    /** Exchanges chats, notes and skills with the owner's other phone, through Layer. */
    fun syncNow() = scope.launch {
        _list.first { it != null }
        if (sync.run(_runs.value.keys)) {
            val disk = chats.all()
            _list.update { l ->
                // Chats being worked on here are newer in memory.
                val live = l.orEmpty().filter { it.id in _runs.value }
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

    fun refreshModels() = scope.launch {
        val caps: Capabilities = inference.capabilities() ?: return@launch
        needsModelAccess.value = !caps.cloudGranted && !caps.localGranted
        _models.value = listOf(ModelChoice("Auto", null, false)) + caps.profiles.map { ModelChoice(it.label, it.id, it.local) }
    }

    fun choose(m: ModelChoice) {
        _model.value = m
        prefs.edit().putString("model", m.profileId).putString("modelLabel", m.label).putBoolean("modelLocal", m.local).apply()
    }

    fun accessIntent(): Intent = inference.requestAccessIntent()

    fun chat(id: String): Chat? = _list.value?.firstOrNull { it.id == id }

    /**
     * Sends [text]: to a run in progress it's a change of direction, picked up
     * at its next step; otherwise it starts one. Returns the chat's id.
     */
    fun send(chatId: String?, text: String, context: String? = null): String {
        val id = chatId ?: UUID.randomUUID().toString()
        val entry = Entry(Entry.Kind.OWNER, text, detail = context.orEmpty())
        _list.update { l ->
            val have = l.orEmpty()
            val old = have.firstOrNull { it.id == id }
            val now = old?.copy(entries = old.entries + entry, updatedAt = entry.at)
                ?: Chat(id, text.lineSequence().first().take(48), listOf(entry), entry.at)
            listOf(now) + have.filter { it.id != id }
        }
        persist(id)
        if (jobs[id]?.isActive != true) start(id)
        return id
    }

    private fun start(id: String) {
        _runs.update { it + (id to Run(id, System.currentTimeMillis(), "Thinking")) }
        RunService.start(app)
        jobs[id] = scope.launch {
            try {
                run(id)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { add(id, Entry(Entry.Kind.PROBLEM, "Stopped")) }
                throw e
            } catch (e: Exception) {
                add(id, Entry(Entry.Kind.PROBLEM, e.message ?: "Something went wrong"))
            } finally {
                withContext(NonCancellable) { finish(id) }
            }
        }
    }

    fun stop(id: String) {
        val job = jobs[id] ?: return
        scope.launch { runCatching { Phone.server.value?.stopRun(id) } }
        job.cancel()
    }

    fun delete(id: String) {
        stop(id)
        _list.update { l -> l?.filter { it.id != id } }
        scope.launch {
            chats.delete(id)
            sync.deleted(Sync.CHAT, id)
            syncNow()
        }
    }

    fun setDriving(screen: Int, driving: Boolean) {
        val run = _runs.value.values.firstOrNull { it.screen == screen } ?: return
        if (run.driving == driving) return
        change(run.chatId) { it.copy(driving = driving) }
        scope.launch { runCatching { Phone.server.value?.setDriving(screen, driving) } }
    }

    private fun change(id: String, f: (Run) -> Run) = _runs.update { m -> m[id]?.let { m + (id to f(it)) } ?: m }

    private fun add(id: String, e: Entry) {
        _list.update { l -> l?.map { if (it.id == id) it.copy(entries = it.entries + e, updatedAt = e.at) else it } }
        persist(id)
    }

    private fun persist(id: String) = chat(id)?.let { c -> synchronized(chats) { chats.save(c) } }

    /** Leaves the app behind as if the owner had used it and switched away. */
    private fun finish(id: String) {
        val screen = _runs.value[id]?.screen
        val server = Phone.server.value
        if (screen != null && server != null) {
            runCatching { server.picture(screen, 900) }.getOrNull()?.let { b ->
                runCatching { chats.savePicture(id, b) }
                _list.update { l -> l?.map { if (it.id == id) it.copy(hasPicture = true) else it } }
                persist(id)
            }
            runCatching { server.releaseScreen(screen) }
        }
        jobs.remove(id)
        _runs.update { it - id }
        // Something the owner added after the last step would otherwise be lost.
        val last = chat(id)?.entries?.lastOrNull()
        if (last?.kind == Entry.Kind.OWNER) start(id) else {
            RunService.finished(app, chat(id))
            syncNow()
        }
    }

    // ---- one run ----

    private suspend fun run(id: String) {
        val server = if (Phone.connect(app)) Phone.server.value else null
        var picture: Bitmap? = null
        var misreads = 0
        var lastTry = ""
        var repeats = 0
        val system = Protocol.system(
            apps = Apps.list(app),
            skills = skills.index(),
            notes = chats.notes(),
            now = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm zzz", Locale.US).format(Date()),
            device = "${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
        ) + if (server == null) "\n\nPhone control is off right now, so you can only answer. If the goal needs the phone, say that control needs starting." else ""

        while (true) {
            val c = chat(id) ?: return
            val seen = c.entries.size
            val prompt = buildString {
                append(Protocol.transcript(c.entries.map { if (it.kind == Entry.Kind.OWNER && it.detail.isNotEmpty()) it.copy(text = it.text + "\n(On the owner's screen when they asked:\n" + it.detail + ")") else it }))
                if (misreads > 0) append("Your last answer wasn't one JSON object in the format above. Send only that.\n")
                append("Your next JSON object:")
            }
            val raw = ask(system, prompt, picture)
            picture = null
            val turn = Protocol.parse(raw)
            if (turn == null) {
                if (++misreads > 2) throw IllegalStateException("The model's answer couldn't be read. Try another model.")
                continue
            }
            misreads = 0
            turn.title?.let { t ->
                if (c.entries.count { it.kind == Entry.Kind.OWNER } == 1) {
                    _list.update { l -> l?.map { if (it.id == id) it.copy(title = t.take(60)) else it } }
                }
            }
            if (turn.actions.isEmpty() || server == null) {
                // The owner may have added something while the model was finishing.
                if ((chat(id)?.entries?.size ?: 0) > seen) continue
                add(id, Entry(Entry.Kind.REPLY, turn.reply ?: turn.step))
                return
            }

            val step = turn.step.ifEmpty { "Working" }
            change(id) { it.copy(status = step) }
            val did = turn.actions.joinToString("\n") { Protocol.describe(it) }
            val result = StringBuilder()
            var touchedScreen = false
            for (a in turn.actions) {
                waitWhileDriving(id)
                val r = perform(id, server, a) { picture = it }
                if (a !is Action.Shell && a !is Action.Js && a !is Action.Note && a !is Action.Skill && a !is Action.SaveSkill) touchedScreen = true
                if (r.isNotEmpty()) result.append(Protocol.describe(a).take(60)).append(" → ").append(r).append('\n')
                if (r.startsWith("error")) break // later actions assumed this one worked
            }
            val screen = _runs.value[id]?.screen
            if (touchedScreen && screen != null) result.append("SCREEN:\n").append(server.see(screen))
            add(id, Entry(Entry.Kind.STEP, step, did, result.toString().trim()))

            val attempt = did + result
            repeats = if (attempt == lastTry) repeats + 1 else 0
            lastTry = attempt
            if (repeats == 2) add(id, Entry(Entry.Kind.PROBLEM, "That gave the same result three times. Try a different way."))
            if (repeats >= 5) throw IllegalStateException("Stuck: the same step kept giving the same result.")
        }
    }

    private suspend fun waitWhileDriving(id: String) {
        if (_runs.value[id]?.driving == true) _runs.first { it[id]?.driving != true }
    }

    private suspend fun perform(id: String, server: IHelmServer, a: Action, onPicture: (Bitmap?) -> Unit): String {
        fun screen(): Int = _runs.value[id]?.screen ?: run {
            val s = server.createScreen(SCREEN_W, SCREEN_H, SCREEN_DPI)
            change(id) { it.copy(screen = s) }
            s
        }
        fun existing(): Int? = _runs.value[id]?.screen
        val none = "error: nothing is open yet"
        return when (a) {
            is Action.Open -> {
                val component = a.app?.let { Apps.component(app, it) }
                if (a.app != null && component == null) return "error: ${a.app} isn't installed"
                server.open(screen(), component, a.url).also { r ->
                    val pkg = component?.substringBefore('/')
                    if (r == "opened" && pkg != null) _list.update { l -> l?.map { if (it.id == id) it.copy(lastApp = pkg) else it } }
                }.let { if (it == "opened") "" else it }
            }
            is Action.Tap -> existing()?.let { ok(server.tap(it, a.item, a.long)) } ?: none
            is Action.Type -> existing()?.let { ok(server.type(it, a.item, a.text, a.enter)) } ?: none
            is Action.Scroll -> existing()?.let { ok(server.scroll(it, a.item, a.direction)) } ?: none
            Action.Back -> existing()?.let { ok(server.key(it, 4)) } ?: none
            Action.See -> if (existing() == null) none else ""
            Action.Look -> existing()?.let { s ->
                delay(400)
                val b = server.picture(s, 1400)
                onPicture(b)
                if (b == null) "error: no picture yet" else "the picture is attached"
            } ?: none
            is Action.Shell -> server.shell(id, a.command, a.seconds * 1000).ifEmpty { "(no output)" }
            is Action.Js -> JsRunner(app, server, id).run(a.code, a.seconds * 1000L)
            is Action.Skill -> skills.read(a.name) ?: "error: no skill called ${a.name}"
            is Action.SaveSkill -> skills.save(a.name, a.text)
            is Action.Wait -> { delay(a.seconds * 1000L); "" }
            is Action.Note -> { chats.addNote(a.text); "" }
            is Action.Bad -> "error: ${a.why}"
        }
    }

    private fun ok(r: String) = if (r == "ok") "" else r

    /** Debug builds: files/script.txt answers instead of a model, one line per turn, for tests without an account. */
    private fun scripted(): String? {
        if (!BuildConfig.DEBUG) return null
        val f = File(app.filesDir, "script.txt")
        val lines = f.takeIf { it.exists() }?.readLines().orEmpty()
        if (lines.isEmpty()) return null
        f.writeText(lines.drop(1).joinToString("\n"))
        return lines[0]
    }

    private suspend fun ask(system: String, prompt: String, picture: Bitmap?): String {
        scripted()?.let { delay(1_500); return it }
        val m = _model.value
        val parts = buildList {
            add(Part.Text(system + "\n\n--- The chat so far ---\n\n" + prompt))
            picture?.let { add(imagePart(it)) }
        }
        val out = StringBuilder()
        var failure: Exception? = null
        for (attempt in 0..2) {
            out.clear()
            failure = null
            val req = InferenceRequest(
                target = m.profileId?.let { Target.Profile(it) } ?: Target.TierTarget(Tier.SMART_CLOUD),
                parts = if (attempt == 0) parts else buildList {
                    add(parts[0])
                    picture?.let { add(imagePart(it)) }
                },
                privacy = if (m.local) Privacy.LOCAL_ONLY else Privacy.ALLOW_CLOUD,
                maxOutputTokens = if (m.local) 1024 else 8192,
            )
            var retry = false
            inference.generate(req).collect { ev ->
                when (ev) {
                    is InferenceEvent.Delta -> out.append(ev.text)
                    is InferenceEvent.Failed -> {
                        if (ev.error.code == InferenceErrorCode.ACCESS_REQUIRED) needsModelAccess.value = true
                        retry = ev.error.code in RETRY
                        failure = IllegalStateException(ev.error.message)
                    }
                    else -> {}
                }
            }
            if (failure == null || !retry) break
            delay(2_000L * (attempt + 1))
        }
        failure?.let { throw it }
        return out.toString()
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
        const val SCREEN_W = 1080
        const val SCREEN_H = 2340
        const val SCREEN_DPI = 400
        private val RETRY = setOf(
            InferenceErrorCode.NETWORK, InferenceErrorCode.RATE_LIMITED, InferenceErrorCode.PROVIDER_ERROR,
            InferenceErrorCode.INTERRUPTED, InferenceErrorCode.BUSY,
        )
    }
}

/** Installed apps the owner can launch. */
object Apps {
    private fun launchers(ctx: Context) = ctx.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0,
    )

    fun list(ctx: Context): String = launchers(ctx)
        .filter { it.activityInfo.packageName != ctx.packageName }
        .map { it.loadLabel(ctx.packageManager).toString() + " = " + it.activityInfo.packageName }
        .distinct().sorted().joinToString("\n")

    fun component(ctx: Context, app: String): String? {
        val all = launchers(ctx)
        val hit = all.firstOrNull { it.activityInfo.packageName == app }
            ?: all.firstOrNull { it.loadLabel(ctx.packageManager).toString().equals(app, ignoreCase = true) }
        return hit?.activityInfo?.let { "${it.packageName}/${it.name}" }
    }
}
