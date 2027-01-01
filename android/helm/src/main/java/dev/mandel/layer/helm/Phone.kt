package dev.mandel.layer.helm

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Base64
import dev.mandel.layer.helm.server.HelmServer
import dev.mandel.layer.helm.server.IHelmListener
import dev.mandel.layer.helm.server.IHelmServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.FileNotFoundException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

data class CallServerEvent(val callId: String, val state: String, val detail: String)

/** The connection to [HelmServer], which does the things only the shell user may. */
object Phone {
    private val _server = MutableStateFlow<IHelmServer?>(null)
    private val calls = kotlinx.coroutines.flow.MutableSharedFlow<CallServerEvent>(extraBufferCapacity = 32)
    val callEvents: kotlinx.coroutines.flow.SharedFlow<CallServerEvent> = calls
    val server: StateFlow<IHelmServer?> = _server.asStateFlow()

    /** Screens the owner opened themselves; the UI shows them expanded. */
    val openedByOwner = MutableStateFlow<Int?>(null)

    /** The owner opened the app on a hidden screen: it's theirs until they're done with it. */
    val ownerTook = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val frames = kotlinx.coroutines.flow.MutableSharedFlow<Pair<Int, PreviewAvailability>>(extraBufferCapacity = 64)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectLock = Mutex()
    @Volatile private var appContext: Context? = null
    @Volatile private var staleEvicted: CompletableDeferred<Unit>? = null

    @Volatile internal var watches: WatchManager? = null
    internal val screenDirty = kotlinx.coroutines.flow.MutableSharedFlow<Pair<Int, String>>(
        extraBufferCapacity = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    init {
        scope.launch { screenDirty.collect { (display, token) -> watches?.dirty(display, token) } }
    }

    private fun listenerFor(binder: IBinder) = object : IHelmListener.Stub() {
        override fun onCallState(callId: String, state: String, detail: String) {
            if (_server.value?.asBinder() === binder) calls.tryEmit(CallServerEvent(callId, state, detail))
        }

        override fun onScreenDirty(screen: Int, token: String) { screenDirty.tryEmit(screen to token) }
        override fun onWatchTaken(screen: Int, token: String) { watches?.taken(screen, token) }
        override fun onOpenedByOwner(screen: Int) {
            if (_server.value?.asBinder() !== binder) return
            openedByOwner.value = screen
            ownerTook.tryEmit(screen)
        }
        override fun onPreview(screen: Int, availability: String) {
            if (_server.value?.asBinder() === binder) frames.tryEmit(screen to PreviewAvailability.valueOf(availability))
        }
    }

    @Synchronized internal fun attach(binder: IBinder) {
        val s = IHelmServer.Stub.asInterface(binder)
        // A server from before an update runs the old code: replace it immediately.
        if (runCatching { s.version() }.getOrNull() != HelmServer.VERSION) {
            runCatching { s.quit() }
            staleEvicted?.complete(Unit)
            return
        }
        if (_server.value?.asBinder() === binder) return
        runCatching {
            binder.linkToDeath({ synchronized(Phone) {
                if (_server.value?.asBinder() === binder) {
                    _server.value = null
                    watches?.lost(binder)
                    appContext?.let { ctx -> scope.launch { connect(ctx) } }
                }
            } }, 0)
            s.setListener(listenerFor(binder))
            _server.value?.let { watches?.lost(it.asBinder()) }
            _server.value = s
        }
    }

    /** Asks a running server to introduce itself; starts one through Layer if there's none. */
    suspend fun connect(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        appContext = app
        if (_server.value?.asBinder()?.isBinderAlive == true) return@withContext true
        connectLock.withLock {
            if (_server.value?.asBinder()?.isBinderAlive == true) return@withLock true
            val evicted = CompletableDeferred<Unit>()
            staleEvicted = evicted
            try {
                if (poke()) {
                    val arrivedOrEvicted = withTimeoutOrNull(3_000) {
                        val waitServer = scope.launch { server.first { it != null } }
                        val waitEvict = scope.launch { evicted.await() }
                        kotlinx.coroutines.selects.select<Boolean> {
                            waitServer.onJoin { true }
                            waitEvict.onJoin { false }
                        }.also { waitServer.cancel(); waitEvict.cancel() }
                    }
                    if (arrivedOrEvicted == true && _server.value != null) return@withLock true
                }
            } finally {
                if (staleEvicted === evicted) staleEvicted = null
            }
            LayerShell.start(app) && arrived(8_000)
        }
    }

    private fun poke() = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", HelmServer.PORT), 500) }
    }.isSuccess

    private suspend fun arrived(ms: Long) = withTimeoutOrNull(ms) { server.first { it != null } } != null
}

/** Where [HelmServer] hands over its binder. Only the shell user may call it. */
class ServerProvider : ContentProvider() {
    override fun onCreate() = true

