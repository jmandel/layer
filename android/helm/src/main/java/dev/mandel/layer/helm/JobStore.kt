package dev.mandel.layer.helm

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal enum class JobState {
    Active,
    Paused,
    Claimed,
    Finished,
    Failed
}

internal val JobState.terminal get() = this == JobState.Finished || this == JobState.Failed
internal val JobState.canRun get() = !terminal && this != JobState.Claimed
internal const val OWNER_STOPPED = "Stopped by owner"

internal enum class ResultKind {
    Running,
    Success,
    Failed,
    Missed,
    Stopped
}

internal enum class ArmState { Legacy, Armed, Claimed, AwaitingOwner, Inactive }
internal enum class WakeKind { Notification, Timeout, Manual }

internal data class PhaseTransition(val seq: Long, val job: String, val revision: Int, val generation: Long,
    val at: Long, val from: String?, val to: String?, val cause: String, val runId: String?)

internal data class Plan(
    val id: String,
    val source: String,
    val spec: JobSpec,
    val revision: Int,
    val state: JobState,
    val next: Long,
    val elapsed: Long = 0,
    val boot: Int = -1,
    val consumed: Long = Long.MIN_VALUE,
    val failures: Int = 0,
    val zone: String = "",
    val reason: String? = null,
    val epoch: Long? = null,
    val matches: Int = 0,
    val suppressed: Int = 0,
    val activePhase: String? = null,
    val armGeneration: Long = 0,
    val timeoutAt: Long? = null,
    val armState: ArmState = ArmState.Legacy,
    val phaseEpochs: Map<String, Long> = emptyMap(),
    val phaseTriggerId: String? = null,
    val previousShortWake: Long? = null,
    val lastShortWake: Long? = null,
) {
    val outcome get() = when (state) {
        JobState.Finished -> if (reason == OWNER_STOPPED) "Cancelled" else "Success"
        JobState.Failed -> "Failed"
        else -> null
    }
    val phaseSpec get() = activePhase?.let(spec::phase)
    val wakeable get() = active && (!spec.phased || armState == ArmState.Armed)
    val alarmDue get() = if (spec.phased) timeoutAt else next.takeIf { requiresExactAlarm }
    val alarmUri get() = "helm-job://$id/$revision/" + (if (spec.phased) "$armGeneration/" else "") + next

    // Charge actual timeout claims only. Notifications, manual checks and missed slots cost nothing.
    fun phaseDue(name: String, now: Long): Long? {
        val seconds = spec.phase(name).afterSeconds ?: return null
        val requested = Math.addExact(now, seconds * 1000)
        return if (seconds < 900 && previousShortWake != null)
            maxOf(requested, Math.addExact(previousShortWake, 900_000L))
        else requested
    }

    fun nextWakeup(name: String, due: Long?) = spec.phase(name).json().put("due", due)

    fun armPhase(name: String, generation: Long, clock: ClockReading): Plan {
        val phase = spec.phase(name)
        val due = phaseDue(name, clock.now)
        val delay = due?.minus(clock.now)
        return copy(activePhase = name, armGeneration = generation, state = JobState.Active, armState = ArmState.Armed,
            timeoutAt = due, next = due ?: 0, elapsed = delay?.let { Math.addExact(clock.elapsed, it) } ?: 0,
            boot = clock.boot, zone = clock.zone.id, phaseTriggerId = null, epoch = phase.notification?.let { phaseEpochs[it.packageName] })
    }

    val active
        get() = state == JobState.Active

    val canPause get() = active || state == JobState.Claimed

    val requiresExactAlarm
        get() = spec.requiresExactAlarm

    fun slot(clock: ClockReading): String =
        when (spec.time) {
            null -> "event-$revision"
            is Schedule.Wall -> clock.date(next).toString()
            is Schedule.Once -> "once-$revision"
            is Schedule.Interval -> "period-$next"
        }

    fun armed(clock: ClockReading): Plan {
        if (spec.phased) return armPhase(activePhase ?: spec.initialPhase!!, armGeneration, clock)
        val next = spec.time?.next(clock, consumed) ?: 0L
        require(next == 0L || next > clock.now) { "That time has passed" }
        val delay = (spec.time as? Schedule.Once)?.delay ?: 0
        return copy(
            state = JobState.Active,
            next = next,
            elapsed = if (delay > 0) clock.elapsed + delay else 0,
            boot = clock.boot,
            zone = clock.zone.id,
            failures = 0)
    }

    fun adjusted(clock: ClockReading): Plan {
        if (!wakeable) return this
        if (timeoutAt != null && boot != clock.boot)
            return copy(boot = clock.boot, elapsed = if (next > clock.now) Math.addExact(clock.elapsed, next - clock.now) else 0)
        val wall = spec.time as? Schedule.Wall
        if (elapsed > 0 && clock.boot == boot) {
            val due = clock.now + (elapsed - clock.elapsed)
            val shift = due - next
            if (kotlin.math.abs(shift) <= 1000) return this
            // Keep the same elapsed spacing when the owner changes the wall clock.
            return copy(next = due, timeoutAt = timeoutAt?.let { due },
                previousShortWake = previousShortWake?.plus(shift), lastShortWake = lastShortWake?.plus(shift))
        }
        if (wall == null) return this
        if (zone != clock.zone.id || clock.now < next) {
            val due = wall.next(clock, consumed)
            return copy(next = due, zone = clock.zone.id)
        }
        val latest = wall.latest(clock)
        return if (latest != null && latest > next) copy(next = latest) else this
    }
}

internal data class Proposal(val token: String, val action: String, val plan: Plan, val expectedGeneration: Long = plan.armGeneration)

internal data class Claim(
    val id: String,
    val plan: Plan,
    val at: Long,
    val slot: String = "",
    val input: String? = null,
    val lease: TriggerLease? = null,
    val reply: Ask? = null,
    val target: String? = null,
    val triggerInput: String? = input
) {
    val activePhase get() = plan.activePhase
    val armGeneration get() = plan.armGeneration
}

internal data class Outcome(
    val kind: ResultKind,
    val text: String,
    val chat: String? = null,
    val notice: String? = null,
    val neutral: Boolean = false,
    val quiet: Boolean = false,
    val originMissing: Boolean = false,
)

internal data class Record(
    val id: String,
    val job: String,
    val at: Long,
    val result: Outcome,
    val name: String = "Routine",
    val quiet: Boolean = false,
    val revision: Int = 0,
)

internal data class Attention(val id: String, val source: String, val reason: String)

internal data class JobList(
    val plans: List<Plan> = emptyList(),
    val pending: List<Proposal> = emptyList(),
    val history: List<Record> = emptyList(),
    val issues: List<Attention> = emptyList(),
    val loaded: Boolean = false,
    val triggers: List<Occurrence> = emptyList(),
    val transitions: List<PhaseTransition> = emptyList(),
    private val liveClaims: Map<String, String> = emptyMap(),
    val activityRevision: Long = 0,
) {
    // Only one claim can run per routine. A continuation has a new claim ID on the original trigger.
    val running: Map<String, String> = buildMap {
        for (t in triggers) if (t.state.executing) put(t.job, t.id)
        for (r in history) if (r.result.kind == ResultKind.Running) put(r.job, r.id)
        putAll(liveClaims)
    }
}

