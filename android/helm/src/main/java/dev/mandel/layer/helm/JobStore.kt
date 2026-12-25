package dev.mandel.layer.helm

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File

internal enum class JobState { Active, Paused, Finished }
internal enum class ResultKind { Running, Success, Failed, Missed, Stopped }

internal data class Plan(
    val id: String, val source: String, val spec: JobSpec, val revision: Int, val state: JobState,
    val next: Long, val elapsed: Long = 0, val boot: Int = -1, val consumed: Long = Long.MIN_VALUE,
    val failures: Int = 0, val zone: String = "",
) {
    val active get() = state == JobState.Active
    val timed get() = spec.schedule !is Schedule.Interval
    fun slot(clock: ClockReading): String = when (spec.schedule) {
        is Schedule.Wall -> clock.date(next).toString()
        is Schedule.Once -> "once-$revision"
        is Schedule.Interval -> "period-$next"
    }

    fun armed(clock: ClockReading): Plan {
        val next = spec.schedule.next(clock, consumed)
        require(next > clock.now) { "That time has passed" }
        val delay = (spec.schedule as? Schedule.Once)?.delay ?: 0
        return copy(state = JobState.Active, next = next, elapsed = if (delay > 0) clock.elapsed + delay else 0,
            boot = clock.boot, zone = clock.zone.id, failures = 0)
    }

    fun adjusted(clock: ClockReading): Plan {
        if (!active) return this
        val wall = spec.schedule as? Schedule.Wall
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

internal data class Proposal(val token: String, val action: String, val plan: Plan)
internal data class Claim(val id: String, val plan: Plan, val at: Long)
internal data class Outcome(val kind: ResultKind, val text: String, val chat: String? = null, val notice: String? = null)
internal data class Record(val id: String, val job: String, val at: Long, val result: Outcome)
internal data class JobList(val plans: List<Plan> = emptyList(), val pending: List<Proposal> = emptyList(), val history: List<Record> = emptyList())

/** One app process, one connection. All callers off main. An approved revision never changes its work. */
internal class JobStore(file: File) : AutoCloseable {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null)
    init {
        db.execSQL("""CREATE TABLE IF NOT EXISTS jobs(
            id TEXT PRIMARY KEY, source TEXT, spec TEXT, revision INTEGER, state TEXT,
            due INTEGER, elapsed INTEGER, boot INTEGER, consumed INTEGER, failures INTEGER, zone TEXT)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS proposals(
            token TEXT PRIMARY KEY, action TEXT, id TEXT UNIQUE, source TEXT, spec TEXT, revision INTEGER)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS runs(
            id TEXT PRIMARY KEY, job TEXT, slot TEXT, at INTEGER, kind TEXT, output TEXT, chat TEXT,
            UNIQUE(job,slot))""")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS single_run ON runs(job) WHERE kind='Running'")
    }

    override fun close() = db.close()

    @Synchronized private fun <T> transaction(work: () -> T): T {
        db.beginTransaction()
        try { return work().also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    private fun <T> rows(sql: String, vararg args: String, read: Cursor.() -> T): List<T> =
        db.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(c.read()) } }

    private fun Cursor.plan() = Plan(getString(0), getString(1), JobSpec.parse(JSONObject(getString(2))), getInt(3),
        JobState.valueOf(getString(4)), getLong(5), getLong(6), getInt(7), getLong(8), getInt(9), getString(10))

    private fun save(p: Plan) = db.execSQL("INSERT OR REPLACE INTO jobs VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        arrayOf<Any>(p.id, p.source, p.spec.json, p.revision, p.state.name, p.next, p.elapsed, p.boot, p.consumed, p.failures, p.zone))

    fun get(id: String) = rows("SELECT * FROM jobs WHERE id=?", id) { plan() }.singleOrNull()
    fun plans() = rows("SELECT * FROM jobs ORDER BY due") { plan() }
    private fun proposals() = rows("SELECT * FROM proposals") {
        val existing = get(getString(2))
        Proposal(getString(0), getString(1), Plan(getString(2), getString(3), JobSpec.parse(JSONObject(getString(4))),
            getInt(5), JobState.Paused, 0, consumed = existing?.consumed ?: Long.MIN_VALUE))
    }
    private fun records(where: String = "") = rows("SELECT id, job, at, kind, output, chat FROM runs $where ORDER BY rowid DESC") {
        Record(getString(0), getString(1), getLong(2), Outcome(ResultKind.valueOf(getString(3)), getString(4), getString(5)))
    }
    @Synchronized fun snapshot() = JobList(plans(), proposals(), records())

    private fun pendingWait(source: String) = rows("SELECT * FROM jobs WHERE source=? AND state='Active'", source) { plan() }
        .firstOrNull { it.spec.waitHop > 0 }

    private fun delete(id: String) {
        db.execSQL("DELETE FROM jobs WHERE id=?", arrayOf(id))
        db.execSQL("DELETE FROM runs WHERE job=?", arrayOf(id))
        db.execSQL("DELETE FROM proposals WHERE id=?", arrayOf(id))
    }

    /** Register before committing so a failed alarm request leaves the previous wait intact. */
    fun replaceWait(source: String, spec: JobSpec, clock: ClockReading, arm: (Plan) -> Unit): Pair<Plan?, Plan> = transaction {
        require(spec.waitHop in 1..MAX_WAIT_HOPS && spec.chatId == source && spec.schedule is Schedule.Once)
        val previous = pendingWait(source)
        val plan = Plan(newId(), source, spec, 1, JobState.Active, 0).armed(clock)
        previous?.let { delete(it.id) }
        save(plan)
        arm(plan)
        previous to plan
    }

    fun cancelWait(source: String, expected: String? = null): Plan? = transaction {
        pendingWait(source)?.takeIf { expected == null || it.id == expected }?.also { delete(it.id) }
    }

    fun propose(source: String, action: String, id: String?, spec: JobSpec?, clock: ClockReading): Proposal = transaction {
        require(spec == null || spec.waitHop == 0) { "Use schedule.wait for a check-in" }
        val old = id?.let { get(it)?.takeIf { p -> p.source == source } ?: error("No such job in this chat") }
        when (action) {
            "pause" -> check(old?.active == true) { "Job isn't active" }
            "resume" -> check(old?.state == JobState.Paused) { "Job isn't paused" }
            "runNow" -> check(old != null && old.state != JobState.Finished) { "Job has finished" }
        }
        val plan = if (action == "add") {
            Plan(id ?: newId(), source, requireNotNull(spec), old?.revision ?: 0, JobState.Paused, 0,
                consumed = old?.consumed ?: Long.MIN_VALUE).armed(clock)
        } else requireNotNull(old)
        val proposal = Proposal(newId(), action, plan)
        db.execSQL("INSERT OR REPLACE INTO proposals VALUES(?,?,?,?,?,?)",
            arrayOf<Any>(proposal.token, action, plan.id, source, plan.spec.json, plan.revision))
        proposal
    }

    fun cancel(token: String) = db.execSQL("DELETE FROM proposals WHERE token=?", arrayOf(token))

    /** Only called from owner UI. A stale card cannot approve its replacement. */
    fun change(request: Proposal, clock: ClockReading): Plan? = transaction {
        if (request.token.isNotEmpty()) check(proposals().any { it.token == request.token && it.plan.id == request.plan.id &&
            it.plan.spec == request.plan.spec && it.action == request.action }) { "Proposal changed" }
        val p = request.plan
        val old = get(p.id)
        check((old?.revision ?: 0) == p.revision) { "Job changed" }
        if (old?.state == JobState.Finished) check(request.action in setOf("remove", "add")) { "Job has finished" }
        val rev = p.revision + 1
        val next = when (request.action) {
            "add" -> {
                check(!running(p.id)) { "Stop the running job first" }
                p.copy(revision = rev, consumed = old?.consumed ?: Long.MIN_VALUE).armed(clock)
            }
            "pause" -> {
                check(old != null && old.active) { "Job isn't active" }
                old.copy(state = JobState.Paused, revision = rev)
            }
            "resume" -> {
                check(old != null && old.state == JobState.Paused) { "Job isn't paused" }
                if (old.spec.waitHop > 0) check(pendingWait(old.source) == null) { "This chat already has a check-in" }
                old.copy(revision = rev).armed(clock)
            }
            "remove" -> {
                delete(p.id)
                null
            }
            "runNow" -> requireNotNull(old)
            else -> error("Unknown job operation")
        }
        db.execSQL("DELETE FROM proposals WHERE id=?", arrayOf(p.id))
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
        if (p.revision != revision || p.state == JobState.Finished) return@transaction null
        if (!manual && (!p.active || due != p.next || p.next > clock.now)) return@transaction null
        val busy = running(id)
        if (manual && busy) return@transaction null
        val schedule = p.spec.schedule
        val slot = if (manual && schedule !is Schedule.Once) "manual-${newId()}" else p.slot(clock)
        if (rows("SELECT 1 FROM runs WHERE job=? AND slot=?", id, slot) { true }.isNotEmpty()) return@transaction null
        val next = when {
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
        val late = !manual && p.timed && clock.now - due >= p.spec.lateMs
        val claim = Claim(newId(), p, clock.now)
        val reason = when {
            busy -> "A previous run was still working"
            late -> "Missed by ${(clock.now - due) / 1000} s"
            else -> ""
        }
        db.execSQL("INSERT INTO runs VALUES(?,?,?,?,?,?,NULL)", arrayOf<Any>(claim.id, id, slot, clock.now,
            if (reason.isEmpty()) "Running" else "Missed", reason))
        if (reason.isNotEmpty()) trim(id)
        claim.takeIf { reason.isEmpty() }
    }

    private fun trim(id: String) {
        db.execSQL("""DELETE FROM runs WHERE job=? AND kind!='Running' AND rowid NOT IN
            (SELECT rowid FROM runs WHERE job=? AND kind!='Running' ORDER BY rowid DESC LIMIT 30)""", arrayOf(id, id))
    }

    fun finish(id: String, outcome: Outcome): Plan? = transaction {
        val job = rows("SELECT job FROM runs WHERE id=? AND kind='Running'", id) { getString(0) }.singleOrNull() ?: return@transaction null
        val p = get(job) ?: return@transaction null
        db.execSQL("UPDATE runs SET kind=?,output=?,chat=? WHERE id=?", arrayOf(outcome.kind.name, outcome.text.take(14_000), outcome.chat, id))
        trim(job)
        val failures = when (outcome.kind) {
            ResultKind.Failed -> p.failures + 1
            ResultKind.Success -> 0
            else -> p.failures
        }
        val pause = failures >= 3 && p.active
        p.copy(failures = failures, state = if (pause) JobState.Paused else p.state,
            revision = if (pause) p.revision + 1 else p.revision).also(::save)
    }

    /** Once, when this process first opens the private store. */
    fun abandoned() = records("WHERE kind='Running'")
}
