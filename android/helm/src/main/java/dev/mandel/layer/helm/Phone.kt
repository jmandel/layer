package dev.mandel.layer.helm

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import dev.mandel.layer.helm.server.HelmServer
import dev.mandel.layer.helm.server.IHelmListener
import dev.mandel.layer.helm.server.IHelmServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket

/** The connection to [HelmServer], which does the things only the shell user may. */
object Phone {
    private val _server = MutableStateFlow<IHelmServer?>(null)
    val server: StateFlow<IHelmServer?> = _server.asStateFlow()

    /** Screens the owner opened themselves; the UI shows them expanded. */
    val openedByOwner = MutableStateFlow<Int?>(null)

    private val listener = object : IHelmListener.Stub() {
        override fun onOpenedByOwner(screen: Int) { openedByOwner.value = screen }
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
        if (method == "server") extras?.getBinder("server")?.let(Phone::attach)
        return null
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
