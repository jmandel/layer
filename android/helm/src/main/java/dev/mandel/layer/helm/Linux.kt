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

/** The phone's Linux, which Layer keeps. Every chat works in the same one, in a folder of its own. */
class Linux(ctx: Context) {
    private val app = ctx.applicationContext
    private val lock = Mutex()
    // The history only sees "js", including calls made through helpers and copy().
    private val folders = app.getSharedPreferences("linux-folders", Context.MODE_PRIVATE)
    private fun mark(chat: String) {
        if (chat != "setup" && !used(chat)) folders.edit().putBoolean(chat, true).apply()
    }
    fun used(chat: String) = folders.getBoolean(chat, false)
    @Volatile private var service: ILayerLinux? = null
    @Volatile private var bound: ServiceConnection? = null

    enum class State { NONE, NOT_ALLOWED, SETTING_UP, READY }

    val state = MutableStateFlow(State.NONE)
    val ready get() = state.value == State.READY

    suspend fun refresh() {
        state.value = when (runCatching { ask { it.state() } }.getOrNull()) {
            ILayerLinux.READY -> State.READY
            ILayerLinux.SETTING_UP -> State.SETTING_UP
            ILayerLinux.NOT_ALLOWED -> State.NOT_ALLOWED
            else -> State.NONE
        }
        // Its first start puts the tools in. Any command begins that.
        if (state.value == State.SETTING_UP) runCatching { run("setup", "true", 1).close() }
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

    suspend fun run(chat: String, script: String, seconds: Int): ParcelFileDescriptor = ask { mark(chat); it.run(chat, chat, script, seconds) }
    suspend fun stop(chat: String) { runCatching { if (service != null) ask { it.stop(chat) } } }

    /** [path] as given, or in the chat's folder. */
    private fun at(chat: String, path: String) = if (path.startsWith("/")) path else "/work/$chat/$path"

    suspend fun put(chat: String, from: File, path: String) = put(chat, ParcelFileDescriptor.open(from, ParcelFileDescriptor.MODE_READ_ONLY), from.length(), path)

    suspend fun put(chat: String, from: ParcelFileDescriptor, size: Long, path: String) {
        val r = from.use { fd -> ask { mark(chat); it.put(at(chat, path), fd, size) } }
        if (r.isNotEmpty()) throw IOException(r)
    }

    suspend fun <T> preview(chat: String, path: String, cache: File, render: (File) -> T): T = withContext(Dispatchers.IO) {
        require(path.isNotBlank()) { "Use linux:path" }
        val file = File.createTempFile("look", null, cache)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(get(chat, path)).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            render(file)
        } finally {
            file.delete()
        }
    }

    suspend fun get(chat: String, path: String): ParcelFileDescriptor = ask { mark(chat); it.get(at(chat, path)) } ?: throw IOException("there's no $path in Linux")

    suspend fun pin(chat: String, file: File, path: String) {
        check(quietly("rm -f " + quoted(path),chat))
        put(chat,file,path)
        check(quietly("chmod 400 " + quoted(path),chat))
    }

    suspend fun reset(): String = runCatching { ask { it.reset() } }.getOrElse { it.message ?: "Layer didn't answer" }

    /** A chat's folder goes with it, and a chat branched off gets a copy. */
    suspend fun drop(chat: String) {
        if (quietly("rm -rf /work/${quoted(chat)}")) folders.edit().remove(chat).apply()
    }

    suspend fun copy(chat: String, to: String) {
        mark(to)
        quietly("cp -a /work/${quoted(chat)}/. .", to)
    }

    private suspend fun quietly(script: String, folder: String = "") =
        runCatching {
            ParcelFileDescriptor.AutoCloseInputStream(ask { it.run(folder, folder, script, 60) }).use {
                String(it.readBytes()).substringAfter('\u001e', "").trim() == "0"
            }
        }.getOrDefault(false)
}

/** The service appends a record separator and exit status after combined stdout and stderr. */
internal fun linuxResult(all: String, seconds: Int): String {
    val text = all.substringBeforeLast('\u001e').trim()
    return when (val code = all.substringAfterLast('\u001e', "").trim().toIntOrNull()) {
        0 -> text
        null -> "error: stopped after $seconds s, still running.\n$text"
        else -> "error: Linux command failed (exit $code)\n$text".trimEnd()
    }
}
