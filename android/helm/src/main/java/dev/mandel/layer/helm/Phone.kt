package dev.mandel.layer.helm

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Base64
import dev.mandel.layer.helm.server.HelmServer
import dev.mandel.layer.helm.server.IHelmListener
import dev.mandel.layer.helm.server.IHelmServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.FileNotFoundException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/** The connection to [HelmServer], which does the things only the shell user may. */
object Phone {
    private val _server = MutableStateFlow<IHelmServer?>(null)
    val server: StateFlow<IHelmServer?> = _server.asStateFlow()

    /** Screens the owner opened themselves; the UI shows them expanded. */
    val openedByOwner = MutableStateFlow<Int?>(null)

    /** The owner opened the app on a hidden screen: it's theirs until they're done with it. */
    val ownerTook = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 8)

    private val listener = object : IHelmListener.Stub() {
        override fun onOpenedByOwner(screen: Int) { openedByOwner.value = screen; ownerTook.tryEmit(screen) }
    }

    internal fun attach(binder: IBinder) {
        val s = IHelmServer.Stub.asInterface(binder)
        // A server from before an update runs the old code: replace it.
        if (runCatching { s.version() }.getOrNull() != HelmServer.VERSION) {
            runCatching { s.quit() }
            return
        }
        runCatching {
            binder.linkToDeath({ if (_server.value?.asBinder() === binder) _server.value = null }, 0)
            s.setListener(listener)
            _server.value = s
        }
    }

    /** Asks a running server to introduce itself; starts one through Layer if there's none. */
    suspend fun connect(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        if (_server.value != null) return@withContext true
        if (poke() && arrived(3_000)) return@withContext true
        LayerShell.start(ctx) && arrived(8_000)
    }

    private fun poke() = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", HelmServer.PORT), 500) }
    }.isSuccess

    private suspend fun arrived(ms: Long) = withTimeoutOrNull(ms) { server.first { it != null } } != null
}

/** Where [HelmServer] hands over its binder. Only the shell user may call it. */
class ServerProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        if (uid != 2000 && uid != 0) throw SecurityException("shell only")
        when (method) {
            "server" -> extras?.getBinder("server")?.let(Phone::attach)
            // Starts a chat, or adds to one, as if the owner had typed it (tools/helm-chats ask).
            "ask" -> if (!arg.isNullOrBlank()) return Bundle().apply { putString("chat", context!!.agent.send(extras?.getString("chat"), arg, how = extras?.getString("how")?.let(How::valueOf) ?: How.NEXT)) }
            "guest" -> return Bundle().apply {
                val a = JSONObject(String(Base64.decode(arg, Base64.DEFAULT)))
                val agent = context!!.agent
                val r = runCatching {
                    runBlocking(Dispatchers.IO) {
                        when (a.getString("do")) {
                            "admit" -> agent.admit(a.getString("text"), a.getString("name"), Tools.Group.entries.filter { it.name in a.optString("off").split(',') }.toSet())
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
     * /pictures/<id> is what it looked at.
     */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val uid = Binder.getCallingUid()
        if (uid != 2000 && uid != 0) throw SecurityException("shell only")
        if (mode != "r") throw SecurityException("read only")
        val chats = context!!.agent.chats
        val path = uri.pathSegments
        val id = path.getOrNull(1)?.takeIf { it.matches(Regex("[A-Za-z0-9.-]+")) }
        val file = when {
            path == listOf("chats") -> null
            path.size == 2 && path[0] == "chats" && id != null -> chats.file(id)
            path.size == 2 && path[0] == "pictures" && id != null -> chats.pictureFile(id)
            else -> throw FileNotFoundException(uri.toString())
        }
        if (file != null) return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val list = chats.all().joinToString("") { "${it.id}\t${it.updatedAt}\t${it.entries.size}\t${it.title}\n" }
        val pipe = ParcelFileDescriptor.createPipe()
        thread { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(list.toByteArray()) } }
        return pipe[0]
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
