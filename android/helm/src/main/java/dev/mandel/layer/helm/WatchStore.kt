package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.json.JSONTokener

/** As many as a tab buffers. */
private const val MAX_CDP_INPUTS = 1_000L
/** When to look again at a deadline that fell within a check, which takes 40 seconds at most. */
private const val CHECK_GRACE = 45_000L

internal data class WatchClaim(val row: WatchRecord, val token: String, val event: JSONObject, val input: String?)

internal class WatchStore(private val db: SQLiteDatabase, private val now: () -> Long) {
    fun create() {
        db.execSQL("""CREATE TABLE IF NOT EXISTS linux_tasks(
            id TEXT PRIMARY KEY,chat TEXT NOT NULL,data TEXT NOT NULL,active INTEGER NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS watches(
            id TEXT PRIMARY KEY, chat TEXT NOT NULL, spec TEXT NOT NULL, status TEXT NOT NULL,
            revision INTEGER DEFAULT 1, seq INTEGER DEFAULT 0, state TEXT NOT NULL,
            web INTEGER NOT NULL, privateData INTEGER NOT NULL, disabled TEXT NOT NULL, used TEXT NOT NULL,
            epoch INTEGER, expires INTEGER NOT NULL, due INTEGER, checked INTEGER, matched INTEGER,
            failures INTEGER DEFAULT 0, claim TEXT, dropped INTEGER DEFAULT 0, elapsed INTEGER, boot INTEGER,
            created INTEGER, deferred INTEGER DEFAULT 0, checks INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS watch_inputs(
            watch TEXT,event TEXT,observed INTEGER,data TEXT,PRIMARY KEY(watch,event))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS watch_events(
            watch TEXT,seq INTEGER,reason TEXT,data TEXT,observed INTEGER,delivery TEXT,admitted INTEGER DEFAULT 0,
            PRIMARY KEY(watch,seq))""")
        db.execSQL("CREATE TABLE IF NOT EXISTS watch_starts(watch TEXT,delivery TEXT PRIMARY KEY,at INTEGER)")
        db.execSQL("CREATE INDEX IF NOT EXISTS watch_due ON watches(status,due)")
        db.execSQL("CREATE INDEX IF NOT EXISTS watch_chat ON watches(chat)")
        db.execSQL("CREATE INDEX IF NOT EXISTS watch_pending ON watch_events(watch,delivery,observed)")
        db.execSQL("CREATE INDEX IF NOT EXISTS watch_rate ON watch_starts(watch,at)")
    }

    private fun <T> tx(block: () -> T): T {
        db.beginTransactionNonExclusive()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally { db.endTransaction() }
    }

    private fun sql(statement: String, vararg args: Any?) = db.execSQL(statement, args)
    private fun groups(raw: String) = raw.split(',').filter(String::isNotEmpty).map { Tools.Group.valueOf(it) }.toSet()

    private fun rows(where: String, vararg args: String) = db.all("""SELECT id,chat,spec,status,revision,seq,state,
        web,privateData,disabled,used,epoch,expires,due,checked,matched,failures,claim,dropped,
        (SELECT count(*) FROM watch_events WHERE watch=id AND admitted=0),
        (SELECT count(*) FROM watch_starts WHERE watch=id AND at>?),checks
        FROM watches WHERE $where ORDER BY created,rowid""", (now() - HOUR).toString(), *args) {
        fun long(i: Int) = if (isNull(i)) null else getLong(i)
        fun flag(i: Int) = when (getString(i)) {
            "1" -> true
            "0" -> false
            else -> error("Invalid watch privacy metadata")
        }
        WatchRecord(getString(0), getString(1), WatchSpec.decode(getString(2)), WatchStatus.valueOf(getString(3)),
            getLong(4), getLong(5), getString(6), flag(7), flag(8), groups(getString(9)), groups(getString(10)),
            long(11), getLong(12), long(13), long(14), long(15), getInt(16), getInt(19), getInt(20), !isNull(17), getInt(18), getInt(21))
    }

