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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** Serialize changes to the private schedule and its OS wakeups. Never hold this lock while running work. */
internal class JobAlarms(private val app: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val list = MutableStateFlow(JobList())
    val access = MutableStateFlow(false)
    val problem = MutableStateFlow<String?>(null)
    val foreground = MutableStateFlow<Map<String, Claim>>(emptyMap())
    // Registered at claim, before RunService or JobService can start the coroutine.
    private val stops = ConcurrentHashMap<String, Job>()
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val intervals = app.getSystemService(JobScheduler::class.java)
    private val db by lazy {
        JobStore(File(app.noBackupFilesDir, "scheduled.db")).also { store ->
            for (r in store.abandoned()) {
                val outcome = Outcome(ResultKind.Failed, "Interrupted. Check the result before trying again.")
                store.finish(r.id, outcome)?.let { RunService.report(app, it, outcome) }
            }
        }
    }

    private fun clock() = ClockReading(System.currentTimeMillis(), ZoneId.systemDefault(), SystemClock.elapsedRealtime(),
        Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1))

    private fun intent(p: Plan, create: Boolean): PendingIntent? {
        val uri = Uri.Builder().scheme("helm-job").authority(p.id).appendPath(p.revision.toString()).appendPath(p.next.toString()).build()
        val i = Intent(app, JobReceiver::class.java).setAction(FIRE).setData(uri)
        return PendingIntent.getBroadcast(app, 0, i, PendingIntent.FLAG_IMMUTABLE or
            if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE)
    }

    private fun jobNumber(p: Plan) = p.id.hashCode() and Int.MAX_VALUE

    private fun disarm(p: Plan) {
        if (p.timed) intent(p, false)?.let { alarms.cancel(it); it.cancel() }
        else if (intervals.getPendingJob(jobNumber(p))?.extras?.getString("id") == p.id) intervals.cancel(jobNumber(p))
    }

    private fun arm(p: Plan, requireAccess: Boolean = false) {
        if (!p.active) return
        val interval = p.spec.schedule as? Schedule.Interval
        if (interval != null) {
            val number = jobNumber(p)
            val current = intervals.getPendingJob(number)?.extras
            if (current != null) {
                check(current.getString("id") == p.id) { "Interval id already in use" }
                if (current.getInt("revision") == p.revision) return
            }
            val info = JobInfo.Builder(number, ComponentName(app, IntervalService::class.java))
                .setPeriodic(interval.period).setExtras(PersistableBundle().apply {
                    putString("id", p.id)
                    putInt("revision", p.revision)
                }).build()
            check(intervals.schedule(info) == JobScheduler.RESULT_SUCCESS) { "Android refused the interval" }
        } else {
            access.value = alarms.canScheduleExactAlarms()
            if (!access.value) {
                check(!requireAccess) { "Allow Alarms & reminders for Helm to check back" }
                return
            }
            val elapsed = p.elapsed > 0 && p.boot == clock().boot
            alarms.setExactAndAllowWhileIdle(if (elapsed) AlarmManager.ELAPSED_REALTIME_WAKEUP else AlarmManager.RTC_WAKEUP,
                if (elapsed) p.elapsed else p.next, checkNotNull(intent(p, true)))
        }
    }

    fun repair() = scope.launch { runCatching { reconcile() }.onFailure(::failed) }

    fun failed(e: Throwable) {
        Log.e("Helm", "Scheduling failed", e)
        problem.value = e.message ?: "Couldn't schedule work"
    }

    @Synchronized fun reconcile() {
        access.value = alarms.canScheduleExactAlarms()
        val now = clock()
        for (old in db.plans().filter { it.active }) {
            runCatching {
                val p = db.adjust(old.id, now) ?: return@runCatching
                if (p != old) disarm(old)
                if (p.timed && now.now - p.next >= p.spec.lateMs) {
                    claim(p, now)
                } else arm(p)
            }.onFailure(::failed)
        }
        list.value = db.snapshot()
    }

    /** A check-in may already have fired and be waiting for the owner's turn to end. */
    @Synchronized fun chatDeleted(source: String) {
        for ((_, task) in foreground.value) {
            if (task.plan.source == source && task.plan.spec.waitHop > 0) stop(task.plan.id)
        }
        cancelWait(source)
    }

    @Synchronized fun cancelWait(source: String, expected: String? = null): Boolean {
        val old = db.cancelWait(source, expected) ?: return false
        runCatching { disarm(old) }.onFailure(::failed)
        list.value = db.snapshot()
        return true
    }

    /** Only bounded check-ins can arm directly. A stale OS delivery can't claim a replaced id. */
    private fun wait(source: String, spec: JobSpec): String {
        val (old, next) = db.replaceWait(source, spec, clock()) { arm(it, requireAccess = true) }
        if (old != null) runCatching { disarm(old) }.onFailure(::failed)
        list.value = db.snapshot()
        return JSONObject().put("id", next.id).put("state", "Waiting").put("next", localTime(next.next))
            .put("hop", spec.waitHop).put("maxHops", MAX_WAIT_HOPS).toString()
    }

    @Synchronized fun bridge(
        source: String, action: String, args: JSONObject, off: Set<Tools.Group>, model: ModelChoice,
        scheduled: JobSpec?, guest: Boolean,
    ): String {
        checkScheduling(action, scheduled, guest)
        if (action == "cancelWait") return JSONObject().put("cancelled", cancelWait(source)).toString()
        if (action == "wait") return wait(source, JobSpec.wait(source, args, model, off, (scheduled?.waitHop ?: 0) + 1))
        val raw = args.optJSONObject("spec")
        val id = (raw ?: args).optString("id").ifBlank { null }
        fun summary(p: Plan) = JSONObject().put("id", p.id).put("name", p.spec.name).put("state", p.state.name)
            .put("next", if (p.active) localTime(p.next) else null)
        if (action == "list") return JSONArray(db.plans().filter { it.source == source }.map(::summary)).toString()
        if (action == "get") {
            val p = db.get(requireNotNull(id))?.takeIf { it.source == source } ?: error("No such job in this chat")
            val last = list.value.history.firstOrNull { it.job == id }
            return summary(p).put("spec", JSONObject(p.spec.json)).put("last", last?.result?.kind?.name).toString()
        }
        require(action == "add" || id != null) { "Job id required" }
        val proposed = db.propose(source, action, id, raw?.let { JobSpec.parse(it, off, model) }, clock())
        list.value = db.snapshot()
        return JSONObject().put("id", proposed.plan.id).put("state", "Pending owner approval in this chat").toString()
    }

    @Synchronized fun cancel(token: String) {
        db.cancel(token)
        list.value = db.snapshot()
    }

    @Synchronized fun approve(request: Proposal) {
        val old = db.get(request.plan.id)
        if (request.action in setOf("add", "resume") && request.plan.timed) {
            check(alarms.canScheduleExactAlarms()) { "Grant alarm access first" }
        }
        val now = clock()
        val next = db.change(request, now)
        try {
            if (request.action == "runNow") {
                val p = requireNotNull(next)
                val task = db.claim(p.id, p.revision, p.next, now, manual = true) ?: error("Already running or finished")
                if (p.spec.schedule is Schedule.Once) runCatching { disarm(p) }.onFailure(::failed)
                start(task)
            } else {
                old?.let(::disarm)
                if (next == null) stop(request.plan.id) else arm(next)
            }
        } finally { list.value = db.snapshot() }
    }

    /** A miss consumes the slot too. Arm its successor even if the foreground start fails. */
    private fun claim(p: Plan, now: ClockReading): Claim? {
        val task = db.claim(p.id, p.revision, p.next, now)
        val next = db.get(p.id) ?: return null
        if (p.timed) runCatching { arm(next) }.onFailure(::failed)
        list.value = db.snapshot()
        if (task == null && next != p) {
            val last = list.value.history.firstOrNull { it.job == p.id }
            if (last?.result?.kind == ResultKind.Missed) RunService.report(app, next, last.result)
        }
        return task
    }

    @Synchronized fun fire(id: String, revision: Int, due: Long, key: String): Boolean {
        val p = db.get(id) ?: return false
        if (!p.active || !p.timed || p.revision != revision || p.next != due) return false
        val now = clock()
        val adjusted = db.adjust(id, now) ?: return false
        return start(claim(adjusted, now) ?: return false, key)
    }

    @Synchronized fun interval(id: String, revision: Int): Claim? {
        val p = db.get(id) ?: return null
        if (!p.active || p.timed || p.revision != revision) return null
        return claim(p, clock())?.also { stops[p.id] = Job() }
    }

    private fun start(task: Claim, key: String? = null): Boolean {
        stops[task.plan.id] = Job()
        foreground.update { it + (task.id to task) }
        return try { RunService.startJob(app, task.id, key); true } catch (e: Exception) { rejected(task.id, e); false }
    }

    fun rejected(id: String, e: Throwable) {
        foreground.value[id]?.let { complete(it, Outcome(ResultKind.Failed, "Couldn't start work: ${e.message}")) }
    }

    fun stop(job: String) { stops[job]?.cancel() }

    suspend fun execute(task: Claim) {
        val owner = currentCoroutineContext()[Job]!!
        val stop = stops[task.plan.id] ?: return
        val registration = stop.invokeOnCompletion { if (it != null) owner.cancel() }
        var result = Outcome(ResultKind.Stopped, "Stopped")
        try {
            currentCoroutineContext().ensureActive()
            result = withContext(Dispatchers.IO) { app.agent.scheduledRunner.run(task.plan.spec) }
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

    @Synchronized private fun complete(task: Claim, result: Outcome) {
        try {
            stops.remove(task.plan.id)
            val p = db.finish(task.id, result) ?: return
            if (!p.active) runCatching { disarm(p) }.onFailure(::failed)
            list.value = db.snapshot()
            RunService.report(app, p, result)
        } finally { foreground.update { it - task.id } }
    }

    companion object { const val FIRE = "dev.mandel.layer.helm.FIRE" }
}
