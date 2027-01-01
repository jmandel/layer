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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Serialize changes to the private schedule and its OS wakeups. Never hold this lock while running work. */
internal class JobAlarms(private val app: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val list = MutableStateFlow(JobList())
    fun activitySnapshot(now: Long) = db.activitySnapshot(now)

    fun timeline(id: String) = db.timeline(id)

    @Synchronized
    fun transition(run: Execution, action: TriggerAction, json: String?, done: Boolean = false, requestedPhase: String? = null) {
        check(stops[run.claimId]?.isActive == true)
        db.transition(run, action, json, done, requestedPhase)
        list.value = db.snapshot(claims.values)
    }

    @Synchronized
    fun closeTrigger(t: Occurrence, state: TriggerState) {
        db.closeTrigger(t, state, clock())
        claims.values.filter { it.lease?.id == t.id }.forEach { stopClaim(it.id) }
        refresh()
    }

    @Synchronized
    fun continueTrigger(t: Occurrence, reply: Ask) {
        val p = requireNotNull(db.get(t.job))
        if (p.spec.threadMode == ConversationMode.THIS_CHAT && app is HelmApp) {
            check(app.agent.chat(p.source) != null) { "Linked chat is no longer available" }
        }
        val task = db.continueTrigger(t, reply).also(::register)
        check(start(task)) { "Couldn’t start the reply" }
        refresh()
    }

    fun history(job: String) = db.history(job)

    fun feed(query: String, limit: Int, before: Record?) = db.feed(query, limit, before)

    @Synchronized
    fun clearOrphanHistory(jobId: String? = null): Int =
        db.clearOrphanHistory(jobId).also { refresh() }

    fun inspectJson(): String {
        val snap = db.snapshot()
        return JSONObject()
            .put("watches", JSONArray((if (app is HelmApp) app.agent.watchViews.value.values.flatten()
                else watchStore.list().filter { it.visible }.map { it.view() }).map { it.json().put("chat", it.chatId) }))
            .put("plans", JSONArray(snap.plans.map { p ->
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.spec.name)
                    .put("state", p.state.name)
                    .put("outcome", p.outcome)
                    .put("threadMode", p.spec.threadMode?.name)
                    .phaseInfo(p)
                    .put("source", p.source)
                    .put("failures", p.failures)
                    .put("reason", p.reason)
                    .put("next", p.next.takeIf { p.active && it > 0 }?.let(::localTime))
            }))
            .put("triggers", JSONArray(snap.triggers.map { t ->
                JSONObject()
                    .put("id", t.id)
                    .put("job", t.job)
                    .put("phase", t.phase)
                    .put("name", t.name)
                    .put("state", t.state.name)
                    .put("chat", t.chat)
                    .put("summary", t.summary)
                    .put("updated", localTime(t.updated))
            }))
            .put("issues", JSONArray(snap.issues.map { i ->
                JSONObject().put("id", i.id).put("source", i.source).put("reason", i.reason)
            }))
            .put("runs", JSONArray(snap.history.map { r ->
                JSONObject()
                    .put("id", r.id)
                    .put("job", r.job)
                    .put("name", r.name)
                    .put("kind", r.result.kind.name)
                    .put("chat", r.result.chat)
                    .put("at", localTime(r.at))
                    .put("text", r.result.text.take(200))
            }))
            .toString()
    }

    data class Undo(val label: String, val plans: List<Plan>, val deleted: Boolean)

    val undo = MutableStateFlow<Undo?>(null)

    private fun offer(item: Undo) {
        undo.value = item
        scope.launch {
            kotlinx.coroutines.delay(10000)
            synchronized(this@JobAlarms) {
                undo.compareAndSet(item, null)
                if (item.deleted) {
                    val gone = item.plans.filter { db.get(it.id) == null }
                    gone.forEach {
                        db.clearWorkspace(it.id, queueLinuxCleanup = true)
                        if (app is HelmApp) app.agent.clearRoutine(it.id)
                    }
                    if (gone.isNotEmpty()) {
                        workspaceRevision.value++
                        launchLinuxCleanup()
                    }
                }
            }
        }
    }

    @Synchronized
    fun restore(item: Undo) {
        if (!undo.compareAndSet(item, null)) return
        for (old in item.plans) runCatching {
                if (item.deleted) {
                    val p = old.copy(revision = old.revision + 2)
                    if (p.spec.threadMode == ConversationMode.THIS_CHAT && app is HelmApp) {
                        check(app.agent.chat(p.source) != null) { "Linked chat is no longer available" }
                    }
                    if (p.active) {
                        p.spec.bindings.forEach(bindings::file)
                        consumer.verify(p)
                        check(!p.requiresExactAlarm || alarms.canScheduleExactAlarms())
                        check(p.spec.time !is Schedule.Once || p.next > clock().now)
                    }
                    val restored = if (p.active && p.spec.time != null && p.spec.time !is Schedule.Once) p.armed(clock()) else p
                    if (restored.active && !restored.spec.phased) install(restored)
                    db.restore(restored, clock())
                } else {
                    val p = requireNotNull(db.get(old.id))
                    check(p.state == JobState.Paused && p.revision == old.revision + (if (p.spec.phased) 0 else 1))
                    consumer.verify(p)
                    approve(Proposal("", "resume", p))
                }
            }
            .onFailure(::failed)
        refresh()
    }

    val access = MutableStateFlow(false)
    val problem = MutableStateFlow<String?>(null)
    val foreground = MutableStateFlow<Map<String, Claim>>(emptyMap())
    val workspaceRevision = MutableStateFlow(0L)
    // Registered at claim, before RunService or JobService can start the coroutine.
    private val stops = ConcurrentHashMap<String, Job>()
    val bindings = Bindings(File(app.noBackupFilesDir, "bindings"))
    private val claims = ConcurrentHashMap<String, Claim>()
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val intervals = app.getSystemService(JobScheduler::class.java)
    private val db by lazy {
        JobStore(File(app.noBackupFilesDir, "scheduled.db")).also { store ->
            val snapshot = store.snapshot()
            bindings.sweep((snapshot.plans + snapshot.pending.map { it.plan }).flatMap { it.spec.bindings })
            if (app is HelmApp)
                scope.launch {
                    val liveIds = store.plans().map { it.id }.toSet()
                    app.agent.sweepRoutines(liveIds)
                    synchronized(this@JobAlarms) { store.sweepWorkspaces(liveIds) }
                    drainLinuxCleanups()
                    val missing = store.unlinked()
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
                store.complete(r.id, outcome, clock())?.let { (plan, recorded) -> RunService.report(app, plan, recorded, store.triggerForRun(r.id)) }
            }
        }
    }

    val notifications = dev.mandel.layer.client.notifications.LayerNotifications(app)
    private val consumer by lazy { NotificationConsumer(notifications, db, ::stopRoutine) }
    val checked = MutableStateFlow(0L)

    val watchStore get() = db.watches
    @Synchronized fun watchEpoch(pkg: String, reason: String = "") = consumer.watchEpoch(pkg, reason)
    @Synchronized fun verifyWatch(row: WatchRecord) = consumer.verifyWatch(row)
    @Synchronized fun refreshWatches(strict: Boolean = false) = refresh(strict)
    @Synchronized fun requestDispatch() = wake(clock().now)

    fun requireExact() = check(alarms.canScheduleExactAlarms()) { "Allow Alarms & reminders for Helm" }

    @Synchronized
    fun watchAlarm(id: String, revision: Long, due: Long) {
        val r = watchStore.get(id) ?: return
        if (r.active && r.revision == revision && r.alarmAt == due) wake(due)
    }

    private val timers = mutableSetOf<String>()
    private fun reconcileTimers() {
        val desired = watchStore.list().filter { it.active && it.alarmAt != null }
            .associateBy { "helm-watch://${it.id}/${it.revision}/${it.alarmAt}" }
        for (uri in timers - desired.keys) {
            intent(Uri.parse(uri), false)?.let { alarms.cancel(it); it.cancel() }
            timers.remove(uri)
        }
        for ((uri, r) in desired) {
            val at = requireNotNull(r.alarmAt)
            if (uri in timers || at <= clock().now) continue
            // A timer is nothing without its alarm. A deadline still has the scheduled dispatch.
            if (r.spec.on is WatchTrigger.Timer) requireExact() else if (!alarms.canScheduleExactAlarms()) continue
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at,
                requireNotNull(intent(Uri.parse(uri), true)))
            timers += uri
        }
    }

    suspend fun recent(args: JSONObject): String {
        val pkg = resolve(args.getString("app"))
        val rawLimit = args.opt("limit")
        val limit = (rawLimit as? Number)?.toDouble()?.takeIf { it.isFinite() && it == it.toInt().toDouble() }?.toInt()
        require(limit != null && limit in 1..20) {
            "notifications.recent(app, limit): limit must be an integer from 1 to 20; got $rawLimit"
        }
        val result = notifications.recent(pkg, limit)
        if (!result.optBoolean("ok")) {
            val err = result.optString("error").ifEmpty { "Unavailable" }
            if (err == "DENIED") error("Notification access for $pkg is turned off in Layer → Apps with access.")
            error("Enable Android notification access for Layer to read notifications ($err).")
        }
        return result.toString()
    }

    suspend fun replyNotification(args: JSONObject): String {
        val pkg = resolve(args.getString("app"))
        val key = args.getString("key").trim()
        val text = args.getString("text")
        val hash = args.optString("contentHash", "")
        val actionId = args.optString("actionId", "")
        require(key.isNotEmpty() && text.isNotBlank()) { "notifications.reply requires notificationKey and nonblank text" }
        val result = notifications.reply(pkg, key, text, hash, actionId)
        if (!result.optBoolean("ok") && result.optString("error") in setOf("OFF", "DISCONNECTED", "DENIED")) {
            val err = result.optString("error")
            if (err == "DENIED") error("Notification access for $pkg is turned off in Layer → Apps with access.")
            error("Notification listener unavailable in Layer ($err).")
        }
        return result.toString()
    }

    suspend fun actNotification(args: JSONObject): String {
        val pkg = resolve(args.getString("app"))
        val key = args.getString("key").trim()
        val actionId = args.getString("actionId").trim()
        val hash = args.optString("contentHash", "")
        require(key.isNotEmpty() && actionId.isNotEmpty()) { "notifications.act requires notificationKey and actionId" }
        val result = notifications.act(pkg, key, actionId, hash)
        if (!result.optBoolean("ok") && result.optString("error") in setOf("OFF", "DISCONNECTED", "DENIED")) {
            val err = result.optString("error")
            if (err == "DENIED") error("Notification access for $pkg is turned off in Layer → Apps with access.")
            error("Notification listener unavailable in Layer ($err).")
        }
        return result.toString()
    }

    suspend fun dismissNotification(args: JSONObject): String {
        val pkg = resolve(args.getString("app"))
        val key = args.getString("key").trim()
        require(key.isNotEmpty()) { "notifications.dismiss requires notificationKey" }
        val result = notifications.dismiss(pkg, key)
        if (!result.optBoolean("ok") && result.optString("error") in setOf("OFF", "DISCONNECTED")) {
            error("Notification listener unavailable in Layer (${result.optString("error")}).")
        }
        return result.toString()
    }

    private fun install(p: Plan) {
        arm(p, true)
        if (p.notification != null || db.get(p.id)?.notification != null) consumer.sync(p)
    }

    private suspend fun drain() {
        DrainHints.consume()
        synchronized(this) {
            try {
                consumer.repair()
            } finally {
                refresh()
            }
        }
        do {
            val result = notifications.drain()
            check(result.optBoolean("ok")) { "Layer unavailable. Retry." }
            val ids =
                synchronized(this) {
                    val stopped = mutableListOf<String>()
                    val page = db.receive(result.getJSONArray("events"), stopped)
                    stopped.forEach(::stopRoutine)
                    refresh(strict = true)
                    page
                }
            if (ids.isNotEmpty()) check(notifications.ack(ids).optBoolean("ok")) { "Layer acknowledgement failed" }
        } while (result.optBoolean("more") || DrainHints.consume())
    }

    fun clock() =
        ClockReading(
            System.currentTimeMillis(),
            ZoneId.systemDefault(),
            SystemClock.elapsedRealtime(),
            Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1))

    private fun intent(p: Plan, create: Boolean) = intent(Uri.parse(p.alarmUri), create)

    private fun intent(uri: Uri, create: Boolean): PendingIntent? {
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
        else if (p.spec.time is Schedule.Interval && intervals.getPendingJob(jobNumber(p))?.extras?.let {
            it.getString("id") == p.id && it.getInt("revision") == p.revision
        } == true) intervals.cancel(jobNumber(p))
    }

    private fun arm(p: Plan, requireAccess: Boolean = false) {
        if (!p.wakeable) return
        if (p.spec.time == null && p.timeoutAt == null) {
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
        installedPhases.clear()
        timers.clear()
        watchStore.adjust(now)
        watchStore.expire()
        for (old in db.plans().filter { it.wakeable }) {
            runCatching {
                    val p = db.adjust(old.id, now) ?: return@runCatching
                    if (p != old && !p.spec.phased) disarm(old)
                    if (p.alarmDue != null && now.now - p.next >= p.spec.lateMs &&
                        (!p.spec.phased || !db.hasBatch(p))) {
                        claim(p, now)
                    } else if (!p.spec.phased) arm(p)
                }
                .onFailure(::failed)
        }
        try {
            consumer.repair()
        } catch (e: Exception) {
            retryRegistration(e)
        } finally {
            checked.value = now.now
            refresh()
        }
    }

    @Synchronized
    fun chatDeleted(source: String) {
        val (linked, routines) = db.forget(source)
        routines.forEach { r ->
            stopRoutine(r.id)
            runCatching { disarm(r) }.onFailure(::failed)
        }
        for ((_, task) in claims) {
            if (task.lease?.id in linked) stops[task.id]?.cancel()
        }
        refresh()
    }

    @Synchronized
    fun purgeChat(source: String) {
        val (linked, routines) = db.purgeChat(source)
        routines.forEach { r ->
            stopRoutine(r.id)
            runCatching { disarm(r) }.onFailure(::failed)
            runCatching { RunService.clearJob(app, r.id) }
            if (app is HelmApp) app.agent.clearRoutine(r.id)
        }
        val purgedIds = routines.mapTo(mutableSetOf()) { it.id }
        if (purgedIds.isNotEmpty()) {
            undo.value?.takeIf { u -> u.plans.any { it.id in purgedIds } }?.let { undo.compareAndSet(it, null) }
            workspaceRevision.value++
            launchLinuxCleanup()
        }
        if (routines.isNotEmpty()) {
            val snapshot = db.snapshot()
            bindings.sweep((snapshot.plans + snapshot.pending.map { it.plan }).flatMap { it.spec.bindings })
        }
        for ((_, task) in claims) {
            if (task.lease?.id in linked) stops[task.id]?.cancel()
        }
        refresh()
    }

    fun resolve(name: String): String {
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
        authority: TurnAuthority,
    ): String {
        checkScheduling(action, authority)
        if (args.has("action")) {
            check(args.text("action") == action)
            when (action) {
                "add" -> args.only("action", "spec")
                "list" -> args.only("action")
                "workspace" -> Unit
                else -> args.only("action", "id")
            }
        }
        val raw = args.optJSONObject("spec")?.let { JSONObject(it.toString()) }
        val id = (raw ?: args).optString("id").ifBlank { null }
        fun resolveModelField(obj: JSONObject) {
            val v = obj.opt("model")
            if (v is String) {
                val m = app.agent.resolveModel(v)
                obj.put("model", JSONObject().put("label", m.label).put("accountId", m.accountId).put("modelId", m.modelId))
            }
        }
        val allRoutines = authority.manageAutomation && Tools.Group.MEMORY !in off
        val existing = id?.let { db.get(it)?.takeIf { p -> (allRoutines || p.source == source) } }
        val pendingExisting = if (existing == null && id != null) {
            db.pendingProposal(id)?.takeIf { prop -> prop.action == "add" && (allRoutines || prop.plan.source == source) }
        } else null
        raw?.let {
            require(it.toString().length <= 200000) { "Oversized job" }
            it.only(
                "id", "name", "when", "trigger", "phases", "initialPhase", "bindings", "threadMode", "lateSeconds", "ask", "agent", "js", "model", "memory", "off")
            it.remove("id")
            if (action == "add" && !it.has("threadMode")) {
                (existing ?: pendingExisting?.plan)?.spec?.threadMode?.let { mode -> it.put("threadMode", mode.name) }
            }
            resolveModelField(it)
            if (it.has("js")) it.put("triage", true)
            it.optJSONObject("agent")?.let(::resolveModelField)
            it.optJSONObject("ask")?.let(::resolveModelField)
            it.optJSONObject("js")?.let(::resolveModelField)
            if (it.has("bindings")) {
                // Initializing the store also sweeps unreferenced pins.
                val pins = db.run { app.agent.pin(it.getJSONArray("bindings"), source) }
                it.put("bindings", pins)
            }
            it.optJSONObject("phases")?.let { phases ->
                require(phases.length() in 1..16)
                for (name in phases.keys().asSequence().toList())
                    phases.put(name, PhaseSpec.parse(phases.getJSONObject(name), ::resolve).json())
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
                .phaseInfo(p)
                .put("state", p.state.name)
                .put("outcome", p.outcome)
                .put("reason", p.reason)
                .put("threadMode", p.spec.threadMode?.name)
                .put("next", if (p.active && p.next > 0) localTime(p.next) else null)
        fun summaryPending(prop: Proposal) =
            JSONObject()
                .put("id", prop.plan.id)
                .put("name", prop.plan.spec.name)
                .phaseInfo(prop.plan)
                .put("state", "Pending")
                .put("token", prop.token)
                .put("threadMode", prop.plan.spec.threadMode?.name)
                .put("next", null)
        if (action == "list") {
            val plans = db.plans().filter { (allRoutines || it.source == source) }
            val planIds = plans.mapTo(mutableSetOf()) { it.id }
            val pendingAdds = db.pendingProposals().filter {
                it.action == "add" && it.plan.id !in planIds && (allRoutines || it.plan.source == source)
            }
            return JSONArray(plans.map(::summary) + pendingAdds.map(::summaryPending)).toString()
        }
        if (action == "get") {
            val p = existing
            if (p != null) {
                val last = db.history(requireNotNull(id)).firstOrNull()
                val out = summary(p).put("spec", JSONObject(p.spec.json)).put("last", last?.result?.kind?.name)
                if (p.spec.phased) out.put("transitions", JSONArray(db.transitions(p.id, 5).map {
                    JSONObject().put("at", it.at).put("from", it.from ?: JSONObject.NULL).put("to", it.to).put("cause", it.cause)
                }))
                if (p.spec.recurring) out.put("workspace", RoutineWorkspace.summaryJson(db.workspace(p.id)))
                return out.toString()
            }
            val prop = pendingExisting ?: error("No such job")
            return summaryPending(prop)
                .put("spec", JSONObject(prop.plan.spec.json))
                .put("last", JSONObject.NULL)
                .toString()
        }
        if (action == "workspace") {
            check(authority.manageAutomation) { "Only an interactive chat may access another routine's workspace via schedule.workspace()" }
            val p =
                db.get(requireNotNull(id))?.takeIf { (allRoutines || it.source == source) } ?: error("No such job")
            require(p.spec.recurring) { "Routine workspaces are only available for recurring routines" }
            val op = args.text("op")
            if (op.startsWith("scratch") && app is HelmApp) {
                return when (op) {
                    "scratchKeys" -> JSONArray(app.agent.routineScratchKeys(p.id)).toString()
                    "scratchGet" -> {
                        val raw = app.agent.routineScratchCall(p.id, JSONObject().put("action", "get").put("key", args.text("key")))
                        JSONObject().put("found", raw.isNotEmpty()).put("json", raw).toString()
                    }
                    "scratchPut" -> {
                        app.agent.routineScratchCall(p.id, JSONObject().put("action", "put").put("key", args.text("key")).put("json", args.text("json")))
                        workspaceRevision.value++
                        JSONObject().put("ok", true).toString()
                    }
                    "scratchRemove" -> {
                        app.agent.routineScratchCall(p.id, JSONObject().put("action", "remove").put("key", args.text("key")))
                        workspaceRevision.value++
                        JSONObject().put("ok", true).toString()
                    }
                    "scratchClear" -> {
                        app.agent.clearRoutine(p.id)
                        workspaceRevision.value++
                        JSONObject().put("ok", true).toString()
                    }
                    else -> error("Unknown routine scratch operation: $op")
                }
            }
            val inner = JSONObject(args.toString()).put("action", op)
            val result = db.callWorkspaceInteractive(p.id, p.spec, inner, "Owner")
            if (op in setOf("setPlaybook", "write", "remove", "setTriage")) workspaceRevision.value++
            return result
        }
        require(action == "add" || id != null) { "Job id required" }
        if (action == "runNow" &&
            existing?.spec?.threadMode == ConversationMode.THIS_CHAT &&
            existing.spec.chatId == source
        ) {
            error(
                "This routine runs in the current chat and cannot start until this turn ends. " +
                    "To test it now, use schedule.trial(\"${existing.id}\"). Do not sleep or poll schedule.get().",
            )
        }
        if (action == "remove" && existing == null) {
            val removed = db.cancelPendingAdd(requireNotNull(id), source, allRoutines) ?: error("No such job")
            refresh()
            return JSONObject()
                .put("id", removed.plan.id)
                .put("state", "Removed")
                .put("threadMode", removed.plan.spec.threadMode?.name)
                .put("recurring", removed.plan.spec.recurring)
                .toString()
        }
        val spec = raw?.let { JobSpec.parse(it, off, model, source = source) }
        if (spec?.threadMode == ConversationMode.THIS_CHAT && app is HelmApp) {
            require(app.agent.chat(source) != null) { "THIS_CHAT requires an existing chat" }
        }
        val proposed = db.propose(source, action, id, spec, clock(), allowAnySource = allRoutines)
        val needsAlarmAccess = action in setOf("add", "resume") && proposed.plan.requiresExactAlarm && !alarms.canScheduleExactAlarms()
        val needsNotificationAccess = action in setOf("add", "resume") &&
            proposed.plan.packages.any { runCatching { consumer.checkAccess(it) }.isFailure }
        if (needsAlarmAccess || needsNotificationAccess) return pending(proposed)
        approve(proposed)
        val current = db.get(proposed.plan.id)
        RunService.scheduled(app, current ?: proposed.plan, action)
        return JSONObject()
            .put("id", proposed.plan.id)
            .phaseInfo(current)
            .put("state", current?.state?.name ?: if (action == "remove") "Removed" else "Applied")
            .put("threadMode", (current ?: proposed.plan).spec.threadMode?.name)
            .put("recurring", (current ?: proposed.plan).spec.recurring)
            .put("next", current?.takeIf { it.active && it.next > 0 }?.next?.let(::localTime))
            .toString()
    }

    private fun JSONObject.phaseInfo(p: Plan?) = apply {
        if (p != null && p.spec.phased) {
            val name = p.activePhase ?: p.spec.initialPhase!!
            put("phase", name)
            put("nextWakeup", if (p.wakeable || p.armGeneration == 0L) p.nextWakeup(name, p.timeoutAt) else JSONObject.NULL)
        }
    }

    private fun pending(proposed: Proposal): String {
        refresh()
        return JSONObject().put("id", proposed.plan.id).phaseInfo(proposed.plan).put("state", "Pending").put("token", proposed.token).toString()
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
    fun approve(original: Proposal) {
        val request =
            if (original.plan.spec.phased && original.action in setOf("add", "resume")) {
                val epochs = original.plan.packages.associateWith { consumer.checkAccess(it) }
                original.copy(plan = original.plan.copy(phaseEpochs = epochs))
            } else if (original.plan.notification != null && original.action in setOf("add", "resume")) {
                val epoch = consumer.checkAccess(original.plan.copy(epoch = null))
                original.copy(plan = original.plan.copy(epoch = epoch))
            } else original
        val spec = request.plan.spec
        if (request.action in setOf("add", "resume")) {

            spec.bindings.forEach(bindings::file)
        }
        val old = db.get(request.plan.id)
        if (request.action == "runNow" && old?.spec?.phased == true) check(old.wakeable)
        if (request.action == "runNow" && old?.notification != null) {
            check(old.epoch != null) { "Review access" }
            consumer.verify(old)
        }
        if (request.action in setOf("add", "resume", "runNow") && spec.threadMode == ConversationMode.THIS_CHAT && app is HelmApp) {
            check(app.agent.chat(request.plan.source) != null) { "Linked chat is no longer available" }
        }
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
                        registered = candidate
                        install(candidate)
                    }
                } catch (e: Exception) {
                    registered?.let { runCatching { disarm(it) } }
                    old?.let { runCatching { arm(it) } }
                    refresh()
                    throw e
                }
            }
        if (old != null && next == null) offer(Undo("Routine deleted", listOf(old), true))
        if (old != null && next != null && request.action == "add" && old.spec.resetScratch(next.spec)) {
            if (app is HelmApp) app.agent.clearRoutine(old.id)
            if (db.disableWorkspaceTriage(old.id, "Disabled after routine instructions changed", "System")) {
                workspaceRevision.value++
            }
        }
        if (request.action in setOf("pause", "end", "remove")) stopRoutine(request.plan.id)
        try {
            if (request.action == "runNow") {
                val p = requireNotNull(next)
                val task = db.claim(p.id, p.revision, p.next, now, manual = true, armGeneration = p.armGeneration) ?: error("Already running or finished")
                register(task)
                if (p.spec.time is Schedule.Once) runCatching { disarm(p) }.onFailure(::failed)
                start(task)
            } else if (old != null) {
                disarm(old)
            }
        } finally {
            refresh()
        }
    }

    /** A miss consumes the slot too. Arm its successor even if the foreground start fails. */
    private fun claim(p: Plan, now: ClockReading): Claim? {
        val task = db.claim(p.id, p.revision, p.next, now, armGeneration = p.armGeneration,
            wake = if (p.timeoutAt != null && p.next <= now.now) WakeKind.Timeout else WakeKind.Notification)?.also(::register)
        val next =
            db.get(p.id)
                ?: run {
                    refresh()
                    return null
                }
        if (!p.spec.phased && p.requiresExactAlarm) runCatching { arm(next) }.onFailure(::failed)
        refresh()
        if (task == null && next != p) {
            val last = list.value.history.firstOrNull { it.job == p.id }
            if (last?.result?.kind == ResultKind.Missed) RunService.report(app, next, last.result)
        }
        return task
    }

    @Synchronized
    fun fire(id: String, revision: Int, due: Long, key: String, generation: Long = 0): Boolean {
        val p = db.get(id) ?: return false
        if (!p.wakeable || p.armGeneration != generation || p.revision != revision || p.alarmDue != due) return false
        val now = clock()
        val adjusted = db.adjust(id, now) ?: return false
        if (adjusted.next > now.now || adjusted.elapsed > now.elapsed && adjusted.boot == now.boot) {
            arm(adjusted)
            refresh()
            return false
        }
        return start(claim(adjusted, now) ?: return false, key)
    }

    @Synchronized
    fun interval(id: String, revision: Int): Claim? {
        val p = db.get(id) ?: return null
        if (!p.active || p.spec.time !is Schedule.Interval || p.revision != revision) return null
        return claim(p, clock())
    }

    private fun start(task: Claim, key: String? = null): Boolean {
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

    fun stopCurrentRun(job: String, claimId: String) {
        if (claims[claimId]?.plan?.id == job) stopClaim(claimId)
    }

    fun stopClaim(id: String) {
        stops[id]?.cancel()
    }

    fun stopRoutine(job: String) {
        claims.values.filter { it.plan.id == job }.forEach { stopClaim(it.id) }
    }

    @Synchronized
    fun pauseAll(): List<Plan> {
        val paused = db.pauseAll()
        claims.keys.forEach(::stopClaim)
        if (paused.isNotEmpty()) offer(Undo("Routines paused", paused, false))
        paused.forEach(::disarm)
        refresh()
        return paused
    }

    @Synchronized
    fun checkAdmission(run: Execution) {
        if (run.hasPrivateTriggerData) {
            val current = requireNotNull(db.get(run.jobId))
            check(current.revision == run.revision && current.armGeneration == run.armGeneration)
            consumer.verify(current)
        }
    }

    @Synchronized
    fun admit(run: Execution, chat: String) {
        db.admit(run, chat)
        refresh()
    }


    @Synchronized
    fun routineForInteractive(source: String, id: String, off: Set<Tools.Group>): Plan {
        val allRoutines = Tools.Group.MEMORY !in off
        return db.get(id)?.takeIf { (allRoutines || it.source == source) }
            ?: error("No such job")
    }

    @Synchronized
    fun effectiveScript(plan: Plan): EffectiveScript? = db.effectiveScript(plan)

    @Synchronized
    fun workspace(jobId: String): WorkspaceSnapshot = db.workspace(jobId)

    @Synchronized
    fun workspaceFile(jobId: String, path: String): RoutineFile? = db.workspaceFile(jobId, path)

    @Synchronized
    fun workspaceFiles(jobId: String): List<RoutineFile> = db.workspaceFiles(jobId)

    @Synchronized
    fun workspaceBundle(jobId: String): Pair<WorkspaceSnapshot, List<RoutineFile>> =
        db.workspace(jobId) to db.workspaceFiles(jobId)

    @Synchronized
    fun setWorkspacePlaybook(jobId: String, text: String, actor: String = "Owner", expectedRevision: Long? = null): WorkspaceSnapshot =
        db.setWorkspacePlaybook(jobId, text, actor, expectedRevision).also { workspaceRevision.value++ }

    @Synchronized
    fun writeWorkspaceFile(
        jobId: String,
        path: String,
        body: String,
        actor: String = "Owner",
        expectedRevision: Int? = null,
    ): RoutineFile =
        db.writeWorkspaceFile(jobId, path, body, actor, expectedRevision).also { workspaceRevision.value++ }

    @Synchronized
    fun removeWorkspaceFile(jobId: String, path: String, actor: String = "Owner"): Boolean =
        db.removeWorkspaceFile(jobId, path, actor).also { if (it) workspaceRevision.value++ }

    @Synchronized
    fun setWorkspaceTriage(jobId: String, path: String?, actor: String = "Owner", note: String? = null): WorkspaceSnapshot =
        db.setWorkspaceTriage(jobId, path, actor, note).also { workspaceRevision.value++ }

    @Synchronized
    fun disableWorkspaceTriage(jobId: String, note: String?, actor: String = "System") {
        if (db.disableWorkspaceTriage(jobId, note, actor)) workspaceRevision.value++
    }

    @Synchronized
    fun callWorkspace(run: Execution, args: JSONObject, actor: String): String {
        val action = args.optString("action")
        val result = if (run.dryRun) {
            db.callWorkspaceInteractive(run.jobId, run.spec, args, actor)
        } else {
            db.callWorkspace(run, args, actor)
        }
        if (action in setOf("setPlaybook", "write", "remove", "setTriage")) workspaceRevision.value++
        return result
    }

    @Synchronized
    fun resetWorkspace(jobId: String) {
        db.clearWorkspace(jobId, queueLinuxCleanup = true)
        if (app is HelmApp) app.agent.clearRoutine(jobId)
        workspaceRevision.value++
        launchLinuxCleanup()
    }

    fun launchLinuxCleanup() {
        if (app !is HelmApp) return
        scope.launch { drainLinuxCleanups() }
    }

    suspend fun drainLinuxCleanups() {
        if (app !is HelmApp) return
        val items = synchronized(this) { db.pendingLinuxCleanups() }
        if (items.isEmpty()) return
        app.agent.linux.refresh()
        if (!app.agent.linux.ready) return
        for (item in items) {
            val busy = synchronized(this) { claims.values.any { it.plan.id == item.job } }
            if (busy) continue
            if (app.agent.linux.drop(item.folder)) {
                synchronized(this) { db.clearLinuxCleanup(item.job) }
            }
        }
    }

    suspend fun execute(task: Claim) {
        val owner = currentCoroutineContext()[Job]!!
        val stop = stops[task.id] ?: return
        val registration = stop.invokeOnCompletion { if (it != null) owner.cancel() }
        var result = Outcome(ResultKind.Stopped, "Stopped")
        try {
            currentCoroutineContext().ensureActive()
            val p = task.plan
            val target =
                when {
                    p.spec.threadMode == ConversationMode.THIS_CHAT -> {
                        val bound = requireNotNull(p.spec.chatId)
                        check(bound == p.source)
                        check(task.target == null || task.target == bound)
                        bound
                    }
                    task.reply != null -> task.target
                    else -> p.spec.chatId
                }
            val run =
                Execution(
                    p.spec,
                    task.id,
                    p.id,
                    p.revision,
                    p.source,
                    task.slot,
                    task.input,
                    target,
                    background = task.id !in foreground.value,
                    lease = task.lease,
                    reply = task.reply, activePhase = p.activePhase, armGeneration = p.armGeneration, triggerInput = task.triggerInput)
            result =
                withContext(Dispatchers.IO) {
                    synchronized(this@JobAlarms) {
                        if (db.valid(run)) consumer.verify(p)
                    }
                    val activeRun = synchronized(this@JobAlarms) {
                        if (!db.valid(run)) return@synchronized null
                        run.copy(effectiveScript = db.effectiveScript(p))
                    } ?: return@withContext Outcome(ResultKind.Stopped, "Expired or cancelled")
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
                    app.agent.scheduledRunner.run(activeRun, activeRun.timeoutMs())
                }
        } catch (e: CancellationException) {
            val preempted = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SchedulerPreemptedException>().firstOrNull()
            if (preempted != null) result = Outcome(ResultKind.Stopped, "Interrupted by Android (reason ${preempted.stopReason})", neutral = true)
            else if (stop.isActive) result = Outcome(ResultKind.Failed, "Interrupted")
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
            val cancelled = stops.remove(task.id)?.isCancelled == true
            val outcome = if (cancelled) Outcome(ResultKind.Stopped, OWNER_STOPPED) else result
            val (p, recorded) =
                db.complete(task.id, outcome, clock())
                    ?: run {
                        // Owner dismissal may have rearmed while this run was still unwinding.
                        db.get(task.plan.id)?.takeIf { it.timeoutAt != null }?.let { installedPhases.remove(it.alarmUri) }
                        refresh()
                        return
                    }
            if (!p.active) runCatching { disarm(task.plan) }.onFailure(::failed)
            refresh()
            RunService.report(app, p, recorded, db.triggerForRun(task.id))
        } finally {
            foreground.update { it - task.id }
        }
    }

    private var waking = Long.MAX_VALUE
    private var nextId = -102
    private val dispatching = mutableSetOf<Int>()

    private fun wake(at: Long) {
        // Do not replace either running JobService. Completion refreshes all deadlines.
        if (nextId in dispatching) return
        if (at >= waking && intervals.getPendingJob(nextId) != null) return
        val info =
            JobInfo.Builder(nextId, ComponentName(app, DispatchService::class.java))
                .setMinimumLatency((at - clock().now).coerceAtLeast(0))
                .build()
        check(intervals.schedule(info) == JobScheduler.RESULT_SUCCESS) { "Android refused scheduled work. Retry." }
        waking = at
    }

    private val installedPhases = mutableSetOf<String>()
    private var retryAt: Long? = null
    private var retryDelay = 15000L

    private fun retryRegistration(e: Throwable) {
        failed(e)
        if (retryAt == null) {
            retryAt = clock().now + retryDelay
            retryDelay = minOf(900000L, retryDelay * 2)
        }
    }

    // The journal is committed with the plan. Replaying cancellation or setExact is safe after a crash.
    private fun reconcilePhases() {
        for (p in db.plans().filter { it.spec.phased && it.wakeable }) {
            runCatching {
                if (p.requiresExactAlarm && !alarms.canScheduleExactAlarms()) {
                    if (db.revoke(p)) stopRoutine(p.id)
                } else if (p.timeoutAt != null && p.alarmUri !in installedPhases) {
                    arm(p, true)
                    installedPhases += p.alarmUri
                }
            }.onFailure(::retryRegistration)
        }
        for (uri in db.retiredAlarms()) {
            installedPhases.remove(uri)
            intent(Uri.parse(uri), false)?.let { alarms.cancel(it); it.cancel() }
            db.cancelledAlarm(uri)
        }
    }

    private fun refresh(strict: Boolean = false) {
        val registration = runCatching { consumer.sync() }.onFailure(::retryRegistration)
        runCatching { reconcilePhases() }.onFailure(::retryRegistration)
        list.value = db.snapshot(claims.values)
        runCatching { reconcileTimers() }.onFailure {
            if (strict) throw it
            retryRegistration(it)
        }
        val at = watchStore.nextDue()
        val earliest = listOfNotNull(at, db.nextBatch()?.second, retryAt).minOrNull()
        if (earliest != null)
            try {
                wake(earliest)
            } catch (e: Exception) {
                if (strict) throw e
                failed(e)
            }
        if (strict) registration.getOrThrow()
    }

    suspend fun dispatch(id: Int) {
        if (id == DRAIN) {
            drain()
            requestDispatch()
            return
        }
        synchronized(this) {
            waking = Long.MAX_VALUE
            dispatching.add(id)
            nextId = if (id == -102) -103 else -102
        }
        try {
            synchronized(this) {
                if ((retryAt ?: Long.MAX_VALUE) <= clock().now) {
                    retryAt = null
                    runCatching { reconcile() }.onFailure(::retryRegistration)
                    if (retryAt == null) retryDelay = 15000L else wake(retryAt!!)
                }
            }
            kotlinx.coroutines.coroutineScope {
                if (app is HelmApp) {
                    app.agent.awaitRecovered()
                    // Drain any last-second Layer events before expiring notification watches that crossed their cutoff.
                    if (watchStore.list().any { it.active && it.spec.on is WatchTrigger.Notification && clock().now >= it.expiresAt }) {
                        runCatching { drain() }
                    }
                    launch { app.agent.watches.resumeChildren() }
                    launch { app.agent.watches.dispatch() }
                }
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val now = clock()
                    val task = synchronized(this) {
                        val batch = db.nextBatch()?.takeIf { it.second <= now.now }
                        val p = batch?.let { db.get(it.first) } ?: return@synchronized null
                        consumer.verify(p)
                        claim(p, now)
                    } ?: break
                    // Give execute its own cancellation target while preserving serial batch delivery.
                    launch(start = CoroutineStart.UNDISPATCHED) { execute(task) }.join()
                }
            }
        } finally {
            synchronized(this) {
                dispatching.remove(id)
                if (nextId in dispatching) nextId = id
                refresh()
            }
        }
    }

    companion object {
        const val DRAIN = -101
        const val FIRE = "dev.mandel.layer.helm.FIRE"
    }
}