    fun get(id: String) = rows("id=?", id).singleOrNull()
    fun list() = rows("status!='Stopped' AND id NOT LIKE 'tasks-%'")

    fun pendingChats() = db.all("""SELECT DISTINCT chat FROM watches w WHERE status NOT IN ('Installing','Stopped')
        AND EXISTS(SELECT 1 FROM watch_events WHERE watch=w.id AND admitted=0)""") { getString(0) }

    // Task subscriptions have no sampling schedule. The host journal is their
    // only input. Keep the counter across process death and reset on owner input.
    fun taskOwnerTurn(chat: String) = sql("UPDATE watches SET checks=0,deferred=0 WHERE id=?", "tasks-$chat")

    fun tasks() = db.all("SELECT chat,data FROM linux_tasks ORDER BY rowid DESC") {
        LinuxTask.decode(getString(0), JSONObject(getString(1)))
    }

    fun beginTask(task: LinuxTask) = tx {
        checkTaskLimit(tasks(), task.chatId)
        val id = "tasks-${task.chatId}"
        val spec = WatchSpec("Linux task finished", WatchTrigger.TaskExit, repeat = true)
        sql("""INSERT OR IGNORE INTO watches(id,chat,spec,status,state,web,privateData,disabled,used,expires,created)
            VALUES(?,?,?,'Watching','{}',0,0,'','',?,?)""", id, task.chatId, spec.encode(), Long.MAX_VALUE, now())
        sql("INSERT INTO linux_tasks VALUES(?,?,?,1)", task.id, task.chatId, task.persist().toString())
    }

    fun confirmTask(task: LinuxTask) = sql("UPDATE linux_tasks SET data=? WHERE id=? AND active=1",
        task.persist().toString(), task.id)

    fun removeTask(id: String) = sql("DELETE FROM linux_tasks WHERE id=?", id)

    fun clearTasks(chat: String) = tx {
        delete("tasks-$chat")
        val ids = db.all("SELECT id FROM linux_tasks WHERE chat=? AND active=1", chat) { getString(0) }
        sql("DELETE FROM linux_tasks WHERE chat=?", chat)
        ids
    }

    fun finishTask(task: LinuxTask, result: JSONObject, stopped: Boolean = false) = tx {
        val row = get("tasks-${task.chatId}") ?: return@tx false
        val done = task.finished(result, now(), stopped)
        // Append in completion order so a long task is still recent even
        // when many shorter tasks have run since it started.
        sql("DELETE FROM linux_tasks WHERE id=? AND chat=? AND active=1", task.id, task.chatId)
        if (db.count("SELECT changes()") != 1L) return@tx false
        sql("INSERT INTO linux_tasks VALUES(?,?,?,0)", task.id, task.chatId, done.persist().toString())
        sql("""DELETE FROM linux_tasks WHERE id IN (SELECT id FROM linux_tasks WHERE chat=? AND active=0
            ORDER BY rowid DESC LIMIT -1 OFFSET 12)""", task.chatId)
        if (stopped) return@tx false
        // A batched wake must honor every contributing launch.
        val off = if (row.pending == 0) task.off else task.off + row.off
        val privateData = task.privateData || row.pending > 0 && row.privateData
        queue(row, "task", done.observation(result.optString("tail")), now())
        sql("UPDATE watches SET seq=seq+1,disabled=?,privateData=?,matched=? WHERE id=?",
            off.joinToString(","), if (privateData) 1 else 0, now(), row.id)
        true
    }

