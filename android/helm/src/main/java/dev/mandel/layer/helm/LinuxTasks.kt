package dev.mandel.layer.helm

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal data class LinuxTask(
    val id: String, val chatId: String, val title: String, val started: Long, val deadline: Long,
    val state: String = "running", val exitCode: Int? = null, val elapsedMs: Long? = null,
    val off: Set<Tools.Group> = emptySet(), val privateData: Boolean = false,
) {
    val active get() = state == "running"
    val log get() = ".tasks/$id.log"
    fun json() = JSONObject().put("id", id).put("title", title).put("state", state).put("log", log)
        .put("deadline", deadline).put("exitCode", exitCode).put("elapsedMs", elapsedMs)

    fun persist() = json().put("started", started).put("off", off.joinToString(",")).put("privateData", privateData)

    fun finished(result: JSONObject, now: Long, stopped: Boolean) = copy(
        state = if (stopped) "stopped" else result.getString("state"),
        exitCode = (result.opt("exitCode") as? Number)?.toInt(),
        elapsedMs = result.optLong("elapsedMs", (now - started).coerceAtLeast(0)),
    )

    fun observation(output: String): String {
        val value = json().put("status", state).put("exitCode", exitCode ?: JSONObject.NULL)
        var tail = cleanTaskOutput(output).takeLast(2048).dropWhile(Char::isLowSurrogate)
        while (true) {
            val encoded = value.put("tail", tail).toString()
            val excess = maxOf(encoded.toByteArray().size - 4096, tail.toByteArray().size - 2048)
            if (excess <= 0) return encoded
            check(tail.isNotEmpty())
            tail = tail.drop(maxOf(1, excess / 4)).dropWhile(Char::isLowSurrogate)
        }
    }

    companion object {
        fun decode(chat: String, o: JSONObject) = LinuxTask(o.getString("id"), chat, o.getString("title"),
            o.getLong("started"), o.getLong("deadline"), o.getString("state"),
            (o.opt("exitCode") as? Number)?.toInt(), (o.opt("elapsedMs") as? Number)?.toLong(),
            o.getString("off").split(',').filter(String::isNotEmpty).map { Tools.Group.valueOf(it) }.toSet(),
            o.getBoolean("privateData"))
    }
}

private val ansi = Regex("""(?:\x1B\]|\x9D).*?(?:\x07|\x1B\\|\x9C)|(?:\x1B\[|\x9B)[0-?]*[ -/]*[@-~]|\x1B[ -/]*[@-~]""",
    RegexOption.DOT_MATCHES_ALL)

internal fun cleanTaskOutput(text: String) = text.replace(ansi, "").filter { it == '\n' || !it.isISOControl() }

internal fun checkTaskLimit(tasks: List<LinuxTask>, chat: String) {
    check(tasks.count { it.active && it.chatId == chat } < 3) { "At most 3 active tasks per chat" }
    check(tasks.count { it.active } < 8) { "At most 8 active tasks overall" }
}

internal fun taskRequest(chat: String, args: JSONObject, limits: Restrictions, now: Long): LinuxTask {
    args.only("command", "title", "seconds")
    val cmd = args.opt("command") as? String
    require(!cmd.isNullOrBlank() && '\u0000' !in cmd && cmd.toByteArray().size <= 128 * 1024) { "Expected a bash command up to 128 KiB" }
    val title = (args.opt("title") as? String)?.trim()
    require(!title.isNullOrEmpty() && title.length <= 100 && title.none { it.isISOControl() }) { "Provide a short task title (1–100 characters)" }
    val seconds = if (args.has("seconds")) args.number("seconds", 1, 21600) else 3600L
    return LinuxTask("t-" + newId(), chat, title, now, now + seconds * 1000, off = limits.off, privateData = limits.privateData)
}

internal fun taskId(args: JSONObject): String {
    args.only("id")
    return (args.opt("id") as? String)?.takeIf { it.matches(Regex("t-[a-zA-Z0-9_-]{1,98}")) }
        ?: error("Expected a task id")
}

