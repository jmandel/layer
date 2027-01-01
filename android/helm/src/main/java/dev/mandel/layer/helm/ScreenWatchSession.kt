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

internal class ScreenWatchSession(
    private val app: Context, private val scope: CoroutineScope, private val worker: Worker,
    private val store: Store, private val eligible: (String) -> Boolean,
    private val connected: (IHelmServer) -> Boolean = { Phone.server.value === it },
    private val running: () -> Boolean = { RunService.running },
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val fallbackMs: Long = 12_000,
    private val disabled: (String) -> Set<Tools.Group> = { emptySet() },
    private val installationOff: (String) -> Set<Tools.Group> = disabled,
    private val linux: Linux? = null,
    private val changed: () -> Unit = {},
    private val retryMs: (Int) -> Long = { if (it == 1) 30000L else 120000L },
    private val probe: suspend (JSONObject, suspend (JSONObject) -> Any) -> JSONObject =
        { request, observe -> WatchProbe.submit(app, request, observe) },
) {
    private val lock = worker.lock
    private val sessions = ScreenSessions(scope)
    private val views = MutableStateFlow<Map<String, WatchView>>(emptyMap())
    val watches = views.asStateFlow()
    private val marker = AtomicFile(File(app.noBackupFilesDir, "screen-watch"))
    private var active: Watch? = null
    private var cleanup: Job? = null

    private fun limitMs(spec: WatchSpec) = (spec.timeoutSeconds ?: 300) * 1000L

    private inner class Watch(
        val session: ScreenSession, val spec: WatchSpec, val pkg: String, val off: Set<Tools.Group>,
        var view: WatchView, val runToken: String, val preview: PreviewAvailability,
    ) {
        val deadline = now() + limitMs(spec)
        val id = view.chatId
        val token = view.id
        val installed = CompletableDeferred<Unit>()
        val signals = Channel<JSONObject>(64)
        val pending = mutableSetOf<String>()
        val groups = mutableSetOf<Tools.Group>()
        var saved = WatchEvaluation(spec.initialState, null, false, true)
        var runtime: WatchRuntime? = null
        @Volatile var revoked: String? = null
        var installing: Job? = null
        var last = ""
        var sampled = 0L
        var loop: Job? = null
        var timer: Job? = null
        var wake: WatchWake? = null
        var provisional = true
    }

    init {
        worker.ready = { event ->
            val w = active
            w != null && w.wake === event && (event.reason != "match" || w.revoked == null && w.groups.none { it in disabled(w.id) })
        }
        worker.delivered = { event -> stop(event.chatId, event.id) }
        worker.retireWatch = { stop(it) }
        worker.attachScreen = { run ->
            val w = active
            if (w == null || w.id != run.chatId || w.view.expired || w.revoked != null) run
            else w.session.attach(run, w.pkg, w.view.app, w.preview)
        }
    }

    private fun publish(w: Watch, view: WatchView) {
        w.view = view
        views.value = mapOf(w.id to view)
        changed()
    }

    // Keep notices outside the branch. Appending a problem would displace an
    // unanswered ask_user receipt or change history during an owner turn.
    private val messages = MutableStateFlow<Map<String, WatchNotice>>(emptyMap())
    val notices = messages.asStateFlow()

    fun notice(id: String, message: String, kind: WatchNotice.Kind = WatchNotice.Kind.Ended) {
        if (store.chat(id) != null) messages.update { it + (id to WatchNotice(message, kind)) }
    }

    fun dismissNotice(id: String) = messages.update { it - id }


    fun recover(): String? {
        val id = runCatching { JSONObject(marker.readFully().decodeToString()).getString("chatId") }.getOrNull()
        if (id != null) {
            notice(id, "Screen watching ended when Helm restarted.")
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
        check(active === w && w.revoked == null && w.wake == null && running()) { "Watch ended" }
        check(group !in w.off && group !in disabled(w.id)) { "${group.label} is disabled or unavailable" }
        w.groups += group
        if (w.view.resources.size < 64) publish(w, w.view.copy(resources = w.view.resources + resource))
    }

    fun stopScreen(id: String) = synchronized(lock) {
        stop(id)
    }

    fun disabled(id: String, group: Tools.Group) = synchronized(lock) {
        active?.takeIf { it.id == id && group in it.groups }?.let {
            revoke(it, "${group.label} access was revoked", "screen")
        }
    }

    private fun signal(w: Watch, kind: String) = synchronized(lock) {
        if (active !== w || w.wake != null || !w.pending.add(kind)) return@synchronized
        if (w.signals.trySend(JSONObject().put("kind", kind)).isFailure) {
            revoke(w, "Too many watch events arrived", kind)
        }
    }

    private fun revoke(w: Watch, message: String, source: String) = synchronized(lock) {
        if (active !== w) return@synchronized
        w.revoked = message
        when (w.view.status) {
            WatchStatus.Installing -> stop(w.id, w.token)
            WatchStatus.Watching -> complete(w, "error", watchError(message), source)
            else -> {
                // A deferred match may contain evidence from the revoked capability.
                val event = requireNotNull(w.wake)
                if (event.reason == "match") replaceWake(w, event.copy(reason = "error",
                    observations = org.json.JSONArray().put(JSONObject(watchError(message)))))
            }
        }
        Unit
    }

    // Registration precedes the start evaluation. No run operation lock spans JS or host IO.
    suspend fun start(id: String, server: IHelmServer?, spec: WatchSpec): String {
        val run = requireNotNull(store.run(id))
        check(running()) { "Foreground service unavailable" }
        require(spec.on is WatchTrigger.Screen)
        val screenTrigger = spec.on
        val display = run.screen
        check(Tools.Group.PHONE !in disabled(id) && display != null && display > 0 && server != null && connected(server)) {
            "Enable Phone and open an app on a connected hidden screen first"
        }
        val pkg = server.topApp(display)?.takeIf { it.isNotBlank() } ?: error("Unknown foreground app")
        require(screenTrigger.sinceApp == null || screenTrigger.sinceApp == pkg) {
            "screen.since is from ${screenTrigger.sinceApp}, but the open app is $pkg"
        }
        val label = runCatching { Apps.label(app, pkg) }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
        val token = UUID.randomUUID().toString()
        val (watch, previous) = synchronized(lock) {
            check(active == null) { "A screen watch is already active. Stop watching first." }
            check(eligible(id) && worker.working(id) && store.run(id)?.ownership == ScreenOwnership.Helm)
            check(store.run(id)?.runToken == run.runToken)
            check(Tools.Group.PHONE !in disabled(id) && store.run(id)?.screen == display)
            val session = sessions.promote(run, server)
            session.retain(token)
            store.change(id) { it.copy(sessionId = session.id) }
            Watch(session, spec, pkg, installationOff(id), WatchView(id, token, spec.purpose, spec.on,
                spec.check.orEmpty(), System.currentTimeMillis() + limitMs(spec), WatchStatus.Installing,
                app = label, display = display, shape = run.shape), run.runToken, run.preview).also {
                dismissNotice(id)
                store.screenOwner = id
                it.groups += Tools.Group.PHONE
                active = it
                publish(it, it.view)
            } to cleanup
        }
        try {
            previous?.join()
            synchronized(lock) { check(active === watch) }
            // Initial state stays in the isolated checker, outside the owner-visible view and wake metadata.
            watch.runtime = WatchRuntime(spec, { group, resource -> authorize(watch, group, resource) },
                { path, stat, tail -> requireNotNull(linux).observe(id, path, stat, tail) },
                { JSONObject(app.jobs.recent(it)) }, evaluate = probe)
            watch.session.let { it.server.startScreenWatch(it.display, token) }
            val match = withTimeoutOrNull(watch.deadline - now()) {
                val initial = async(start = CoroutineStart.LAZY) {
                    evaluate(watch, JSONObject().put("kind", "start"))
                }
                synchronized(lock) {
                    check(active === watch) { "Watch stopped" }
                    watch.installing = initial
                }
                try { initial.await() } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    error(watch.revoked ?: "Watch stopped")
                }
            }
            check(watch.revoked == null) { watch.revoked ?: "Watch stopped" }
            mark(watch)
            synchronized(lock) {
                val current = store.run(id)
                check(active === watch && watch.revoked == null && current?.runToken == run.runToken && current.ownership == ScreenOwnership.Helm &&
                    eligible(id) && connected(watch.session.server) && running())
                publish(watch, watch.view.copy(status = WatchStatus.Watching))
                watch.timer = scope.launch {
                    delay(watch.deadline - now())
                    complete(watch, "timeout", null)
                    expire(watch)
                }
                if (match?.value != null) complete(watch, "match", match.value, "start")
                else watch.loop = scope.launch { sampleLoop(watch) }
            }
            return watch.view.json().toString()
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
            w.wake?.let { deliver(w, it) }
            false
        } else {
            stop(id, w.token)
            true
        }
    }

    private class ScreenUnavailable(cause: Exception) : Exception("Screen unavailable", cause)
    private class AppSwitched(val toApp: String) : Exception("App switched to $toApp")

    // null means skipped. A completed false predicate is an Evaluation(null).
    private class Evaluation(val value: String?)

    private suspend fun evaluate(w: Watch, event: JSONObject): Evaluation? {
        w.sampled = now()
        val sample = w.session.let { session ->
            authorize(w, Tools.Group.PHONE, "screen: ${w.pkg}")
            try {
                session.operations.withLock {
                    snapshot(session.server, session.display).also {
                        val currentApp = it.getString("app")
                        if (currentApp != w.pkg) {
                            if (w.spec.check == null) throw AppSwitched(currentApp)
                            error("App changed to $currentApp")
                        }
                    }
                }
            } catch (e: AppSwitched) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw ScreenUnavailable(e)
            }
        }
        val raw = sample.toString()
        if (event.getString("kind") == "screen" && raw == w.last) return null
        synchronized(lock) {
            check(active === w && w.revoked == null && w.wake == null && running())
            check(w.groups.none { it in disabled(w.id) }) { "Watch capability unavailable" }
        }
        w.saved = requireNotNull(w.runtime).check(event.put("now", System.currentTimeMillis()), sample, w.saved)
        val value = w.saved.observation
        synchronized(lock) {
            if (active === w && w.revoked == null && w.wake == null) {
                val at = System.currentTimeMillis()
                publish(w, w.view.copy(checks = w.view.checks + 1, lastChecked = at,
                    lastMatched = if (value != null) at else w.view.lastMatched))
            }
        }
        w.last = raw
        return Evaluation(value)
    }

    private suspend fun sampleLoop(w: Watch) {
        var failures = 0
        var retry: JSONObject? = null
        while (currentCoroutineContext().isActive) {
            val event = retry ?: withTimeoutOrNull(fallbackMs) { w.signals.receive() } ?: JSONObject().put("kind", "screen")
            val kind = event.getString("kind")
            val retryDelay = if (retry == null) 0L else retryMs(failures)
            delay(maxOf(w.sampled + 500 - now(), retryDelay))
            if (now() >= w.deadline) {
                complete(w, "timeout", null)
                return
            }
            synchronized(lock) {
                if (active !== w || w.wake != null || w.revoked != null) return
                if (retry == null) w.pending.remove(kind)
                retry = null
                publish(w, w.view.copy(checking = true))
            }
            try {
                val result = evaluate(w, event) ?: continue
                failures = 0
                if (result.value != null) {
                    complete(w, "match", result.value, kind)
                    return
                }
            } catch (e: AppSwitched) {
                currentCoroutineContext().ensureActive()
                if (++failures < 2 && now() < w.deadline) {
                    retry = event
                    continue
                }
                complete(w, "match", ScreenDiff.appSwitchedObservation(w.pkg, e.toApp), "screen")
                return
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if ((e is ScreenUnavailable || e is TransientWatchFailure) && ++failures < 3 && now() < w.deadline) {
                    // Retry the same sample before consuming another dirty signal.
                    retry = event
                    continue
                }
                if (e is ScreenUnavailable) complete(w, "unavailable", null, "screen")
                else complete(w, "error", watchError(e), kind)
                return
            } finally {
                synchronized(lock) {
                    if (active === w && w.wake == null) publish(w, w.view.copy(checking = false))
                }
            }
        }
    }

    private fun complete(w: Watch, reason: String, value: String?, source: String = "screen") = synchronized(lock) {
        if (active !== w || w.wake != null) return@synchronized
        // Never let a racing sample deliver evidence after revocation.
        if (w.revoked != null && reason != "error") return@synchronized
        if (!running()) {
            serviceEnded()
            return@synchronized
        }
        val time = now()
        val result = if (time >= w.deadline) "timeout" else reason
        val observation = when (result) {
            "match" -> value
            "error" -> w.revoked?.let { watchError(it) } ?: value
            else -> null
        }
        val events = org.json.JSONArray().put(JSONObject().put("kind", source).put("observedAt", System.currentTimeMillis())
            .put("value", observation?.let { JSONTokener(it).nextValue() } ?: JSONObject.NULL))
        val event = WatchWake(w.id, w.token, w.spec.purpose, result, events,
            prompt = w.spec.prompt, expired = w.view.expired, off = w.off, privateData = false)
        w.wake = event
        w.runtime = null
        w.last = ""
        w.loop?.cancel()
        // Keep the server token until delivery so takeover still wins while Ready.
        publish(w, w.view.copy(status = WatchStatus.Completed, pending = 1, checking = false))
        if (!w.provisional) deliver(w, event)
    }

    private fun deliver(w: Watch, event: WatchWake) {
        if (worker.wake(event)) return
        if (event.reason == "match" && w.revoked != null) return // pending asynchronous revocation
        if (stop(w.id, w.token)) scope.launch { notice(w.id, "Screen watch ended (${event.reason}). Unable to resume this chat.") }
    }

    private fun replaceWake(w: Watch, event: WatchWake) {
        worker.cancelWake(w.id, w.token)
        w.wake = event
        if (!w.provisional) deliver(w, event)
    }

    private fun expire(w: Watch) = synchronized(lock) {
        if (active !== w || w.view.expired) return@synchronized
        val event = w.wake ?: return@synchronized
        val session = w.session
        publish(w, w.view.copy(expired = true))
        sessions.release(session.id, w.token)
        replaceWake(w, event.copy(expired = true))
    }

    fun dirty(screen: Int, token: String) = synchronized(lock) {
        active?.takeIf { it.token == token && it.session.display == screen && it.wake == null }?.let { signal(it, "screen") }
        Unit
    }

    fun checkNow(token: String) = synchronized(lock) {
        active?.takeIf { it.token == token && it.wake == null }?.let {
            signal(it, "manual")
        }
        Unit
    }

    fun stop(id: String, token: String? = null): Boolean = synchronized(lock) {
        val w = active?.takeIf { it.id == id && (token == null || it.token == token) } ?: return false
        active = null
        store.screenOwner = null
        worker.cancelWake(id, w.token)
        w.loop?.cancel()
        w.timer?.cancel()
        w.installing?.cancel()
        val previous = cleanup
        cleanup = scope.launch {
            previous?.join()
            w.installed.await()
            w.session.let { runCatching { it.server.stopScreenWatch(it.display, w.token) } }
            marker.delete()
            w.session.let { synchronized(lock) { sessions.release(it.id, w.token) } }
        }
        views.value = emptyMap()
        changed()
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
        val w = active?.takeIf { it.token == token && !it.view.expired && it.revoked == null } ?: return null
        val holder = newId()
        val session = w.session
        session.retain(holder)
        return { synchronized(lock) { sessions.release(session.id, holder) } }
    }

    fun taken(screen: Int, token: String) = synchronized(lock) {
        active?.takeIf { it.session.display == screen && it.token == token }?.let {
            stop(it.id, token)
            detach(it)
        }
        Unit
    }

    private fun detach(w: Watch) {
        val session = w.session
        val holder = store.run(w.id)?.takeIf { it.sessionId == session.id } ?: return
        store.change(w.id) { run ->
            if (run.sessionId != session.id) run else run.copy(screen = null, sessionId = null,
                lookedForApp = true, read = "", pictureScale = null, looked = null, pictured = null, screenApp = null)
        }
        sessions.release(session.id, holder.runToken)
    }

    fun serviceEnded() {
        val view = views.value.values.singleOrNull() ?: return
        if (stop(view.chatId, view.id)) scope.launch {
            notice(view.chatId, "Screen watching stopped because the foreground service ended.")
        }
    }

    fun lost(binder: IBinder) = synchronized(lock) {
        active?.takeIf { it.session.server.asBinder() === binder }?.let { w ->
            detach(w)
            when (w.view.status) {
                WatchStatus.Installing -> stop(w.id, w.token)
                WatchStatus.Watching -> {
                    publish(w, w.view.copy(expired = true))
                    complete(w, "unavailable", null, "screen")
                }
                else -> expire(w)
            }
        }
        Unit
    }
}
