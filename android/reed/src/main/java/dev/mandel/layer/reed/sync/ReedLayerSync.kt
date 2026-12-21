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
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest

enum class LayerSyncMode {
    STANDALONE,
    AVAILABLE,
    CONNECTED,
}

/**
 * Optional Layer companion sync (`UX_MANIFESTO.md` §11): when Layer is installed
 * and granted, syncs `reed.saved` and `reed.position`. Never blocks local UI or fails
 * visibly when Layer is absent or ungranted.
 */
class ReedLayerSync(
    context: Context,
    private val repo: ReedRepository,
) {
    private val appCtx = context.applicationContext
    private val layer = LayerClient(appCtx)

    private val _mode = MutableStateFlow(LayerSyncMode.STANDALONE)
    val mode: StateFlow<LayerSyncMode> = _mode.asStateFlow()

    suspend fun pullFromLayer() = withContext(Dispatchers.IO) {
        if (!LayerClient.isAvailable(appCtx)) {
            _mode.value = LayerSyncMode.STANDALONE
            return@withContext
        }
        val ok = runCatching {
            val savedObj = layer.list(COLL_SAVED)
            val parsed = buildList {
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
            // Only reconcile deletions once we've confirmed a live Layer grant; if local has
            // unsynced bookmarks from standalone mode and remote is empty, push them instead.
            if (parsed.isEmpty() && repo.saved.value.isNotEmpty()) {
                for (p in repo.saved.value) {
                    pushSavedLocked(p, true, System.currentTimeMillis())
                }
            } else {
                repo.syncRemoteSaved(parsed)
            }

            val posObj = layer.list(COLL_POSITION)
            val remoteCaughtUp = posObj.optJSONObject("caught_up")?.optLong("caughtUpMs", 0L) ?: 0L
            if (remoteCaughtUp > repo.caughtUpMs.value) {
                repo.setCaughtUpMs(remoteCaughtUp)
            }
        }
        _mode.value = if (ok.isSuccess) LayerSyncMode.CONNECTED else LayerSyncMode.AVAILABLE
    }

    suspend fun pushSaved(post: Post, saved: Boolean, nowMs: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        if (_mode.value != LayerSyncMode.CONNECTED && !LayerClient.isAvailable(appCtx)) return@withContext
        val res = runCatching { pushSavedLocked(post, saved, nowMs) }
        if (res.isSuccess) _mode.value = LayerSyncMode.CONNECTED
    }

    suspend fun pushCaughtUp(caughtUpMs: Long) = withContext(Dispatchers.IO) {
        if (caughtUpMs <= 0L) return@withContext
        if (_mode.value != LayerSyncMode.CONNECTED && !LayerClient.isAvailable(appCtx)) return@withContext
        runCatching {
            layer.set(
                COLL_POSITION,
                "caught_up",
                JSONObject().put("caughtUpMs", caughtUpMs),
                lazy = true,
            )
        }
    }

    private fun pushSavedLocked(post: Post, saved: Boolean, nowMs: Long) {
        val id = shortHash(post.postKey)
        if (saved) {
            layer.set(
                COLL_SAVED,
                id,
                JSONObject()
                    .put("postKey", post.postKey)
                    .put("network", post.network.wire)
                    .put("savedAtMs", nowMs)
                    .put("json", PostCodec.encode(post)),
            )
        } else {
            layer.delete(COLL_SAVED, id)
        }
    }

    companion object {
        private const val COLL_SAVED = "reed.saved"
        private const val COLL_POSITION = "reed.position"

        fun shortHash(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
