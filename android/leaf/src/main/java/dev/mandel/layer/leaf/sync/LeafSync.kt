package dev.mandel.layer.leaf.sync

import android.content.Context
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONObject

interface Gateway {
    fun page(collection: String, after: String?): LayerClient.ListPage
    fun deleted(collection: String): List<LayerClient.Removed>
    fun send(batch: List<LayerClient.Write>)
}

class Provider(app: Context) : Gateway {
    private val client = LayerClient(app)
    override fun page(collection: String, after: String?) = client.listPage(collection, after, 240 * 1024)
    override fun deleted(collection: String) = client.deleted(collection)
    override fun send(batch: List<LayerClient.Write>) = client.batch(batch)
    fun describe() {
        for (coll in collections) client.describe(coll, "Leaf", listOf(when (coll) {
            CATALOG -> "name"
            BOOK -> "title"
            else -> "label"
        }), if (coll == BOOK) listOf("author") else emptyList())
    }
}

private fun patch(row: Row): Fields = if (row.base == null || "_deleted" in row.base) row.fields
    else row.fields.filter { (key, value) -> row.base[key] != value }

// A tombstone is an observed state. Only an explicit local restore may supersede it.
internal fun reconcile(local: Row?, key: Key, remote: Fields, deleted: Boolean): Row {
    val base = if (deleted) mapOf("_deleted" to "1") else remote
    val revision = local?.revision ?: 0
    if (local == null || !local.dirty)
        return Row(key, remote, base, deleted, false, revision, 0)
    if (deleted) {
        if (!local.removed && local.base?.containsKey("_deleted") == true) return local
        return Row(key, remote.ifEmpty { local.fields }, base, true, false, revision, 0)
    }
    if (local.removed) return local.copy(base = base)
    val ours = patch(local).filterKeys { local.base != null || it !in remote }
    val merged = remote + ours
    return Row(key, merged, base, false, merged != remote, revision, if (merged == remote) 0 else local.eligible)
}

class TooLarge : Exception()

class Exchange(private val db: LeafDb, private val gateway: Gateway) {
    fun run(now: Long = System.currentTimeMillis(), active: () -> Boolean = { true }) {
        var oversized = false
        for (coll in collections) {
            if (!active()) return
            var after: String? = null
            val live = mutableMapOf<String, Fields>()
            do {
                val page = gateway.page(coll, after)
                for (id in page.records.keys()) {
                    val fields = page.records.getJSONObject(id).strings()
                    val required = when (coll) {
                        BOOK -> "added"
                        POSITION -> "state"
                        MEMBER -> "label"
                        MARK -> "anchor"
                        else -> "origin"
                    }
                    if (required in fields) live[id] = fields
                }
                val next = page.nextAfterId
                check(!page.hasMore || next != null && next > after.orEmpty())
                after = if (page.hasMore) next else null
            } while (after != null)
            val removed = gateway.deleted(coll).associate { it.id to it.fields.strings() }
            if (!active()) return
            val local = db.rows(coll, deleted = true).associateBy { it.key.id }
            val pending = mutableListOf<Pair<Row?, Row>>()
            for ((id, remote) in live + removed) {
                val old = local[id]
                val row = reconcile(old, Key(coll, id), remote, id in removed)
                if (row != old) pending.add(old to row)
            }
            for (chunk in pending.chunked(128)) db.write(collection = coll) {
                for ((old, row) in chunk) {
                    if (db.get(row.key) != old) continue
                    if (row.removed && old?.dirty == true && !old.removed) {
                        execSQL("INSERT OR REPLACE INTO draft VALUES(?,?,?)", arrayOf<Any?>(
                            coll, row.key.id, JSONObject(old.fields).toString()))
                    }
                    db.put(row)
                }
            }

            val batch = mutableListOf<LayerClient.Write>()
            val revisions = mutableListOf<Row>()
            var bytes = 0
            fun flush() {
                if (batch.isEmpty() || !active()) return
                gateway.send(batch)
                db.write(notify = false) {
                    for (sent in revisions) {
                        val current = db.get(sent.key) ?: continue
                        val base = if (sent.removed) mapOf("_deleted" to "1") else sent.fields
                        if (current == sent) db.put(sent.copy(base = base, dirty = false, eligible = 0))
                        else if (current.dirty) db.put(current.copy(base = base))
                    }
                }
                batch.clear()
                revisions.clear()
                bytes = 0
            }
            for (row in db.rows(coll, deleted = true, pending = true)) {
                if (!active()) return
                if (row.eligible > now) continue
                val fields = if (row.removed) null else JSONObject(patch(row))
                val length = (row.key.id.length + coll.length + 64) * 4 + fields.toString().toByteArray().size
                if (length > 240 * 1024) { oversized = true; continue }
                if (batch.size == 200 || bytes + length > 240 * 1024) flush()
                batch.add(LayerClient.Write(coll, row.key.id, fields))
                revisions.add(row)
                bytes += length
            }
            flush()
        }
        if (oversized) throw TooLarge()
    }
}

enum class Mode { Absent, Offer, Standalone, Connected }

class LeafSync(private val app: Context, private val db: LeafDb, private val scope: CoroutineScope) {
    private val prefs by lazy { app.getSharedPreferences("sync", Context.MODE_PRIVATE) }
    val mode = MutableStateFlow(Mode.Absent)
    val status = MutableStateFlow("")
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val provider = Provider(app)
    private val exchange = Exchange(db, provider)
    fun refresh() { requests.trySend(Unit) }
    fun resume() = scope.launch {
        mode.value = when {
            !LayerClient.isAvailable(app) -> Mode.Absent
            !prefs.contains("enabled") -> Mode.Offer
            prefs.getBoolean("enabled", false) -> Mode.Connected
            else -> Mode.Standalone
        }
        refresh()
    }
    fun enable(on: Boolean) {
        mode.value = if (on) Mode.Connected else Mode.Standalone
        scope.launch { prefs.edit().putBoolean("enabled", on).apply(); refresh() }
    }

    init {
        scope.launch {
            db.changes.collectLatest {
                delay(240)
                if (mode.value == Mode.Connected) refresh()
            }
        }
        scope.launch {
            var described = false
            var wake: Job? = null
            for (request in requests) {
                if (mode.value != Mode.Connected) continue
                try {
                    if (!LayerClient.isAvailable(app)) { mode.value = Mode.Absent; continue }
                    if (!described) { provider.describe(); described = true }
                    val now = System.currentTimeMillis()
                    exchange.run(now) { mode.value == Mode.Connected }
                    status.value = ""
                    wake?.cancel()
                    val next = db.readableDatabase.rawQuery(
                        "SELECT min(eligible) FROM record WHERE dirty=1 AND eligible>?", arrayOf(now.toString())
                    ).use { it.moveToFirst(); it.getLong(0) }
                    if (next > 0) wake = launch { delay(maxOf(50, next - System.currentTimeMillis())); refresh() }
                } catch (_: TooLarge) {
                    status.value = "Very large edits are local only. Export notes from Book details."
                } catch (_: Exception) {
                    status.value = "Layer unavailable. Changes saved here. Tap to retry."
                }
            }
        }
    }
}