    /** A chat's own programs run as the shell user too, but what they may see of the chats is for db() to say. */
    private fun guard(programs: Boolean = false) {
        val uid = Binder.getCallingUid()
        if (uid != 2000 && uid != 0) throw SecurityException("shell only")
        val pid = Binder.getCallingPid()
        if (!programs && runCatching { Phone.server.value?.fromRun(pid) }.getOrNull() == true) throw SecurityException("not for Helm's own programs. Use db() in js")
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        guard(programs = method == "server")
        when (method) {
            "server" -> extras?.getBinder("server")?.let(Phone::attach)
            // Starts a chat, or adds to one, as if the owner had typed it (tools/helm-chats ask).
            "ask" -> if (!arg.isNullOrBlank()) return Bundle().apply {
                val agent = context!!.agent
                val chosen = extras?.getString("model")?.trim()?.takeIf { it.isNotEmpty() }?.let { spec ->
                    if (agent.models.value.size <= 1) runBlocking(Dispatchers.IO) { agent.refreshModels().join() }
                    runCatching { agent.resolveModel(spec) }.getOrElse {
                        val parts = spec.split("/", limit = 2)
                        if (parts.size == 2 && !parts[1].startsWith("preset:", ignoreCase = true)) {
                            ModelChoice(parts[1] + if (parts[0] == "local") " · On this phone" else "", parts[0], parts[1])
                        } else {
                            throw it
                        }
                    }
                }
                putString("chat", agent.send(extras?.getString("chat"), arg, how = extras?.getString("how")?.let(How::valueOf) ?: DEFAULT_ENQUEUED_HOW, model = chosen))
            }
            "purge" -> if (!arg.isNullOrBlank()) return Bundle().apply {
                val id = arg.trim()
                runBlocking(Dispatchers.IO) { context!!.agent.purgeNow(id) }
                putString("purged", id)
            }
            "dismiss" -> if (!arg.isNullOrBlank()) return Bundle().apply {
                val jobs = context!!.jobs
                val id = arg.trim()
                val trigger = jobs.list.value.triggers.firstOrNull { it.id == id } ?: error("No such trigger $id")
                jobs.closeTrigger(trigger, TriggerState.Dismissed)
                putString("dismissed", id)
            }
            "clear-history" -> return Bundle().apply {
                val cleared = context!!.jobs.clearOrphanHistory(arg?.trim()?.ifBlank { null })
                putInt("cleared", cleared)
            }
            "guest" -> return Bundle().apply {
                val a = JSONObject(String(Base64.decode(arg, Base64.DEFAULT)))
                val agent = context!!.agent
                val r = runCatching {
                    runBlocking(Dispatchers.IO) {
                        when (a.getString("do")) {
                            "admit" -> agent.admit(a.getString("text"), a.getString("name"), Tools.Group.parse(a.optString("off").split(',')))
                            "serve" -> agent.serve(a.getString("chat"), a.getJSONArray("calls"))
                            else -> JSONObject().also { agent.dismiss(a.getString("chat"), a.optString("answer"), a.optBoolean("keep")) }
                        }
                    }
                }.getOrElse { JSONObject().put("error", it.toString()) }
                putString("result", Base64.encodeToString(r.toString().toByteArray(), Base64.NO_WRAP))
            }
        }
        return null
    }

    /**
     * The owner's chats, read-only, for looking into how a job went (tools/helm-chats):
     * /chats lists them, /chats/<id> is one with everything its tools returned,
     * /pictures/<id> is what it looked at. For tools/helm-calls, /calls lists calls without who or why,
     * /calls/<id> is one's audio timeline and /calls/<id>/audio its recording.
     */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        guard()
        if (mode != "r") throw SecurityException("read only")
        val agent = context!!.agent
        val path = uri.pathSegments
        val id = path.getOrNull(1)?.takeIf { it.matches(Regex("[A-Za-z0-9.-]+")) }
        val text = try { when {
            path == listOf("chats") -> agent.chats.db.listing()
            path == listOf("calls") -> agent.calls.diagnosticListing()
            path.firstOrNull() == "calls" && id != null && (path.size == 2 || path.size == 3 && path[2] == "audio") ->
                return ParcelFileDescriptor.open(agent.calls.diagnosticFile(id, audio = path.size == 3)
                    ?: throw FileNotFoundException(uri.toString()), ParcelFileDescriptor.MODE_READ_ONLY)
            path == listOf("jobs") -> context!!.jobs.inspectJson()
            path == listOf("skills") -> org.json.JSONArray(agent.skills.all().map { s ->
                org.json.JSONObject().put("name", s.name).put("source", s.source.name).put("about", s.about)
            }).toString()
            path.size == 2 && path[0] == "skills" && id != null -> agent.skills.detail(id)?.let { d ->
                org.json.JSONObject().put("name", d.name).put("source", d.source.name).put("text", d.text).toString()
            }
            path.size == 2 && path[0] == "chats" && id != null -> agent.chats.db.readWithTraces(id)?.let { (chat, traces) ->
                Chats.encode(chat).apply { if (traces.isNotEmpty()) put("traces", TurnTrace.encodeAll(traces)) }.toString()
            }
            path.size == 2 && path[0] == "pictures" && id != null -> return ParcelFileDescriptor.open(agent.chats.pictureFile(id), ParcelFileDescriptor.MODE_READ_ONLY)
            else -> null
        } } catch (e: SQLiteException) { throw FileNotFoundException("$uri: ${e.message}") } ?: throw FileNotFoundException(uri.toString())
        val pipe = ParcelFileDescriptor.createPipe()
        thread { runCatching { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(text.toByteArray()) } } } // whoever asked may have gone
        return pipe[0]
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
