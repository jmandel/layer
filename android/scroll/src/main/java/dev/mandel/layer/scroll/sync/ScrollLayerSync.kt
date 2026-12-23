package dev.mandel.layer.scroll.sync

import android.content.Context
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.scroll.db.Bookmark
import dev.mandel.layer.scroll.db.ScrollRepository
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class LayerSyncMode { STANDALONE, AVAILABLE, CONNECTED }

internal interface LayerGateway {
    fun isAvailable(): Boolean
    fun page(collection: String, cursor: String?): LayerClient.ListPage
    fun set(collection: String, id: String, fields: JSONObject)
    fun request(collection: String)
}

private class Provider(private val context: Context) : LayerGateway {
    private val client = LayerClient(context)
    override fun isAvailable() = LayerClient.isAvailable(context)
    override fun page(collection: String, cursor: String?) = client.listPage(collection, cursor)
    override fun set(collection: String, id: String, fields: JSONObject) {
        require(collection == SAVED || collection == POSITION)
        client.set(collection, id, fields, lazy = collection == POSITION)
    }
    override fun request(collection: String) {
        require(collection == OLD_SAVED || collection == OLD_POSITION)
        client.requestAccess("$collection/", write = false, reason = "Import bookmarks and reading progress into Scroll")
    }
}

internal const val SAVED = "scroll.saved"
internal const val POSITION = "scroll.position"
internal const val OLD_SAVED = "reed.saved"
internal const val OLD_POSITION = "reed.position"

data class ImportStatus(
    val needsAccess: Set<String> = emptySet(),
    val unresolved: Int = 0,
    val imported: Int = 0,
)

class ScrollLayerSync internal constructor(
    private val repo: ScrollRepository,
    private val gateway: LayerGateway,
) {
    constructor(context: Context, repo: ScrollRepository) : this(repo, Provider(context.applicationContext))

    private val mutex = Mutex()
    private val _mode = MutableStateFlow(LayerSyncMode.STANDALONE)
    val mode = _mode.asStateFlow()
    private val _status = MutableStateFlow(ImportStatus())
    val status = _status.asStateFlow()

    suspend fun requestImport() = withContext(Dispatchers.IO) {
        for (collection in status.value.needsAccess) gateway.request(collection)
    }

    /** Cursor failures abort the scan. Already validated pages are safe to replay. */
    private fun scan(collection: String, accept: (JSONObject) -> Unit) {
        var cursor: String? = null
        do {
            val page = gateway.page(collection, cursor)
            val next = page.nextAfterId
            if (page.hasMore) {
                require(next != null && next > cursor.orEmpty() && page.records.has(next))
            }
            accept(page.records)
            cursor = next
        } while (page.hasMore)
    }

    private fun send(row: Bookmark) {
        val payload = SavedMerge.encode(row)
        require(payload.toString().toByteArray().size < LayerClient.DEFAULT_LIST_PAGE_BYTES)
        gateway.set(SAVED, SavedMerge.id(row.key), payload)
    }

    private fun syncPosition(legacy: Boolean) {
        val collection = if (legacy) OLD_POSITION else POSITION
        var remote = 0L
        scan(collection) { records ->
            if (records.has("caught_up")) {
                remote = SavedMerge.position(records.getJSONObject("caught_up"))
                repo.setCaughtUpMs(remote)
            }
        }
        if (legacy) return
        val high = repo.caughtUpMs.value // SQLite high-water mark doubles as a durable outbox.
        if (high > remote) {
            val field = repo.getMeta("position_field") ?: "device_${UUID.randomUUID()}".also {
                repo.setMeta("position_field", it)
            }
            gateway.set(POSITION, "caught_up", JSONObject().put("caughtUpMs", high).put(field, high))
        }
    }

    suspend fun pullFromLayer() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!gateway.isAvailable()) {
                _mode.value = LayerSyncMode.STANDALONE
                _status.value = ImportStatus()
                return@withLock
            }
            val denied = mutableSetOf<String>()
            var unresolved = 0
            var imported = 0
            val blocked = mutableSetOf<String>()
            fun attempt(collection: String, operation: () -> Unit): Boolean = try {
                operation()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (collection in listOf(OLD_SAVED, OLD_POSITION) && e.message.orEmpty().contains("access denied")) {
                    denied += collection
                } else unresolved++
                false
            }

            fun readSaved(legacy: Boolean) {
                scan(if (legacy) OLD_SAVED else SAVED) { page ->
                    val valid = mutableListOf<Bookmark>()
                    for (id in page.keys()) {
                        if (legacy && id in blocked) continue
                        try {
                            valid += SavedMerge.decode(id, page.getJSONObject(id), legacy)
                        } catch (_: Exception) {
                            blocked += id
                            unresolved++
                        }
                    }
                    val count = repo.archive.merge(valid, importing = legacy)
                    if (legacy) imported += count
                }
            }

            // Oversize or rejected saves must not block unrelated keys or clear their outbox rows.
            var writesOk = true
            for (row in repo.archive.pending().filter { it.legacyJson == null }) {
                if (!attempt(SAVED) {
                    send(row)
                    repo.archive.acknowledge(row)
                }) writesOk = false
            }
            val connected = attempt(SAVED) { readSaved(false) }
            if (connected) {
                attempt(OLD_SAVED) { readSaved(true) }
                val sent = mutableMapOf<String, Long>()
                for (row in repo.archive.pending()) {
                    val id = SavedMerge.id(row.key)
                    if (row.legacyJson != null && id !in blocked && attempt(SAVED) { send(row) }) sent[id] = row.revision
                }
                if (sent.isNotEmpty()) {
                    attempt(SAVED) {
                        scan(SAVED) { page ->
                            for (id in page.keys()) {
                                val revision = sent[id] ?: continue
                                val back = SavedMerge.decode(id, page.getJSONObject(id), false)
                                val row = repo.archive.find(back.key) ?: continue
                                if (revision == row.revision && (back.legacyJson == null ||
                                        (back.at == row.at && back.legacyJson == row.legacyJson))) {
                                    repo.archive.acknowledge(row)
                                    repo.archive.merge(listOf(back), false)
                                } else if (revision == row.revision) {
                                    continue
                                }
                                sent.remove(id)
                            }
                        }
                    }
                    unresolved += sent.size
                }
            }
            attempt(OLD_POSITION) { syncPosition(true) }
            val positionOk = attempt(POSITION) { syncPosition(false) }
            _mode.value = if (connected && positionOk && writesOk) LayerSyncMode.CONNECTED else LayerSyncMode.AVAILABLE
            _status.value = ImportStatus(denied, unresolved, imported)
        }
    }
}
