package dev.mandel.layer.notifications

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class Grant(val pkg: String, val scope: String, val state: String, val epoch: Long, val reason: String, val signer: String)

internal fun ok() = JSONObject().put("ok", true)

internal fun errorReply(code: String) = JSONObject().put("ok", false).put("error", code)

/** Only the verified Helm principal can subscribe in v1. Broker serializes all access. */
internal class NotificationStore(file: File, private val now: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null)
    private var index = emptyMap<String, List<Subscription>>()
    private var createdAt = emptyMap<String, Long>()

    private fun <T> rows(sql: String, vararg args: String, read: Cursor.() -> T) =
        db.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(c.read()) } }

    private fun sql(query: String, vararg args: Any?) = db.execSQL(query, args)

    private fun <T> write(action: () -> T): T {
        db.beginTransactionNonExclusive()
        try {
            return action().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    init {
        db.enableWriteAheadLogging()
        check(db.version in 0..2)
        if (db.version == 0)
            write {
                db.execSQL(
                    "CREATE TABLE grants(client TEXT, signer TEXT, package TEXT, scope TEXT, state TEXT, epoch INTEGER, reason TEXT, changed INTEGER, PRIMARY KEY(client,package,scope))")
                db.execSQL("CREATE TABLE snapshots(client TEXT PRIMARY KEY, generation INTEGER, digest TEXT)")
                db.execSQL(
                    "CREATE TABLE subscriptions(client TEXT,id TEXT,package TEXT,epoch INTEGER, filter TEXT,expires INTEGER,created INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(client,id))")
                db.execSQL(
                    "CREATE TABLE events(seq INTEGER PRIMARY KEY,eventId TEXT UNIQUE,client TEXT, sub TEXT,kind TEXT,package TEXT,epoch INTEGER,observed INTEGER,expires INTEGER,payload TEXT)")
                db.execSQL("CREATE INDEX delivery ON events(client,seq)")
                db.execSQL(
                    "CREATE TABLE delivered(client TEXT,sub TEXT,keyHash TEXT,contentHash TEXT,at INTEGER,PRIMARY KEY(client,sub,keyHash,contentHash))")
                db.execSQL("CREATE TABLE audit(at INTEGER,client TEXT,package TEXT,scope TEXT,operation TEXT)")
                db.version = 2
            }
        else if (db.version == 1)
            write {
                db.execSQL("ALTER TABLE subscriptions ADD COLUMN created INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS delivered(client TEXT,sub TEXT,keyHash TEXT,contentHash TEXT,at INTEGER,PRIMARY KEY(client,sub,keyHash,contentHash))")
                db.version = 2
            }
        prune()
        rebuild()
    }

    override fun close() = db.close()

    fun grants() =
        rows("SELECT package,scope,state,epoch,reason,signer FROM grants WHERE client=?", CLIENT) {
            Grant(getString(0), getString(1), getString(2), getLong(3), getString(4).orEmpty(), getString(5))
        }

    fun grant(pkg: String, scope: String) = grants().firstOrNull { it.pkg == pkg && it.scope == scope }

    fun audit() =
        rows("SELECT at,package,scope,operation FROM audit WHERE client=? ORDER BY rowid DESC LIMIT 100", CLIENT) {
            JSONObject().put("at", getLong(0)).put("package", getString(1)).put("scope", getString(2)).put("operation", getString(3))
        }

    /** Auto-allows verified same-signature Helm unless the owner explicitly denied [pkg]. Preserves existing epochs. */
    fun ensureAllowed(pkg: String, scope: String, signer: String, reason: String = ""): Grant {
        require(sourceAllowed(pkg) && scope in setOf("MATCH", "RECENT") && reason.length <= 240)
        val old = grant(pkg, scope)
        if (old != null && old.state == "DENIED" && old.signer == signer) return old
        if (old != null && old.state == "ALLOWED" && old.signer == signer) return old
        val g = Grant(pkg, scope, "ALLOWED", maxOf(1L, (old?.epoch ?: 0L) + 1L), reason, signer)
        write {
            prune()
            sql(
                "INSERT OR REPLACE INTO grants(client,signer,package,scope,state,epoch,reason,changed) VALUES(?,?,?,?,?,?,?,?)",
                CLIENT, signer, pkg, scope, "ALLOWED", g.epoch, reason, now())
            sql("UPDATE snapshots SET digest=NULL WHERE client=?", CLIENT)
        }
        rebuild()
        return g
    }

    fun change(pkg: String, scope: String, state: String, signer: String, reason: String = ""): Grant {
        require(sourceAllowed(pkg) && scope in setOf("MATCH", "RECENT") && reason.length <= 240)
        val old = grant(pkg, scope)
        if (state == "PENDING" && old != null && old.state in setOf("ALLOWED", "PENDING")) return old
        if (state == "ALLOWED") require(old?.state in setOf("PENDING", "DENIED") && old?.signer == signer)
        if (state == "DENIED") require(old?.state in setOf("PENDING", "ALLOWED") && old?.signer == signer)
        val g = Grant(pkg, scope, state, (old?.epoch ?: 0) + 1, reason, signer)
        write {
            prune()
            sql(
                "INSERT OR REPLACE INTO grants(client,signer,package,scope,state,epoch,reason,changed) VALUES(?,?,?,?,?,?,?,?)",
                CLIENT,
                signer,
                pkg,
                scope,
                state,
                g.epoch,
                reason,
                now())
            sql("UPDATE snapshots SET digest=NULL WHERE client=?", CLIENT)
            if (old?.state == "ALLOWED") {
                if (scope == "MATCH") {
                    sql("DELETE FROM events WHERE client=? AND package=? AND kind='MATCH'", CLIENT, pkg)
                    sql("DELETE FROM subscriptions WHERE client=? AND package=?", CLIENT, pkg)
                }
                control("REVOKED", pkg, g.epoch)
            }
            sql("INSERT INTO audit(at,client,package,scope,operation) VALUES(?,?,?,?,?)", now(), CLIENT, pkg, scope, state)
            sql(
                "DELETE FROM audit WHERE client=? AND rowid NOT IN (SELECT rowid FROM audit WHERE client=? ORDER BY rowid DESC LIMIT 100)",
                CLIENT,
                CLIENT)
        }
        rebuild()
        return g
    }

    private fun rebuild() {
        val byPkg = grants().filter { it.scope == "MATCH" }.associateBy { it.pkg }
        val active =
            rows("SELECT filter,created FROM subscriptions WHERE client=? AND expires>?", CLIENT, now().toString()) {
                    Subscription(JSONObject(getString(0))) to getLong(1)
                }
                .filter { (sub, _) ->
                    val g = byPkg[sub.pkg]
                    g == null || (g.state != "DENIED" && (g.state != "ALLOWED" || g.epoch == sub.epoch))
                }
        createdAt = active.associate { (sub, created) -> sub.id to created }
        index = active.map { it.first }.groupBy { it.pkg }
    }

    fun replace(generation: Long, raw: String, system: String): JSONObject {
        if (raw.toByteArray().size > MAX) return errorReply("TOO_LARGE")
        val a = JSONArray(raw)
        require(generation >= 0 && a.length() <= 64)
        val desired = List(a.length()) { Subscription(a.getJSONObject(it)) }.sortedBy { it.id }
        require(desired.distinctBy { it.id }.size == desired.size)
        val digest = sha(desired.joinToString("\n") { it.canonical })
        val last = rows("SELECT generation,digest FROM snapshots WHERE client=?", CLIENT) { getLong(0) to getString(1) }.singleOrNull()
        if (last != null && (generation < last.first || generation == last.first && digest != last.second))
            return errorReply("STALE").put("generation", last.first)
        val current = index.values.flatten().associateBy { it.id }
        require(desired.all { current[it.id]?.canonicalWithoutExpiry?.equals(it.canonicalWithoutExpiry) != false })
        val blocked = JSONArray()
        val keep =
            desired.filter { sub ->
                val grant = grant(sub.pkg, "MATCH")
                val why =
                    when {
                        system == "OFF" -> "OFF"
                        grant?.state == "DENIED" -> "DENIED"
                        grant?.state == "ALLOWED" && grant.epoch != sub.epoch -> "DENIED"
                        sub.expires <= now() -> "STALE"
                        else -> null
                    }
                if (why != null) blocked.put(JSONObject().put("id", sub.id).put("error", why))
                why == null
            }
        write {
            prune()
            val at = now()
            val priorCreated = rows("SELECT id,created FROM subscriptions WHERE client=?", CLIENT) { getString(0) to getLong(1) }.toMap()
            sql("DELETE FROM subscriptions WHERE client=?", CLIENT)
            for (sub in keep) sql(
                "INSERT INTO subscriptions(client,id,package,epoch,filter,expires,created) VALUES(?,?,?,?,?,?,?)",
                CLIENT,
                sub.id,
                sub.pkg,
                sub.epoch,
                sub.canonical,
                sub.expires,
                priorCreated[sub.id] ?: at)
            sql(
                "DELETE FROM events WHERE client=? AND kind='MATCH' AND sub NOT IN (SELECT id FROM subscriptions WHERE client=?)",
                CLIENT,
                CLIENT)
            sql(
                "DELETE FROM delivered WHERE client=? AND sub NOT IN (SELECT id FROM subscriptions WHERE client=?)",
                CLIENT,
                CLIENT)
            sql("INSERT OR REPLACE INTO snapshots(client,generation,digest) VALUES(?,?,?)", CLIENT, generation, digest)
        }
        rebuild()
        return ok().put("generation", generation).put("blocked", blocked)
    }

    private fun prune() {
        val at = now()
        sql("DELETE FROM events WHERE expires<=?", at)
        sql("DELETE FROM subscriptions WHERE expires<=?", at)
        sql("DELETE FROM delivered WHERE at<=?", at - 7L * 86_400_000L)
    }

    fun interested(pkg: String) = index[pkg]?.any { it.expires > now() } == true

    fun matches(p: Post) = index[p.pkg].orEmpty().filter { it.matches(p, now()) }

    private fun alreadyDelivered(subId: String, p: Post): Boolean =
        rows(
                "SELECT 1 FROM delivered WHERE client=? AND sub=? AND keyHash=? AND contentHash=? LIMIT 1",
                CLIENT,
                subId,
                p.keyHash,
                p.hash) { true }
            .isNotEmpty()

    private fun enforceQueueBound() {
        val lost =
            rows("SELECT seq FROM events WHERE client=? AND kind='MATCH' ORDER BY seq DESC LIMIT -1 OFFSET 256", CLIENT) { getLong(0) }
        if (lost.isNotEmpty()) {
            sql("DELETE FROM events WHERE client=? AND kind='MATCH' AND seq<=?", CLIENT, lost.first())
            control("OVERFLOW", "", 0, lost.size)
        }
    }

    fun post(p: Post): Boolean {
        val matches = matches(p)
        if (matches.isEmpty()) return false
        write {
            prune()
            val at = now()
            for (sub in matches) {
                val data = p.json(at).put("id", sub.id)
                insert("MATCH", p.pkg, sub.epoch, sub.id, minOf(at + 3600000, sub.expires), data)
                sql(
                    "INSERT OR REPLACE INTO delivered(client,sub,keyHash,contentHash,at) VALUES(?,?,?,?,?)",
                    CLIENT,
                    sub.id,
                    p.keyHash,
                    p.hash,
                    at)
            }
            enforceQueueBound()
        }
        return true
    }

    /**
     * Delivers any matching currently-active notifications that have not already been delivered
     * and were posted at or after each subscription's creation time (with 5 s clock-skew grace).
     */
    fun reconcile(active: List<Post>): Boolean {
        if (active.isEmpty()) return false
        var enqueued = false
        write {
            prune()
            val at = now()
            for (p in active) {
                for (sub in matches(p)) {
                    val created = createdAt[sub.id] ?: 0L
                    if (created > 0L && p.posted > 0L && p.posted < created - 5_000L) continue
                    if (alreadyDelivered(sub.id, p)) continue
                    val data = p.json(at).put("id", sub.id)
                    insert("MATCH", p.pkg, sub.epoch, sub.id, minOf(at + 3600000, sub.expires), data)
                    sql(
                        "INSERT OR REPLACE INTO delivered(client,sub,keyHash,contentHash,at) VALUES(?,?,?,?,?)",
                        CLIENT,
                        sub.id,
                        p.keyHash,
                        p.hash,
                        at)
                    enqueued = true
                }
            }
            if (enqueued) enforceQueueBound()
        }
        return enqueued
    }

    fun gap(disconnectedMs: Long = 0L) = write {
        val meta = if (disconnectedMs > 0L) JSONObject().put("disconnectedMs", disconnectedMs) else null
        index.values.forEach { list -> list.firstOrNull()?.let { control("GAP", it.pkg, it.epoch, data = meta) } }
    }

    private fun control(kind: String, pkg: String, epoch: Long, lost: Int = 0, data: JSONObject? = null) {
        val old =
            rows("SELECT payload FROM events WHERE client=? AND kind=? AND package=? AND expires>?", CLIENT, kind, pkg, now().toString()) {
                    getString(0)?.toIntOrNull() ?: 0
                }
                .sum()
        sql("DELETE FROM events WHERE client=? AND kind=? AND package=?", CLIENT, kind, pkg)
        insert(kind, pkg, epoch, null, now() + 86400000, data, (lost + old).takeIf { it > 0 })
    }

    private fun insert(kind: String, pkg: String, epoch: Long, sub: String?, expires: Long, data: JSONObject?, lost: Int? = null) {
        sql(
            "INSERT INTO events(eventId,client,sub,kind,package,epoch,observed,expires,payload) VALUES(?,?,?,?,?,?,?,?,?)",
            UUID.randomUUID().toString(),
            CLIENT,
            sub,
            kind,
            pkg,
            epoch,
            now(),
            expires,
            data?.toString() ?: lost?.toString())
    }

    fun pending(): Boolean {
        prune()
        return rows("SELECT 1 FROM events WHERE client=? LIMIT 1", CLIENT) { true }.isNotEmpty()
    }

    fun drain(limit: Int): JSONObject {
        require(limit in 1..32)
        prune()
        val events =
            rows(
                "SELECT eventId,kind,package,epoch,observed,payload FROM events WHERE client=? ORDER BY seq LIMIT ?",
                CLIENT,
                (limit + 1).toString()) {
                    val rawPayload = getString(5)
                    val o = when {
                        getString(1) == "MATCH" -> JSONObject(rawPayload)
                        rawPayload != null && rawPayload.startsWith("{") -> JSONObject(rawPayload)
                        else -> JSONObject().put("lost", rawPayload?.toIntOrNull())
                    }
                    o.put("eventId", getString(0))
                        .put("kind", getString(1))
                        .put("packageName", getString(2).ifBlank { null })
                        .put("epoch", getLong(3))
                        .put("observedAt", getLong(4))
                }
        return batch(events, limit, "events", "more")
    }

    fun recent(pkg: String, limit: Int, active: () -> List<Post>): JSONObject {
        require(limit in 1..20 && sourceAllowed(pkg))
        if (grant(pkg, "RECENT")?.state == "DENIED") return errorReply("DENIED")
        return batch(
            active().filter { it.pkg == pkg }.sortedByDescending { it.posted }.take(limit + 1).map { it.json(now()) },
            limit,
            "items",
            "truncated")
    }

    private fun batch(items: List<JSONObject>, limit: Int, key: String, more: String): JSONObject {
        val array = JSONArray()
        val reply = ok().put(key, array).put(more, false)
        var size = reply.toString().toByteArray().size
        for (item in items.take(limit)) {
            size += item.toString().toByteArray().size + 1
            if (size > MAX) break
            array.put(item)
        }
        return reply.put(more, array.length() < items.size)
    }

    fun ack(raw: String): JSONObject {
        if (raw.toByteArray().size > MAX) return errorReply("TOO_LARGE")
        val a = JSONArray(raw)
        require(a.length() <= 32)
        write {
            prune()
            repeat(a.length()) { sql("DELETE FROM events WHERE client=? AND eventId=?", CLIENT, a.get(it) as String) }
        }
        return ok()
    }
}
