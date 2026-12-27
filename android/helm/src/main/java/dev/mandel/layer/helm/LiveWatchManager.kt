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
    private val disabled: (String) -> Set<Tools.Group> = { emptySet() },
    private val linux: Linux? = null,
    private val notifications: () -> LiveNotifications = { app.jobs },
    private val fetch: suspend (String) -> JSONObject = WatchProbe::get,
    private val probe: suspend (JSONObject, suspend (JSONObject) -> Any) -> JSONObject =
        { request, observe -> WatchProbe.submit(app, request, observe) },
) {
    private val lock = worker.lock
    private val sessions = ScreenSessions(scope)
    private val views = MutableStateFlow<Map<String, LiveWatchView>>(emptyMap())
    val watches = views.asStateFlow()
    private val marker = AtomicFile(File(app.noBackupFilesDir, "screen-watch"))
    private var active: Watch? = null
    private var cleanup: Job? = null

    private class Watch(
        val session: ScreenSession?, val spec: LiveWatchSpec, val pkg: String, val budget: WatchBudget,
        var view: LiveWatchView, val runToken: String, val preview: PreviewAvailability,
    ) {
        val id = view.chatId
        val token = view.token
        val installed = CompletableDeferred<Unit>()
        val signals = Channel<JSONObject>(64)
        val pending = mutableSetOf<String>()
        val groups = mutableSetOf<Tools.Group>()
        var runtime: LiveWatchRuntime? = null
        @Volatile var revoked = false
        var installing: Job? = null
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
            if (w?.session == null || w.id != run.chatId || w.view.expired || !eligible(run.chatId)) run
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
            notice(id, "Live watching ended when Helm restarted. Nothing is being watched now.")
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

    private fun authorize(w: Watch, group: Tools.Group, resource: String) = synchronized(lock) {
        check(active === w && !w.revoked && eligible(w.id) && w.wake == null && running()) { "Watch ended" }
        check(group !in disabled(w.id)) { "${group.label} is disabled or unavailable" }
        w.groups += group
        if (w.view.resources.size < 64) publish(w, w.view.copy(resources = w.view.resources + resource))
    }

    fun stopScreen(id: String) = synchronized(lock) {
        if (active?.session != null) stop(id)
    }

    fun disabled(id: String, group: Tools.Group) = synchronized(lock) {
        active?.takeIf { it.id == id && group in it.groups }?.let { stop(id, it.token) }
    }

    private fun signal(w: Watch, kind: String) = synchronized(lock) {
        if (active !== w || w.wake != null || !w.pending.add(kind)) return@synchronized
        if (w.signals.trySend(JSONObject().put("kind", kind)).isFailure) {
            stop(w.id, w.token)
            scope.launch { notice(w.id, "Watching stopped because too many events arrived.") }
        }
    }

    // Called under the JobAlarms lock. Admission can take that lock while holding
    // Worker.lock, so only enqueue here and dispatch cancellation asynchronously.
    private fun notification(w: Watch, event: JSONObject?) {
        if (event != null && w.signals.trySend(JSONObject().put("kind", "notification").put("notification", event)).isSuccess) return
        w.revoked = true
        scope.launch {
            if (stop(w.id, w.token)) notice(w.id, if (event == null)
                "Notification watch ended. Review MATCH access in Layer."
            else "Watching stopped because too many events arrived.")
        }
    }

    // Registration precedes the start evaluation. No run operation lock spans JS or host IO.
    suspend fun start(id: String, server: IHelmServer?, args: JSONObject): String {
        val spec = LiveWatchSpec.parse(args) { notifications().resolve(it) }
        val run = requireNotNull(store.run(id))
        check(running()) { "Foreground service unavailable" }
        val display = run.screen.takeIf { spec.on.screen }
        val pkg = if (spec.on.screen) {
            check(Tools.Group.PHONE !in disabled(id) && display != null && display > 0 && server != null && connected(server)) {
                "Enable Phone and open an app on a connected hidden screen first"
            }
            server.topApp(display)?.takeIf { it.isNotBlank() } ?: error("Unknown foreground app")
        } else ""
        val label = if (display == null) "" else runCatching { Apps.label(app, pkg) }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
        val budget = worker.liveWake(id)?.budget ?: WatchBudget(now())
        val backoff = budget.delayMs(now())
        require(spec.seconds * 1000L >= backoff) { "Rapid wakeups require a timeout of at least ${backoff / 1000} seconds" }
        val token = UUID.randomUUID().toString()
        val (watch, previous) = synchronized(lock) {
            check(active == null) { "A Live Watch is already active. Stop watching first." }
            check(eligible(id) && worker.working(id) && store.run(id)?.ownership == ScreenOwnership.Helm)
            check(store.run(id)?.runToken == run.runToken)
            val session = if (display != null) {
                check(Tools.Group.PHONE !in disabled(id) && store.run(id)?.screen == display)
                sessions.promote(run, requireNotNull(server)).also { session ->
                    session.retain(token)
                    store.change(id) { it.copy(sessionId = session.id) }
                }
            } else null
            Watch(session, spec, pkg, budget, LiveWatchView(id, token, spec.purpose,
                label, display, run.shape,
                minOf(now() + spec.seconds * 1000L, budget.cap), on = spec.on, code = spec.code), run.runToken, run.preview).also {
                dismissNotice(id)
                store.watched = id
                if (session != null) it.groups += Tools.Group.PHONE
                active = it
                publish(it, it.view)
            } to cleanup
        }
        try {
            previous?.join()
            synchronized(lock) { check(active === watch) }
            // Initial state stays in the isolated checker, outside the owner-visible view and wake metadata.
            watch.runtime = LiveWatchRuntime(spec, { group, resource -> authorize(watch, group, resource) },
                { path, stat, tail -> requireNotNull(linux).observe(id, path, stat, tail) },
                { JSONObject(notifications().recent(it)) }, fetch, probe)
            watch.session?.let { it.server.startScreenWatch(it.display, token) }
            spec.on.notification?.let { filter ->
                notifications().subscribeLive(token, filter, System.currentTimeMillis() + watch.view.deadline - now()) { event ->
                    notification(watch, event)
                }
            }
            val match = withTimeoutOrNull(watch.view.deadline - now()) {
                val initial = async(start = CoroutineStart.LAZY) {
                    evaluate(watch, JSONObject().put("kind", "start"))
                }
                synchronized(lock) {
                    check(active === watch) { "Watch stopped" }
                    watch.installing = initial
                }
                try { initial.await() } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    error("Watch stopped")
                }
            }
            check(!watch.revoked) { "Notification access lost. Review MATCH access in Layer." }
            if (match != null && now() < watch.view.deadline) {
                check(stop(id, token))
                return JSONObject().put("state", "Matched").put("observation", JSONTokener(match).nextValue()).toString()
            }
            mark(watch)
            synchronized(lock) {
                val current = store.run(id)
                check(active === watch && current?.runToken == run.runToken && current.ownership == ScreenOwnership.Helm &&
                    eligible(id) && (watch.session == null || connected(watch.session.server)) && running())
                publish(watch, watch.view.copy(state = WatchState.Armed))
                watch.loop = scope.launch {
                    spec.on.everySeconds?.let { seconds ->
                        launch {
                            while (isActive) {
                                delay(seconds * 1000L)
                                signal(watch, "timer")
                            }
                        }
                    }
                    delay(backoff)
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
            synchronized(lock) { watch.installing = null }
            watch.installed.complete(Unit)
        }
    }

    fun provisional(id: String) = synchronized(lock) { active?.let { it.id == id && it.provisional } == true }

    fun finishProgram(id: String, success: Boolean): Boolean = synchronized(lock) {
        val w = active?.takeIf { it.id == id && it.provisional } ?: return@synchronized false
        if (success && store.run(id)?.runToken == w.runToken) {
            w.provisional = false
            false
        } else {
            stop(id, w.token)
            true
        }
    }

    private class ScreenUnavailable(cause: Exception) : Exception("Screen unavailable", cause)

    private suspend fun evaluate(w: Watch, event: JSONObject): String? {
        w.sampled = now()
        val sample = w.session?.let { session ->
            authorize(w, Tools.Group.PHONE, "screen: ${w.pkg}")
            val snapshot = try {
                session.operations.withLock {
                    snapshot(session.server, session.display).also { check(it.getString("app") == w.pkg) }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw ScreenUnavailable(e)
            }
            val raw = snapshot.toString()
            if (event.getString("kind") == "screen" && raw == w.last) return null
            w.last = raw
            snapshot
        }
        synchronized(lock) {
            check(active === w && !w.revoked && w.wake == null && eligible(w.id) && running())
            check(w.groups.none { it in disabled(w.id) }) { "Watch capability unavailable" }
            publish(w, w.view.copy(checks = w.view.checks + 1))
        }
        return requireNotNull(w.runtime).check(event, sample)
    }

    private suspend fun sampleLoop(w: Watch) {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            val event = if (w.session == null) w.signals.receive()
                else withTimeoutOrNull(fallbackMs) { w.signals.receive() } ?: JSONObject().put("kind", "screen")
            val kind = event.getString("kind")
            delay(w.sampled + 500 - now())
            synchronized(lock) {
                if (active !== w || w.wake != null) return
                w.pending.remove(kind)
                publish(w, w.view.copy(checking = true))
            }
            try {
                val value = evaluate(w, event)
                failures = 0
                if (value != null) {
                    complete(w, "match", value, kind)
                    return
                }
            } catch (e: ScreenUnavailable) {
                if (++failures >= 3) {
                    complete(w, "unavailable", null, "screen")
                    return
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (stop(w.id, w.token)) notice(w.id, "Watching stopped because the check failed. ${e.message.orEmpty().take(200)}")
                return
            } finally {
                synchronized(lock) {
                    if (active === w && w.wake == null) publish(w, w.view.copy(checking = false))
                }
            }
        }
    }

    private fun complete(w: Watch, reason: String, value: String?, source: String = "live") = synchronized(lock) {
        if (active !== w || w.wake != null) return@synchronized
        if (w.revoked) return@synchronized
        val time = now()
        val result = if (time >= w.view.deadline) "timeout" else reason
        val event = LiveWake(w.id, w.token, w.spec.purpose, result, value.takeIf { result == "match" },
            w.budget.next(time), source = if (result == "timeout") "live" else source)
        w.wake = event
        w.runtime = null
        w.last = ""
        if (w.spec.on.notification != null) scope.launch { notifications().unsubscribeLive(w.token) }
        w.loop?.cancel()
        // Keep the server token until delivery so takeover still wins while Ready.
        publish(w, w.view.copy(state = WatchState.Ready, checking = false))
        if (event.budget.wakes.size >= 6 || time >= w.budget.cap) {
            scope.launch { notice(w.id, "Automatic monitoring reached its limit. Ask again to start a new watch.") }
        }
        if (!worker.wake(event)) stop(w.id, w.token)
    }

    private fun expire(w: Watch) = synchronized(lock) {
        if (active !== w) return@synchronized
        val event = w.wake ?: return@synchronized
        val session = w.session ?: return@synchronized
        worker.cancelWake(w.id, w.token)
        publish(w, w.view.copy(expired = true))
        sessions.release(session.id, w.token)
        w.wake = event.copy(expired = true)
        worker.wake(requireNotNull(w.wake))
    }

    fun dirty(screen: Int, token: String) = synchronized(lock) {
        active?.takeIf { it.token == token && it.session?.display == screen && it.wake == null }?.let { signal(it, "screen") }
        Unit
    }

    fun checkNow(token: String) = synchronized(lock) {
        active?.takeIf { it.token == token && it.wake == null }?.let {
            signal(it, "manual")
        }
        Unit
    }

    fun status(id: String): String {
        val view = views.value[id]
        return JSONObject().put("state", view?.state?.name ?: "Inactive").put("purpose", view?.purpose)
            .put("on", view?.on?.json()).put("checks", view?.checks).put("app", view?.app?.ifEmpty { null })
            .put("remainingSeconds", view?.let { (it.deadline - now()).coerceAtLeast(0) / 1000 }).toString()
    }

    fun stop(id: String, token: String? = null): Boolean = synchronized(lock) {
        val w = active?.takeIf { it.id == id && (token == null || it.token == token) } ?: return false
        active = null
        store.watched = null
        worker.cancelWake(id, w.token)
        w.loop?.cancel()
        w.timer?.cancel()
        w.installing?.cancel()
        val previous = cleanup
        cleanup = scope.launch {
            previous?.join()
            w.installed.await()
            if (w.spec.on.notification != null) notifications().unsubscribeLive(w.token)
            w.session?.let { runCatching { it.server.stopScreenWatch(it.display, w.token) } }
            marker.delete()
            w.session?.let { synchronized(lock) { sessions.release(it.id, w.token) } }
        }
        views.value = emptyMap()
        true
    }

    /** Drain the token on the server before navigating or mutating this display. */
    suspend fun beforeMutation(id: String) {
        val retiring = synchronized(lock) {
            if (active?.session != null && stop(id)) cleanup else null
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
        val session = w.session ?: return null
        session.retain(holder)
        return { synchronized(lock) { sessions.release(session.id, holder) } }
    }

    fun taken(screen: Int, token: String) = synchronized(lock) {
        active?.takeIf { it.session?.display == screen && it.token == token }?.let {
            stop(it.id, token)
            val session = requireNotNull(it.session)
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
            notice(view.chatId, "Live watching stopped because the foreground service ended.")
        }
    }

    fun lost(binder: IBinder) = synchronized(lock) {
        active?.takeIf { it.session?.server?.asBinder() === binder }?.let {
            stop(it.id, it.token)
            scope.launch { notice(it.id, "Screen watching stopped because Helm lost its phone connection.") }
        }
        Unit
    }
}