    fun install(chat: String, spec: WatchSpec, clock: ClockReading, off: Set<Tools.Group> = emptySet(), epoch: Long? = null) = tx {
        require(spec.on !is WatchTrigger.Screen && spec.on != WatchTrigger.TaskExit)
        val timer = spec.on as? WatchTrigger.Timer
        val phone = spec.on is WatchTrigger.Notification
        // Browser events keep Web on when they wake the chat. Private data would turn it off.
        val web = spec.on is WatchTrigger.Cdp
        val startsAt = spec.from?.takeIf { it > clock.now }
        require(spec.until == null || spec.until > clock.now) { "Watch window already ended" }
        val expires = timer?.due?.plus(300000) ?: spec.until
            ?: ((startsAt ?: clock.now) + (spec.timeoutSeconds?.times(1000L) ?: (24 * HOUR)))
        val id = "w-" + newId()
        sql("""INSERT INTO watches(id,chat,spec,status,state,web,privateData,disabled,used,epoch,expires,due,elapsed,boot,created)
            VALUES(?,?,?,'Installing',?,?,?,?,?,?,?,?,?,?,?)""", id, chat, spec.encode(), spec.initialState,
            if (web) 1 else 0, if (phone) 1 else 0, off.joinToString(","), if (phone) "PHONE" else if (web) "WEB" else "", epoch,
            expires,
            timer?.due ?: (startsAt ?: clock.now).takeIf { spec.on is WatchTrigger.Poll },
            timer?.delayMs?.let { clock.elapsed + it }, clock.boot, clock.now)
        get(id)!!
    }

    fun activate(id: String) = tx {
        val row = get(id) ?: return@tx false
        if (row.status != WatchStatus.Installing || row.checking) return@tx false
        val next = if (!row.spec.repeat && row.pending > 0) "Completed" else "Watching"
        sql("UPDATE watches SET status=? WHERE id=?", next, id)
        if (next == "Watching") expireIfSettled(id)
        true
    }

    fun adjust(clock: ClockReading) = tx {
        db.all("SELECT id,due,elapsed,boot FROM watches WHERE status='Watching' AND elapsed IS NOT NULL") {
            val next = if (getInt(3) == clock.boot) clock.now + getLong(2) - clock.elapsed else getLong(1)
            getString(0) to next
        }.forEach { (id, next) ->
            sql("UPDATE watches SET due=?,expires=?,elapsed=?,boot=? WHERE id=?", next, next + 300000,
                clock.elapsed + next - clock.now, clock.boot, id)
        }
    }

    fun claimCheck(id: String, kind: String = "timer", fast: Boolean = false): WatchClaim? = tx {
        val r = get(id) ?: return@tx null
        val at = now()
        if (r.spec.on == WatchTrigger.TaskExit || r.checking || !(r.active || kind == "start" && r.status == WatchStatus.Installing)) return@tx null
        if (r.spec.from != null && at < r.spec.from) return@tx null
        if (fast && r.failures == 0 && r.spec.on is WatchTrigger.Poll && r.lastChecked != null &&
            at < r.lastChecked + r.spec.on.seconds * 1000L) return@tx null
        if (r.spec.on is WatchTrigger.Timer && r.nextDue == null) return@tx null
        if (r.nextDue != null && at < r.nextDue && (r.failures > 0 || r.spec.on is WatchTrigger.Timer ||
                !fast && kind != "manual")) return@tx null
        val input = db.all("SELECT event,data FROM watch_inputs WHERE watch=? ORDER BY observed,rowid LIMIT 1", id) {
            getString(0) to JSONObject(getString(1))
        }.firstOrNull()
        val cdp = r.spec.on is WatchTrigger.Cdp
        if ((cdp || r.spec.on is WatchTrigger.Notification) && input == null) return@tx null
        // Only what came in before the deadline is let in, so it can still be judged after it.
        if (at >= r.expiresAt && input == null) return@tx null
        val token = newId()
        sql("UPDATE watches SET claim=? WHERE id=?", token, id)
        val source = if (cdp) "cdp" else "notification"
        WatchClaim(r, token, JSONObject().put("kind", if (input != null) source else kind)
            .put("now", at).put(source, input?.second), input?.first)
    }

    private fun valid(c: WatchClaim) = db.count("""SELECT count(*) FROM watches WHERE id=? AND claim=?
        AND revision=? AND seq=? AND status IN ('Watching','Installing')""", c.row.id, c.token,
        c.row.revision.toString(), c.row.sequence.toString()) == 1L

