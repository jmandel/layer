package dev.mandel.layer.helm

import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.util.AtomicFile
import dev.mandel.layer.helm.server.IHelmServer
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.json.JSONTokener

internal class LiveWatchManager(
    private val app: Context, private val scope: CoroutineScope, private val worker: Worker,
    private val store: Store, private val eligible: (String) -> Boolean,
    private val connected: (IHelmServer) -> Boolean = { Phone.server.value === it },
    private val running: () -> Boolean = { RunService.running },
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val fallbackMs: Long = 12_000,
    private val probe: suspend (String, JSONObject) -> String? = { check, sample -> WatchProbe.checkScreen(app, check, sample) },
) {
    private val lock = worker.lock
    private val sessions = ScreenSessions(scope)
    private val views = MutableStateFlow<Map<String, LiveWatchView>>(emptyMap())
    val watches = views.asStateFlow()
    private val marker = AtomicFile(File(app.noBackupFilesDir, "screen-watch"))
    private var active: Watch? = null
    private var cleanup: Job? = null

    private class Watch(
        val session: ScreenSession, val spec: LiveWatchSpec, val pkg: String, val budget: WatchBudget,
        var view: LiveWatchView, val runToken: String, val preview: PreviewAvailability,
    ) {
        val id = session.chat
        val token = view.token
        val installed = CompletableDeferred<Unit>()
        val signals = Channel<Unit>(Channel.CONFLATED)
        var force = false
        var last = ""
        var sampled = 0L
        var loop: Job? = null
        var timer: Job? = null
        var wake: LiveWake? = null
        var provisional = true
    }

    init {
        worker.ready = { event -> active?.wake === event }
        worker.delivered = { event -> stop(event.chatId, event.token) }
        worker.retireWatch = { stop(it) }
        worker.attachScreen = { run ->
            val w = active
            if (w == null || w.id != run.chatId || w.view.expired || !eligible(run.chatId)) run
            else w.session.attach(run, w.pkg, w.view.app, w.preview)
        }
    }

    private fun publish(w: Watch, view: LiveWatchView) {
        w.view = view
        views.value = mapOf(w.id to view)
    }

    // Keep notices outside the branch. Appending a problem would displace an
    // unanswered ask_user receipt or change history during an owner turn.
    private val messages = MutableStateFlow<Map<String, String>>(emptyMap())
    val notices = messages.asStateFlow()

    private fun notice(id: String, message: String) {
        if (store.chat(id) != null) messages.update { it + (id to message) }
    }

    fun dismissNotice(id: String) = messages.update { it - id }


    fun recover(): String? {
        val id = runCatching { JSONObject(marker.readFully().decodeToString()).getString("chatId") }.getOrNull()
        if (id != null) {
            notice(id, "Screen watching ended when Helm restarted. Nothing is being watched now.")
        }
        marker.delete()
        return id
    }

    private fun mark(w: Watch) {
        val out = marker.startWrite()
        try {
            out.write(JSONObject().put("chatId", w.id).put("watchId", w.token)
                .put("startedAt", System.currentTimeMillis()).toString().toByteArray())
            marker.finishWrite(out)
        } catch (e: Exception) {
            marker.failWrite(out)
            throw e
        }
    }

    fun snapshot(server: IHelmServer, display: Int): JSONObject {
        check(display > 0 && connected(server)) { "Open an app on a connected hidden screen first" }
        val sample = JSONObject(server.snapshotScreenText(display))
        check(!sample.has("error") && sample.optString("app").isNotBlank()) { "Screen text unavailable" }
        return sample
    }

    // Called inside the run operation gate. Registration precedes baseline sampling.
    suspend fun start(id: String, server: IHelmServer, args: JSONObject): String {
        val spec = LiveWatchSpec.parse(args)
        val run = requireNotNull(store.run(id))
        val display = requireNotNull(run.screen) { "Open an app first" }
        check(display > 0 && connected(server) && running()) { "Screen service unavailable" }
        val pkg = server.topApp(display)?.takeIf { it.isNotBlank() } ?: error("Unknown foreground app")
        val label = runCatching { Apps.label(app, pkg) }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
        val budget = worker.liveWake(id)?.budget ?: WatchBudget(now())
        val backoff = budget.delayMs(now())
        require(spec.seconds * 1000L >= backoff) { "Rapid wakeups require a timeout of at least ${backoff / 1000} seconds" }
        val token = UUID.randomUUID().toString()
        val (watch, previous) = synchronized(lock) {
            check(active == null) { "Already watching a screen. Stop watching first." }
            check(eligible(id) && worker.working(id) && store.run(id)?.ownership == ScreenOwnership.Helm)
            val session = sessions.promote(run, server)
            session.retain(token)
            store.change(id) { it.copy(sessionId = session.id) }
            Watch(session, spec, pkg, budget, LiveWatchView(id, token, spec.purpose,
                label, display, run.shape,
                minOf(now() + spec.seconds * 1000L, budget.cap)), run.runToken, run.preview).also {
                dismissNotice(id)
                store.watched = id
                active = it
                publish(it, it.view)
            } to cleanup
        }
        try {
            previous?.join()
            synchronized(lock) { check(active === watch) }
            server.startScreenWatch(display, token)
            val sample = snapshot(server, display)
            check(sample.getString("app") == pkg)
            watch.last = sample.toString()
            watch.sampled = now()
            val match = probe(spec.check, sample)
            if (match != null && now() < watch.view.deadline) {
                check(stop(id, token))
                return JSONObject().put("state", "Matched").put("value", JSONTokener(match).nextValue()).toString()
            }
            mark(watch)
            synchronized(lock) {
                val current = store.run(id)
                check(active === watch && current?.runToken == run.runToken && current.ownership == ScreenOwnership.Helm &&
                    eligible(id) && connected(server) && running())
                publish(watch, watch.view.copy(state = WatchState.Armed))
                watch.loop = scope.launch {
                    if (backoff > 0) {
                        delay(backoff)
                        watch.signals.trySend(Unit)
                    }
                    sampleLoop(watch)
                }
                watch.timer = scope.launch {
                    delay(watch.view.deadline - now())
                    complete(watch, "timeout", null)
                    delay(budget.cap - now())
                    expire(watch)
                }
            }
            return JSONObject().put("state", "Armed").put("timeoutSeconds", spec.seconds).toString()
        } catch (e: Throwable) {
            stop(id, token)
            throw e
        } finally {
            watch.installed.complete(Unit)
        }
    }

    fun provisional(id: String) = synchronized(lock) { active?.let { it.id == id && it.provisional } == true }

    fun finishProgram(id: String, success: Boolean) = synchronized(lock) {
        val w = active?.takeIf { it.id == id && it.provisional } ?: return@synchronized
        if (success && store.run(id)?.runToken == w.runToken) {
            worker.yieldWatch(id)
            w.provisional = false
        } else stop(id, w.token)
    }

    private suspend fun sampleLoop(w: Watch) {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            withTimeoutOrNull(fallbackMs) { w.signals.receive() }
            delay(w.sampled + 500 - now())
            val force = synchronized(lock) {
                if (active !== w || w.wake != null) return
                w.signals.tryReceive()
                publish(w, w.view.copy(checking = true))
                w.force.also { w.force = false }
            }
            try {
                w.sampled = now()
                val sample = w.session.operations.withLock {
                    snapshot(w.session.server, w.session.display).also { check(it.getString("app") == w.pkg) }
                }
                failures = 0
                val raw = sample.toString()
                if (force || raw != w.last) {
                    w.last = raw
                    val value = try { probe(w.spec.check, sample) }
                    catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (stop(w.id, w.token)) notice(w.id, "Screen watching stopped because the check failed.")
                        return
                    }
                    if (value != null) {
                        complete(w, "match", value)
                        return
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (++failures >= 3) {
                    complete(w, "unavailable", null)
                    return
                }
            } finally {
                synchronized(lock) {
                    if (active === w && w.wake == null) publish(w, w.view.copy(checking = false))
                }
            }
        }
    }

    private fun complete(w: Watch, reason: String, value: String?) = synchronized(lock) {
        if (active !== w || w.wake != null) return@synchronized
        val time = now()
        val result = if (time >= w.view.deadline) "timeout" else reason
        val event = LiveWake(w.id, w.token, w.spec.purpose, result, value.takeIf { result == "match" }, w.budget.next(time))
        w.wake = event
        w.loop?.cancel()
        // Keep the server token until delivery so takeover still wins while Ready.
        publish(w, w.view.copy(state = WatchState.Ready, checking = false))
        if (event.budget.wakes.size >= 6 || time >= w.budget.cap) {
            scope.launch { notice(w.id, "Automatic screen monitoring reached its limit. Ask again to start a new watch.") }
        }
        if (!worker.wake(event)) stop(w.id, w.token)
    }

    private fun expire(w: Watch) = synchronized(lock) {
        if (active !== w) return@synchronized
        val event = w.wake ?: return@synchronized
        worker.cancelWake(w.id, w.token)
        publish(w, w.view.copy(expired = true))
        sessions.release(w.session.id, w.token)
        w.wake = event.copy(expired = true)
        worker.wake(requireNotNull(w.wake))
    }

    fun dirty(screen: Int, token: String) = synchronized(lock) {
        active?.takeIf { it.token == token && it.session.display == screen && it.wake == null }?.signals?.trySend(Unit)
        Unit
    }

    fun checkNow(token: String) = synchronized(lock) {
        active?.takeIf { it.token == token && it.wake == null }?.let {
            it.force = true
            it.signals.trySend(Unit)
        }
        Unit
    }

    fun status(id: String): String {
        val view = views.value[id]
        return JSONObject().put("state", view?.state?.name ?: "Inactive").put("purpose", view?.purpose)
            .put("app", view?.app).put("remainingSeconds", view?.let { (it.deadline - now()).coerceAtLeast(0) / 1000 }).toString()
    }

    fun stop(id: String, token: String? = null): Boolean = synchronized(lock) {
        val w = active?.takeIf { it.id == id && (token == null || it.token == token) } ?: return false
        active = null
        store.watched = null
        worker.cancelWake(id, w.token)
        w.loop?.cancel()
        w.timer?.cancel()
        val previous = cleanup
        cleanup = scope.launch {
            previous?.join()
            w.installed.await()
            runCatching { w.session.server.stopScreenWatch(w.session.display, w.token) }
            marker.delete()
            synchronized(lock) { sessions.release(w.session.id, w.token) }
        }
        views.value = emptyMap()
        true
    }

    /** Drain the token on the server before navigating or mutating this display. */
    suspend fun beforeMutation(id: String) {
        val retiring = synchronized(lock) {
            if (stop(id)) cleanup else null
        }
        retiring?.join()
    }

    fun attached(run: Run, server: IHelmServer) = synchronized(lock) { sessions.attached(run, server) }

    fun leave(run: Run) = synchronized(lock) {
        if (provisional(run.chatId)) stop(run.chatId)
        run.sessionId?.let { sessions.release(it, run.runToken) }
    }

    fun preview(token: String): (() -> Unit)? = synchronized(lock) {
        val w = active?.takeIf { it.token == token && !it.view.expired } ?: return null
        val holder = newId()
        w.session.retain(holder)
        return { synchronized(lock) { sessions.release(w.session.id, holder) } }
    }

    fun taken(screen: Int, token: String) = synchronized(lock) {
        active?.takeIf { it.session.display == screen && it.token == token }?.let {
            stop(it.id, token)
            val session = it.session
            val holder = store.run(it.id)?.takeIf { run -> run.sessionId == session.id } ?: return@let
            store.change(it.id) { run ->
                if (run.sessionId != session.id) run else run.copy(screen = null, sessionId = null,
                    lookedForApp = true, read = "", pictureScale = null, looked = null, pictured = null, screenApp = null)
            }
            sessions.release(session.id, holder.runToken)
        }
        Unit
    }

    fun serviceEnded() {
        val view = views.value.values.singleOrNull() ?: return
        if (stop(view.chatId, view.token)) scope.launch {
            notice(view.chatId, "Screen watching stopped because the foreground service ended.")
        }
    }

    fun lost(binder: IBinder) = synchronized(lock) {
        active?.takeIf { it.session.server.asBinder() === binder }?.let {
            stop(it.id, it.token)
            scope.launch { notice(it.id, "Screen watching stopped because Helm lost its phone connection.") }
        }
        Unit
    }
}