internal class LinuxTasks(
    private val app: Context, private val scope: CoroutineScope, private val linux: Linux,
    private val watches: WatchManager,
) {
    private val db get() = app.jobs.watchStore
    private val lock = Mutex()
    private val current = MutableStateFlow<List<LinuxTask>>(emptyList())
    val all = current.asStateFlow()
    private val leases = mutableMapOf<String, Job>()

    private fun publish() {
        val tasks = db.tasks()
        current.value = tasks
        val live = tasks.filter { it.active }
        leases.keys.retainAll(live.map { it.id }.toSet())
        for (task in live) leases.getOrPut(task.id) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val ms = (task.deadline - System.currentTimeMillis()).coerceIn(1L, 21600000L)
                val wake = app.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "helm:task/${task.id}")
                wake.setReferenceCounted(false)
                val ended = try {
                    wake.acquire(ms)
                    withTimeoutOrNull(ms) { all.first { list -> list.none { it.id == task.id && it.active } } }
                } finally {
                    if (wake.isHeld) wake.release()
                }
                // One deadline fallback for a missed broadcast, never a status loop.
                if (ended == null) {
                    delay(5000)
                    if (all.value.any { it.id == task.id && it.active }) reconcile()
                }
            }
        }
    }

    suspend fun start(task: LinuxTask, cmd: String, register: (() -> Unit) -> Unit) = lock.withLock {
        currentCoroutineContext().ensureActive()
        register { db.beginTask(task) }
        withContext(NonCancellable) {
            try {
                val reply = try {
                    JSONObject(linux.startTask(task, cmd))
                } catch (e: Exception) {
                    db.removeTask(task.id)
                    throw e
                }
                // VM startup and attachment projection precede the guest's limit.
                val started = reply.getLong("started")
                val running = task.copy(started = started, deadline = started + (task.deadline - task.started))
                db.confirmTask(running)
                running.json().toString()
            } finally { publish() }
        }
    }

    fun list(chat: String) = JSONArray(all.value.filter { it.chatId == chat }.map { it.json() }).toString()

    suspend fun stop(chat: String, id: String): Boolean = lock.withLock {
        val task = current.value.find { it.chatId == chat && it.id == id && it.active } ?: return@withLock false
        withContext(NonCancellable) {
            linux.stopTask(id)
            db.finishTask(task, JSONObject(), stopped = true)
            publish()
            true
        }
    }

    // Remove the subscription synchronously, even if a launch is still in Binder.
    fun clear(chat: String) {
        val ids = db.clearTasks(chat)
        scope.launch {
            lock.withLock {
                publish()
                ids.forEach { runCatching { linux.stopTask(it) }.onFailure(app.jobs::failed) }
            }
        }
    }

    suspend fun reconcile(recover: Boolean = false) = lock.withLock {
        val tasks = db.tasks()
        if (recover) {
            publish()
            if (tasks.none { it.active }) return@withLock
        }
        val rows = runCatching { linux.taskResults() }.getOrElse {
            // A server death can race the helper reconnect. Retry the failed
            // read once before reporting that the outcome is unavailable.
            delay(1000)
            runCatching { linux.taskResults() }.getOrElse { failure ->
                app.jobs.failed(failure)
                if (tasks.none { it.active && it.deadline <= System.currentTimeMillis() }) return@withLock
                null
            }
        }
        val changed = mutableSetOf<String>()
        for (task in tasks.filter { it.active }) {
            if (rows == null && task.deadline > System.currentTimeMillis()) continue
            val result = rows?.optJSONObject(task.id) ?: JSONObject().put("state", "lost")
            if (result.optString("state") == "running") continue
            if (db.finishTask(task, result, stopped = result.optString("state") == "stopped")) changed += task.chatId
        }
        publish()
        if (recover && current.value.any { it.active } && !RunService.running) RunService.start(app)
        changed.forEach(watches::taskReady)
        if (rows == null) return@withLock
        for (id in rows.keys()) if (rows.getJSONObject(id).optString("state") != "running")
            runCatching { linux.ackTask(id) }.onFailure(app.jobs::failed)
    }
}