    // Reserve the source before crossing the native boundary. Even a thrown
    // predicate or a killed process cannot switch sources on the next check.
    fun authorize(c: WatchClaim, group: Tools.Group) = tx {
        check(valid(c))
        val r = requireNotNull(get(c.row.id))
        check(group !in r.off)
        val web = r.web || group == Tools.Group.WEB
        val privateData = r.privateData || group != Tools.Group.WEB
        sql("UPDATE watches SET web=?,privateData=?,used=? WHERE id=?",
            if (web) 1 else 0, if (privateData) 1 else 0, (r.used + group).joinToString(","), r.id)
    }

    fun release(c: WatchClaim) = sql("UPDATE watches SET claim=NULL WHERE id=? AND claim=?", c.row.id, c.token)

    private fun queue(r: WatchRecord, reason: String, value: String?, observed: Long) {
        if (db.count("SELECT count(*) FROM watch_events WHERE watch=? AND admitted=0", r.id) >= 64) {
            sql("DELETE FROM watch_events WHERE rowid=(SELECT rowid FROM watch_events WHERE watch=? AND delivery IS NULL ORDER BY seq LIMIT 1)", r.id)
            val full = db.count("SELECT changes()") == 0L
            sql("UPDATE watches SET dropped=dropped+1 WHERE id=?", r.id)
            if (full) return
        }
        sql("INSERT INTO watch_events(watch,seq,reason,data,observed) VALUES(?,?,?,?,?)", r.id, r.sequence, reason, value, observed)
    }

    fun commitCheck(c: WatchClaim, result: WatchEvaluation, disabled: Set<Tools.Group> = emptySet()) = tx {
        if (!valid(c)) return@tx false
        val r = requireNotNull(get(c.row.id))
        val at = now()
        val used = r.used + result.used
        if (used.any { it in disabled || it in r.off }) { stop(r.id); return@tx false }
        require(result.state.toByteArray().size <= 65536 && (result.observation?.toByteArray()?.size ?: 0) <= 4096)
        val web = result.web || r.web
        val privateData = result.privateData || r.privateData
        val match = result.observation != null
        val done = match && !r.spec.repeat
        val status = if (done && r.active) WatchStatus.Completed else r.status
        val next = (at + 900000).takeIf { !done && r.spec.on is WatchTrigger.Poll }
        sql("""UPDATE watches SET state=?,web=?,privateData=?,used=?,checked=?,matched=?,due=?,status=?,
            failures=0,checks=checks+1,seq=seq+1,claim=NULL,elapsed=NULL WHERE id=?""", result.state, if (web) 1 else 0,
            if (privateData) 1 else 0, used.joinToString(","), at, if (match) at else r.lastMatched, next, status.name, r.id)
        if (done) sql("DELETE FROM watch_inputs WHERE watch=?", r.id)
        else c.input?.let { sql("DELETE FROM watch_inputs WHERE watch=? AND event=?", r.id, it) }
        if (match) queue(r, "match", result.observation, c.event.optJSONObject("notification")?.optLong("observedAt", at) ?: at)
        if (!done) expireIfSettled(r.id)
        true
    }

    /** Past its deadline a watch ends here, unless something that came in before it still waits to be judged. */
    private fun expireIfSettled(id: String) {
        val r = get(id) ?: return
        if (!r.active || now() < r.expiresAt || r.checking ||
            db.count("SELECT count(*) FROM watch_inputs WHERE watch=?", id) > 0) return
        if (!r.spec.repeat) queue(r, "timeout", null, now())
        sql("UPDATE watches SET status='Expired',seq=seq+1,claim=NULL WHERE id=?", id)
    }

    fun recordFailure(c: WatchClaim, error: Exception) = tx {
        if (!valid(c)) return@tx
        val r = c.row
        val retry = error is TransientWatchFailure && r.failures < 2
        if (retry && c.input == null && r.active && now() >= r.expiresAt) {
            // There's no time left to look again. An event that came in time still gets its tries.
            release(c)
            expireIfSettled(r.id)
            return@tx
        }
        if (!retry) {
            queue(r, "error", watchError(error), now())
            sql("DELETE FROM watch_inputs WHERE watch=?", r.id)
        }
        sql("""UPDATE watches SET failures=failures+1,claim=NULL,elapsed=NULL,seq=seq+1,due=?,status=? WHERE id=?""",
            if (retry) now() + (if (r.failures == 0) 30000 else 120000) else null,
            if (retry) r.status.name else "Failed", r.id)
    }

