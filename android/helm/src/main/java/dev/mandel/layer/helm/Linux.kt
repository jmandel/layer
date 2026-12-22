package dev.mandel.layer.helm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.linux.ILayerLinux
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException

/** The phone's Linux, which Layer keeps. Each chat has a fork of its own, named after it. */
class Linux(ctx: Context) {
    private val app = ctx.applicationContext
    private val lock = Mutex()
    @Volatile private var service: ILayerLinux? = null
    @Volatile private var bound: ServiceConnection? = null

    /** Whether there's a Linux to offer. */
    val ready = MutableStateFlow(false)

    suspend fun refresh() {
        ready.value = runCatching { connect().state() == ILayerLinux.READY }.getOrDefault(false)
    }

    private suspend fun connect(): ILayerLinux = lock.withLock {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        bound?.let { runCatching { app.unbindService(it) } }
        val got = CompletableDeferred<ILayerLinux?>()
        val c = object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName?, b: IBinder?) { service = ILayerLinux.Stub.asInterface(b); got.complete(service) }
            override fun onServiceDisconnected(n: ComponentName?) { service = null }
            override fun onNullBinding(n: ComponentName?) { got.complete(null) }
        }
        bound = c
        val ok = runCatching { app.bindService(Intent().setClassName(LayerClient.LAYER_PACKAGE, "dev.mandel.layer.linux.LinuxService"), c, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        (if (ok) withTimeoutOrNull(5_000) { got.await() } else null) ?: throw IOException("Layer doesn't offer Linux")
    }

    private suspend fun <T> ask(f: (ILayerLinux) -> T): T = withContext(Dispatchers.IO) { f(connect()) }

    suspend fun run(chat: String, script: String, seconds: Int): ParcelFileDescriptor = ask { it.run(chat, chat, script, seconds) }
    suspend fun stop(chat: String) { runCatching { if (service != null) ask { it.stop(chat) } } }

    suspend fun put(chat: String, from: File, path: String) {
        val r = ask { s -> ParcelFileDescriptor.open(from, ParcelFileDescriptor.MODE_READ_ONLY).use { s.put(chat, path, it, from.length()) } }
        if (r.isNotEmpty()) throw IOException(r)
    }

    suspend fun put(chat: String, from: ParcelFileDescriptor, size: Long, path: String) {
        val r = from.use { fd -> ask { it.put(chat, path, fd, size) } }
        if (r.isNotEmpty()) throw IOException(r)
    }

    suspend fun get(chat: String, path: String): ParcelFileDescriptor = ask { it.get(chat, path) } ?: throw IOException("there's no $path in Linux")

    /** Makes what this chat installed part of every later chat's Linux. */
    suspend fun keep(chat: String) = ask { it.save(chat) }

    /** Only when Linux is there: a chat that never used it shouldn't start it. */
    suspend fun copy(chat: String, to: String) { runCatching { ask { it.copy(chat, to) } } }
    suspend fun drop(chat: String) { runCatching { ask { it.drop(chat) } } }
}