/** One app process, one connection. All callers off main. An approved revision never changes its work. */
internal class JobStore(file: File, private val now: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null)
    val watches = WatchStore(db, now)
    // A purge may only affect records older than the visible history page.
    @Volatile private var activityRevision = 0L
    private val columns =
        "id,source,spec,revision,state,due,elapsed,boot,consumed,failures,zone,reason,epoch,matches,suppressed,activePhase,armGeneration,timeoutAt,armState,phaseEpochs,phaseTriggerId,previousShortWake,lastShortWake"

    init {
        db.enableWriteAheadLogging()
        try {
            check(db.version in 0..9) { "Unsupported schedule database" }
            transaction { upgrade() }
        } catch (e: Throwable) {
            db.close()
            throw e
        }
    }

    private fun upgrade() {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS jobs(
            id TEXT PRIMARY KEY, source TEXT, spec TEXT, revision INTEGER, state TEXT,
            due INTEGER, elapsed INTEGER, boot INTEGER, consumed INTEGER, failures INTEGER, zone TEXT)""")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS proposals(
            token TEXT PRIMARY KEY, action TEXT, id TEXT UNIQUE, source TEXT, spec TEXT, revision INTEGER)""")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS runs(
            id TEXT PRIMARY KEY, job TEXT, slot TEXT, at INTEGER, kind TEXT, output TEXT, chat TEXT,
            UNIQUE(job,slot))""")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS single_run ON runs(job) WHERE kind='Running'")
        fun add(table: String, column: String) {
            if (column.substringBefore(' ') !in db.all("PRAGMA table_info($table)") { getString(1) })
                db.execSQL("ALTER TABLE $table ADD COLUMN $column")
        }
        if (db.version == 0) {
            add("jobs", "kind TEXT NOT NULL DEFAULT 'ROUTINE'")
            add("jobs", "epoch INTEGER")
            add("jobs", "reason TEXT")
            add("jobs", "matches INTEGER NOT NULL DEFAULT 0")
            add("jobs", "suppressed INTEGER NOT NULL DEFAULT 0")
            add("proposals", "stage TEXT NOT NULL DEFAULT 'Pending'")
            add("proposals", "epoch INTEGER")
            add("runs", "revision INTEGER NOT NULL DEFAULT 0")
            add("runs", "name TEXT")
            add("runs", "ended INTEGER")
            add("runs", "quiet INTEGER NOT NULL DEFAULT 0")
            add("runs", "routine INTEGER NOT NULL DEFAULT 1")
            db.execSQL("CREATE INDEX IF NOT EXISTS due_work ON jobs(state,due)")
            db.execSQL("CREATE INDEX IF NOT EXISTS run_feed ON runs(routine,at DESC,id DESC)")
            db.execSQL("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY,n INTEGER)")
            db.execSQL("CREATE TABLE IF NOT EXISTS receipts(eventId TEXT PRIMARY KEY,at INTEGER)")
            db.execSQL("CREATE TABLE IF NOT EXISTS seen(job TEXT,rev INTEGER,key TEXT,hash TEXT,at INTEGER,PRIMARY KEY(job,rev,key,hash))")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS inbox(job TEXT,rev INTEGER,firstId TEXT,ready INTEGER, count INTEGER,data TEXT,PRIMARY KEY(job,rev))")
            db.execSQL("CREATE TABLE IF NOT EXISTS starts(run TEXT PRIMARY KEY,job TEXT,at INTEGER,keysJson TEXT,ended INTEGER)")
            db.execSQL("CREATE INDEX IF NOT EXISTS rate ON starts(at)")
            db.execSQL("CREATE TABLE IF NOT EXISTS quarantine(origin TEXT,id TEXT,raw TEXT,PRIMARY KEY(origin,id))")
            db.execSQL("CREATE TABLE IF NOT EXISTS attention(id TEXT PRIMARY KEY,source TEXT,reason TEXT,at INTEGER)")
        }
        if (db.version < 6) {
            add("jobs", "previousShortWake INTEGER")
            add("jobs", "lastShortWake INTEGER")
        }
        val generation = "armGeneration INTEGER NOT NULL DEFAULT 0"
        if (db.version < 5) {
            for (table in listOf("jobs", "runs", "seen", "inbox")) add(table, generation)
            add("jobs", "activePhase TEXT")
            add("jobs", "timeoutAt INTEGER")
            add("jobs", "armState TEXT NOT NULL DEFAULT 'Legacy'")
            add("jobs", "phaseEpochs TEXT")
            add("jobs", "phaseTriggerId TEXT")
            add("proposals", "expectedGeneration INTEGER NOT NULL DEFAULT 0")
            add("runs", "phase TEXT")
        }
        db.execSQL("""CREATE TABLE IF NOT EXISTS alarm_registrations(uri TEXT PRIMARY KEY, job TEXT NOT NULL,
            revision INTEGER NOT NULL, generation INTEGER NOT NULL, due INTEGER NOT NULL, desired INTEGER NOT NULL)""")
        if (db.version < 8) discardLegacyWaits()
        watches.create()
        if (db.version < 9) add("watches", "checks INTEGER NOT NULL DEFAULT 0")
        if (db.version < 7) migrateConversationModes()
        if (db.version == 0) backfill()
        db.execSQL("UPDATE proposals SET stage='Pending' WHERE stage='Installing'")
        // Delivery gaps/overflows wake the watching agent instead of pinning static red banners.
        db.execSQL("DELETE FROM attention WHERE id LIKE 'loss/%'")
        rows("SELECT id,job,kind FROM runs WHERE kind IS NULL OR kind NOT IN ('Running','Success','Failed','Missed','Stopped')") {
            val id = getString(0)
            db.execSQL("INSERT OR REPLACE INTO quarantine(origin,id,raw) VALUES('runs',?,?)", arrayOf(id, getString(2)))
            // Keep the consumed slot even if its outcome was damaged.
            db.execSQL("UPDATE runs SET kind='Failed',output='Unreadable outcome' WHERE id=?", arrayOf(id))
        }
        db.execSQL("UPDATE runs SET output='' WHERE output IS NULL")
        if (db.version < 2) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS triggers(
                id TEXT PRIMARY KEY,job TEXT,revision INTEGER,slot TEXT,created INTEGER,updated INTEGER,
                state TEXT,dataJson TEXT,chat TEXT,version INTEGER)""")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS trigger_events(
                triggerId TEXT,seq INTEGER,at INTEGER,actor TEXT,kind TEXT,dataJson TEXT,runId TEXT,
                PRIMARY KEY(triggerId,seq))""")
            db.execSQL("CREATE INDEX IF NOT EXISTS trigger_runs ON trigger_events(runId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS trigger_feed ON triggers(updated DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS trigger_chat ON triggers(chat)")
            db.version = 2
        }
        if (db.version < 3) {
            RoutineWorkspace.createTables(db)
            db.version = 3
        }
        if (db.version < 4) {
            val cols = rows("PRAGMA table_info(trigger_events)") { getString(1) }
            if ("finishRoutine" !in cols) {
                db.execSQL("ALTER TABLE trigger_events ADD COLUMN finishRoutine INTEGER NOT NULL DEFAULT 0")
            }
        }
        if (db.version < 5) {
            add("triggers", generation)
            add("triggers", "phase TEXT")
            add("trigger_events", "requestedPhase TEXT")
            db.execSQL("""CREATE TABLE IF NOT EXISTS phase_transitions(seq INTEGER PRIMARY KEY AUTOINCREMENT,
                job TEXT NOT NULL, revision INTEGER NOT NULL, generation INTEGER NOT NULL, at INTEGER NOT NULL,
                fromPhase TEXT, toPhase TEXT, cause TEXT NOT NULL, runId TEXT)""")
            db.execSQL("CREATE INDEX IF NOT EXISTS phase_transition_feed ON phase_transitions(job,seq DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS run_arm ON runs(job,revision,armGeneration,kind)")
        }
        validateRows()
        // A surviving Running record goes through complete() in JobAlarms, honoring any
        // committed trigger disposition. A lost record cannot be resumed or replayed.
        val orphaned = rows("""SELECT id,revision FROM jobs WHERE state='Claimed'
            AND NOT EXISTS (SELECT 1 FROM runs WHERE job=jobs.id AND revision=jobs.revision AND kind='Running')""") {
            getString(0) to getInt(1)
        }
        for ((id, revision) in orphaned) {
            val reason = "Interrupted before completion"
            db.execSQL("UPDATE jobs SET state='Failed',reason=? WHERE id=?", arrayOf(reason, id))
            rows("SELECT $triggerColumns FROM triggers t WHERE job=? AND revision=?", id, revision.toString()) {
                occurrence()
            }.filterNot { it.state.closed || it.state.attention }.forEach {
                append(it, TriggerState.Failed, "System", null, JSONObject().put("reason", reason).toString())
            }
        }
        if (db.version < 7) {
            // A previous destination may still contain findings. Keep its link for review,
            // but never continue that exchange against the newly bound origin.
            rows("""SELECT t.id,t.dataJson FROM triggers t JOIN jobs j ON j.id=t.job
                WHERE j.revision=t.revision AND t.chat<>j.source AND t.state NOT IN ('Resolved','Dismissed')
                AND json_extract(j.spec,'$.threadMode')='THIS_CHAT'""") {
                getString(0) to getString(1)
            }.forEach { (id, data) ->
                val old = requireNotNull(trigger(id))
                append(old, TriggerState.Unresolved, "System", null, data, "Review previous chat")
            }
        }
        // Rebuild desired identities and retain any interrupted installation for cancellation.
        db.execSQL("UPDATE alarm_registrations SET desired=0")
        rows("SELECT $columns FROM jobs WHERE timeoutAt IS NOT NULL") { plan() }.forEach { journal(it, true) }
        db.execSQL("""CREATE TABLE IF NOT EXISTS routine_activity(
            run_id TEXT PRIMARY KEY, job_id TEXT NOT NULL, started_at INTEGER NOT NULL,
            ended_at INTEGER NOT NULL, outcome TEXT NOT NULL, quiet INTEGER NOT NULL)""")
        db.execSQL("CREATE INDEX IF NOT EXISTS routine_activity_time ON routine_activity(started_at)")
        retainActivity()
        db.version = 9
    }

    private fun discardLegacyWaits() {
        val kinds = setOf("TIMER", "WATCH", "NOTIFICATION_WAIT")
        fun legacy(raw: String?) = runCatching {
            val json = JSONObject(raw ?: return@runCatching false)
            json.optString("kind") in kinds || json.optInt("waitHop") > 0
        }.getOrDefault(false)
        val ids = rows("SELECT id,kind,spec FROM jobs") {
            getString(0).takeIf { getString(1) in kinds || legacy(getString(2)) }
        }.filterNotNull().toSet()
        val proposals = rows("SELECT id,action,spec FROM proposals") {
            getString(0).takeIf { it in ids || getString(1) in setOf("wait","watch","waitForNotification") || legacy(getString(2)) }
        }.filterNotNull()
        proposals.forEach { db.delete("proposals", "id=?", arrayOf(it)) }
        val orphans = proposals.filter { db.count("SELECT count(*) FROM jobs WHERE id=?", it) == 0L }
        for (id in ids + orphans) {
            for (table in listOf("inbox", "seen", "runs", "starts", "alarm_registrations"))
                db.delete(table, "job=?", arrayOf(id))
            db.delete("jobs", "id=?", arrayOf(id))
        }
        // Some early routine envelopes explicitly stored a zero hop count.
        for (table in listOf("jobs", "proposals")) {
            rows("SELECT id,spec FROM $table WHERE spec LIKE '%waitHop%'") {
                getString(0) to runCatching { JSONObject(getString(1)) }.getOrNull()
            }.forEach { (id, obj) ->
                if (obj != null && obj.opt("waitHop") == 0) {
                    obj.remove("waitHop")
                    db.execSQL("UPDATE $table SET spec=? WHERE id=?", arrayOf(obj.toString(), id))
                }
            }
        }
        db.execSQL("DELETE FROM meta WHERE k LIKE 'wait/%'")
        db.execSQL("DELETE FROM runs WHERE routine=0")
        db.execSQL("DROP TABLE IF EXISTS watch_values")
        db.execSQL("DROP INDEX IF EXISTS one_wait")
        db.execSQL("DROP INDEX IF EXISTS one_proposal")
    }

    private fun migrateConversationModes() {
        // Keep past run/trigger destinations. Only future admissions use the new binding.
        for (table in listOf("jobs", "proposals")) {
            rows("SELECT id,spec FROM $table") { getString(0) to getString(1) }.forEach { (id, raw) ->
                val spec = runCatching { JSONObject(raw) }.getOrNull() ?: return@forEach
                when (spec.optString("threadMode")) {
                    "SHARED" -> spec.put("threadMode", "THIS_CHAT")
                    "NEW_PER_RUN" -> spec.put("threadMode", "NEW_CHAT")
                    else -> return@forEach
                }
                if (!spec.has("ask") && !spec.has("agent")) spec.remove("threadMode")
                db.execSQL("UPDATE $table SET spec=? WHERE id=?", arrayOf(spec.toString(), id))
            }
        }
        if ("sharedChat" in rows("PRAGMA table_info(jobs)") { getString(1) }) {
            db.execSQL("ALTER TABLE jobs DROP COLUMN sharedChat")
        }
    }

    /** Do not let one unreadable envelope disable repair of every other alarm. */
    private fun validateRows() {
        for (table in listOf("jobs", "proposals")) {
            val attributes = if (table == "jobs") "kind,state,due" else "action,stage,0"
            rows("SELECT id,source,spec,$attributes FROM $table") {
                val id = getString(0)
                val source = getString(1).orEmpty()
                val raw = getString(2)
                try {
                    val o = JSONObject(raw)
                    require(o.has("v") && o.has("kind") && source.isNotBlank())
                    val spec = JobSpec.parse(o, source = source)
                    if (table == "jobs") {
                        require(getString(3) == "ROUTINE")
                        JobState.valueOf(getString(4))
                        require(spec.time == null || !isNull(5))
                        if (spec.phased) {
                            val plan = requireNotNull(get(id))
                            require(plan.phaseSpec != null && plan.armGeneration > Int.MAX_VALUE)
                            require(plan.next == (plan.timeoutAt ?: 0L))
                            require((plan.timeoutAt != null) == (plan.wakeable && plan.phaseSpec!!.requiresExactAlarm))
                            require(if (plan.active) plan.armState in setOf(ArmState.Armed, ArmState.Claimed, ArmState.AwaitingOwner)
                                else plan.armState == ArmState.Inactive)
                            require((plan.phaseTriggerId != null) == (plan.active && !plan.wakeable))
                            plan.phaseTriggerId?.let { owner ->
                                val occurrence = requireNotNull(trigger(owner))
                                require(occurrence.job == id && occurrence.armGeneration == plan.armGeneration &&
                                    occurrence.revision == plan.revision && occurrence.phase == plan.activePhase)
                                if (plan.armState == ArmState.Claimed) require(running(id))
                                else require(occurrence.state.attention)
                            }
                        }
                    } else {
                        require(getString(4) in setOf("Pending", "Installing"))
                        require(getString(3) in setOf("add", "pause", "resume", "end", "remove", "runNow"))
                    }
                } catch (_: Exception) {
                    db.execSQL("INSERT OR REPLACE INTO quarantine(origin,id,raw) VALUES(?,?,?)", arrayOf(table, id, raw))
                    db.delete(table, "id=?", arrayOf(id))
                    attention(id, source, "Unreadable schedule. Review before recreating.")
                }
            }
        }
    }

    private fun attention(id: String, source: String, reason: String) =
        db.execSQL("INSERT OR REPLACE INTO attention(id,source,reason,at) VALUES(?,?,?,?)", arrayOf<Any>(id, source, reason, now()))

    private fun backfill() {
        for (table in listOf("jobs", "proposals")) {
            val extra = if (table == "jobs") "due,state" else "0,action"
            rows("SELECT id,source,spec,$extra FROM $table ORDER BY rowid DESC") {
                val id = getString(0)
                val source = getString(1).orEmpty()
                val raw = getString(2)
                val state = getString(4)
                val spec =
                    try {
                        require(source.isNotBlank() && id.isNotBlank())
                        if (table == "jobs") JobState.valueOf(state)
                        JobSpec.parse(JSONObject(raw), source = source, legacyId = id)
                    } catch (_: Exception) {
                        db.execSQL("INSERT OR REPLACE INTO quarantine(origin,id,raw) VALUES(?,?,?)", arrayOf(table, id, raw))
                        attention(id, source, "Invalid schedule. Review before recreating.")
                        db.delete(table, "id=?", arrayOf(id))
                        return@rows
                    }
                val explicit = listOf("ask", "js").any { JSONObject(raw).optJSONObject(it)?.has("chatId") == true }
                if (table == "proposals") {
                    if (explicit ||
                        state !in setOf("add", "remove", "pause", "resume", "runNow") ||
                        (state != "add" && get(id) == null))
                        db.delete(table, "id=?", arrayOf(id))
                    else db.execSQL("UPDATE proposals SET spec=?,token=? WHERE id=?", arrayOf(spec.json, newId(), id))
                    return@rows
                }
                db.execSQL("UPDATE runs SET name=?,routine=? WHERE job=?", arrayOf(spec.name, 1, id))
                if (explicit) {
                    db.execSQL("UPDATE jobs SET state='Paused',reason='Review conversation mode' WHERE id=?", arrayOf(id))
                    attention(id, source, "Review conversation mode")
                }
                db.execSQL("UPDATE jobs SET spec=? WHERE id=?", arrayOf(spec.json, id))
            }
        }
    }

    override fun close() = db.close()

    @Synchronized
    private fun <T> transaction(work: () -> T): T {
        db.beginTransactionNonExclusive()
        try {
            return work().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    private fun <T> rows(sql: String, vararg args: String, read: Cursor.() -> T): List<T> =
        db.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(c.read()) } }

    private fun Cursor.plan() =
        Plan(
            getString(0),
            getString(1),
            JobSpec.parse(JSONObject(getString(2)), source = getString(1)),
            getInt(3),
            JobState.valueOf(getString(4)),
            getLong(5),
            getLong(6),
            getInt(7),
            getLong(8),
            getInt(9),
            getString(10).orEmpty(),
            getString(11),
            if (isNull(12)) null else getLong(12),
            getInt(13),
            getInt(14), getString(15), getLong(16), if (isNull(17)) null else getLong(17),
            ArmState.valueOf(getString(18)), getString(19)?.let { raw ->
                val epochs = JSONObject(raw)
                epochs.keys().asSequence().associateWith { epochs.getLong(it) }
            }.orEmpty(), getString(20),
            if (isNull(21)) null else getLong(21), if (isNull(22)) null else getLong(22))

    private fun save(p: Plan) {
        db.execSQL(
            "INSERT OR REPLACE INTO jobs($columns) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(
                p.id,
                p.source,
                p.spec.json,
                p.revision,
                p.state.name,
                p.next.takeIf { it != 0L },
                p.elapsed,
                p.boot,
                p.consumed,
                p.failures,
                p.zone,
                p.reason,
                p.epoch,
                p.matches,
                p.suppressed,
                p.activePhase, p.armGeneration, p.timeoutAt, p.armState.name,
                if (p.spec.phased) JSONObject(p.phaseEpochs).toString() else null, p.phaseTriggerId, p.previousShortWake, p.lastShortWake))
        if (p.spec.phased) {
            db.execSQL("UPDATE alarm_registrations SET desired=0 WHERE job=?", arrayOf(p.id))
            journal(p, true)
        }
    }

    private fun journal(p: Plan, desired: Boolean) {
        val due = p.timeoutAt ?: return
        db.execSQL("INSERT OR REPLACE INTO alarm_registrations(uri,job,revision,generation,due,desired) VALUES(?,?,?,?,?,?)",
            arrayOf<Any>(p.alarmUri, p.id, p.revision, p.armGeneration, due, if (desired) 1 else 0))
    }

    fun retiredAlarms() = rows("SELECT uri FROM alarm_registrations WHERE desired=0") { getString(0) }
    fun cancelledAlarm(uri: String) = db.delete("alarm_registrations", "uri=? AND desired=0", arrayOf(uri))

    private fun newGeneration(): Long {
        val last = rows("SELECT n FROM meta WHERE k='phaseArmGeneration'") { getLong(0) }.singleOrNull()
        val next = Math.incrementExact(maxOf(last ?: 0L, Int.MAX_VALUE.toLong()))
        db.execSQL("INSERT OR REPLACE INTO meta VALUES('phaseArmGeneration',?)", arrayOf(next))
        return next
    }

    private fun Plan.inactive(reason: String? = this.reason, state: JobState = JobState.Paused) =
        if (!spec.phased) copy(state = state, revision = revision + 1, reason = reason)
        else copy(state = state, armGeneration = newGeneration(), armState = ArmState.Inactive, reason = reason,
            timeoutAt = null, next = 0, elapsed = 0, phaseTriggerId = null, epoch = null)

    private fun retire(id: String) {
        dropBatch(id)
        db.delete("seen", "job=?", arrayOf(id))
        db.execSQL("UPDATE alarm_registrations SET desired=0 WHERE job=?", arrayOf(id))
    }

    private fun move(old: Plan?, next: Plan, cause: String, run: String? = null): Plan {
        if (old?.spec?.phased == true || next.spec.phased) retire(next.id)
        save(next)
        if (next.spec.phased) {
            db.execSQL("INSERT INTO phase_transitions(job,revision,generation,at,fromPhase,toPhase,cause,runId) VALUES(?,?,?,?,?,?,?,?)",
                arrayOf<Any?>(next.id, next.revision, next.armGeneration, now(), old?.activePhase, next.activePhase, cause, run))
            db.execSQL("DELETE FROM phase_transitions WHERE job=? AND seq NOT IN (SELECT seq FROM phase_transitions WHERE job=? ORDER BY seq DESC LIMIT 50)",
                arrayOf(next.id, next.id))
        }
        return next
    }

    fun transitions(job: String, limit: Int = 50) =
        rows("SELECT seq,job,revision,generation,at,fromPhase,toPhase,cause,runId FROM phase_transitions WHERE job=? ORDER BY seq DESC LIMIT ?", job, limit.toString()) {
            PhaseTransition(getLong(0), getString(1), getInt(2), getLong(3), getLong(4), getString(5), getString(6), getString(7), getString(8))
        }


    fun generation(floor: Long = 0): Long = transaction {
        val value = maxOf(floor, generationValue()) + 1
        db.execSQL("INSERT OR REPLACE INTO meta VALUES('generation',?)", arrayOf(value))
        value
    }

    fun generationValue() = rows("SELECT n FROM meta WHERE k='generation'") { getLong(0) }.singleOrNull() ?: 0L

    fun revoke(p: Plan) = transaction {
        val current = get(p.id)
        if (current == null || current.revision != p.revision || current.armGeneration != p.armGeneration ||
            current.state.terminal || current.reason == "Linked chat deleted") return@transaction false
        dropBatch(p.id)
        move(current, current.inactive("Review access").copy(epoch = null), "revoked")
        db.delete("proposals", "id=?", arrayOf(p.id))
        attention(p.id, p.source, "Review access")
        true
    }

    /** The receiver never carries data. Commit the entire broker page before returning IDs for ack. */
    fun receive(events: JSONArray, stopped: MutableList<String>): List<String> = transaction {
        val at = now()
        db.execSQL("DELETE FROM receipts WHERE at<=?", arrayOf(at - 25 * HOUR))
        db.execSQL("DELETE FROM seen WHERE at<=?", arrayOf(at - 24 * HOUR))
        List(events.length()) { i ->
            val e = events.getJSONObject(i)
            val event = e.getString("eventId")
            if (db.count("SELECT count(*) FROM receipts WHERE eventId=?", event) > 0) return@List event
            db.execSQL("INSERT INTO receipts VALUES(?,?)", arrayOf<Any>(event, at))
            val pkg = e.optString("packageName")
            val epoch = e.getLong("epoch")
            when (e.getString("kind")) {
                "REVOKED" -> {
                    watches.list().filter { it.epoch != null && it.epoch <= epoch &&
                        (pkg.isEmpty() || it.spec.on.notification?.packageName == pkg) }.forEach { watches.stop(it.id) }
                    plans()
                        .filter {
                            it.notification != null &&
                                (pkg.isEmpty() || it.notification?.packageName == pkg) &&
                                it.epoch != null &&
                                it.epoch <= epoch
                        }
                        .forEach {
                            revoke(it)
                            stopped.add(it.id)
                        }
                }
                "MATCH" -> {
                    val id = e.getString("id")
                    if (id.startsWith("watch/")) {
                        watches.enqueueInput(e)
                        return@List event
                    }
                    val p = get(id.substringBefore('/')) ?: return@List event
                    if (!p.wakeable || e.getLong("observedAt") > (p.timeoutAt ?: Long.MAX_VALUE) ||
                        p.subscription != id ||
                        p.epoch != epoch ||
                        p.notification?.packageName != pkg ||
                        e.getLong("observedAt") <= at - HOUR)
                        return@List event
                    val key = e.getString("notificationKey")
                    val hash = e.getString("contentHash")
                    val args = arrayOf(p.id, p.revision.toString(), key, hash)
                    val duplicate = db.count("SELECT count(*) FROM seen WHERE job=? AND rev=? AND key=? AND hash=? AND armGeneration=?", *args, p.armGeneration.toString()) > 0
                    db.execSQL("INSERT OR REPLACE INTO seen(job,rev,key,hash,at,armGeneration) VALUES(?,?,?,?,?,?)", arrayOf<Any>(*args, at, p.armGeneration))
                    if (duplicate) return@List event
                    db.execSQL(
                        "DELETE FROM seen WHERE rowid IN (SELECT rowid FROM seen WHERE job=? ORDER BY at DESC,rowid DESC LIMIT -1 OFFSET 512)",
                        arrayOf(p.id))
                    val prior = inbox(p)
                    val bodies =
                        (listOf(e) + prior?.events.orEmpty())
                            .sortedByDescending { it.getLong("observedAt") }
                            .distinctBy { it.getString("notificationKey") }
                            .take(8)
                    db.execSQL(
                        "INSERT OR REPLACE INTO inbox(job,rev,firstId,ready,count,data,armGeneration) VALUES(?,?,?,?,?,?,?)",
                        arrayOf<Any>(
                            p.id,
                            p.revision,
                            prior?.first ?: event,
                            prior?.ready ?: (at + 15000),
                            (prior?.count ?: 0) + 1,
                            JSONArray(bodies).toString(), p.armGeneration))
                    save(p.copy(matches = p.matches + 1))
                }
                "GAP",
                "OVERFLOW" -> {
                    val kind = e.getString("kind")
                    watches.enqueueDeliveryNotice(pkg, kind, e)
                    val targets = plans().filter { p ->
                        p.wakeable && p.notification != null &&
                            (pkg.isEmpty() || p.notification?.packageName == pkg) &&
                            at <= (p.timeoutAt ?: Long.MAX_VALUE)
                    }
                    for (p in targets) {
                        val synthetic = JSONObject(e.toString())
                            .put("notificationKey", "delivery/$kind/${pkg.ifEmpty { "all" }}")
                            .put("observedAt", e.optLong("observedAt").takeIf { it > 0L } ?: at)
                            .put(
                                "guidance",
                                "Notification delivery recovered after an interruption; active notifications were reconciled. Check current state if needed and only notify the owner (explaining clearly) if something needs their attention.",
                            )
                        val prior = inbox(p)
                        val bodies =
                            (listOf(synthetic) + prior?.events.orEmpty())
                                .sortedByDescending { it.getLong("observedAt") }
                                .distinctBy { it.getString("notificationKey") }
                                .take(8)
                        db.execSQL(
                            "INSERT OR REPLACE INTO inbox(job,rev,firstId,ready,count,data,armGeneration) VALUES(?,?,?,?,?,?,?)",
                            arrayOf<Any>(
                                p.id,
                                p.revision,
                                prior?.first ?: event,
                                minOf(prior?.ready ?: at, at),
                                (prior?.count ?: 0) + 1,
                                JSONArray(bodies).toString(),
                                p.armGeneration))
                    }
                }
            }
            event
        }
    }

    private data class Batch(val first: String, val ready: Long, val count: Int, val events: List<JSONObject>)

    private fun inbox(p: Plan) =
        rows("SELECT firstId,ready,count,data FROM inbox WHERE job=? AND rev=? AND armGeneration=?", p.id, p.revision.toString(), p.armGeneration.toString()) {
                val events = JSONArray(getString(3))
                Batch(getString(0), getLong(1), getInt(2), List(events.length(), events::getJSONObject))
            }
            .singleOrNull()

    private fun dropBatch(job: String) {
        db.delete("inbox", "job=?", arrayOf(job))
    }

    fun hasBatch(p: Plan) = inbox(p) != null

    fun nextBatch() =
        rows(
                """SELECT i.job,min(i.ready,coalesce(j.timeoutAt,i.ready)) AS eligible FROM inbox i JOIN jobs j ON j.id=i.job AND j.revision=i.rev
        WHERE i.armGeneration=j.armGeneration AND j.armState IN ('Legacy','Armed') AND j.state='Active' AND NOT EXISTS(SELECT 1 FROM runs r WHERE r.job=i.job AND r.kind='Running')
        ORDER BY eligible LIMIT 1""") {
                    getString(0) to getLong(1)
                }
            .firstOrNull()

    private fun notificationClaim(p: Plan, at: Long): Claim? {
        val b = inbox(p) ?: return null
        if (minOf(b.ready, p.timeoutAt ?: Long.MAX_VALUE) > at || running(p.id)) return null
        dropBatch(p.id)
        val events = b.events.filter {
            val observed = it.getLong("observedAt")
            observed > at - HOUR && observed <= (p.timeoutAt ?: Long.MAX_VALUE)
        }
        if (events.isEmpty()) return null
        db.execSQL("DELETE FROM starts WHERE at<=?", arrayOf(at - HOUR))
        val keys = events.map { it.getString("notificationKey") }
        data class Start(val time: Long, val arrived: Long, val end: Long, val keys: List<String>)
        val previous =
            rows("SELECT at,ended,keysJson FROM starts WHERE job=? ORDER BY at DESC,rowid DESC", p.id) {
                val obj = JSONObject(getString(2))
                val list = obj.getJSONArray("keys")
                Start(getLong(0), obj.getLong("arrived"), getLong(1), List(list.length(), list::getString))
            }
        val arrived = b.ready - 15000
        if (previous.size >= 2) {
            val (last, first) = previous
            if (arrived - first.arrived in 0..120000 &&
                last.arrived in first.time..first.end + 30000 &&
                arrived in last.time..last.end + 30000 &&
                keys.any { it in last.keys && it in first.keys }) {
                val reason = "Suspected notification loop"
                move(p, p.inactive(reason), "paused")
                attention(p.id, p.source, reason)
                return null
            }
        }
        val capped = previous.size >= 6 || db.count("SELECT count(*) FROM starts") >= 20
        val slot = "batch/${p.revision}/${b.first}"
        val run = newId()
        if (capped) {
            save(p.copy(suppressed = p.suppressed + b.count))
            val last =
                rows("SELECT at FROM runs WHERE job=? AND output='Notification rate limit' ORDER BY at DESC LIMIT 1", p.id) { getLong(0) }
                    .firstOrNull()
            if (last == null || last <= at - HOUR) {
                db.execSQL(
                    "INSERT INTO runs(id,job,slot,at,kind,output,revision,name,ended,quiet) VALUES(?,?,?,?,'Missed','Notification rate limit',?,?,?,1)",
                    arrayOf<Any>(run, p.id, slot, at, p.revision, p.spec.name, at))
                retainActivity(run)
                trim(p.id)
            }
            return null
        }
        val info = JSONObject().put("arrived", arrived).put("keys", JSONArray(keys))
        db.execSQL("INSERT INTO starts VALUES(?,?,?,?,NULL)", arrayOf<Any>(run, p.id, at, info.toString()))
        if (p.spec.phased) return consume(p, run, at, WakeKind.Notification, batchInput(events, b.count, false))
        db.execSQL(
            "INSERT INTO runs(id,job,slot,at,kind,output,revision,name) VALUES(?,?,?,?,'Running','',?,?)",
            arrayOf<Any>(run, p.id, slot, at, p.revision, p.spec.name))
        return createTrigger(Claim(run, p, at, slot, batchInput(events, b.count, false)))
    }

    fun get(id: String) = rows("SELECT $columns FROM jobs WHERE id=?", id) { plan() }.singleOrNull()

    fun plans() = rows("SELECT $columns FROM jobs ORDER BY due") { plan() }

    fun pendingProposals(): List<Proposal> = proposals()

    fun pendingProposal(id: String): Proposal? = proposals().singleOrNull { it.plan.id == id }

    fun cancelPendingAdd(id: String, source: String, allowAnySource: Boolean = false): Proposal? = transaction {
        if (get(id) != null) return@transaction null
        val prop = pendingProposal(id)?.takeIf {
            it.action == "add" && (allowAnySource || it.plan.source == source)
        } ?: return@transaction null
        cancel(prop.token)
        prop
    }

    private fun proposals() =
        rows("SELECT token,action,id,source,spec,revision,expectedGeneration FROM proposals WHERE stage='Pending'") {
            val existing = get(getString(2))
            Proposal(
                getString(0),
                getString(1),
                Plan(
                    getString(2),
                    getString(3),
                    JobSpec.parse(JSONObject(getString(4)), source = getString(3)),
                    getInt(5),
                    JobState.Paused,
                    0,
                    consumed = existing?.consumed ?: Long.MIN_VALUE,
                    activePhase = existing?.activePhase.takeUnless { getString(1) == "add" }),
                getLong(6))
        }

    private fun records(where: String = "", vararg args: String, limit: Int = 100) =
        rows("SELECT id,job,at,kind,output,chat,name,quiet,revision FROM runs $where ORDER BY at DESC,id DESC LIMIT $limit", *args) {
            Record(
                getString(0),
                getString(1),
                getLong(2),
                Outcome(ResultKind.valueOf(getString(3)), getString(4), getString(5)),
                getString(6) ?: "Routine",
                getInt(7) != 0,
                getInt(8))
        }

    fun history(job: String) = records("WHERE routine=1 AND job=?", job)

    /** Seek from the last visible row so new arrivals never shift the next page. */
    fun feed(query: String, limit: Int, before: Record? = null): List<Record> {
        val args = mutableListOf<String>()
        val where = buildString {
            append("WHERE routine=1")
            if (before != null) {
                append(" AND (at,id)<(?,?)")
                args.add(before.at.toString())
                args.add(before.id)
            }
            if (query.isNotBlank()) {
                append(
                    """ AND (instr(lower(name),lower(?)) OR instr(lower(output),lower(?))
                    OR job IN (SELECT id FROM jobs WHERE instr(lower(spec),lower(?))))""")
                repeat(3) { args.add(query) }
            }
        }
        return records(where, *args.toTypedArray(), limit = limit)
    }

    fun unlinked() =
        rows(
                """SELECT id FROM runs WHERE routine=1 AND chat IS NULL
        AND NOT EXISTS(SELECT 1 FROM trigger_events e WHERE e.runId=runs.id)""") {
                    getString(0)
                }
            .toSet()

    fun restore(plan: Plan, clock: ClockReading = reading()) = transaction {
        check(get(plan.id) == null)
        if (plan.spec.phased) {
            val next = if (plan.active) plan.armPhase(plan.activePhase!!, newGeneration(), clock)
                else plan.copy(armGeneration = newGeneration())
            move(null, next, "resumed")
        } else if (plan.state == JobState.Claimed) {
            // Undo restores the plan after deletion cancelled the original run.
            save(plan.copy(state = JobState.Finished, reason = OWNER_STOPPED))
        } else save(plan)
    }

    @Synchronized
    fun snapshot(registered: Collection<Claim> = emptyList()) =
        JobList(
            plans(),
            proposals(),
            records("WHERE routine=1"),
            rows("SELECT id,source,reason FROM attention ORDER BY at DESC") { Attention(getString(0), getString(1), getString(2)) },
            true,
            rows("SELECT $triggerColumns FROM triggers t ORDER BY updated DESC,rowid DESC") { occurrence() },
            rows("SELECT id FROM jobs WHERE activePhase IS NOT NULL") { getString(0) }.flatMap { transitions(it, 5) },
            // The history page may be full of newer completed runs.
            rows("SELECT job,id FROM runs WHERE kind='Running'") { getString(0) to getString(1) }
                .toMap() + registered.associate { it.plan.id to it.id },
            activityRevision)

    fun acknowledge(id: String) {
        db.delete("attention", "id=?", arrayOf(id))
    }

    private fun delete(id: String) {
        retire(id)
        db.execSQL("DELETE FROM jobs WHERE id=?", arrayOf(id))
        db.execSQL("DELETE FROM inbox WHERE job=?", arrayOf(id))
        db.execSQL("DELETE FROM proposals WHERE id=?", arrayOf(id))
    }

    fun propose(
        source: String,
        action: String,
        id: String?,
        spec: JobSpec?,
        clock: ClockReading,
        allowAnySource: Boolean = false
    ): Proposal = transaction {
        val old = id?.let { get(it)?.takeIf { p -> (allowAnySource || p.source == source) } }
        val pendingAdd = if (old == null && id != null && action == "add") {
            pendingProposal(id)?.takeIf { it.action == "add" && (allowAnySource || it.plan.source == source) }
        } else null
        if (id != null && old == null && pendingAdd == null) error("No such job")
        val target = old ?: pendingAdd?.plan
        val bindsOrigin = spec?.threadMode == ConversationMode.THIS_CHAT || target?.spec?.threadMode == ConversationMode.THIS_CHAT
        if (action in setOf("add", "resume", "runNow")) {
            require(!bindsOrigin || target == null || target.source == source) {
                "Manage this routine from its originating chat"
            }
        }
        if (action == "add" && spec?.threadMode == ConversationMode.THIS_CHAT) {
            require(spec.chatId == source) { "THIS_CHAT must target its originating chat" }
        }
        when (action) {
            "end" -> check(old != null && !old.state.terminal) { "Job has finished" }
            "pause" -> check(old?.canPause == true) { "Job isn't active" }
            "resume" -> check(old?.state == JobState.Paused) { "Job isn't paused" }
            "runNow" -> check(old != null && old.state.canRun) { "Job is running or finished" }
        }
        val plan =
            if (action == "add") {
                Plan(
                        id ?: newId(),
                        target?.source ?: source,
                        requireNotNull(spec),
                        old?.revision ?: 0,
                        JobState.Paused,
                        0,
                        consumed = old?.consumed ?: Long.MIN_VALUE)
                    .armed(clock)
            } else requireNotNull(old)
        val proposal = Proposal(newId(), action, plan, expectedGeneration = old?.armGeneration ?: 0)
        db.execSQL(
            "INSERT OR REPLACE INTO proposals(token,action,id,source,spec,revision,expectedGeneration) VALUES(?,?,?,?,?,?,?)",
            arrayOf<Any>(proposal.token, action, plan.id, plan.source, plan.spec.json, plan.revision, proposal.expectedGeneration))
        proposal
    }

    fun cancel(token: String) = db.execSQL("DELETE FROM proposals WHERE token=?", arrayOf(token))

    /** Stage the new wakeup while the old revision is still authoritative. */
    fun install(request: Proposal, clock: ClockReading, arm: (Plan) -> Unit): Plan {
        require(request.action in setOf("add", "resume"))
        val (before, candidate) = transaction {
            val plan = requireNotNull(changed(request, clock))
            if (request.token.isNotEmpty()) db.execSQL("UPDATE proposals SET stage='Installing' WHERE token=?", arrayOf(request.token))
            // Until commit, a crash must cancel any alarm installed by the external callback.
            journal(plan, false)
            get(plan.id) to plan
        }
        try {
            arm(candidate)
            return transaction {
                if (request.token.isNotEmpty()) {
                    check(db.count("SELECT count(*) FROM proposals WHERE stage='Installing' AND token=?", request.token) == 1L)
                    db.execSQL("UPDATE proposals SET stage='Pending' WHERE token=?", arrayOf(request.token))
                }
                check(get(candidate.id) == before && !running(candidate.id)) { "Job changed" }
                requireNotNull(commitChange(request, candidate))
            }
        } catch (e: Throwable) {
            db.execSQL("UPDATE proposals SET stage='Pending' WHERE token=?", arrayOf(request.token))
            throw e
        }
    }

    private fun changed(request: Proposal, clock: ClockReading): Plan? {
        if (request.token.isNotEmpty())
            check(
                proposals().any {
                    it.token == request.token &&
                        it.plan.id == request.plan.id &&
                        it.plan.source == request.plan.source &&
                        it.plan.revision == request.plan.revision &&
                        it.expectedGeneration == request.expectedGeneration && it.plan.spec == request.plan.spec &&
                        it.action == request.action
                }) {
                    "Proposal changed"
                }
        val p = request.plan
        val old = get(p.id)
        check((old?.revision ?: 0) == p.revision && (old?.armGeneration ?: 0) == request.expectedGeneration) { "Job changed" }
        if (old?.state == JobState.Claimed) check(request.action in setOf("pause", "end", "remove")) { "Job is running" }
        if (old?.state?.terminal == true) check(request.action in setOf("remove", "add")) { "Job has finished" }
        val rev = p.revision + 1
        return when (request.action) {
            "add" -> {
                check(!running(p.id)) { "Stop the running job first" }
                val edited = p.copy(revision = rev, reason = null, failures = 0, consumed = old?.consumed ?: Long.MIN_VALUE,
                    previousShortWake = old?.previousShortWake, lastShortWake = old?.lastShortWake)
                if (p.spec.phased) edited.armPhase(p.spec.initialPhase!!, newGeneration(), clock) else edited.armed(clock)
            }
            "end" -> requireNotNull(old).inactive(OWNER_STOPPED, JobState.Finished).copy(epoch = null)
            "pause" -> {
                check(old != null && old.canPause) { "Job isn't active" }
                old.inactive()
            }
            "resume" -> {
                check(old != null && old.state == JobState.Paused) { "Job isn't paused" }
                check(old.reason != "Review conversation mode" && old.reason != "Linked chat deleted") {
                    old.reason ?: "Job cannot be resumed"
                }
                if (old.spec.phased) old.copy(reason = null, failures = 0, phaseEpochs = p.phaseEpochs.ifEmpty { old.phaseEpochs })
                    .armPhase(old.activePhase!!, newGeneration(), clock)
                else old.copy(revision = rev, reason = null, epoch = p.epoch).armed(clock)
            }
            "remove" -> null
            "runNow" -> requireNotNull(old).also {
                check(!it.spec.phased || it.wakeable) { "Routine isn't waiting for a wakeup" }
            }
            else -> error("Unknown job operation")
        }
    }

    fun change(request: Proposal, clock: ClockReading): Plan? = transaction {
        commitChange(request, changed(request, clock))
    }

    private fun commitChange(request: Proposal, next: Plan?): Plan? {
        val p = request.plan
        val old = get(p.id)
        if (next == null) delete(p.id)
        if (request.action in setOf("add", "remove", "resume", "end")) acknowledge(p.id)
        db.execSQL("DELETE FROM proposals WHERE id=?", arrayOf(p.id))
        if (next == null || request.action == "runNow") return next
        if (next.revision != p.revision) dropBatch(p.id)
        val cause = when (request.action) {
            "add" -> when (old?.state) {
                null -> "created"
                JobState.Finished -> "restarted"
                else -> "edited"
            }
            "end" -> "ended"
            "resume" -> "resumed"
            else -> "paused"
        }
        return move(old, next, cause)
    }

    fun adjust(id: String, clock: ClockReading): Plan? = transaction {
        val old = get(id) ?: return@transaction null
        old.adjusted(clock).also { if (it != old) save(it) }
    }

    private fun running(id: String) = rows("SELECT id FROM runs WHERE job=? AND kind='Running'", id) { getString(0) }.isNotEmpty()

    private fun consume(p: Plan, run: String, at: Long, kind: WakeKind, batch: String = batchInput(emptyList(), 0, kind == WakeKind.Manual)): Claim {
        val data = JSONObject(batch).put("phase", p.activePhase).put("kind", kind.name.lowercase())
        if (kind == WakeKind.Timeout) data.put("due", p.timeoutAt)
        val slot = "phase/${p.revision}/${p.armGeneration}"
        db.execSQL("INSERT INTO runs(id,job,slot,at,kind,output,revision,name,phase,armGeneration) VALUES(?,?,?,?,'Running','',?,?,?,?)",
            arrayOf<Any?>(run, p.id, slot, at, p.revision, p.spec.name, p.activePhase, p.armGeneration))
        val claim = createTrigger(Claim(run, p, at, slot, data.toString()))
        retire(p.id)
        val charged = if (kind == WakeKind.Timeout && p.phaseSpec!!.afterSeconds!! < 900)
            p.copy(previousShortWake = p.lastShortWake, lastShortWake = at)
        else p
        save(charged.copy(armState = ArmState.Claimed, timeoutAt = null, next = 0, elapsed = 0, phaseTriggerId = run))
        return claim
    }

    private fun claimPhase(original: Plan, due: Long, clock: ClockReading, wake: WakeKind): Claim? {
        if (!original.wakeable || running(original.id)) return null
        if (wake == WakeKind.Manual) return consume(original, newId(), clock.now, wake)
        if (wake == WakeKind.Notification && original.notification == null) return null
        if (wake == WakeKind.Timeout && (original.timeoutAt != due || clock.now < due)) return null
        if (original.notification != null) notificationClaim(original, clock.now)?.let { return it }
        val p = get(original.id) ?: return null
        if (!p.wakeable || p.timeoutAt == null || clock.now < p.timeoutAt) return null
        if (clock.now - p.timeoutAt < p.spec.lateMs) return consume(p, newId(), clock.now, WakeKind.Timeout)
        val run = newId()
        db.execSQL("INSERT INTO runs(id,job,slot,at,kind,output,revision,name,phase,armGeneration,ended) VALUES(?,?,?,?,'Missed','Missed timeout',?,?,?,?,?)",
            arrayOf<Any?>(run, p.id, "phase/${p.revision}/${p.armGeneration}", clock.now, p.revision, p.spec.name, p.activePhase, p.armGeneration, clock.now))
        retainActivity(run)
        trim(p.id)
        move(p, p.armPhase(p.activePhase!!, newGeneration(), clock), "missed", run)
        return null
    }

    /** Commit the consumed slot before any external call. No execution lease expires into a retry. */
    fun claim(id: String, revision: Int, due: Long, clock: ClockReading, manual: Boolean = false,
        armGeneration: Long = 0, wake: WakeKind? = null): Claim? = transaction {
        val p = get(id) ?: return@transaction null
        if (p.revision != revision || !p.state.canRun) return@transaction null
        if (p.armGeneration != armGeneration) return@transaction null
        if (p.spec.phased) return@transaction claimPhase(p, due, clock,
            if (manual) WakeKind.Manual else wake ?: if (p.timeoutAt == due && clock.now >= due) WakeKind.Timeout else WakeKind.Notification)
        if (!manual && (!p.active || due != p.next || p.next > clock.now)) return@transaction null
        if (!manual && p.notification != null) return@transaction notificationClaim(p, clock.now)
        val busy = running(id)
        if (manual && busy) return@transaction null
        if (p.spec.time == null && !manual)
            return@transaction null
        val schedule = p.spec.time
        val slot = when {
            manual && schedule !is Schedule.Once -> "manual-${newId()}"
            else -> p.slot(clock)
        }
        if (rows("SELECT 1 FROM runs WHERE job=? AND slot=?", id, slot) { true }.isNotEmpty()) return@transaction null
        val next =
            when {
                schedule is Schedule.Once -> p.copy(state = JobState.Claimed, reason = null)
                manual -> p
                schedule is Schedule.Wall -> {
                    val consumed = clock.date(p.next).toEpochDay()
                    p.copy(consumed = consumed, next = schedule.next(clock, consumed))
                }
                else -> {
                    // Anchor to the original period. Delivery a few seconds late mustn't skip the next check.
                    val period = (schedule as Schedule.Interval).period
                    p.copy(next = p.next + (1 + (clock.now - p.next) / period) * period)
                }
            }
        val late = !manual && p.requiresExactAlarm && clock.now - due >= p.spec.lateMs
        val input =
            if (manual && p.notification != null) batchInput(emptyList(), 0, true)
            else rows("SELECT data FROM inbox WHERE job=?", id) { getString(0) }.firstOrNull()
        val claim = Claim(newId(), p, clock.now, slot, input)
        val reason =
            when {
                busy -> "A previous run was still working"
                late -> "Missed by ${(clock.now - due) / 1000} s"
                else -> ""
            }
        save(if (schedule is Schedule.Once && reason.isNotEmpty()) next.copy(state = JobState.Failed, reason = reason) else next)
        db.execSQL(
            "INSERT INTO runs(id,job,slot,at,kind,output,revision,name,routine) VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(
                claim.id,
                id,
                slot,
                clock.now,
                if (reason.isEmpty()) "Running" else "Missed",
                reason,
                p.revision,
                p.spec.name,
                1))
        if (reason.isNotEmpty()) {
            retainActivity(claim.id)
            trim(id)
        }
        if (reason.isNotEmpty()) null else createTrigger(claim)
    }

    // Used during upgrade, before properties below the init block are initialized.
    private val triggerColumns get() =
        """id,job,revision,slot,created,updated,state,chat,version,
        coalesce((SELECT name FROM runs WHERE runs.id=t.id), (SELECT json_extract(spec,'$.name') FROM jobs WHERE jobs.id=t.job),'Routine'),
        CASE WHEN state IN ('NeedsOwner','Failed','Unresolved','Resolved') THEN dataJson END,
        coalesce((SELECT quiet FROM runs WHERE runs.id=t.id),1),phase,armGeneration"""

    private fun Cursor.occurrence() =
        Occurrence(
            getString(0),
            getString(1),
            getInt(2),
            getString(3),
            getLong(4),
            getLong(5),
            TriggerState.valueOf(getString(6)),
            getString(7),
            getInt(8),
            getString(9),
            triggerSummary(getString(10)),
            getInt(11) != 0, getString(12), getLong(13))

    fun trigger(id: String) = rows("SELECT $triggerColumns FROM triggers t WHERE id=?", id) { occurrence() }.singleOrNull()

    fun timeline(id: String) =
        rows("SELECT seq,at,actor,kind,dataJson,runId,finishRoutine,requestedPhase FROM trigger_events WHERE triggerId=? ORDER BY seq", id) {
            TriggerEvent(getInt(0), getLong(1), getString(2), getString(3), getString(4), getString(5), finishRoutine = getInt(6) != 0, requestedPhase = getString(7))
        }

    private fun createTrigger(c: Claim): Claim {
        val data = c.input ?: JSONObject().put("due", c.plan.next).put("manual", c.slot.startsWith("manual")).toString()
        require(data.toByteArray().size <= 256 * 1024)
        db.execSQL(
            "INSERT INTO triggers(id,job,revision,slot,created,updated,state,dataJson,chat,version,phase,armGeneration) VALUES(?,?,?,?,?,?,'Triggered',?,NULL,1,?,?)",
            arrayOf<Any?>(c.id, c.plan.id, c.plan.revision, c.slot, c.at, c.at, data, c.plan.activePhase, c.plan.armGeneration))
        db.execSQL(
            "INSERT INTO trigger_events(triggerId,seq,at,actor,kind,dataJson,runId,finishRoutine) VALUES(?,1,?,'System','Triggered',?,?,0)",
            arrayOf<Any>(c.id, c.at, data, c.id))
        return c.copy(input = data, triggerInput = data, lease = TriggerLease(c.id, 1))
    }

    private fun append(
        t: Occurrence,
        state: TriggerState,
        actor: String,
        run: String?,
        data: String? = null,
        kind: String = state.name,
        chat: String? = t.chat,
        finishRoutine: Boolean = false,
        requestedPhase: String? = null,
    ): Int {
        check(!t.state.closed || kind == "Chat deleted")
        val seq = t.version + 1
        val at = now()
        db.execSQL(
            "UPDATE triggers SET updated=?,state=?,dataJson=?,chat=?,version=? WHERE id=? AND version=?",
            arrayOf<Any?>(at, state.name, data, chat, seq, t.id, t.version))
        db.execSQL(
            "INSERT INTO trigger_events(triggerId,seq,at,actor,kind,dataJson,runId,finishRoutine,requestedPhase) VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(t.id, seq, at, actor, kind, data, run, if (finishRoutine) 1 else 0, requestedPhase))
        if (state.closed) {
            rows(
                    """SELECT id FROM triggers WHERE state IN ('Resolved','Dismissed')
                ORDER BY updated DESC,rowid DESC LIMIT -1 OFFSET 500""") {
                        getString(0)
                    }
                .forEach { id ->
                    db.delete("trigger_events", "triggerId=?", arrayOf(id))
                    db.delete("triggers", "id=?", arrayOf(id))
                }
        }
        return seq
    }

    private fun current(run: Execution): Occurrence? {
        val lease = run.lease ?: return null
        val t = trigger(lease.id) ?: return null
        if (t.armGeneration != run.armGeneration || t.job != run.jobId || t.revision != run.revision || t.version != lease.version) return null
        return t.takeIf {
            db.count(
                "SELECT count(*) FROM trigger_events WHERE triggerId=? AND seq=? AND runId=?", t.id, t.version.toString(), run.claimId) ==
                1L
        }
    }

    fun transition(run: Execution, action: TriggerAction, json: String? = null, done: Boolean = false, requestedPhase: String? = null) = transaction {
        ResolutionOptions(done, requestedPhase).validate(action.to == TriggerState.Resolved, run.spec.phases.keys)
        val lease = checkNotNull(run.lease)
        val agent = action.from == TriggerState.Working
        check(claimed(run)) { "Expired trigger execution" }
        val t = checkNotNull(current(run))
        val actor = if (agent) "Agent" else "Routine"
        // An identical receipt from this execution is safe to acknowledge until the run ends.
        if (t.state == action.to && (t.state.closed || t.state == TriggerState.NeedsOwner)) {
            check(
                db.count(
                    """SELECT count(*) FROM trigger_events WHERE triggerId=? AND seq=?
                AND actor=? AND kind=? AND coalesce(requestedPhase,'')=? AND coalesce(dataJson,'')=? AND finishRoutine=?""",
                    t.id,
                    t.version.toString(),
                    actor, action.event, requestedPhase.orEmpty(),
                    json.orEmpty(),
                    if (done) "1" else "0") == 1L)
            return@transaction
        }
        check(t.state == action.from && (!agent || t.chat != null))
        if (action == TriggerAction.Update)
            check(db.count("SELECT count(*) FROM trigger_events WHERE triggerId=? AND kind='Update'", t.id) < 64) {
                "Progress limit reached"
            }
        if (agent || (run.spec.triage || run.effectiveScript?.triage == true) && action != TriggerAction.Triage) triggerPayload(requireNotNull(json))
        else if (json != null) require(json.toByteArray().size <= 400000 && ScratchStore.valid(json))
        lease.version = append(t, action.to, actor, run.claimId, json, action.event, finishRoutine = done, requestedPhase = requestedPhase)
    }

    private fun reading() = ClockReading(now(), java.time.ZoneId.systemDefault(), android.os.SystemClock.elapsedRealtime(), -1)

    fun closeTrigger(expected: Occurrence, state: TriggerState, clock: ClockReading = reading()): Unit = transaction {
        require(state.closed)
        val t = checkNotNull(trigger(expected.id))
        if (t.state == state) return@transaction
        check(!t.state.closed && t.version == expected.version) { "Trigger changed" }
        append(t, state, "Owner", null)
        val p = get(t.job)
        if (p != null && p.phaseTriggerId == t.id && p.armGeneration == t.armGeneration && p.revision == t.revision)
            move(p, p.armPhase(p.activePhase!!, newGeneration(), clock), "dismissed")
    }

    fun continueTrigger(expected: Occurrence, reply: Ask): Claim = transaction {
        val t = checkNotNull(trigger(expected.id))
        val p = checkNotNull(get(t.job))
        check(t.version == expected.version && p.canContinue(t) && !running(p.id)) {
            "Routine or trigger changed, or another run is active"
        }
        if (p.spec.phased) save(p.copy(armState = ArmState.Claimed))
        else if (p.spec.time is Schedule.Once) save(p.copy(state = JobState.Claimed, reason = null))
        val events = timeline(t.id)
        check(events.count { it.kind == "Continued" } < 32) { "Continuation limit reached" }
        val run = newId()
        val at = now()
        val slot = "continue-$run"
        db.execSQL(
            "INSERT INTO runs(id,job,slot,at,kind,output,revision,name,phase,armGeneration) VALUES(?,?,?,?,'Running','',?,?,?,?)",
            arrayOf<Any?>(run, t.job, slot, at, t.revision, p.spec.name, p.activePhase, p.armGeneration))
        val version = append(t, TriggerState.Working, "Owner", run, kind = "Continued")
        val input = triggerContext(events.first().data, events.firstOrNull { it.kind == "Escalated" }?.data, events.last().data)
        Claim(run, p, at, slot, input, lease = TriggerLease(t.id, version), reply = reply, target = t.chat, triggerInput = events.first().data)
    }

    private data class TriggerFinish(
        val outcome: Outcome,
        val state: TriggerState? = null,
        val finishRoutine: Boolean = false,
        val requestedPhase: String? = null,
        val summary: String = "",
    )

    fun triggerForRun(run: String) =
        rows("SELECT triggerId FROM trigger_events WHERE runId=? LIMIT 1", run) { getString(0) }.firstOrNull()

    private fun finishTrigger(run: String, result: Outcome): TriggerFinish {
        val id = triggerForRun(run)
            ?: return TriggerFinish(result)
        val t = trigger(id) ?: return TriggerFinish(result)
        if (t.state.closed || t.state.attention) {
            val (actor, finishRoutine, requestedPhase) = rows(
                """SELECT actor,finishRoutine,requestedPhase FROM trigger_events
                    WHERE triggerId=? AND (runId=? OR actor='Owner') ORDER BY seq DESC LIMIT 1""", id, run
            ) { Triple(getString(0), getInt(1) != 0, getString(2)) }.single()
            return if (actor == "Owner" || t.state == TriggerState.Unresolved) {
                TriggerFinish(Outcome(ResultKind.Stopped, OWNER_STOPPED), t.state, finishRoutine = false, summary = t.summary)
            } else {
                TriggerFinish(
                    outcome = result.copy(kind = ResultKind.Success),
                    state = t.state,
                    finishRoutine = finishRoutine && t.state == TriggerState.Resolved,
                    requestedPhase = requestedPhase,
                    summary = t.summary,
                )
            }
        }
        val next =
            when {
                result.kind == ResultKind.Failed -> TriggerState.Failed
                result.kind == ResultKind.Stopped || result.neutral -> TriggerState.Dismissed
                else -> TriggerState.Unresolved
            }
        val reason = if (result.kind == ResultKind.Success) "Finished without a disposition" else result.text.take(500)
        append(t, next, "System", run, JSONObject().put("reason", reason).toString())
        return TriggerFinish(result, next, finishRoutine = false, summary = reason)
    }

    // Called inside the run transaction before trim, including directly inserted misses.
    // On open, recover only surviving records still inside the retention window.
    private fun retainActivity(run: String? = null) {
        val cutoff = now() - 8 * 24 * HOUR
        val filter = if (run == null) "" else " AND id=?"
        val args = if (run == null) arrayOf<Any>(cutoff) else arrayOf<Any>(cutoff, run)
        db.execSQL("""INSERT OR IGNORE INTO routine_activity(run_id,job_id,started_at,ended_at,outcome,quiet)
            SELECT id,job,at,coalesce(ended,at),kind,quiet FROM runs
            WHERE routine=1 AND kind!='Running' AND at>=?$filter""", args)
        db.delete("routine_activity", "started_at<?", arrayOf(cutoff.toString()))
        if (run != null) activityRevision++
    }

    fun activitySnapshot(at: Long = now()): RoutineActivitySnapshot {
        val recent = mutableMapOf<String, MutableList<PastRun>>()
        var day = RoutineCounts()
        var week = RoutineCounts()
        val args = arrayOf((at - 7 * 24 * HOUR).toString(), at.toString())
        db.rawQuery("""SELECT job_id,started_at,outcome FROM routine_activity
            WHERE started_at BETWEEN ? AND ? AND outcome IN ('Success','Failed','Missed')
            ORDER BY started_at DESC""", args).use { c ->
            while (c.moveToNext()) {
                val kind = ResultKind.valueOf(c.getString(2))
                val start = c.getLong(1)
                week = week.add(kind)
                if (start >= at - 24 * HOUR) {
                    day = day.add(kind)
                    recent.getOrPut(c.getString(0)) { mutableListOf() }.add(PastRun(start, kind != ResultKind.Success))
                }
            }
        }
        return RoutineActivitySnapshot(recent.mapValues { it.value.toList() }, day, week)
    }

    private fun trim(id: String) {
        db.execSQL(
            """DELETE FROM runs WHERE job=? AND kind!='Running' AND rowid NOT IN
            (SELECT rowid FROM runs WHERE job=? AND kind!='Running' ORDER BY rowid DESC LIMIT 30)""",
            arrayOf(id, id))
    }

    fun finish(id: String, result: Outcome): Plan? = complete(id, result)?.first

    /** Reporting and failure accounting must agree even if an owner action won a race with completion. */
    fun complete(id: String, result: Outcome, clock: ClockReading = reading()): Pair<Plan, Outcome>? = transaction {
        data class Running(val job: String, val revision: Int, val generation: Long, val phase: String?)
        val (job, revision, generation, activePhase) =
            rows("SELECT job,revision,armGeneration,phase FROM runs WHERE id=? AND kind='Running'", id) {
                Running(getString(0), getInt(1), getLong(2), getString(3))
            }.singleOrNull()
                ?: return@transaction null
        val finish = finishTrigger(id, result)
        val p = get(job)
        val quiet =
            finish.outcome.kind == ResultKind.Success &&
            finish.outcome.notice == null &&
            (finish.state == TriggerState.Resolved ||
                (finish.state == null && finish.outcome.chat == null && finish.outcome.text.isBlank()))
        val outcome = finish.outcome.copy(quiet = quiet)
        val recordedOutput = outcome.text
            .ifBlank { outcome.notice?.replace("\n", " — ")?.trim().orEmpty() }
            .ifBlank { finish.summary }
        db.execSQL(
            "UPDATE runs SET kind=?,output=?,chat=coalesce(?,chat),ended=?,quiet=? WHERE id=?",
            arrayOf<Any?>(
                outcome.kind.name,
                recordedOutput.take(14_000),
                outcome.chat,
                now(),
                if (quiet) 1 else 0,
                id))
        retainActivity(id)
        db.execSQL("UPDATE starts SET ended=? WHERE run=?", arrayOf<Any>(now(), id))
        if (p == null) return@transaction null
        if (revision != p.revision && (revision != 0 || p.spec.phased)) return@transaction null
        trim(job)
        if (p.spec.time is Schedule.Once && !p.spec.phased) {
            val next = when {
                outcome.kind == ResultKind.Success -> p.copy(state = JobState.Finished, reason = null, failures = 0)
                outcome.kind == ResultKind.Stopped && !outcome.neutral ->
                    p.copy(state = JobState.Finished, reason = OWNER_STOPPED)
                else -> p.copy(state = JobState.Failed, failures = p.failures + 1,
                    reason = recordedOutput.trim().take(500).ifEmpty { "Run failed" })
            }
            save(next)
            return@transaction next to outcome
        }
        if (result.originMissing && p.spec.chatId == p.source && generation == p.armGeneration) {
            return@transaction pauseMissingOrigin(p) to outcome
        }
        if (p.spec.phased) {
            if (generation != p.armGeneration || activePhase != p.activePhase || p.armState != ArmState.Claimed ||
                db.count("SELECT count(*) FROM trigger_events WHERE triggerId=? AND runId=?", p.phaseTriggerId ?: "", id) == 0L)
                return@transaction null
            val next = when {
                finish.state == TriggerState.Resolved -> {
                    val clean = p.copy(failures = 0)
                    val phase = p.successor(finish.requestedPhase, finish.finishRoutine)
                    if (phase == null) move(p, clean.inactive(null, JobState.Finished), "finished", id)
                    else move(p, clean.armPhase(phase, newGeneration(), clock),
                        if (phase == p.activePhase) "rearmed" else "resolved", id)
                }
                outcome.kind == ResultKind.Stopped && !outcome.neutral && finish.state == TriggerState.Dismissed ->
                    move(p, p.armPhase(p.activePhase!!, newGeneration(), clock), "stopped", id)
                outcome.kind == ResultKind.Failed || outcome.neutral -> {
                    val failed = if (outcome.neutral) p else p.copy(failures = p.failures + 1)
                    if (failed.failures >= 3) {
                        attention(job, p.source, "Paused after three failures")
                        move(p, failed.inactive("Paused after three failures"), "paused", id)
                    } else move(p, failed.armPhase(p.activePhase!!, newGeneration(), clock),
                        if (outcome.neutral) "interrupted" else "failed", id)
                }
                else -> p.copy(armState = ArmState.AwaitingOwner).also(::save)
            }
            return@transaction next to outcome
        }
        val failures =
            when (outcome.kind) {
                ResultKind.Failed -> p.failures + 1
                ResultKind.Success -> 0
                else -> p.failures
            }
        val pause = failures >= 3 && p.active
        val finishPlan = !pause && finish.finishRoutine && outcome.kind == ResultKind.Success && p.active
        if (pause || finishPlan) dropBatch(job)
        if (pause) attention(job, p.source, "Paused after three failures")
        val nextState = when {
            pause -> JobState.Paused
            finishPlan -> JobState.Finished
            else -> p.state
        }
        val nextRevision = if (pause || finishPlan) p.revision + 1 else p.revision
        val nextReason = when {
            pause -> "Paused after three failures"
            finishPlan -> null
            else -> p.reason
        }
        p.copy(
                reason = nextReason,
                failures = failures,
                state = nextState,
                revision = nextRevision)
            .also(::save) to outcome
    }

    /** Once, when this process first opens the private store. */
    fun abandoned() = records("WHERE kind='Running'", limit = -1)

    fun pauseDamaged(p: Plan) = transaction {
        val current = get(p.id) ?: return@transaction
        if (current.revision != p.revision || current.armGeneration != p.armGeneration) return@transaction
        move(current, current.inactive("Missing or damaged binding"), "paused")
        attention(p.id, p.source, "Missing or damaged binding")
    }

    fun pauseAll() = transaction {
        val active = plans().filter { it.active }
        active.forEach { move(it, it.inactive(), "paused") }
        db.execSQL("DELETE FROM inbox")
        db.execSQL("DELETE FROM proposals")
        active
    }

    fun recoverLink(run: String, chat: String) {
        db.execSQL("UPDATE runs SET chat=? WHERE id=? AND chat IS NULL", arrayOf(chat, run))
    }

    data class ChatRemoval(val triggers: Set<String>, val routines: List<Plan> = emptyList())

    private fun pauseMissingOrigin(p: Plan): Plan {
        dropBatch(p.id)
        db.delete("proposals", "id=?", arrayOf(p.id))
        attention(p.id, p.source, "Linked chat deleted")
        return move(p, p.inactive("Linked chat deleted").copy(epoch = null), "paused")
    }

    fun forget(source: String): ChatRemoval = transaction {
        val linked = rows("SELECT $triggerColumns FROM triggers t WHERE chat=?", source) { occurrence() }
        linked.forEach { t ->
            append(
                t,
                if (t.state.closed) t.state else TriggerState.Unresolved,
                "Owner",
                null,
                """{"reason":"Chat deleted"}""",
                "Chat deleted",
                null)
        }
        db.execSQL("UPDATE runs SET chat=NULL,output='' WHERE chat=?", arrayOf(source))
        watches.deleteChat(source)
        db.delete("proposals", "source=?", arrayOf(source))
        db.delete("attention", "source=?", arrayOf(source))
        val bound = plans().filter { it.source == source && it.spec.threadMode == ConversationMode.THIS_CHAT }
        bound.filterNot { it.state == JobState.Finished }.forEach { pauseMissingOrigin(it) }
        ChatRemoval(linked.map { it.id }.toSet(), bound)
    }

    fun purgeChat(source: String): ChatRemoval {
        val result = transaction {
            db.pragma("PRAGMA secure_delete = ON")
            val bound = plans().filter { it.source == source && it.spec.threadMode == ConversationMode.THIS_CHAT }
            val linked = rows("SELECT id FROM triggers WHERE chat=?", source) { getString(0) }.toMutableSet()
            plans().filter { it.phaseTriggerId in linked && it !in bound }.forEach {
                move(it, it.inactive("Linked chat deleted"), "paused")
            }
            db.execSQL("DELETE FROM trigger_events WHERE triggerId IN (SELECT id FROM triggers WHERE chat=?)", arrayOf(source))
            db.delete("triggers", "chat=?", arrayOf(source))
            activityRevision++
            db.delete("routine_activity", "run_id IN (SELECT id FROM runs WHERE chat=?)", arrayOf(source))
            db.delete("runs", "chat=?", arrayOf(source))
            for (p in bound) {
                linked += rows("SELECT id FROM triggers WHERE job=?", p.id) { getString(0) }
                db.execSQL("DELETE FROM trigger_events WHERE triggerId IN (SELECT id FROM triggers WHERE job=?)", arrayOf(p.id))
                db.delete("triggers", "job=?", arrayOf(p.id))
                db.delete("routine_activity", "job_id=?", arrayOf(p.id))
                db.delete("runs", "job=?", arrayOf(p.id))
                db.delete("starts", "job=?", arrayOf(p.id))
                db.delete("phase_transitions", "job=?", arrayOf(p.id))
                RoutineWorkspace.clear(db, p.id, queueLinuxCleanup = true)
                delete(p.id)
            }
            watches.deleteChat(source)
            db.delete("proposals", "source=?", arrayOf(source))
            db.delete("attention", "source=?", arrayOf(source))
            ChatRemoval(linked, bound)
        }
        db.scrub()
        return result
    }

    /** Removes completed runs, triggers, and issues belonging to routines that no longer exist. */
    fun clearOrphanHistory(jobId: String? = null): Int {
        val removed = transaction {
            db.pragma("PRAGMA secure_delete = ON")
            val jobs =
                if (jobId != null) {
                    require(get(jobId) == null) { "Routine $jobId still exists" }
                    listOf(jobId)
                } else {
                    (rows("SELECT DISTINCT job FROM phase_transitions WHERE job NOT IN (SELECT id FROM jobs)") { getString(0) } +
                        rows("SELECT DISTINCT job_id FROM routine_activity WHERE job_id NOT IN (SELECT id FROM jobs)") { getString(0) } +
                        rows("SELECT DISTINCT job FROM runs WHERE kind!='Running' AND job NOT IN (SELECT id FROM jobs)") { getString(0) } +
                        rows("SELECT DISTINCT job FROM triggers WHERE job NOT IN (SELECT id FROM jobs)") { getString(0) } +
                        rows("SELECT DISTINCT id FROM attention WHERE id NOT IN (SELECT id FROM jobs)") { getString(0) })
                        .distinct()
                }
            var count = 0
            if (jobs.isNotEmpty()) activityRevision++
            for (j in jobs) {
                count += db.delete("phase_transitions", "job=?", arrayOf(j))
                count += db.delete("trigger_events", "triggerId IN (SELECT id FROM triggers WHERE job=?)", arrayOf(j))
                count += db.delete("triggers", "job=?", arrayOf(j))
                count += db.delete("routine_activity", "job_id=?", arrayOf(j))
                count += db.delete("runs", "job=? AND kind!='Running'", arrayOf(j))
                count += db.delete("starts", "job=?", arrayOf(j))
                count += db.delete("attention", "id=?", arrayOf(j))
            }
            count
        }
        if (removed > 0) db.scrub()
        return removed
    }

    fun valid(run: Execution) =
        claimed(run) &&
            (current(run)?.state in setOf(TriggerState.Triggered, TriggerState.Triaging, TriggerState.Working))

    private fun claimed(run: Execution): Boolean =
        get(run.jobId)?.let {
            it.revision == run.revision && it.armGeneration == run.armGeneration &&
                (!it.spec.phased || it.armState == ArmState.Claimed && it.phaseTriggerId == run.lease?.id && it.activePhase == run.activePhase) &&
                it.spec == run.spec &&
                (!run.targetsOrigin || it.source == run.source && run.spec.chatId == it.source) &&
                db.count("SELECT count(*) FROM runs WHERE id=? AND job=? AND kind='Running'", run.claimId, it.id) == 1L
        } == true

    fun admit(run: Execution, chat: String) = transaction {
        check(valid(run)) { "Expired or cancelled" }
        if (run.targetsOrigin) check(chat == run.source && chat == run.spec.chatId) { "Invalid originating chat target" }
        val t = checkNotNull(current(run))
        check(t.state == TriggerState.Working && (t.chat == null || t.chat == chat))
        run.lease!!.version = append(t, t.state, "System", run.claimId, kind = "Chat linked", chat = chat)
        db.execSQL("UPDATE runs SET chat=? WHERE id=?", arrayOf(chat, run.claimId))
    }


    fun workspace(jobId: String): WorkspaceSnapshot = RoutineWorkspace.snapshot(db, jobId)

    fun workspaceFile(jobId: String, path: String): RoutineFile? = RoutineWorkspace.readFile(db, jobId, path)

    fun workspaceFiles(jobId: String): List<RoutineFile> = RoutineWorkspace.readAllFiles(db, jobId)

    fun setWorkspacePlaybook(jobId: String, text: String, actor: String, expectedRevision: Long? = null): WorkspaceSnapshot =
        transaction {
            check(get(jobId) != null) { "Routine no longer exists" }
            RoutineWorkspace.setPlaybook(db, jobId, text, actor, now(), expectedRevision)
        }

    fun writeWorkspaceFile(
        jobId: String,
        path: String,
        body: String,
        actor: String,
        expectedRevision: Int? = null,
    ): RoutineFile =
        transaction {
            check(get(jobId) != null) { "Routine no longer exists" }
            RoutineWorkspace.writeFile(db, jobId, path, body, actor, now(), expectedRevision)
        }

    fun removeWorkspaceFile(jobId: String, path: String, actor: String): Boolean =
        transaction {
            check(get(jobId) != null) { "Routine no longer exists" }
            RoutineWorkspace.removeFile(db, jobId, path, actor, now())
        }

    fun setWorkspaceTriage(jobId: String, path: String?, actor: String, note: String? = null): WorkspaceSnapshot =
        transaction {
            val plan = checkNotNull(get(jobId)) { "Routine no longer exists" }
            if (path != null && plan.spec.code != null) {
                error("Explicit js already controls this routine; call routine.run(\"$path\", triggerData) from your js script instead.")
            }
            RoutineWorkspace.setTriage(db, jobId, path, actor, now(), note)
        }

    fun disableWorkspaceTriage(jobId: String, note: String?, actor: String): Boolean =
        transaction {
            if (get(jobId) == null) return@transaction false
            RoutineWorkspace.disableTriage(db, jobId, note, actor, now())
        }

    fun callWorkspace(run: Execution, args: JSONObject, actor: String): String =
        transaction {
            check(valid(run)) { "Expired or cancelled" }
            RoutineWorkspace.callJson(db, run.jobId, run.spec, args, actor, now())
        }

    fun callWorkspaceInteractive(jobId: String, spec: JobSpec, args: JSONObject, actor: String): String =
        transaction {
            check(get(jobId) != null) { "Routine no longer exists" }
            RoutineWorkspace.callJson(db, jobId, spec, args, actor, now())
        }

    fun clearWorkspace(jobId: String, queueLinuxCleanup: Boolean = true) =
        transaction { RoutineWorkspace.clear(db, jobId, queueLinuxCleanup) }

    fun sweepWorkspaces(liveJobs: Set<String>): List<String> =
        transaction { RoutineWorkspace.sweepOrphans(db, liveJobs) }

    fun pendingLinuxCleanups(): List<CleanupItem> = RoutineWorkspace.pendingCleanups(db)

    fun clearLinuxCleanup(jobId: String) = transaction { RoutineWorkspace.clearCleanup(db, jobId) }

    fun effectiveScript(plan: Plan): EffectiveScript? {
        if (plan.spec.code != null) {
            return EffectiveScript(code = plan.spec.code, triage = plan.spec.triage, workspaceEntry = null)
        }
        if (!plan.spec.recurring) return null
        val entry = RoutineWorkspace.snapshot(db, plan.id).triage ?: return null
        return EffectiveScript(
            code = "return await routine.run(${JSONObject.quote(entry)}, triggerData);",
            triage = true,
            workspaceEntry = entry,
        )
    }
}