    fun enqueueInput(event: JSONObject) = tx {
        val sub = event.getString("id")
        val r = get(sub.substringAfter('/').substringBefore('/')) ?: return@tx
        val at = event.getLong("observedAt")
        if (sub != r.subscription || r.epoch != event.getLong("epoch") || at <= now() - HOUR ||
            r.spec.on.notification?.packageName != event.getString("packageName") ||
            (r.spec.from != null && at < r.spec.from) || at >= r.expiresAt ||
            !(r.active || r.status == WatchStatus.Installing)) return@tx
        val key = event.getString("notificationKey")
        val hash = event.getString("contentHash")
        if (db.count("SELECT count(*) FROM seen WHERE job=? AND rev=? AND key=? AND hash=?", r.id,
                r.revision.toString(), key, hash) > 0) return@tx
        sql("INSERT INTO seen(job,rev,key,hash,at) VALUES(?,?,?,?,?)", r.id, r.revision, key, hash, now())
        sql("DELETE FROM seen WHERE rowid IN (SELECT rowid FROM seen WHERE job=? ORDER BY at DESC,rowid DESC LIMIT -1 OFFSET 512)", r.id)
        sql("INSERT OR IGNORE INTO watch_inputs VALUES(?,?,?,?)", r.id, event.getString("eventId"), at, event.toString())
    }

    /**
     * Wakes active notification watches after a real listener gap or queue overflow so the agent
     * can reconcile app state itself and decide whether the owner needs any explanation.
     */
    fun enqueueDeliveryNotice(pkg: String, kind: String, event: JSONObject): Int = tx {
        val at = event.optLong("observedAt").takeIf { it > 0L } ?: now()
        val reason = if (kind == "OVERFLOW") "notification_overflow" else "notification_reconnected"
        val targets = list().filter { r ->
            r.active && r.spec.on is WatchTrigger.Notification &&
                (pkg.isEmpty() || r.spec.on.notification?.packageName == pkg) &&
                (r.spec.from == null || at >= r.spec.from) && at < r.expiresAt
        }
        val payload = JSONObject()
            .put("event", reason)
            .put("packageName", pkg.ifEmpty { JSONObject.NULL })
            .apply {
                if (event.has("lost") && !event.isNull("lost")) put("lost", event.optInt("lost"))
                if (event.has("disconnectedMs") && !event.isNull("disconnectedMs")) put("disconnectedMs", event.optLong("disconnectedMs"))
            }
            .put(
                "guidance",
                "Notification delivery recovered after an interruption; active notifications were reconciled. Check current app state if needed, handle silently if everything looks normal, and only message the owner with a clear explanation if something needs their attention.",
            )
            .toString()
        for (r in targets) {
            queue(r, reason, payload, at)
            sql("UPDATE watches SET seq=seq+1 WHERE id=?", r.id)
        }
        targets.size
    }

    /** Queues browser events by number. False when more wait than can be judged. */
    fun enqueueCdp(id: String, events: List<Pair<Long, JSONObject>>, observed: Long): Boolean = tx {
        val r = get(id) ?: return@tx true
        if (observed >= r.expiresAt || !(r.active || r.status == WatchStatus.Installing)) return@tx true
        var room = MAX_CDP_INPUTS - db.count("SELECT count(*) FROM watch_inputs WHERE watch=?", id)
        for ((seq, event) in events) {
            if (room-- <= 0) return@tx false
            sql("INSERT OR IGNORE INTO watch_inputs(watch,event,observed,data) VALUES(?,?,?,?)", id, seq.toString(), observed, event.toString())
        }
        true
    }

