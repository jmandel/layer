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

    suspend fun run(id: String, script: String, seconds: Int, folder: String = id): ParcelFileDescriptor =
        ask { mark(folder); it.run(id, folder, script, seconds) }
    internal suspend fun observationPipe(chat: String, script: String) =
        // Layer creates the working directory for commands. Start at /work so a
        // stat of a missing chat folder has no side effects.
        ask { it.run("", "live-$chat", script, 5) }

    suspend fun stop(chat: String) { runCatching { if (service != null) ask { it.stop(chat) } } }

    /** [path] as given, or in the chat's folder. */
    private fun at(folder: String, path: String) = if (path.startsWith("/")) path else "/work/$folder/$path"

    suspend fun put(chat: String, from: File, path: String) = put(chat, ParcelFileDescriptor.open(from, ParcelFileDescriptor.MODE_READ_ONLY), from.length(), path)

    suspend fun put(chat: String, from: ParcelFileDescriptor, size: Long, path: String) {
        val r = from.use { fd -> ask { mark(chat); it.put(at(chat, path), fd, size) } }
        if (r.isNotEmpty()) throw IOException(r)
    }

    suspend fun putBytes(folder: String, path: String, bytes: ByteArray, cache: File) {
        val tmp = File.createTempFile("lput", null, cache)
        try {
            tmp.writeBytes(bytes)
            put(folder, tmp, path)
        } finally {
            tmp.delete()
        }
    }

    /** Reads a UTF-8 text file from [folder] into Helm (capped at [maxBytes]). */
    suspend fun readText(folder: String, rawPath: String, maxBytes: Int): String = withContext(Dispatchers.IO) {
        val clean = rawPath.trim()
        require(clean.isNotEmpty() && !clean.startsWith("/")) { "Use a path relative to routine.dir" }
        val normalized = RoutineWorkspace.normalizePath(clean)
        ParcelFileDescriptor.AutoCloseInputStream(get(folder, normalized)).use { input ->
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
                require(total <= maxBytes) { "File exceeds ${requestSize(maxBytes)}" }
                buf.write(chunk, 0, n)
            }
            buf.toString(Charsets.UTF_8.name())
        }
    }

    private val syncedRevisions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Lazily projects canonical workspace files into /work/<folder>/src/ using a revision marker. */
    internal suspend fun syncWorkspaceSrc(folder: String, revision: Long, files: List<RoutineFile>, cache: File) {
        val dir = "/work/$folder"
        val check = runOutput(folder, "cat ${quoted("$dir/src/.helm-rev")} 2>/dev/null || true", 15).trim()
        if (check == revision.toString() && syncedRevisions[folder] == revision) return
        if (check == revision.toString()) {
            syncedRevisions[folder] = revision
            return
        }
        val stage = "$dir/.src-next"
        val parents = files.mapNotNull { f -> f.path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() } }.distinct()
        val mkdirs = buildString {
            append("rm -rf ${quoted(stage)} && mkdir -p ${quoted(stage)}")
            for (p in parents) append(" ${quoted("$stage/$p")}")
        }
        check(quietly(mkdirs, folder)) { "Could not prepare routine Linux workspace" }
        for (f in files) {
            putBytes(folder, "$stage/${f.path}", f.body.toByteArray(Charsets.UTF_8), cache)
        }
        putBytes(folder, "$stage/.helm-rev", revision.toString().toByteArray(Charsets.UTF_8), cache)
        val swap = "rm -rf ${quoted("$dir/src")} && mv ${quoted(stage)} ${quoted("$dir/src")}"
        check(quietly(swap, folder)) { "Could not publish routine Linux workspace" }
        syncedRevisions[folder] = revision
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
    suspend fun drop(folder: String): Boolean {
        val ok = quietly("rm -rf /work/${quoted(folder)}")
        if (ok) {
            folders.edit().remove(folder).apply()
            syncedRevisions.remove(folder)
        }
        return ok
    }

    suspend fun copy(chat: String, to: String) {
        mark(to)
        quietly("cp -a /work/${quoted(chat)}/. .", to)
    }

    private suspend fun runOutput(folder: String, script: String, seconds: Int): String =
        runCatching {
            ParcelFileDescriptor.AutoCloseInputStream(ask { it.run(folder, folder, script, seconds) }).use {
                String(it.readBytes()).substringBefore('\u001e')
            }
        }.getOrDefault("")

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

data class ChatLinuxFile(val path: String, val size: Long, val mtimeMs: Long)

internal suspend fun Linux.chatFiles(chatId: String): List<ChatLinuxFile> = withContext(Dispatchers.IO) {
    if (!ready || !used(chatId)) return@withContext emptyList()
    require('/' !in watchPath(chatId))
    // No symlink traversal. NUL framing preserves spaces and tabs in filenames.
    val script = "LC_ALL=C find -P ${quoted("/work/$chatId")} -type f -printf '%s\\0%T@\\0%P\\0' 2>/dev/null | head -c 131072"
    val output = ParcelFileDescriptor.AutoCloseInputStream(observationPipe(chatId, script)).use {
        it.readNBytes(131104).decodeToString()
    }
    val fields = output.substringBeforeLast('\u001e').split('\u0000').dropLast(1)
    fields.chunked(3).mapNotNull { row ->
        if (row.size != 3) return@mapNotNull null
        val size = row[0].toLongOrNull() ?: return@mapNotNull null
        val seconds = row[1].toDoubleOrNull() ?: return@mapNotNull null
        ChatLinuxFile(row[2], size, (seconds * 1000).toLong())
    }.sortedBy { it.path }
}
