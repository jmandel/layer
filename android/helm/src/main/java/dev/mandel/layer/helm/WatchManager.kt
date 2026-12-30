package dev.mandel.layer.helm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import dev.mandel.layer.helm.server.IHelmServer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal class WatchManager(
    private val app: Context, private val scope: CoroutineScope, private val worker: Worker,
    private val store: Store, private val eligible: (String) -> Boolean,
    private val disabled: (String) -> Set<Tools.Group>, private val linux: Linux,
    private val installationOff: (String) -> Set<Tools.Group> = disabled,
) {
    private val jobs get() = app.jobs
    private val db get() = jobs.watchStore
    private val staged = ConcurrentHashMap<String, Pair<String, String>>()
    private val views = MutableStateFlow<Map<String, List<WatchView>>>(emptyMap())
    val watches = views.asStateFlow()
    private val lease = MutableStateFlow<LiveLease?>(null)
    val liveLease = lease.asStateFlow()
    private val foregroundWatch = MutableStateFlow<WatchView?>(null)
    val foreground = foregroundWatch.asStateFlow()
    private val screen = ScreenWatchSession(app, scope, worker, store, eligible,
        disabled = disabled, installationOff = installationOff, linux = linux, changed = { scope.launch { publish() } })
    val notices = screen.notices
    private val capped = mutableSetOf<String>()
    private val recent = mutableMapOf<String, String>()
    private var sampler: Job? = null
    private var registered = false
    private var powered = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { scope.launch { powerChanged() } }
    }

    private fun showHeldTask(chat: String) {
        val row = db.get("tasks-$chat") ?: return
        if (row.checks >= 12 && row.pending > 0) screen.notice(chat, "Update ready · Send a message to resume task updates.", WatchNotice.Kind.Held)
    }

    init {
        worker.ownerTurn = { chat ->
            db.taskOwnerTurn(chat)
            if (notices.value[chat]?.kind == WatchNotice.Kind.Held) screen.dismissNotice(chat)
        }
        worker.idleWatch = { chat ->
            scope.launch {
                if (chat in db.pendingChats()) {
                    if (RunService.running) deliver(chat, false) else jobs.requestDispatch()
                }
            }
        }
    }

    fun taskReady(chat: String) {
        scope.launch {
            refresh()
            if (RunService.running) deliver(chat, false) else jobs.requestDispatch()
        }
    }

    suspend fun resumeChildren() = worker.resumeBackground()

    fun recover() {
        screen.recover()
        db.recover().forEach { screen.notice(it, "A watch answer was interrupted. Check for effects before retrying.", WatchNotice.Kind.Interrupted) }
        db.pendingChats().forEach(::showHeldTask)
        refresh()
    }

    fun dismissNotice(id: String) = screen.dismissNotice(id)
    fun snapshot(server: IHelmServer, display: Int) = screen.snapshot(server, display)
    fun attached(run: Run, server: IHelmServer) = screen.attached(run, server)
    fun retains(id: String) = store.screenOwner == id
    fun stopScreen(id: String) = screen.stopScreen(id)
    fun preview(id: String) = screen.preview(id)
    fun dirty(display: Int, token: String) = screen.dirty(display, token)
    fun taken(display: Int, token: String) = screen.taken(display, token)
    fun lost(binder: IBinder) = screen.lost(binder)
    fun leave(run: Run) = screen.leave(run)
    suspend fun beforeMutation(id: String) = screen.beforeMutation(id)
    fun provisional(id: String) = staged.containsKey(id) || screen.provisional(id)
    fun list(chat: String) = JSONArray(views.value[chat].orEmpty().map { it.json() }).toString()

    suspend fun start(id: String, server: IHelmServer?, args: JSONObject): String {
        check(eligible(id) && worker.working(id) && !provisional(id))
        val run = requireNotNull(store.run(id))
        val spec = WatchSpec.parse(args, resolve = jobs::resolve)
        if (spec.on == WatchTrigger.Screen) return screen.start(id, server, spec)
        val off = installationOff(id)
        val epoch = spec.on.notification?.let {
            check(Tools.Group.PHONE !in off) { "Enable Phone and grant Layer MATCH access" }
            jobs.watchEpoch(it.packageName)
        }
        if (spec.on is WatchTrigger.Timer) jobs.requireExact()
        val row = db.install(id, spec, jobs.clock(), off, epoch)
        try {
            check(staged.putIfAbsent(id, row.id to run.runToken) == null)
            if (epoch != null) jobs.refreshWatches(true)
            if (spec.on is WatchTrigger.Poll) sample(row.id, "start")
            val saved = requireNotNull(db.get(row.id))
            check(saved.status == WatchStatus.Installing && store.run(id)?.runToken == run.runToken)
            val until = if (spec.on is WatchTrigger.Poll && lease.value == null && powerAllowed() && !(!spec.repeat && saved.pending > 0))
                System.currentTimeMillis() + 900000 else null
            return saved.view(until).copy(status = if (!spec.repeat && saved.pending > 0) WatchStatus.Completed else WatchStatus.Watching).json().toString()
        } catch (e: Throwable) {
            staged.remove(id, row.id to run.runToken)
            db.stop(row.id)
            refresh()
            throw e
        }
    }

    fun finishProgram(id: String, success: Boolean): Boolean {
        val (key, token) = staged.remove(id) ?: return screen.finishProgram(id, success)
        if (success && store.run(id)?.runToken == token && db.activate(key)) {
            try {
                jobs.refreshWatches(true)
                val r = db.get(key)!!
                if (r.active && r.spec.on is WatchTrigger.Poll) accelerate(r, false)
                publish()
                return false
            } catch (e: Exception) {
                db.stop(key)
                refresh()
                throw e
            }
        }
        db.stop(key)
        refresh()
        return true
    }

    private fun allowed(r: WatchRecord) = r.used.none { it in disabled(r.chatId) || it in r.off }

    private suspend fun sample(id: String, kind: String, fast: Boolean = false): Boolean {
        val claim = db.claimCheck(id, kind, fast) ?: return false
        val r = claim.row
        try {
            publish()
            if (store.chat(r.chatId) == null) {
                if (store.missing(r.chatId)) db.deleteChat(r.chatId)
                else db.postpone(r.chatId)
                return false
            }
            if (!allowed(r)) {
                db.stop(id)
                return false
            }
            val runtime = WatchRuntime(r.spec, { group, _ ->
                synchronized(worker.lock) {
                    check(group !in r.off && group !in disabled(r.chatId)) { "Watch capability unavailable" }
                    db.authorize(claim, group)
                }
            }, { path, stat, tail ->
                if (!linux.ready) linux.refresh()
                linux.observe(r.chatId, path, stat, tail)
            },
                { JSONObject(jobs.recent(it)) }, evaluate = { request, observe -> WatchProbe.submit(app, request, observe) })
            val result = runtime.check(claim.event, stored = WatchEvaluation(r.state, null, r.web, r.privateData, r.used))
            currentCoroutineContext().ensureActive()
            return db.commitCheck(claim, result, disabled(r.chatId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (kind == "start" && e !is TransientWatchFailure) error(watchError(e))
            db.recordFailure(claim, e)
            return false
        } finally {
            db.release(claim)
            publish()
        }
    }

    private suspend fun deliver(chat: String, background: Boolean) {
        if (!store.admitting.add(chat)) return
        try {
            if (store.chat(chat) == null) {
                if (store.missing(chat)) db.deleteChat(chat) else db.postpone(chat)
                return
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                val w = db.claimDelivery(chat)
                if (w == null) {
                    showHeldTask(chat)
                    break
                }
                var admitted = false
                try {
                    val row = db.get(w.id) ?: continue
                    if (!allowed(row) || !jobs.verifyWatch(row)) {
                        db.stop(w.id)
                        continue
                    }
                    if (!worker.admitWatch(w, background) {
                            admitted = allowed(row) && db.admitDelivery(w)
                            if (admitted) scope.launch { refresh() }
                            admitted
                        }) break
                } catch (e: CancellationException) {
                    if (admitted) screen.notice(chat, "A watch answer was interrupted. Check for effects before retrying.", WatchNotice.Kind.Interrupted)
                    throw e
                } finally {
                    if (admitted) db.finishDelivery(w) else db.defer(w)
                    publish()
                }
            }
        } finally {
            store.admitting.remove(chat)
            refresh()
        }
    }

    suspend fun dispatch() {
        db.expire()
        try {
            for (r in db.list().filter { it.active }) {
                currentCoroutineContext().ensureActive()
                if (r.spec.on is WatchTrigger.Notification && !jobs.verifyWatch(r)) {
                    db.stop(r.id)
                    continue
                }
                while (sample(r.id, "timer") && r.spec.on is WatchTrigger.Notification)
                    currentCoroutineContext().ensureActive()
            }
            coroutineScope {
                for (chat in db.pendingChats())
                    launch { deliver(chat, true) }
            }
        } finally { refresh() }
    }

    private fun refresh() {
        jobs.refreshWatches()
        publish()
    }

    @Synchronized
    fun publish() {
        val rows = db.list().filter { it.visible }
        val active = lease.value
        val elapsed = SystemClock.elapsedRealtime()
        if (active != null && (elapsed >= active.untilElapsed || rows.none { it.id == active.watchId && it.active })) {
            if (active.untilElapsed == active.cap && elapsed >= active.cap) capped += active.watchId
            lease.value = null
            sampler?.cancel()
            if (registered) app.unregisterReceiver(receiver)
            registered = false
        }
        val live = lease.value?.takeIf { powered }
        val items = rows.map { row ->
            row.view(live?.takeIf { it.watchId == row.id }?.let { System.currentTimeMillis() + it.untilElapsed - elapsed })
                .copy(powerLimited = !powered && active?.watchId == row.id)
        } + screen.watches.value.values
        views.value = items.groupBy { it.chatId }
        foregroundWatch.value = items.firstOrNull { it.mode == WatchMode.Live } ?: screen.watches.value.values.firstOrNull()
    }

    private fun powerAllowed(): Boolean {
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return LiveLease.eligible((battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
            app.getSystemService(PowerManager::class.java).isInteractive)
    }

    @Synchronized
    private fun accelerate(r: WatchRecord, explicit: Boolean) {
        if (!r.active || r.spec.on !is WatchTrigger.Poll || !explicit && r.id in capped) return
        val old = lease.value
        val next = LiveLease.acquire(old, r.id, r.chatId, SystemClock.elapsedRealtime(), explicit) ?: return
        if (next.watchId != r.id) return
        if (old == next && powered && sampler?.isActive == true) return
        if (explicit) capped.remove(r.id)
        lease.value = next
        recent[r.chatId] = r.id
        if (!registered) {
            app.registerReceiver(receiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            })
            registered = true
        }
        powerChanged()
    }

    @Synchronized
    private fun powerChanged() {
        sampler?.cancel()
        powered = powerAllowed() && (worker.foreground || RunService.running)
        publish()
        val active = lease.value ?: return
        if (powered && !RunService.running) RunService.start(app)
        sampler = scope.launch {
            try {
                withTimeoutOrNull((active.untilElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(1)) {
                    if (!powered) awaitCancellation()
                    // Service startup is asynchronous. A refused start leaves
                    // the registered durable deadline in charge.
                    withTimeoutOrNull(5000) { while (!RunService.running) delay(100) }
                    while (isActive && RunService.running) {
                        val row = db.get(active.watchId)?.takeIf { it.active } ?: break
                        val interval = requireNotNull(row.spec.on.everySeconds) * 1000L
                        val next = if (row.failures > 0) row.nextDue else row.lastChecked?.plus(interval)
                        delay(((next ?: 0L) - System.currentTimeMillis()).coerceIn(500L, 120000L))
                        if (sample(row.id, "timer", true)) {
                            if ((db.get(row.id)?.pending ?: 0) > 0) {
                                refresh()
                                scope.launch { deliver(row.chatId, false) }
                            }
                        } else refresh()
                    }
                }
            } finally {
                synchronized(this@WatchManager) {
                    if (lease.value === active && powered && !RunService.running) {
                        lease.value = null
                        if (registered) app.unregisterReceiver(receiver)
                        registered = false
                    }
                    publish()
                }
            }
        }
    }

    fun ownerOpened(chat: String) {
        scope.launch {
            if (!worker.foreground) return@launch
            publish()
            val rows = db.list().filter { it.chatId == chat && it.active && it.spec.on is WatchTrigger.Poll }
            val id = synchronized(this@WatchManager) { recent[chat] }
            (rows.find { it.id == id } ?: rows.lastOrNull())?.let { accelerate(it, false) }
        }
    }

    fun goLive(id: String) { scope.launch { db.get(id)?.let { accelerate(it, true) } } }
    fun renew(id: String) {
        scope.launch {
            val row = db.get(id) ?: return@launch
            if (jobs.verifyWatch(row)) db.renew(id)
            refresh()
        }
    }
    fun checkNow(id: String) {
        screen.checkNow(id)
        scope.launch {
            val row = db.get(id) ?: return@launch
            if (row.spec.on is WatchTrigger.Timer) return@launch
            sample(id, "manual")
            refresh()
            if (worker.foreground || RunService.running) deliver(row.chatId, false) else jobs.requestDispatch()
        }
    }

    fun stop(chat: String, id: String): Boolean {
        if (screen.stop(chat, id)) return true
        if (views.value[chat].orEmpty().none { it.id == id }) return false
        db.stop(id)
        scope.launch { refresh() }
        return true
    }

    fun deleteChat(chat: String) {
        if (notices.value[chat]?.kind == WatchNotice.Kind.Held) screen.dismissNotice(chat)
        screen.stop(chat)
        staged.remove(chat)
        db.deleteChat(chat)
        scope.launch { refresh() }
    }

    fun disabled(chat: String, group: Tools.Group) {
        if (group == Tools.Group.LINUX && notices.value[chat]?.kind == WatchNotice.Kind.Held) screen.dismissNotice(chat)
        screen.disabled(chat, group)
        db.list().filter { it.chatId == chat && group in it.used }.forEach { db.stop(it.id) }
        scope.launch { refresh() }
    }

    fun serviceEnded() {
        screen.serviceEnded()
        synchronized(this) {
            if (powered) {
                powered = false
                sampler?.cancel()
                lease.value = null
                if (registered) app.unregisterReceiver(receiver)
                registered = false
            }
        }
        scope.launch { publish() }
    }
}
