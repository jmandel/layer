package dev.mandel.layer.reed.sync

import android.content.Context
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.reed.db.ReedRepository
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.PostCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest

enum class LayerSyncMode {
    STANDALONE,
    AVAILABLE,
    CONNECTED,
}

internal interface LayerGateway {
    fun isAvailable(): Boolean
    fun list(coll: String): JSONObject
    fun listAllPaged(coll: String): JSONObject
    fun set(coll: String, id: String, fields: JSONObject, lazy: Boolean = false)
    fun delete(coll: String, id: String)
}

/**
 * Optional Layer companion sync (`UX_MANIFESTO.md` §11): when Layer is installed
 * and granted, syncs `reed.saved` and `reed.position`. Never blocks local UI or fails
 * visibly when Layer is absent or ungranted.
 */
class ReedLayerSync internal constructor(
    private val repo: ReedRepository,
    private val gateway: LayerGateway,
) {
    constructor(
        context: Context,
        repo: ReedRepository,
    ) : this(
        repo = repo,
        gateway = AndroidLayerGateway(context.applicationContext),
    )

    private val syncMutex = Mutex()

    private val _mode = MutableStateFlow(LayerSyncMode.STANDALONE)
    val mode: StateFlow<LayerSyncMode> = _mode.asStateFlow()

    suspend fun pullFromLayer() = withContext(Dispatchers.IO) {
        if (!gateway.isAvailable()) {
            _mode.value = LayerSyncMode.STANDALONE
            return@withContext
        }
        syncMutex.withLock {
            val ok = runCatching {
                // Push pending local bookmark saves & deletes BEFORE pulling remote state (R1).
                flushPendingSavedLocked()

                val savedObj = listSavedRecordsLocked()
                val parsed = parseSavedRecords(savedObj)
                repo.syncRemoteSaved(parsed)

                val posObj = gateway.list(COLL_POSITION)
                val remoteCaughtUp = posObj.optJSONObject("caught_up")?.optLong("caughtUpMs", 0L) ?: 0L
                if (remoteCaughtUp > repo.caughtUpMs.value) {
                    repo.setCaughtUpMs(remoteCaughtUp)
                }
            }
            _mode.value = if (ok.isSuccess) LayerSyncMode.CONNECTED else LayerSyncMode.AVAILABLE
        }
    }

    suspend fun pushSaved(post: Post, saved: Boolean, nowMs: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        if (_mode.value != LayerSyncMode.CONNECTED && !gateway.isAvailable()) return@withContext
        syncMutex.withLock {
            val res = runCatching {
                if (saved) {
                    pushSavedRecordLocked(post, nowMs)
                    repo.markSavedSynced(post.postKey, nowMs)
                } else {
                    gateway.delete(COLL_SAVED, shortHash(post.postKey))
                    repo.clearPendingSavedDelete(post.postKey, nowMs)
                }
            }
            if (res.isSuccess) _mode.value = LayerSyncMode.CONNECTED
        }
    }

    suspend fun pushCaughtUp(caughtUpMs: Long) = withContext(Dispatchers.IO) {
        if (caughtUpMs <= 0L) return@withContext
        if (_mode.value != LayerSyncMode.CONNECTED && !gateway.isAvailable()) return@withContext
        runCatching {
            gateway.set(
                COLL_POSITION,
                "caught_up",
                JSONObject().put("caughtUpMs", caughtUpMs),
                lazy = true,
            )
        }
    }

    private fun flushPendingSavedLocked() {
        for (entry in repo.pendingSavedPushes()) {
            pushSavedRecordLocked(entry.post, entry.savedAtMs)
            repo.markSavedSynced(entry.post.postKey, entry.savedAtMs)
        }
        for (del in repo.pendingSavedDeletes()) {
            gateway.delete(COLL_SAVED, shortHash(del.postKey))
            repo.clearPendingSavedDelete(del.postKey, del.deletedAtMs)
        }
    }

    /** R5: Uses byte-bounded paged listing so 500+ bookmarks stay well under Android's 1 MB Binder limit. */
    private fun listSavedRecordsLocked(): JSONObject = gateway.listAllPaged(COLL_SAVED)

    private fun parseSavedRecords(savedObj: JSONObject): List<Pair<Post, Long>> = buildList {
        val keys = savedObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val rec = savedObj.optJSONObject(key) ?: continue
            val raw = rec.optString("json")
            if (raw.isBlank()) continue
            val post = PostCodec.decode(raw) ?: continue
            val savedAt = rec.optLong("savedAtMs", 0L)
            add(post to savedAt)
        }
    }

    private fun pushSavedRecordLocked(post: Post, nowMs: Long) {
        val id = shortHash(post.postKey)
        gateway.set(
            COLL_SAVED,
            id,
            JSONObject()
                .put("postKey", post.postKey)
                .put("network", post.network.wire)
                .put("savedAtMs", nowMs)
                .put("json", PostCodec.encode(post)),
        )
    }

    private class AndroidLayerGateway(private val appCtx: Context) : LayerGateway {
        private val layer = LayerClient(appCtx)

        override fun isAvailable(): Boolean = LayerClient.isAvailable(appCtx)

        override fun list(coll: String): JSONObject = layer.list(coll)

        override fun listAllPaged(coll: String): JSONObject = layer.listAllPaged(coll)

        override fun set(coll: String, id: String, fields: JSONObject, lazy: Boolean) {
            layer.set(coll, id, fields, lazy = lazy)
        }

        override fun delete(coll: String, id: String) {
            layer.delete(coll, id)
        }
    }

    companion object {
        const val COLL_SAVED = "reed.saved"
        const val COLL_POSITION = "reed.position"

        fun shortHash(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