    /** Ends an active watch with one wake, whatever still waits. A check under way has to finish first. */
    fun conclude(id: String, reason: String, value: String? = null): Boolean = tx {
        val r = get(id) ?: return@tx false
        if (!r.active || r.checking) return@tx false
        queue(r, reason, value, now())
        sql("UPDATE watches SET status=?,seq=seq+1,due=NULL WHERE id=?", if (reason == "error") "Failed" else "Completed", id)
        sql("DELETE FROM watch_inputs WHERE watch=?", id)
        true
    }

    fun claimDelivery(chat: String): WatchWake? = tx {
        val id = db.all("""SELECT w.id FROM watches w JOIN watch_events e ON e.watch=w.id
            WHERE chat=? AND status NOT IN ('Installing','Stopped') AND e.delivery IS NULL
            AND NOT EXISTS(SELECT 1 FROM watch_events WHERE watch=w.id AND delivery IS NOT NULL)
            AND CASE WHEN w.id LIKE 'tasks-%' THEN w.checks<12
                ELSE (SELECT count(*) FROM watch_starts WHERE watch=w.id AND at>?)<30 END
            ORDER BY e.observed,e.rowid LIMIT 1""", chat, (now() - HOUR).toString()) { getString(0) }.firstOrNull() ?: return@tx null
        val r = get(id)!!
        val events = db.all("SELECT seq,reason,data,observed FROM watch_events WHERE watch=? AND delivery IS NULL ORDER BY seq", id) {
            JSONObject().put("id", "$id/${getLong(0)}").put("reason", getString(1))
                .put("value", if (isNull(2)) JSONObject.NULL else JSONTokener(getString(2)).nextValue()).put("observedAt", getLong(3))
        }
        val wake = WatchWake(chat, id, r.spec.purpose, events.first().getString("reason"),
            deliveryId = "delivery/" + events.first().getString("id"), prompt = r.spec.prompt,
            repeat = r.spec.repeat, droppedCount = r.dropped, off = r.off, privateData = r.privateData, used = r.used,
            watchedTabId = (r.spec.on as? WatchTrigger.Cdp)?.tabId)
        for (event in events) {
            wake.observations.put(event)
            if (wake.json().toString().toByteArray().size > 16384) {
                wake.observations.remove(wake.observations.length() - 1)
                break
            }
            sql("UPDATE watch_events SET delivery=? WHERE watch=? AND seq=?", wake.deliveryId, id, event.getString("id").substringAfter('/'))
        }
        check(wake.observations.length() > 0)
        wake
    }

    fun admitDelivery(w: WatchWake) = tx {
        val r = get(w.id) ?: return@tx false
        val task = r.spec.on == WatchTrigger.TaskExit
        val limited = if (task) r.checks >= 12 else r.wakes >= 30
        if (limited) return@tx false
        if (r.off != w.off || r.status == WatchStatus.Stopped ||
            db.count("SELECT count(*) FROM watch_events WHERE watch=? AND delivery=? AND admitted=0", w.id, w.deliveryId) == 0L) return@tx false
        if (task) sql("UPDATE watches SET checks=checks+1 WHERE id=?", w.id)
        else sql("INSERT INTO watch_starts VALUES(?,?,?)", w.id, w.deliveryId, now())
        sql("UPDATE watch_events SET admitted=1 WHERE delivery=?", w.deliveryId)
        sql("UPDATE watches SET dropped=max(0,dropped-?),deferred=0 WHERE id=?", w.droppedCount, w.id)
        true
    }

    fun defer(w: WatchWake) = tx {
        sql("UPDATE watch_events SET delivery=NULL WHERE delivery=? AND admitted=0", w.deliveryId)
        sql("UPDATE watches SET deferred=? WHERE id=?", now() + 60000, w.id)
    }

    fun postpone(chat: String) = sql("""UPDATE watches SET deferred=?,
        due=CASE WHEN claim IS NOT NULL THEN ? ELSE due END WHERE chat=?""", now() + 60000, now() + 60000, chat)

    fun finishDelivery(w: WatchWake) = sql("DELETE FROM watch_events WHERE delivery=? AND admitted=1", w.deliveryId)

