package dev.mandel.layer.helm

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal enum class JobState {
    Active,
    Paused,
    Ready,
    Admitting,
    Finished
}

internal enum class ResultKind {
    Running,
    Success,
    Failed,
    Missed,
    Stopped
}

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
    val sharedChat: String? = null,
    val reason: String? = null,
    val parentRun: String? = null,
    val epoch: Long? = null,
    val matches: Int = 0,
    val suppressed: Int = 0,
) {
    val active
        get() = state == JobState.Active

    val requiresExactAlarm
        get() = spec.requiresExactAlarm

    val deadline
        get() =
            minOf(
                spec.until ?: Long.MAX_VALUE,
                when {
                    spec.kind == JobKind.TIMER -> next + spec.lateMs
                    spec.kind == JobKind.NOTIFICATION_WAIT && next > 0 -> next + HOUR
                    else -> Long.MAX_VALUE
                })

    fun slot(clock: ClockReading): String =
        when (spec.time) {
            null -> "event-$revision"
            is Schedule.Wall -> clock.date(next).toString()
            is Schedule.Once -> "once-$revision"
            is Schedule.Interval -> "period-$next"
        }

    fun armed(clock: ClockReading): Plan {
        val next = spec.time?.next(clock, consumed) ?: spec.everySeconds?.let { clock.now + it * 1000 } ?: 0L
        if (spec.until != null) require(maxOf(clock.now, next) < spec.until) { "Wait expires before first check" }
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
        if (!active) return this
        val wall = spec.time as? Schedule.Wall
        if (elapsed > 0 && clock.boot == boot) {
            val due = clock.now + (elapsed - clock.elapsed)
            return if (kotlin.math.abs(next - due) > 1000) copy(next = due) else this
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

internal data class Proposal(val token: String, val action: String, val plan: Plan, val expectedWait: String? = null)

internal data class Claim(
    val id: String,
    val plan: Plan,
    val at: Long,
    val slot: String = "",
    val input: String? = null,
    val fence: Long = 0,
    val lease: TriggerLease? = null,
    val reply: Ask? = null,
    val target: String? = null
)

internal data class Outcome(
    val kind: ResultKind,
    val text: String,
    val chat: String? = null,
    val notice: String? = null,
    val neutral: Boolean = false,
    val quiet: Boolean = false,
)

internal data class Record(
    val id: String,
    val job: String,
    val at: Long,
    val result: Outcome,
    val name: String = "Routine",
    val quiet: Boolean = false
)

internal data class Attention(val id: String, val source: String, val reason: String)

internal data class JobList(
    val plans: List<Plan> = emptyList(),
    val pending: List<Proposal> = emptyList(),
    val history: List<Record> = emptyList(),
    val issues: List<Attention> = emptyList(),
    val loaded: Boolean = false,
    val triggers: List<Occurrence> = emptyList()
)

/** One app process, one connection. All callers off main. An approved revision never changes its work. */
internal class JobStore(file: File, private val now: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null)
    private val columns =
        "id,source,spec,revision,state,due,elapsed,boot,consumed,failures,zone,sharedChat,reason,parentRun,epoch,matches,suppressed,kind,untilMs"

    init {
        db.enableWriteAheadLogging()
        try {
            check(db.version in 0..4) { "Unsupported schedule database" }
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
        if (db.version == 0) {
            fun add(table: String, column: String) {
                if (column.substringBefore(' ') !in db.all("PRAGMA table_info($table)") { getString(1) })
                    db.execSQL("ALTER TABLE $table ADD COLUMN $column")
            }
            add("jobs", "kind TEXT NOT NULL DEFAULT 'ROUTINE'")
            add("jobs", "untilMs INTEGER")
            add("jobs", "epoch INTEGER")
            add("jobs", "sharedChat TEXT")
            add("jobs", "reason TEXT")
            add("jobs", "matches INTEGER NOT NULL DEFAULT 0")
            add("jobs", "suppressed INTEGER NOT NULL DEFAULT 0")
            add("jobs", "parentRun TEXT")
            add("proposals", "expectedWait TEXT")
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
            db.execSQL("CREATE TABLE IF NOT EXISTS watch_values(chain TEXT,k TEXT,value TEXT,PRIMARY KEY(chain,k))")
            backfill()
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS one_wait ON jobs(source) WHERE kind!='ROUTINE' AND state IN ('Active','Ready','Admitting')")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS one_proposal ON proposals(source) WHERE action IN ('wait','watch','waitForNotification')")
        } else validateRows()
        db.execSQL("DELETE FROM proposals WHERE stage='Installing' AND action='wait'")
        db.execSQL("UPDATE proposals SET stage='Pending' WHERE stage='Installing'")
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
            db.version = 4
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
                        require(spec.kind.name == getString(3))
                        val state = JobState.valueOf(getString(4))
                        require(spec.waitHop > 0 || state !in setOf(JobState.Ready, JobState.Admitting))
                        require(spec.time == null || !isNull(5))
                    } else {
                        require(getString(4) in setOf("Pending", "Installing"))
                        require(
                            if (spec.waitHop > 0) getString(3) == spec.waitAction || getString(4) == "Installing"
                            else getString(3) in setOf("add", "pause", "resume", "remove", "runNow"))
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
        val live = mutableSetOf<String>()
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
                        JobSpec.parse(JSONObject(raw), source = source, legacyId = id, due = getLong(3))
                    } catch (_: Exception) {
                        db.execSQL("INSERT OR REPLACE INTO quarantine(origin,id,raw) VALUES(?,?,?)", arrayOf(table, id, raw))
                        attention(id, source, "Invalid schedule. Review before recreating.")
                        db.delete(table, "id=?", arrayOf(id))
                        return@rows
                    }
                val explicit = listOf("ask", "js").any { JSONObject(raw).optJSONObject(it)?.has("chatId") == true }
                if (table == "proposals") {
                    if (spec.waitHop > 0 ||
                        explicit ||
                        state !in setOf("add", "remove", "pause", "resume", "runNow") ||
                        (state != "add" && get(id)?.spec?.waitHop != 0))
                        db.delete(table, "id=?", arrayOf(id))
                    else db.execSQL("UPDATE proposals SET spec=?,token=? WHERE id=?", arrayOf(spec.json, newId(), id))
                    return@rows
                }
                db.execSQL("UPDATE runs SET name=?,routine=? WHERE job=?", arrayOf(spec.name, if (spec.waitHop > 0) 0 else 1, id))
                if (spec.waitHop > 0) {
                    if (running(id) || state != "Active" || now() >= spec.until!! || !live.add(source)) {
                        if (state != "Finished" || running(id)) attention(id, source, "Previous wait ended during upgrade")
                        delete(id)
                        return@rows
                    }
                } else if (explicit) {
                    db.execSQL("UPDATE jobs SET state='Paused',reason='Review conversation mode' WHERE id=?", arrayOf(id))
                    attention(id, source, "Review conversation mode")
                }
                db.execSQL("UPDATE jobs SET spec=?,kind=?,untilMs=? WHERE id=?", arrayOf<Any?>(spec.json, spec.kind.name, spec.until, id))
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
            getString(12),
            getString(13),
            if (isNull(14)) null else getLong(14),
            getInt(15),
            getInt(16))

    private fun save(p: Plan) =
        db.execSQL(
            "INSERT OR REPLACE INTO jobs($columns) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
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
                p.sharedChat,
                p.reason,
                p.parentRun,
                p.epoch,
                p.matches,
                p.suppressed,
                p.spec.kind.name,
                p.spec.until))

    fun generation(floor: Long = 0): Long = transaction {
        val value = maxOf(floor, generationValue()) + 1
        db.execSQL("INSERT OR REPLACE INTO meta VALUES('generation',?)", arrayOf(value))
        value
    }

    fun generationValue() = rows("SELECT n FROM meta WHERE k='generation'") { getLong(0) }.singleOrNull() ?: 0L

    fun revoke(p: Plan) = transaction {
        val current = get(p.id)
        if (current == null || current.revision != p.revision || current.reason == "Linked chat deleted") return@transaction
        db.delete("inbox", "job=?", arrayOf(p.id))
        if (p.spec.waitHop > 0) {
            delete(p.id)
            bump(p.source)
        } else {
            save(p.copy(state = JobState.Paused, revision = p.revision + 1, reason = "Review access", epoch = null))
            db.delete("proposals", "id=?", arrayOf(p.id))
        }
        attention(p.id, p.source, "Review access")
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
                "REVOKED" ->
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
                "MATCH" -> {
                    val id = e.getString("id")
                    val p = get(id.substringBefore('/')) ?: return@List event
                    if (!p.active ||
                        p.subscription != id ||
                        p.epoch != epoch ||
                        p.notification?.packageName != pkg ||
                        at >= p.deadline ||
                        e.getLong("observedAt") <= at - HOUR)
                        return@List event
                    val key = e.getString("notificationKey")
                    val hash = e.getString("contentHash")
                    val args = arrayOf(p.id, p.revision.toString(), key, hash)
                    val duplicate = db.count("SELECT count(*) FROM seen WHERE job=? AND rev=? AND key=? AND hash=?", *args) > 0
                    db.execSQL("INSERT OR REPLACE INTO seen VALUES(?,?,?,?,?)", arrayOf<Any>(*args, at))
                    if (duplicate) return@List event
                    db.execSQL(
                        "DELETE FROM seen WHERE rowid IN (SELECT rowid FROM seen WHERE job=? ORDER BY at DESC,rowid DESC LIMIT -1 OFFSET 512)",
                        arrayOf(p.id))
                    if (p.spec.waitHop > 0) {
                        db.execSQL("INSERT INTO inbox VALUES(?,?,?,?,1,?)", arrayOf<Any>(p.id, p.revision, event, at, e.toString()))
                        save(p.copy(state = JobState.Ready, next = minOf(at, e.getLong("observedAt"))))
                        db.delete("proposals", "expectedWait=?", arrayOf(p.id))
                    } else {
                        val prior = inbox(p)
                        val bodies =
                            (listOf(e) + prior?.events.orEmpty())
                                .sortedByDescending { it.getLong("observedAt") }
                                .distinctBy { it.getString("notificationKey") }
                                .take(8)
                        db.execSQL(
                            "INSERT OR REPLACE INTO inbox VALUES(?,?,?,?,?,?)",
                            arrayOf<Any>(
                                p.id,
                                p.revision,
                                prior?.first ?: event,
                                prior?.ready ?: (at + 15000),
                                (prior?.count ?: 0) + 1,
                                JSONArray(bodies).toString()))
                        save(p.copy(matches = p.matches + 1))
                    }
                }
                "GAP",
                "OVERFLOW" ->
                    attention(
                        "loss/$pkg",
                        "",
                        if (e.has("lost")) "Missed ${e.optInt("lost")} notifications from $pkg"
                        else "Notification delivery interrupted for $pkg")
            }
            event
        }
    }

    private data class Batch(val first: String, val ready: Long, val count: Int, val events: List<JSONObject>)

    private fun inbox(p: Plan) =
        rows("SELECT firstId,ready,count,data FROM inbox WHERE job=? AND rev=?", p.id, p.revision.toString()) {
                val events = JSONArray(getString(3))
                Batch(getString(0), getLong(1), getInt(2), List(events.length(), events::getJSONObject))
            }
            .singleOrNull()

    fun dropBatch(job: String) {
        db.delete("inbox", "job=? AND job IN (SELECT id FROM jobs WHERE kind='ROUTINE')", arrayOf(job))
    }

    fun nextBatch() =
        rows(
                """SELECT i.job,i.ready FROM inbox i JOIN jobs j ON j.id=i.job AND j.revision=i.rev
        WHERE j.kind='ROUTINE' AND j.state='Active' AND NOT EXISTS(SELECT 1 FROM runs r WHERE r.job=i.job AND r.kind='Running')
        ORDER BY ready LIMIT 1""") {
                    getString(0) to getLong(1)
                }
            .firstOrNull()

    private fun notificationClaim(p: Plan, at: Long): Claim? {
        val b = inbox(p) ?: return null
        if (b.ready > at || running(p.id)) return null
        db.delete("inbox", "job=?", arrayOf(p.id))
        val events = b.events.filter { it.getLong("observedAt") > at - HOUR }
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
                save(p.copy(state = JobState.Paused, revision = p.revision + 1, reason = reason))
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
                trim(p.id)
            }
            return null
        }
        val info = JSONObject().put("arrived", arrived).put("keys", JSONArray(keys))
        db.execSQL("INSERT INTO starts VALUES(?,?,?,?,NULL)", arrayOf<Any>(run, p.id, at, info.toString()))
        db.execSQL(
            "INSERT INTO runs(id,job,slot,at,kind,output,revision,name) VALUES(?,?,?,?,'Running','',?,?)",
            arrayOf<Any>(run, p.id, slot, at, p.revision, p.spec.name))
        return createTrigger(Claim(run, p, at, slot, batchInput(events, b.count, false), fence(p.source)))
    }

    fun get(id: String) = rows("SELECT $columns FROM jobs WHERE id=?", id) { plan() }.singleOrNull()

    fun plans() = rows("SELECT $columns FROM jobs ORDER BY due") { plan() }

    fun pendingProposals(): List<Proposal> = proposals()

    fun pendingProposal(id: String): Proposal? = proposals().singleOrNull { it.plan.id == id }

    fun cancelPendingAdd(id: String, source: String, allowAnySource: Boolean = false): Proposal? = transaction {
        if (get(id) != null) return@transaction null
        val prop = pendingProposal(id)?.takeIf {
            it.action == "add" && it.plan.spec.waitHop == 0 && (allowAnySource || it.plan.source == source)
        } ?: return@transaction null
        cancel(prop.token)
        prop
    }

    private fun proposals() =
        rows("SELECT token,action,id,source,spec,revision,expectedWait FROM proposals WHERE stage='Pending'") {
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
                    consumed = existing?.consumed ?: Long.MIN_VALUE),
                getString(6))
        }

    private fun records(where: String = "", vararg args: String, limit: Int = 100) =
        rows("SELECT id,job,at,kind,output,chat,name,quiet FROM runs $where ORDER BY at DESC,id DESC LIMIT $limit", *args) {
            Record(
                getString(0),
                getString(1),
                getLong(2),
                Outcome(ResultKind.valueOf(getString(3)), getString(4), getString(5)),
                getString(6) ?: "Routine",
                getInt(7) != 0)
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

    fun restore(plan: Plan) = transaction {
        check(get(plan.id) == null)
        save(plan)
    }

    @Synchronized
    fun snapshot() =
        JobList(
            plans(),
            proposals(),
            records("WHERE routine=1"),
            rows("SELECT id,source,reason FROM attention ORDER BY at DESC") { Attention(getString(0), getString(1), getString(2)) },
            true,
            rows("SELECT $triggerColumns FROM triggers t ORDER BY updated DESC,rowid DESC") { occurrence() })

    fun acknowledge(id: String) {
        db.delete("attention", "id=?", arrayOf(id))
    }

    private fun pendingWait(source: String) =
        rows("SELECT $columns FROM jobs WHERE source=? AND kind!='ROUTINE' AND state IN ('Active','Ready','Admitting')", source) { plan() }
            .firstOrNull { it.spec.waitHop > 0 }

    private fun delete(id: String) {
        db.execSQL("DELETE FROM jobs WHERE id=?", arrayOf(id))
        db.execSQL("DELETE FROM runs WHERE job=? AND routine=0", arrayOf(id))
        db.execSQL("DELETE FROM inbox WHERE job=?", arrayOf(id))
        db.delete("proposals", "expectedWait=?", arrayOf(id))
        db.execSQL("DELETE FROM proposals WHERE id=?", arrayOf(id))
    }

    fun fence(source: String) = rows("SELECT n FROM meta WHERE k=?", "wait/$source") { getLong(0) }.singleOrNull() ?: 0L

    private fun bump(source: String) =
        db.execSQL("INSERT OR REPLACE INTO meta(k,n) VALUES(?,?)", arrayOf<Any>("wait/$source", fence(source) + 1))

    fun proposeWait(source: String, action: String, spec: JobSpec, clock: ClockReading): Proposal = transaction {
        require(spec.waitHop == 1 && spec.chatId == source && action in setOf("watch", "waitForNotification"))
        val plan = Plan(newId(), source, spec, 0, JobState.Paused, 0).armed(clock)
        val q = Proposal(newId(), action, plan, pendingWait(source)?.id.orEmpty())
        db.execSQL(
            "INSERT OR REPLACE INTO proposals(token,action,id,source,spec,revision,expectedWait) VALUES(?,?,?,?,?,0,?)",
            arrayOf(q.token, action, plan.id, source, spec.json, q.expectedWait))
        q
    }

    fun replaceWait(
        source: String,
        spec: JobSpec,
        clock: ClockReading,
        request: Proposal? = null,
        parent: Execution? = null,
        epoch: Long? = null,
        arm: (Plan) -> Unit
    ): Pair<Plan?, Plan> {
        require(spec.waitHop in 1..MAX_WAIT_HOPS && spec.chatId == source)
        val previous = pendingWait(source)
        if (request != null) {
            check(previous == null || previous.active) { "The previous wait already fired" }
            check(request.action == spec.waitAction && request.plan.revision == 0 && request.plan.source == source)
        }
        val token = request?.token ?: newId()
        val plan =
            Plan(request?.plan?.id ?: newId(), source, spec, 1, JobState.Active, 0, epoch = epoch, parentRun = parent?.claimId).armed(clock)
        val before = fence(source)
        transaction {
            if (parent != null) check(parent.fence == before && previous == null && running(parent.jobId))
            if (request != null) {
                check(
                    proposals().any {
                        it.token == token &&
                            it.expectedWait == previous?.id.orEmpty() &&
                            it.plan.source == source &&
                            it.plan.id == plan.id &&
                            it.plan.spec == spec &&
                            it.plan.revision == 0
                    })
                db.execSQL("UPDATE proposals SET stage='Installing' WHERE token=?", arrayOf(token))
            } else
                db.execSQL(
                    "INSERT OR REPLACE INTO proposals(token,action,id,source,spec,revision,expectedWait,stage) VALUES(?,'wait',?,?,?,0,?,'Installing')",
                    arrayOf(token, plan.id, source, spec.json, previous?.id.orEmpty()))
        }
        try {
            arm(plan)
            return transaction {
                check(
                    before == fence(source) &&
                        pendingWait(source) == previous &&
                        db.count("SELECT count(*) FROM proposals WHERE token=? AND stage='Installing'", token) == 1L)
                previous?.let { delete(it.id) }
                cancel(token)
                save(plan)
                db.delete("attention", "source=? AND id NOT IN (SELECT id FROM jobs WHERE kind='ROUTINE')", arrayOf(source))
                sweepWatches()
                bump(source)
                previous to plan
            }
        } catch (e: Throwable) {
            if (request == null) cancel(token) else db.execSQL("UPDATE proposals SET stage='Pending' WHERE token=?", arrayOf(token))
            throw e
        }
    }

    fun expire(p: Plan, at: Long): Boolean = transaction {
        if (get(p.id) != p || p.deadline > at || p.state == JobState.Finished) return@transaction false
        attention(p.id, p.source, "Wait expired")
        delete(p.id)
        sweepWatches()
        true
    }

    fun cancelWait(source: String, expected: String? = null): Plan? = transaction {
        if (expected == null) bump(source)
        pendingWait(source)
            ?.takeIf { expected == null || it.id == expected }
            ?.also {
                bump(source)
                delete(it.id)
            }
    }

    fun propose(
        source: String,
        action: String,
        id: String?,
        spec: JobSpec?,
        clock: ClockReading,
        allowAnySource: Boolean = false
    ): Proposal = transaction {
        require(spec == null || spec.waitHop == 0) { "Use schedule.wait for a check-in" }
        val old = id?.let { get(it)?.takeIf { p -> p.spec.waitHop == 0 && (allowAnySource || p.source == source) } }
        val pendingAdd = if (old == null && id != null && action == "add") {
            pendingProposal(id)?.takeIf { it.action == "add" && it.plan.spec.waitHop == 0 && (allowAnySource || it.plan.source == source) }
        } else null
        if (id != null && old == null && pendingAdd == null) error("No such job")
        val target = old ?: pendingAdd?.plan
        val linksPersonal = spec?.threadMode == ConversationMode.THIS_CHAT || target?.spec?.threadMode == ConversationMode.THIS_CHAT
        if (action in setOf("add", "resume", "runNow")) {
            require(!linksPersonal || target == null || target.source == source) {
                "Manage this personal-chat routine from its originating chat"
            }
        }
        if (action == "add" && spec?.threadMode == ConversationMode.THIS_CHAT) {
            require(spec.chatId == source) { "THIS_CHAT must target its originating chat" }
        }
        when (action) {
            "pause" -> check(old?.active == true) { "Job isn't active" }
            "resume" -> check(old?.state == JobState.Paused) { "Job isn't paused" }
            "runNow" -> check(old != null && old.state != JobState.Finished) { "Job has finished" }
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
        val proposal = Proposal(newId(), action, plan)
        db.execSQL(
            "INSERT OR REPLACE INTO proposals(token,action,id,source,spec,revision) VALUES(?,?,?,?,?,?)",
            arrayOf<Any>(proposal.token, action, plan.id, plan.source, plan.spec.json, plan.revision))
        proposal
    }

    fun cancel(token: String) = db.execSQL("DELETE FROM proposals WHERE token=?", arrayOf(token))

    /** Stage the new wakeup while the old revision is still authoritative. */
    fun install(request: Proposal, clock: ClockReading, arm: (Plan) -> Unit): Plan {
        require(request.action in setOf("add", "resume"))
        val candidate = transaction {
            val plan = requireNotNull(changed(request, clock))
            if (request.token.isNotEmpty()) db.execSQL("UPDATE proposals SET stage='Installing' WHERE token=?", arrayOf(request.token))
            plan
        }
        try {
            arm(candidate)
            return transaction {
                if (request.token.isNotEmpty()) {
                    check(db.count("SELECT count(*) FROM proposals WHERE stage='Installing' AND token=?", request.token) == 1L)
                    db.execSQL("UPDATE proposals SET stage='Pending' WHERE token=?", arrayOf(request.token))
                }
                requireNotNull(change(request, clock)).also { check(it == candidate) }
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
                        it.plan.spec == request.plan.spec &&
                        it.action == request.action
                }) {
                    "Proposal changed"
                }
        val p = request.plan
        val old = get(p.id)
        check((old?.revision ?: 0) == p.revision) { "Job changed" }
        if (old?.state == JobState.Finished) check(request.action in setOf("remove", "add")) { "Job has finished" }
        val rev = p.revision + 1
        return when (request.action) {
            "add" -> {
                check(!running(p.id)) { "Stop the running job first" }
                p.copy(revision = rev, sharedChat = null, consumed = old?.consumed ?: Long.MIN_VALUE).armed(clock)
            }
            "pause" -> {
                check(old != null && old.active) { "Job isn't active" }
                old.copy(state = JobState.Paused, revision = rev)
            }
            "resume" -> {
                check(old != null && old.state == JobState.Paused) { "Job isn't paused" }
                if (old.spec.waitHop > 0) check(pendingWait(old.source) == null) { "This chat already has a check-in" }
                check(old.reason != "Review conversation mode" && old.reason != "Linked chat deleted") {
                    old.reason ?: "Job cannot be resumed"
                }
                old.copy(revision = rev, reason = null, epoch = p.epoch).armed(clock)
            }
            "remove" -> null
            "runNow" -> requireNotNull(old)
            else -> error("Unknown job operation")
        }
    }

    fun change(request: Proposal, clock: ClockReading): Plan? = transaction {
        val p = request.plan
        val next = changed(request, clock)
        if (next == null) delete(p.id)
        if (request.action in setOf("add", "remove", "resume")) acknowledge(p.id)
        db.execSQL("DELETE FROM proposals WHERE id=?", arrayOf(p.id))
        if (next?.revision != p.revision) db.delete("inbox", "job=?", arrayOf(p.id))
        next?.also(::save)
    }

    fun adjust(id: String, clock: ClockReading): Plan? = transaction {
        val old = get(id) ?: return@transaction null
        old.adjusted(clock).also { if (it != old) save(it) }
    }

    private fun running(id: String) = rows("SELECT id FROM runs WHERE job=? AND kind='Running'", id) { getString(0) }.isNotEmpty()

    /** Commit the consumed slot before any external call. No execution lease expires into a retry. */
    fun claim(id: String, revision: Int, due: Long, clock: ClockReading, manual: Boolean = false): Claim? = transaction {
        val p = get(id) ?: return@transaction null
        if (manual && p.spec.waitHop > 0 && p.spec.kind != JobKind.TIMER) return@transaction null
        if (p.revision != revision || p.state == JobState.Finished) return@transaction null
        if (!manual && ((!p.active && p.state != JobState.Ready) || due != p.next || p.next > clock.now)) return@transaction null
        if (!manual && p.notification != null && p.spec.waitHop == 0) return@transaction notificationClaim(p, clock.now)
        val busy = running(id)
        if (manual && busy) return@transaction null
        if (p.parentRun != null ||
            p.spec.kind == JobKind.WATCH && p.state != JobState.Ready ||
            (p.spec.time == null && !manual && p.state != JobState.Ready))
            return@transaction null
        val schedule = p.spec.time
        val slot = if (manual && schedule !is Schedule.Once) "manual-${newId()}" else p.slot(clock)
        if (rows("SELECT 1 FROM runs WHERE job=? AND slot=?", id, slot) { true }.isNotEmpty()) return@transaction null
        if (p.spec.waitHop > 0) db.delete("proposals", "expectedWait=?", arrayOf(p.id))
        val next =
            when {
                p.spec.waitHop > 0 -> p.copy(state = JobState.Admitting)
                schedule is Schedule.Once -> p.copy(state = JobState.Finished)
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
        save(next)
        val late = !manual && p.requiresExactAlarm && clock.now - due >= p.spec.lateMs
        val input =
            if (manual && p.notification != null) batchInput(emptyList(), 0, true)
            else rows("SELECT data FROM inbox WHERE job=?", id) { getString(0) }.firstOrNull()
        val claim = Claim(newId(), p, clock.now, slot, input, fence(p.source))
        val reason =
            when {
                busy -> "A previous run was still working"
                late || clock.now >= p.deadline -> "Missed by ${(clock.now - due) / 1000} s"
                else -> ""
            }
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
                if (p.spec.waitHop == 0) 1 else 0))
        if (reason.isNotEmpty() && p.spec.waitHop > 0) {
            attention(id, p.source, reason)
            delete(id)
        }
        if (reason.isNotEmpty()) trim(id)
        if (reason.isNotEmpty()) null else if (p.spec.waitHop == 0) createTrigger(claim) else claim
    }

    private val triggerColumns =
        """id,job,revision,slot,created,updated,state,chat,version,
        coalesce((SELECT name FROM runs WHERE runs.id=t.id), (SELECT json_extract(spec,'$.name') FROM jobs WHERE jobs.id=t.job),'Routine'),
        CASE WHEN state IN ('NeedsOwner','Failed','Unresolved','Resolved') THEN dataJson END,
        coalesce((SELECT quiet FROM runs WHERE runs.id=t.id),1)"""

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
            getInt(11) != 0)

    fun trigger(id: String) = rows("SELECT $triggerColumns FROM triggers t WHERE id=?", id) { occurrence() }.singleOrNull()

    fun timeline(id: String) =
        rows("SELECT seq,at,actor,kind,dataJson,runId FROM trigger_events WHERE triggerId=? ORDER BY seq", id) {
            TriggerEvent(getInt(0), getLong(1), getString(2), getString(3), getString(4), getString(5))
        }

    private fun createTrigger(c: Claim): Claim {
        val data = c.input ?: JSONObject().put("due", c.plan.next).put("manual", c.slot.startsWith("manual")).toString()
        require(data.toByteArray().size <= 256 * 1024)
        db.execSQL(
            "INSERT INTO triggers VALUES(?,?,?,?,?,?,'Triggered',?,NULL,1)",
            arrayOf<Any>(c.id, c.plan.id, c.plan.revision, c.slot, c.at, c.at, data))
        db.execSQL(
            "INSERT INTO trigger_events(triggerId,seq,at,actor,kind,dataJson,runId,finishRoutine) VALUES(?,1,?,'System','Triggered',?,?,0)",
            arrayOf<Any>(c.id, c.at, data, c.id))
        return c.copy(input = data, lease = TriggerLease(c.id, 1))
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
    ): Int {
        check(!t.state.closed || kind == "Chat deleted")
        val seq = t.version + 1
        val at = now()
        db.execSQL(
            "UPDATE triggers SET updated=?,state=?,dataJson=?,chat=?,version=? WHERE id=? AND version=?",
            arrayOf<Any?>(at, state.name, data, chat, seq, t.id, t.version))
        db.execSQL(
            "INSERT INTO trigger_events(triggerId,seq,at,actor,kind,dataJson,runId,finishRoutine) VALUES(?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(t.id, seq, at, actor, kind, data, run, if (finishRoutine) 1 else 0))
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
        if (t.job != run.jobId || t.revision != run.revision || t.version != lease.version) return null
        return t.takeIf {
            db.count(
                "SELECT count(*) FROM trigger_events WHERE triggerId=? AND seq=? AND runId=?", t.id, t.version.toString(), run.claimId) ==
                1L
        }
    }

    fun transition(run: Execution, action: TriggerAction, json: String? = null, done: Boolean = false) = transaction {
        require(!done || action in setOf(TriggerAction.Resolve, TriggerAction.ScriptResolve)) {
            "done is only valid on resolve"
        }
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
                AND actor=? AND coalesce(dataJson,'')=? AND finishRoutine=?""",
                    t.id,
                    t.version.toString(),
                    actor,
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
        lease.version = append(t, action.to, actor, run.claimId, json, action.event, finishRoutine = done)
    }

    fun closeTrigger(expected: Occurrence, state: TriggerState): List<Plan> = transaction {
        require(state.closed)
        val t = checkNotNull(trigger(expected.id))
        if (t.state == state) return@transaction emptyList()
        check(!t.state.closed && t.version == expected.version) { "Trigger changed" }
        val waits =
            rows(
                "SELECT $columns FROM jobs WHERE kind!='ROUTINE' AND parentRun IN (SELECT runId FROM trigger_events WHERE triggerId=?)",
                t.id) {
                    plan()
                }
        waits.forEach {
            delete(it.id)
            bump(it.source)
        }
        if (waits.isNotEmpty()) sweepWatches()
        append(t, state, "Owner", null)
        waits
    }

    fun continueTrigger(expected: Occurrence, reply: Ask): Claim = transaction {
        val t = checkNotNull(trigger(expected.id))
        val p = checkNotNull(get(t.job))
        check(t.version == expected.version && t.state.attention && p.revision == t.revision && !running(p.id)) {
            "Routine or trigger changed, or another run is active"
        }
        val events = timeline(t.id)
        check(events.count { it.kind == "Continued" } < 32) { "Continuation limit reached" }
        val run = newId()
        val at = now()
        val slot = "continue-$run"
        db.execSQL(
            "INSERT INTO runs(id,job,slot,at,kind,output,revision,name) VALUES(?,?,?,?,'Running','',?,?)",
            arrayOf<Any>(run, t.job, slot, at, t.revision, p.spec.name))
        val version = append(t, TriggerState.Working, "Owner", run, kind = "Continued")
        val input = triggerContext(events.first().data, events.firstOrNull { it.kind == "Escalated" }?.data, events.last().data)
        Claim(run, p, at, slot, input, lease = TriggerLease(t.id, version), reply = reply, target = t.chat)
    }

    private data class TriggerFinish(
        val outcome: Outcome,
        val state: TriggerState? = null,
        val finishRoutine: Boolean = false,
    )

    private fun finishTrigger(run: String, result: Outcome): TriggerFinish {
        val id = rows("SELECT triggerId FROM trigger_events WHERE runId=? LIMIT 1", run) { getString(0) }.firstOrNull()
            ?: return TriggerFinish(result)
        val t = trigger(id) ?: return TriggerFinish(result)
        if (t.state.closed || t.state.attention) {
            val (actor, finishRoutine) = rows(
                "SELECT actor, finishRoutine FROM trigger_events WHERE triggerId=? ORDER BY seq DESC LIMIT 1",
                id,
            ) { getString(0) to (getInt(1) != 0) }.single()
            return if (actor == "Owner" || t.state == TriggerState.Unresolved) {
                TriggerFinish(Outcome(ResultKind.Stopped, "Stopped by owner"), t.state, finishRoutine = false)
            } else {
                TriggerFinish(
                    outcome = result.copy(kind = ResultKind.Success),
                    state = t.state,
                    finishRoutine = finishRoutine && t.state == TriggerState.Resolved,
                )
            }
        }
        val next =
            when {
                result.kind == ResultKind.Failed -> TriggerState.Failed
                result.neutral -> TriggerState.Dismissed
                else -> TriggerState.Unresolved
            }
        val reason = if (result.kind == ResultKind.Success) "Finished without a disposition" else result.text.take(500)
        append(t, next, "System", run, JSONObject().put("reason", reason).toString())
        return TriggerFinish(result, next, finishRoutine = false)
    }

    private fun trim(id: String) {
        db.execSQL(
            """DELETE FROM runs WHERE job=? AND kind!='Running' AND rowid NOT IN
            (SELECT rowid FROM runs WHERE job=? AND kind!='Running' ORDER BY rowid DESC LIMIT 30)""",
            arrayOf(id, id))
    }

    fun finish(id: String, result: Outcome): Plan? = complete(id, result)?.first

    /** Reporting and failure accounting must agree even if an owner action won a race with completion. */
    fun complete(id: String, result: Outcome): Pair<Plan, Outcome>? = transaction {
        val (job, revision) =
            rows("SELECT job,revision FROM runs WHERE id=? AND kind='Running'", id) { getString(0) to getInt(1) }.singleOrNull()
                ?: return@transaction null
        val finish = finishTrigger(id, result)
        val p = get(job)
        val isWait = p?.spec?.waitHop?.let { it > 0 } == true
        val quiet = !isWait &&
            finish.outcome.kind == ResultKind.Success &&
            finish.outcome.notice == null &&
            (finish.state == TriggerState.Resolved ||
                (finish.state == null && finish.outcome.chat == null && finish.outcome.text.isBlank()))
        val outcome = finish.outcome.copy(quiet = quiet)
        db.execSQL(
            "UPDATE runs SET kind=?,output=?,chat=coalesce(?,chat),ended=?,quiet=? WHERE id=?",
            arrayOf<Any?>(
                outcome.kind.name,
                outcome.text.take(14_000),
                outcome.chat,
                now(),
                if (quiet) 1 else 0,
                id))
        db.execSQL("UPDATE starts SET ended=? WHERE run=?", arrayOf<Any>(now(), id))
        if (p == null) return@transaction null
        if (revision != p.revision && revision != 0) return@transaction null
        if (p.spec.waitHop > 0) {
            if (outcome.kind == ResultKind.Success) db.execSQL("UPDATE jobs SET parentRun=NULL WHERE parentRun=?", arrayOf(id))
            else {
                rows("SELECT id FROM jobs WHERE parentRun=?", id) { getString(0) }.forEach(::delete)
                attention(job, p.source, outcome.text.take(500))
            }
            delete(job)
            sweepWatches()
            return@transaction p.copy(state = JobState.Finished) to outcome
        }
        trim(job)
        if (result.kind == ResultKind.Stopped && !result.neutral && finish.outcome == result) dropBatch(job)
        val failures =
            when (outcome.kind) {
                ResultKind.Failed -> p.failures + 1
                ResultKind.Success -> 0
                else -> p.failures
            }
        val pause = failures >= 3 && p.active
        val finishPlan = !pause && finish.finishRoutine && outcome.kind == ResultKind.Success && p.active
        if (pause) {
            db.delete("inbox", "job=?", arrayOf(job))
            attention(job, p.source, "Paused after three failures")
        } else if (finishPlan) {
            db.delete("inbox", "job=?", arrayOf(job))
        }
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
        if (current.revision != p.revision) return@transaction
        save(current.copy(state = JobState.Paused, revision = current.revision + 1, reason = "Missing or damaged binding"))
        attention(p.id, p.source, "Missing or damaged binding")
    }

    fun pauseAll() = transaction {
        val active = plans().filter { it.active && it.spec.kind == JobKind.ROUTINE }
        db.execSQL("UPDATE jobs SET state='Paused',revision=revision+1 WHERE kind='ROUTINE' AND state='Active'")
        db.execSQL("DELETE FROM inbox WHERE job IN (SELECT id FROM jobs WHERE kind='ROUTINE')")
        db.execSQL("DELETE FROM proposals WHERE action NOT IN ('watch','wait','waitForNotification')")
        active
    }

    fun recoverLink(run: String, chat: String) {
        db.execSQL("UPDATE runs SET chat=? WHERE id=? AND chat IS NULL", arrayOf(chat, run))
    }

    data class ChatRemoval(val triggers: Set<String>, val wait: Plan?, val routines: List<Plan> = emptyList())

    fun detach(chat: String) = db.execSQL("UPDATE jobs SET sharedChat=NULL WHERE sharedChat=?", arrayOf(chat))

    fun forget(source: String): ChatRemoval = transaction {
        detach(source)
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
        val wait = cancelWait(source)
        db.delete("proposals", "source=?", arrayOf(source))
        db.delete("attention", "source=?", arrayOf(source))
        val bound = plans().filter { it.spec.waitHop == 0 && it.source == source && it.spec.threadMode == ConversationMode.THIS_CHAT }
        bound.forEach { p ->
            val updated = p.copy(state = JobState.Paused, revision = p.revision + 1, reason = "Linked chat deleted", epoch = null)
            save(updated)
            db.delete("inbox", "job=?", arrayOf(p.id))
            db.delete("proposals", "id=?", arrayOf(p.id))
            attention(p.id, p.source, "Linked chat deleted")
        }
        ChatRemoval(linked.map { it.id }.toSet(), wait, bound)
    }

    fun purgeChat(source: String): ChatRemoval {
        val result = transaction {
            db.pragma("PRAGMA secure_delete = ON")
            detach(source)
            val bound = plans().filter { it.spec.waitHop == 0 && it.source == source && it.spec.threadMode == ConversationMode.THIS_CHAT }
            val linked = rows("SELECT id FROM triggers WHERE chat=?", source) { getString(0) }.toMutableSet()
            db.execSQL("DELETE FROM trigger_events WHERE triggerId IN (SELECT id FROM triggers WHERE chat=?)", arrayOf(source))
            db.delete("triggers", "chat=?", arrayOf(source))
            db.delete("runs", "chat=?", arrayOf(source))
            for (p in bound) {
                linked += rows("SELECT id FROM triggers WHERE job=?", p.id) { getString(0) }
                db.execSQL("DELETE FROM trigger_events WHERE triggerId IN (SELECT id FROM triggers WHERE job=?)", arrayOf(p.id))
                db.delete("triggers", "job=?", arrayOf(p.id))
                db.delete("runs", "job=?", arrayOf(p.id))
                db.delete("starts", "job=?", arrayOf(p.id))
                RoutineWorkspace.clear(db, p.id, queueLinuxCleanup = true)
                delete(p.id)
            }
            val wait = cancelWait(source)
            db.delete("proposals", "source=?", arrayOf(source))
            db.delete("attention", "source=?", arrayOf(source))
            ChatRemoval(linked, wait, bound)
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
                    (rows("SELECT DISTINCT job FROM runs WHERE kind!='Running' AND job NOT IN (SELECT id FROM jobs)") { getString(0) } +
                        rows("SELECT DISTINCT job FROM triggers WHERE job NOT IN (SELECT id FROM jobs)") { getString(0) } +
                        rows("SELECT DISTINCT id FROM attention WHERE id NOT IN (SELECT id FROM jobs)") { getString(0) })
                        .distinct()
                }
            var count = 0
            for (j in jobs) {
                count += db.delete("trigger_events", "triggerId IN (SELECT id FROM triggers WHERE job=?)", arrayOf(j))
                count += db.delete("triggers", "job=?", arrayOf(j))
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
            (run.spec.waitHop > 0 || current(run)?.state in setOf(TriggerState.Triggered, TriggerState.Triaging, TriggerState.Working))

    private fun claimed(run: Execution): Boolean =
        get(run.jobId)?.let {
            it.revision == run.revision &&
                it.spec == run.spec &&
                (!run.personalTarget || it.source == run.source && run.spec.chatId == it.source) &&
                db.count("SELECT count(*) FROM runs WHERE id=? AND job=? AND kind='Running'", run.claimId, it.id) == 1L &&
                (it.spec.waitHop == 0 || it.state == JobState.Admitting && now() < run.deadline && run.fence == fence(run.source))
        } == true

    fun admit(run: Execution, chat: String) = transaction {
        check(valid(run)) { "Expired or cancelled" }
        if (run.personalTarget) check(chat == run.source && chat == run.spec.chatId) { "Invalid personal chat target" }
        if (run.spec.waitHop > 0) db.execSQL("UPDATE jobs SET state='Finished' WHERE id=?", arrayOf(run.jobId))
        if (run.spec.waitHop == 0) {
            val t = checkNotNull(current(run))
            check(t.state == TriggerState.Working && (t.chat == null || t.chat == chat))
            run.lease!!.version = append(t, t.state, "System", run.claimId, kind = "Chat linked", chat = chat)
        }
        db.execSQL("UPDATE runs SET chat=? WHERE id=?", arrayOf(chat, run.claimId))
    }

    fun link(run: Execution, chat: String) = transaction {
        if (run.shared && run.reply == null && run.lease?.id?.let(::trigger)?.chat == chat)
            db.execSQL("UPDATE jobs SET sharedChat=? WHERE id=? AND revision=?", arrayOf<Any>(chat, run.jobId, run.revision))
    }

    fun watchScratch(chain: String, args: JSONObject) = transaction { db.scoped("watch_values", "chain", chain, args) }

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

    fun sweepWatches() = transaction {
        val live = plans().mapNotNull { it.spec.chain }.toSet()
        rows("SELECT DISTINCT chain FROM watch_values") { getString(0) }
            .filterNot(live::contains)
            .forEach { db.delete("watch_values", "chain=?", arrayOf(it)) }
    }

    fun scratchInput(p: Plan) =
        JSONObject().apply { rows("SELECT k,value FROM watch_values WHERE chain=?", p.spec.chain!!) { put(getString(0), getString(1)) } }

    fun tick(p: Plan, result: JSONObject?, at: Long) = transaction {
        if (get(p.id) != p || !p.active || at < p.next) return@transaction
        val period = p.spec.everySeconds!! * 1000
        if (at >= p.deadline || result == null && p.failures >= 2) {
            attention(p.id, p.source, if (at >= p.deadline) "Wait expired" else "Watch failed three times")
            delete(p.id)
            sweepWatches()
            return@transaction
        }
        if (result == null) {
            save(p.copy(next = at + (period shl (p.failures + 1)), failures = p.failures + 1))
            return@transaction
        }
        val changes = result.getJSONArray("changes")
        require(changes.length() <= 128)
        repeat(changes.length()) {
            val delta = changes.getJSONObject(it)
            delta.only("key", "json")
            watchScratch(p.spec.chain!!, delta.put("action", if (delta.has("json")) "put" else "remove"))
        }
        if (result.get("triggered") as Boolean) {
            val value = result.text("value")
            require(value.toByteArray().size <= 8192 && ScratchStore.valid(value))
            db.execSQL(
                "INSERT INTO inbox(job,rev,firstId,ready,count,data) VALUES(?,?,?,?,1,?)",
                arrayOf<Any>(p.id, p.revision, newId(), at, value))
            save(p.copy(next = at, state = JobState.Ready, failures = 0))
        } else save(p.copy(next = p.next + (1 + (at - p.next) / period) * period, failures = 0))
    }
}
