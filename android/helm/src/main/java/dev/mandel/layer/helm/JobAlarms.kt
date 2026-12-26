package dev.mandel.layer.helm

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Serialize changes to the private schedule and its OS wakeups. Never hold this lock while running work. */
internal class JobAlarms(private val app: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val list = MutableStateFlow(JobList())
    val access = MutableStateFlow(false)
    val problem = MutableStateFlow<String?>(null)
    val foreground = MutableStateFlow<Map<String, Claim>>(emptyMap())
    // Registered at claim, before RunService or JobService can start the coroutine.
    private val stops = ConcurrentHashMap<String, Job>()
    val bindings = Bindings(File(app.noBackupFilesDir, "bindings"))
    private val claims = ConcurrentHashMap<String, Claim>()
    private val probes = ConcurrentHashMap<String, Job>()
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val intervals = app.getSystemService(JobScheduler::class.java)
    private val db by lazy {
        JobStore(File(app.noBackupFilesDir, "scheduled.db")).also { store ->
            store.sweepWatches()
            val snapshot = store.snapshot()
            bindings.sweep((snapshot.plans + snapshot.pending.map { it.plan }).flatMap { it.spec.bindings })
            if (app is HelmApp)
                scope.launch {
                    app.agent.sweepRoutines(store.plans().map { it.id }.toSet())
                    val missing = snapshot.history.filter { it.result.chat == null }.map { it.id }.toSet()
                    if (missing.isNotEmpty()) {
                        val links = app.agent.chats.db.originChats().filterKeys { it in missing }
                        if (links.isNotEmpty())
                            synchronized(this@JobAlarms) {
                                links.forEach { (run, id) -> store.recoverLink(run, id) }
                                refresh()
                            }
                    }
                }
            for (r in store.abandoned()) {
                val outcome = Outcome(ResultKind.Failed, "Interrupted. Check the result before trying again.")
                store.finish(r.id, outcome)?.let { RunService.report(app, it, outcome) }
            }
        }
    }

    private fun clock() =
        ClockReading(
            System.currentTimeMillis(),
            ZoneId.systemDefault(),
            SystemClock.elapsedRealtime(),
            Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1))

    private fun intent(p: Plan, create: Boolean): PendingIntent? {
        val uri = Uri.Builder().scheme("helm-job").authority(p.id).appendPath(p.revision.toString()).appendPath(p.next.toString()).build()
        val i = Intent(app, JobReceiver::class.java).setAction(FIRE).setData(uri)
        return PendingIntent.getBroadcast(
            app, 0, i, PendingIntent.FLAG_IMMUTABLE or if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE)
    }

    private fun jobNumber(p: Plan) = p.id.hashCode() and Int.MAX_VALUE

    private fun disarm(p: Plan) {
        if (p.requiresExactAlarm)
            intent(p, false)?.let {
                alarms.cancel(it)
                it.cancel()
            }
        else if (intervals.getPendingJob(jobNumber(p))?.extras?.getString("id") == p.id) intervals.cancel(jobNumber(p))
    }

    private fun arm(p: Plan, requireAccess: Boolean = false) {
        if (!p.active) return
        if (p.spec.time == null) {
            if (p.spec.everySeconds != null) wake(p.next)
            return
        }
        val interval = p.spec.time as? Schedule.Interval
        if (interval != null) {
            val number = jobNumber(p)
            val current = intervals.getPendingJob(number)?.extras
            if (current != null) {
                check(current.getString("id") == p.id) { "Interval id already in use" }
                if (current.getInt("revision") == p.revision) return
            }
            val info =
                JobInfo.Builder(number, ComponentName(app, IntervalService::class.java))
                    .setPeriodic(interval.period)
                    .setExtras(
                        PersistableBundle().apply {
                            putString("id", p.id)
                            putInt("revision", p.revision)
                        })
                    .build()
            check(intervals.schedule(info) == JobScheduler.RESULT_SUCCESS) { "Android refused the interval" }
        } else {
            access.value = alarms.canScheduleExactAlarms()
            if (!access.value) {
                check(!requireAccess) { "Allow Alarms & reminders for Helm to check back" }
                return
            }
            val elapsed = p.elapsed > 0 && p.boot == clock().boot
            alarms.setExactAndAllowWhileIdle(
                if (elapsed) AlarmManager.ELAPSED_REALTIME_WAKEUP else AlarmManager.RTC_WAKEUP,
                if (elapsed) p.elapsed else p.next,
                checkNotNull(intent(p, true)))
        }
    }

    fun repair() = scope.launch { runCatching { reconcile() }.onFailure(::failed) }

    fun failed(e: Throwable) {
        Log.e("Helm", "Scheduling failed", e)
        problem.value = e.message ?: "Couldn't schedule work"
    }

    @Synchronized
    fun reconcile() {
        access.value = alarms.canScheduleExactAlarms()
        val now = clock()
        for (old in db.plans().filter { it.active }) {
            runCatching {
                    val p = db.adjust(old.id, now) ?: return@runCatching
                    if (p.parentRun != null) return@runCatching
                    if (now.now >= p.deadline && db.expire(p, now.now)) {
                        disarm(p)
                        return@runCatching
                    }
                    if (p != old) disarm(old)
                    if (p.requiresExactAlarm && now.now - p.next >= p.spec.lateMs) {
                        claim(p, now)
                    } else arm(p)
                }
                .onFailure(::failed)
        }
        refresh()
    }

    /** A check-in may already have fired and be waiting for the owner's turn to end. */
    @Synchronized
    fun chatDeleted(source: String) {
        db.forget(source)
        for ((_, task) in claims) {
            if (task.plan.source == source && task.plan.spec.waitHop > 0) stop(task.plan.id)
        }
        cancelWait(source)
    }

    @Synchronized
    fun cancelWait(source: String, expected: String? = null): Boolean {
        val old =
            db.cancelWait(source, expected)
                ?: run {
                    refresh()
                    return false
                }
        stop(old.id)
        db.sweepWatches()
        runCatching { disarm(old) }.onFailure(::failed)
        refresh()
        return true
    }

    private fun resolve(name: String): String {
        if (name.matches(Regex("""[a-zA-Z]\w*(\.[a-zA-Z]\w*)+"""))) return name
        return Apps.find(app, "")
            .filter { it.substringBeforeLast(" = ").equals(name, true) }
            .map { it.substringAfterLast(" = ") }
            .distinct()
            .singleOrNull() ?: error("Specify an exact package")
    }

    @Synchronized
    fun bridge(
        source: String,
        action: String,
        args: JSONObject,
        off: Set<Tools.Group>,
        model: ModelChoice,
        scheduled: JobSpec?,
        guest: Boolean,
        execution: Execution? = null,
    ): String {
        checkScheduling(action, scheduled, guest)
        if (args.has("action")) {
            check(args.text("action") == action)
            when (action) {
                "add" -> args.only("action", "spec")
                "list",
                "cancelWait" -> args.only("action")
                "wait",
                "watch",
                "waitForNotification" -> Unit
                else -> args.only("action", "id")
            }
        }
        if (execution != null && action !in setOf("list", "get")) check(db.fence(source) == execution.fence)
        if (action == "cancelWait") return JSONObject().put("cancelled", cancelWait(source)).toString()
        if (action in setOf("wait", "watch", "waitForNotification")) {
            val now = clock()
            val spec = JobSpec.wait(source, args, model, off, (scheduled?.waitHop ?: 0) + 1, now.now, scheduled, action, ::resolve)
            if (scheduled == null && action != "wait") return pending(db.proposeWait(source, action, spec, now))
            val (old, next) = db.replaceWait(source, spec, now, parent = execution) { arm(it, true) }
            old?.let {
                stop(it.id)
                disarm(it)
            }
            refresh()
            return JSONObject()
                .put("id", next.id)
                .put("state", "Waiting")
                .put("next", localTime(next.next))
                .put("until", spec.until)
                .put("hop", spec.waitHop)
                .put("maxHops", MAX_WAIT_HOPS)
                .toString()
        }
        val raw = args.optJSONObject("spec")?.let { JSONObject(it.toString()) }
        val id = (raw ?: args).optString("id").ifBlank { null }
        raw?.let {
            it.only("id", "name", "when", "trigger", "bindings", "threadMode", "lateSeconds", "ask", "js", "model", "memory", "off")
            it.remove("id")
            if (it.has("bindings")) {
                // Initializing the store also sweeps unreferenced pins.
                val pins = db.run { app.agent.pin(it.getJSONArray("bindings"), source) }
                it.put("bindings", pins)
            }
            it.optJSONObject("trigger")?.let { t ->
                if (t.has("notification"))
                    t.put("notification", NotificationFilter.parse(t.getJSONObject("notification"), ::resolve).json())
            }
        }
        fun summary(p: Plan) =
            JSONObject()
                .put("id", p.id)
                .put("name", p.spec.name)
                .put("state", p.state.name)
                .put("next", if (p.active) localTime(p.next) else null)
        if (action == "list") return JSONArray(db.plans().filter { it.source == source && it.spec.waitHop == 0 }.map(::summary)).toString()
        if (action == "get") {
            val p = db.get(requireNotNull(id))?.takeIf { it.source == source && it.spec.waitHop == 0 } ?: error("No such job in this chat")
            val last = list.value.history.firstOrNull { it.job == id }
            return summary(p).put("spec", JSONObject(p.spec.json)).put("last", last?.result?.kind?.name).toString()
        }
        require(action == "add" || id != null) { "Job id required" }
        val proposed = db.propose(source, action, id, raw?.let { JobSpec.parse(it, off, model) }, clock())
        return pending(proposed)
    }

    private fun pending(proposed: Proposal): String {
        refresh()
        return JSONObject().put("id", proposed.plan.id).put("state", "Pending").put("token", proposed.token).toString()
    }

    @Synchronized
    fun acknowledge(id: String) {
        db.acknowledge(id)
        refresh()
    }

    @Synchronized
    fun cancel(token: String) {
        db.cancel(token)
        refresh()
    }

    @Synchronized
    fun approve(request: Proposal) {
        val spec = request.plan.spec
        if (request.action in setOf("watch", "waitForNotification", "add", "resume")) {
            check(spec.trigger !is Trigger.Notification) { "Set up notification delivery in Layer when the Helm consumer is available" }
            spec.bindings.forEach(bindings::file)
        }
        if (request.action == "watch") {
            val (prior, _) = db.replaceWait(request.plan.source, spec, clock(), request) { arm(it, true) }
            prior?.let {
                stop(it.id)
                disarm(it)
            }
            refresh()
            return
        }
        val old = db.get(request.plan.id)
        if (request.action == "runNow" && spec.waitHop > 0) check(spec.kind == JobKind.TIMER)
        if (request.action in setOf("add", "resume") && request.plan.requiresExactAlarm) {
            check(alarms.canScheduleExactAlarms()) { "Grant alarm access first" }
        }
        val now = clock()
        val install = request.action in setOf("add", "resume")
        val next =
            if (!install) db.change(request, now)
            else {
                var registered: Plan? = null
                try {
                    db.install(request, now) { candidate ->
                        arm(candidate, true)
                        registered = candidate
                    }
                } catch (e: Exception) {
                    registered?.let { runCatching { disarm(it) } }
                    old?.let { runCatching { arm(it) } }
                    refresh()
                    throw e
                }
            }
        if (old != null && (next == null || request.action == "add" && old.spec.resetScratch(next.spec)) && app is HelmApp)
            app.agent.clearRoutine(old.id)
        if (request.action == "pause") stop(request.plan.id)
        try {
            if (request.action == "runNow") {
                val p = requireNotNull(next)
                val task = db.claim(p.id, p.revision, p.next, now, manual = true) ?: error("Already running or finished")
                if (p.spec.time is Schedule.Once) runCatching { disarm(p) }.onFailure(::failed)
                start(task)
            } else {
                if (old != null && !(old.spec.time is Schedule.Interval && next?.spec?.time is Schedule.Interval)) disarm(old)
                if (next == null) stop(request.plan.id)
            }
        } finally {
            refresh()
        }
    }

    /** A miss consumes the slot too. Arm its successor even if the foreground start fails. */
    private fun claim(p: Plan, now: ClockReading): Claim? {
        val task = db.claim(p.id, p.revision, p.next, now)
        val next =
            db.get(p.id)
                ?: run {
                    refresh()
                    return null
                }
        if (p.requiresExactAlarm) runCatching { arm(next) }.onFailure(::failed)
        refresh()
        if (task == null && next != p) {
            val last = list.value.history.firstOrNull { it.job == p.id }
            if (last?.result?.kind == ResultKind.Missed) RunService.report(app, next, last.result)
        }
        return task
    }

    @Synchronized
    fun fire(id: String, revision: Int, due: Long, key: String): Boolean {
        val p = db.get(id) ?: return false
        if (!p.active || !p.requiresExactAlarm || p.revision != revision || p.next != due) return false
        val now = clock()
        val adjusted = db.adjust(id, now) ?: return false
        return start(claim(adjusted, now) ?: return false, key)
    }

    @Synchronized
    fun interval(id: String, revision: Int): Claim? {
        val p = db.get(id) ?: return null
        if (!p.active || p.spec.time !is Schedule.Interval || p.revision != revision) return null
        return claim(p, clock())?.also { register(it) }
    }

    private fun start(task: Claim, key: String? = null): Boolean {
        register(task)
        foreground.update { it + (task.id to task) }
        return try {
            RunService.startJob(app, task.id, key)
            true
        } catch (e: Exception) {
            rejected(task.id, e)
            false
        }
    }

    fun rejected(id: String, e: Throwable) {
        foreground.value[id]?.let { complete(it, Outcome(ResultKind.Failed, "Couldn't start work: ${e.message}")) }
    }

    private fun register(task: Claim) {
        stops[task.id] = Job()
        claims[task.id] = task
    }

    fun stop(job: String) {
        synchronized(this) { deferred.remove(job)?.cancel() }
        probes[job]?.cancel()
        claims.values.filter { it.plan.id == job }.forEach { stops[it.id]?.cancel() }
    }

    @Synchronized
    fun pauseAll(): List<Plan> {
        val paused = db.pauseAll()
        claims.values.filter { it.plan.spec.waitHop == 0 }.forEach { stop(it.plan.id) }
        paused.forEach(::disarm)
        refresh()
        return paused
    }

    @Synchronized
    fun startFresh(id: String) {
        check(claims.values.none { it.plan.id == id })
        db.get(id)?.sharedChat?.let(::detach)
    }

    @Synchronized
    fun detach(chat: String) {
        db.detach(chat)
        refresh()
    }

    @Synchronized
    fun admit(run: Execution, chat: String) {
        if (run.spec.kind == JobKind.TIMER) check(alarms.canScheduleExactAlarms()) { "Alarm access revoked" }
        db.admit(run, chat)
        refresh()
    }

    @Synchronized
    fun link(run: Execution, chat: String) {
        db.link(run, chat)
        refresh()
    }

    fun watchScratch(chain: String, args: JSONObject) = db.watchScratch(chain, args)

    suspend fun execute(task: Claim) {
        val owner = currentCoroutineContext()[Job]!!
        val stop = stops[task.id] ?: return
        val registration = stop.invokeOnCompletion { if (it != null) owner.cancel() }
        var result = Outcome(ResultKind.Stopped, "Stopped")
        try {
            currentCoroutineContext().ensureActive()
            val p = task.plan
            val input =
                task.input
                    ?: if (p.spec.waitHop == 0) JSONObject().put("due", p.next).put("manual", task.slot.startsWith("manual")).toString()
                    else null
            val run =
                Execution(
                    p.spec,
                    task.id,
                    p.id,
                    p.revision,
                    p.source,
                    task.slot,
                    input,
                    p.spec.chatId ?: p.sharedChat,
                    task.fence,
                    p.deadline,
                    background = task.id !in foreground.value)
            result =
                withContext(Dispatchers.IO) {
                    if (!db.valid(run)) return@withContext Outcome(ResultKind.Stopped, "Expired or cancelled")
                    try {
                        p.spec.bindings.forEach(bindings::file)
                    } catch (e: Exception) {
                        synchronized(this@JobAlarms) {
                            db.pauseDamaged(p)
                            disarm(p)
                            refresh()
                        }
                        throw e
                    }
                    app.agent.scheduledRunner.run(run, if (run.background) 240000L else 3600000L)
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            result = Outcome(ResultKind.Failed, e.message ?: "Job failed")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                registration.dispose()
                complete(task, result)
            }
        }
    }

    @Synchronized
    private fun complete(task: Claim, result: Outcome) {
        try {
            claims.remove(task.id)
            stops.remove(task.id)
            val successor = db.plans().firstOrNull { it.parentRun == task.id }
            val p =
                db.finish(task.id, result)
                    ?: run {
                        refresh()
                        return
                    }
            if (successor != null)
                runCatching { if (result.kind == ResultKind.Success) arm(successor.copy(parentRun = null)) else disarm(successor) }
                    .onFailure(::failed)
            if (!p.active) runCatching { disarm(p) }.onFailure(::failed)
            refresh()
            RunService.report(app, p, result)
        } finally {
            foreground.update { it - task.id }
        }
    }

    private val deferred = mutableMapOf<String, Job>()

    @Synchronized
    private fun deferUntilIdle(p: Plan) {
        if (p.id in deferred) return
        deferred[p.id] =
            scope.launch {
                app.agent.runs.first { p.source !in it }
                synchronized(this@JobAlarms) {
                    deferred.remove(p.id)
                    refresh()
                }
            }
    }

    private var waking = Long.MAX_VALUE
    private var nextId = -102
    private var dispatching = false

    private fun wake(at: Long) {
        if (at >= waking && intervals.getPendingJob(nextId) != null) return
        val info =
            JobInfo.Builder(nextId, ComponentName(app, DispatchService::class.java))
                .setMinimumLatency((at - clock().now).coerceAtLeast(0))
                .build()
        check(intervals.schedule(info) == JobScheduler.RESULT_SUCCESS) { "Android refused scheduled work. Retry." }
        waking = at
    }

    private fun refresh() {
        list.value = db.snapshot()
        val at =
            list.value.plans
                .filter { it.spec.waitHop > 0 && it.state !in setOf(JobState.Paused, JobState.Finished) }
                .minOfOrNull {
                    if (it.spec.everySeconds != null &&
                        it.parentRun == null &&
                        !probes.containsKey(it.id) &&
                        it.id !in deferred &&
                        it.state != JobState.Admitting)
                        minOf(it.next, it.deadline)
                    else it.deadline
                }
        if (at != null) runCatching { wake(at) }.onFailure(::failed)
    }

    suspend fun dispatch(id: Int) {
        synchronized(this) {
            if (dispatching) {
                waking = Long.MAX_VALUE
                return
            }
            dispatching = true
            waking = Long.MAX_VALUE
            nextId = if (id == -102) -103 else -102
        }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val now = clock()
                val p =
                    synchronized(this) {
                        db.plans().firstOrNull {
                            it.spec.waitHop > 0 &&
                                it.state !in setOf(JobState.Paused, JobState.Finished) &&
                                (now.now >= it.deadline ||
                                    it.parentRun == null &&
                                        it.spec.everySeconds != null &&
                                        it.id !in deferred &&
                                        it.state in setOf(JobState.Active, JobState.Ready) &&
                                        it.next <= now.now)
                        }
                    } ?: break
                if (now.now >= p.deadline) {
                    synchronized(this) {
                        if (db.expire(p, now.now)) {
                            stop(p.id)
                            disarm(p)
                        }
                    }
                    continue
                }
                if (p.state == JobState.Ready) {
                    if (app.agent.runs.value.containsKey(p.source)) {
                        deferUntilIdle(p)
                        continue
                    }
                    val task = synchronized(this) { claim(p, now)?.also(::register) } ?: break
                    execute(task)
                    continue
                }
                kotlinx.coroutines.supervisorScope {
                    val job =
                        launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                            try {
                                if (p.spec.url != null) {
                                    val chat = requireNotNull(app.agent.chat(p.source))
                                    check(Tools.Group.WEB !in chat.off)
                                }
                                val result = WatchProbe.check(app, p.spec, now.now, db.scratchInput(p))
                                db.tick(p, result, clock().now)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                db.tick(p, null, clock().now)
                            }
                        }
                    synchronized(this@JobAlarms) { if (db.get(p.id) == p) probes[p.id] = job else job.cancel() }
                    try {
                        job.join()
                    } finally {
                        probes.remove(p.id)
                    }
                }
            }
        } finally {
            synchronized(this) {
                dispatching = false
                refresh()
            }
        }
    }

    companion object {
        const val DRAIN = -101
        const val FIRE = "dev.mandel.layer.helm.FIRE"
    }
}