    fun stop(id: String) = tx {
        if (get(id)?.status == WatchStatus.Installing) return@tx delete(id)
        sql("UPDATE watches SET status='Stopped',revision=revision+1,claim=NULL,state='{}' WHERE id=?", id)
        sql("DELETE FROM watch_inputs WHERE watch=?", id)
        sql("DELETE FROM watch_events WHERE watch=? AND admitted=0", id)
    }

    fun expire() = tx {
        // A check under way, or an event from before the deadline, comes first. It ends the watch when it's done.
        rows("status='Watching' AND expires<=?", now().toString()).forEach { expireIfSettled(it.id) }
        sql("DELETE FROM watch_starts WHERE at<=?", now() - HOUR)
        // Keep renewable baselines and any in-flight admission until it finishes.
        rows("""status IN ('Stopped','Completed','Failed','Expired') AND
            NOT EXISTS(SELECT 1 FROM watch_events WHERE watch=id)""").filterNot {
            it.renewable
        }.forEach { delete(it.id) }
    }

    fun renew(id: String) = tx {
        val r = get(id) ?: return@tx
        if (r.renewable)
            sql("UPDATE watches SET status='Watching',revision=revision+1,expires=?,due=? WHERE id=?",
                now() + 24 * HOUR, now().takeIf { r.spec.on is WatchTrigger.Poll }, id)
    }

    private fun delete(id: String) {
        for (table in listOf("watch_inputs", "watch_events", "watch_starts")) sql("DELETE FROM $table WHERE watch=?", id)
        sql("DELETE FROM seen WHERE job=?", id)
        sql("DELETE FROM watches WHERE id=?", id)
    }

    fun deleteChat(chat: String) = tx {
        rows("chat=?", chat).forEach { delete(it.id) }
        sql("DELETE FROM linux_tasks WHERE chat=?", chat)
    }

    fun recover() = tx {
        rows("status='Installing'").forEach { delete(it.id) }
        val interrupted = db.all("SELECT DISTINCT chat FROM watches JOIN watch_events ON watch=id WHERE admitted=1") { getString(0) }
        db.execSQL("DELETE FROM watch_events WHERE admitted=1")
        db.execSQL("UPDATE watch_events SET delivery=NULL")
        db.execSQL("UPDATE watches SET claim=NULL,deferred=0")
        // The tab's events ended with the process. Without a check, one that got here is a match already.
        for (r in rows("status='Watching'").filter { it.spec.on is WatchTrigger.Cdp }) {
            val matched = if (r.spec.check != null) null else
                db.all("SELECT data FROM watch_inputs WHERE watch=? ORDER BY observed,rowid LIMIT 1", r.id) { getString(0) }.firstOrNull()
            conclude(r.id, if (matched == null) "unavailable" else "match", matched)
        }
        interrupted
    }

    fun nextDue(): Long? = db.all("""SELECT min(deadline) FROM (
        SELECT CASE WHEN claim IS NULL THEN expires ELSE max(expires,${now() + CHECK_GRACE}) END deadline
            FROM watches w WHERE status='Watching' AND id NOT LIKE 'tasks-%'
            AND (claim IS NOT NULL OR NOT EXISTS(SELECT 1 FROM watch_inputs WHERE watch=w.id))
        UNION ALL SELECT coalesce(due,0) FROM watches w WHERE status='Watching' AND claim IS NULL
            AND (due IS NOT NULL OR EXISTS(SELECT 1 FROM watch_inputs WHERE watch=w.id))
        UNION ALL SELECT max(deferred,coalesce((SELECT CASE WHEN count(*)>=30 THEN min(at)+$HOUR END FROM watch_starts WHERE watch=w.id AND at>?),0))
            FROM watches w WHERE status!='Installing' AND (id NOT LIKE 'tasks-%' OR checks<12)
            AND EXISTS(SELECT 1 FROM watch_events WHERE watch=w.id AND delivery IS NULL)
            AND NOT EXISTS(SELECT 1 FROM watch_events WHERE watch=w.id AND delivery IS NOT NULL)
        )""", (now() - HOUR).toString()) { if (isNull(0)) null else getLong(0) }.single()
}
