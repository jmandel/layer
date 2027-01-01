package dev.mandel.layer.helm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.database.ContentObserver
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.linux.ILayerLinux
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal fun linuxPath(raw: String): String {
    val path = raw.trim()
    require(path.isNotEmpty() && !path.startsWith('/') && !path.endsWith('/') && path.none { it.isISOControl() }) {
        "Expected a workspace-relative file path"
    }
    val parts = mutableListOf<String>()
    for (part in path.split('/')) when (part) {
        "", "." -> continue
        ".." -> {
            require(parts.isNotEmpty()) { "Path escapes the workspace" }
            parts.removeAt(parts.lastIndex)
        }
        else -> parts.add(part)
    }
    require(parts.isNotEmpty()) { "Expected a workspace-relative file path" }
    return parts.joinToString("/")
}

internal fun linuxEdit(text: String, old: String, replacement: String, replaceAll: Boolean = false): String {
    require(old.isNotEmpty()) { "oldText must be non-empty" }
    val start = text.indexOf(old)
    require(start >= 0) { "oldText was not found" }
    if (replaceAll) return text.replace(old, replacement)
    require(text.indexOf(old, start + 1) < 0) { "oldText matches more than once" }
    return text.replaceRange(start, start + old.length, replacement)
}

/** The phone's Linux, which Layer keeps. Each root chat shares its folder with its children. */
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

    enum class VmState { Unknown, Off, On }
    private val guestState = MutableStateFlow(VmState.Unknown)
    val vm = guestState.asStateFlow()

    enum class State { NONE, NOT_ALLOWED, SETTING_UP, READY }

    private val status = MutableStateFlow(State.NONE)
    val state = status.asStateFlow()
    val ready get() = state.value == State.READY

    private val refreshLock = Mutex()
    internal val previews = LinuxPortManager(File(app.noBackupFilesDir, "linux-previews.json"), dialGuest = { port ->
        runBlocking { connectPreview(port) }
    })

    // Only register when previews are requested. Helm can also run without Layer installed.
    private var observing = false
    internal suspend fun refreshPreviewAccess(scope: CoroutineScope): String? {
        lock.withLock {
            if (!observing) {
                val uri = Uri.parse("content://dev.mandel.layer.linux/previews")
                app.contentResolver.registerContentObserver(uri, false, object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) {
                        updateState(State.NONE)
                        scope.launch { checkGuest() }
                    }
                })
                observing = true
            }
        }
        return checkGuest()
    }

    private fun updateState(next: State) {
        synchronized(previews) {
            status.value = next
            if (next != State.READY) guestState.value = VmState.Unknown
            if (next == State.NOT_ALLOWED) previews.closeAll()
        }
    }

    private suspend fun connectPreview(port: Int): ParcelFileDescriptor? = withContext(Dispatchers.IO) {
        // A browser request can be the first activity after Layer restarts.
        if (checkGuest() == null) return@withContext null
        try {
            service?.connect(port)
        } catch (_: SecurityException) {
            updateState(State.NOT_ALLOWED)
            null
        } catch (_: Exception) {
            updateState(State.NONE)
            null
        }
    }

    // Never start a stopped VM just to check a link. Unknown status is transient.
    private suspend fun checkGuest(): String? = refreshLock.withLock {
        val state = try {
            ask { it.state() }
        } catch (_: SecurityException) {
            ILayerLinux.NOT_ALLOWED
        } catch (_: Exception) {
            null
        }
        updateState(when (state) {
            ILayerLinux.READY -> State.READY
            ILayerLinux.SETTING_UP -> State.SETTING_UP
            ILayerLinux.NOT_ALLOWED -> State.NOT_ALLOWED
            else -> State.NONE
        })
        if (!ready) return@withLock null
        val guest = runCatching { JSONObject(ask { it.status() }) }.getOrNull()
        val running = guest?.opt("running")
        synchronized(previews) {
            if (!ready) return@withLock null
            guestState.value = when (running) {
                true -> VmState.On
                false -> VmState.Off
                else -> VmState.Unknown
            }
        }
        val bootId = when (running) {
            true -> guest.optString("bootId").takeIf { it.isNotBlank() && it != "null" } ?: return@withLock null
            false -> null
            else -> return@withLock null
        }
        try {
            previews.restore(bootId)
            bootId
        } catch (_: IOException) {
            // A failed local bind can be retried on the next refresh.
            null
        }
    }

    suspend fun probe() { checkGuest() }

    suspend fun refresh() {
        checkGuest()
        // Its first start puts the tools in. Any command begins that.
        if (state.value == State.SETTING_UP) runCatching { run("setup", "true", 1).close() }
    }

    private suspend fun connect(): ILayerLinux = lock.withLock {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        bound?.let { runCatching { app.unbindService(it) } }
        val got = CompletableDeferred<ILayerLinux?>()
        val c = object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName?, b: IBinder?) { service = ILayerLinux.Stub.asInterface(b); got.complete(service) }
            override fun onServiceDisconnected(n: ComponentName?) {
                service = null
                updateState(State.NONE)
            }
            override fun onBindingDied(n: ComponentName?) = onServiceDisconnected(n)
            override fun onNullBinding(n: ComponentName?) { got.complete(null) }
        }
        bound = c
        val ok = runCatching { app.bindService(Intent().setClassName(LayerClient.LAYER_PACKAGE, "dev.mandel.layer.linux.LinuxService"), c, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        (if (ok) withTimeoutOrNull(5_000) { got.await() } else null) ?: throw IOException("Layer doesn't offer Linux")
    }

    private suspend fun <T> ask(f: (ILayerLinux) -> T): T = withContext(Dispatchers.IO) { f(connect()) }

    suspend fun run(id: String, script: String, seconds: Int, folder: String = id): ParcelFileDescriptor =
        ask { mark(folder); it.run(folder, id, script, seconds) }
    internal suspend fun observationPipe(chat: String, script: String, seconds: Int = 5) =
        // Layer creates the working directory for commands. Start at /work so a
        // stat of a missing chat folder has no side effects.
        ask { it.run("", "live-$chat", script, seconds) }

    internal suspend fun startTask(task: LinuxTask, command: String) = ask {
        mark(task.chatId)
        it.startTask(task.chatId, task.id, command, ((task.deadline - task.started) / 1000).toInt())
    }
    internal suspend fun taskResults() = JSONObject(ask { it.listTasks() })
    internal suspend fun stopTask(id: String) = ask { it.stopTask(id) }
    internal suspend fun ackTask(id: String) = ask { it.ackTask(id) }

    internal suspend fun taskTail(task: LinuxTask) = withContext(Dispatchers.IO) {
        val path = quoted("/work/${task.chatId}/${task.log}")
        val pipe = observationPipe(task.chatId, "tail -c 4096 -- $path")
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use {
            cleanTaskOutput(it.readNBytes(8192).decodeToString().substringBeforeLast('\u001e'))
        }
    }

    suspend fun stop(chat: String) { runCatching { if (service != null) ask { it.stop(chat) } } }

    /** Stops every running or background Linux process in [folder]'s workspace cgroup without booting a stopped VM. */
    suspend fun stopWorkspace(folder: String) { runCatching { ask { it.stop("workspace:$folder") } } }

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

    internal suspend fun textFile(id: String, folder: String, op: String, args: JSONObject): String {
        val path = linuxPath(args.text("path"))
        fun string(key: String) = args.opt(key) as? String ?: error("Expected a string for $key")
        if (op == "linuxRead") {
            val max = if (args.has("maxBytes")) args.opt("maxBytes") as? Number else 256 * 1024
            require(max != null && max.toDouble() == max.toInt().toDouble() && max.toInt() in 1..512 * 1024) {
                "maxBytes must be an integer from 1 to 524288"
            }
            // Quote file contents so a literal "error: " prefix survives the JS bridge.
            return JSONObject.quote(readText(folder, path, max.toInt()))
        }
        val limit = 2 * 1024 * 1024
        val text = when (op) {
            "linuxWrite" -> string("text")
            "linuxEdit" -> linuxEdit(readText(folder, path, limit), string("oldText"), string("newText"), args.optBoolean("replaceAll", false))
            else -> error("Unknown Linux file operation")
        }
        val bytes = text.toByteArray()
        require(bytes.size <= limit) { "File exceeds 2 MiB" }
        val stage = File(File(path).parentFile, ".helm-${newId()}").path
        putBytes(folder, stage, bytes, app.cacheDir)
        val tmp = quoted(stage)
        check(quietly("mv -fT -- $tmp ${quoted(path)} || { rm -f -- $tmp; exit 1; }", folder, id)) {
            "Could not replace $path"
        }
        return JSONObject().put("path", path).put("bytes", bytes.size).toString()
    }

    /** Reads a UTF-8 text file from [folder] into Helm (capped at [maxBytes]). */
    suspend fun readText(folder: String, rawPath: String, maxBytes: Int): String = withContext(Dispatchers.IO) {
        val normalized = linuxPath(rawPath)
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

    suspend fun pin(id: String, folder: String, file: File, path: String) {
        check(quietly("rm -f " + quoted(path), folder, id))
        put(folder, file, path)
        check(quietly("chmod 400 " + quoted(path), folder, id))
    }

    suspend fun reset(): String = runCatching { previews.closeAll(); ask { it.reset() } }.getOrElse { it.message ?: "Layer didn't answer" }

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

    private suspend fun quietly(script: String, folder: String = "", id: String = folder) =
        runCatching {
            ParcelFileDescriptor.AutoCloseInputStream(ask { it.run(folder, id, script, 60) }).use {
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

internal data class LinuxDirEntry(val path: String, val directory: Boolean, val size: Long, val mtimeMs: Long) {
    val name get() = path.substringAfterLast('/')
}

internal data class LinuxDirListing(
    val entries: List<LinuxDirEntry> = emptyList(),
    val hiddenCount: Int = 0,
    val truncated: Boolean = false,
    val unavailableReason: String? = null,
)

private val generatedDirs = setOf("__pycache__", "node_modules", "venv", "env")
private val generatedSuffixes = listOf(".egg-info", ".pyc", ".pyo", ".tmp", ".swp", "~")

private fun LinuxDirEntry.hidden() = name.startsWith('.') || name in generatedDirs ||
    generatedSuffixes.any { name.endsWith(it) } || (directory && path == "in")

internal fun parseLinuxDirectory(output: String, relativeDir: String, includeHidden: Boolean, truncated: Boolean = false): LinuxDirListing {
    val fields = output.split('\u0000').dropLast(1)
    val entries = mutableListOf<LinuxDirEntry>()
    var hidden = 0
    for (i in 0 until fields.size - 3 step 4) {
        val kind = fields[i]
        if (kind != "d" && kind != "f") continue
        val size = fields[i + 1].toLongOrNull()?.takeIf { it >= 0 } ?: continue
        val time = fields[i + 2].toDoubleOrNull()?.takeIf { it.isFinite() } ?: continue
        val name = fields[i + 3]
        if (name.isEmpty() || name == "." || name == ".." || '/' in name) continue
        val path = if (relativeDir.isEmpty()) name else "$relativeDir/$name"
        val entry = LinuxDirEntry(path, kind == "d", size, (time * 1000).toLong())
        if (entry.hidden()) {
            hidden++
            if (!includeHidden) continue
        }
        entries.add(entry)
    }
    return LinuxDirListing(entries.sortedWith(compareBy({ !it.directory }, { it.name })), hidden,
        truncated || fields.size % 4 != 0 || output.isNotEmpty() && !output.endsWith('\u0000'))
}

// Resolve every component relative to an open descriptor, including when a row has been
// replaced since listing. find -P alone would still follow links in ancestor components.
private const val BROWSER = """
import os, sys, stat, struct, shutil
folder, path, mode = sys.argv[1:]
parts = path.split('/') if path else []
flags = os.O_RDONLY | os.O_NOFOLLOW
fd = os.open('/work', flags | os.O_DIRECTORY)
for part in [folder] + (parts if mode == 'list' else parts[:-1]):
    child = os.open(part, flags | os.O_DIRECTORY, dir_fd=fd)
    os.close(fd)
    fd = child
if mode == 'list':
    os.fchdir(fd)
    os.environ['LC_ALL'] = 'C'
    os.execl('/usr/bin/find', 'find', '-P', '.', '-mindepth', '1', '-maxdepth', '1',
             '(', '-type', 'd', '-o', '-type', 'f', ')', '-printf', r'%y\0%s\0%T@\0%f\0')
f = os.open(parts[-1], flags | os.O_NONBLOCK, dir_fd=fd)
info = os.fstat(f)
if not stat.S_ISREG(info.st_mode): sys.exit(1)
sys.stdout.buffer.write(struct.pack('>q', info.st_size))
if info.st_size <= 64 * 1024 * 1024:
    with os.fdopen(f, 'rb') as src:
        shutil.copyfileobj(src, sys.stdout.buffer)
"""

private fun browserScript(chatId: String, path: String, mode: String): String {
    require('/' !in watchPath(chatId))
    require(path.isEmpty() || path.split('/').none { it.isEmpty() || it == "." || it == ".." || '\u0000' in it })
    return "/usr/bin/python3 -I -S -c " + listOf(BROWSER, chatId, path, mode).joinToString(" ", transform = ::quoted)
}

internal suspend fun Linux.listDirectory(
    chatId: String, relativeDir: String = "", includeHidden: Boolean = false,
): LinuxDirListing = withContext(Dispatchers.IO) {
    if (!ready) return@withContext LinuxDirListing(unavailableReason = "Linux isn’t ready")
    if (!used(chatId)) return@withContext LinuxDirListing(unavailableReason = "No Linux folder for this chat yet")
    try {
        val script = browserScript(chatId, relativeDir, "list")
        val limit = 256 * 1024
        val data = ParcelFileDescriptor.AutoCloseInputStream(observationPipe(chatId, script)).use { it.readNBytes(limit + 1) }
        val truncated = data.size > limit
        val output = data.decodeToString()
        check(truncated || output.endsWith("\u001e0"))
        parseLinuxDirectory(output.removeSuffix("\u001e0"), relativeDir, includeHidden, truncated)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        LinuxDirListing(unavailableReason = "Couldn’t read this folder")
    }
}

internal suspend fun Linux.copyBrowserFile(chatId: String, path: String, target: File) {
    require(path.isNotEmpty())
    val pipe = observationPipe(chatId, browserScript(chatId, path, "read"), 120)
    java.io.DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipe).buffered()).use { input ->
        val size = input.readLong()
        require(size in 0..(64L shl 20)) { "File unavailable or larger than 64 MiB" }
        target.outputStream().use { out ->
            val buffer = ByteArray(65536)
            var remaining = size
            while (remaining > 0) {
                val count = minOf(remaining, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, count)
                out.write(buffer, 0, count)
                remaining -= count
            }
        }
        check(input.readNBytes(3).decodeToString() == "\u001e0") { "Incomplete file transfer" }
    }
}
