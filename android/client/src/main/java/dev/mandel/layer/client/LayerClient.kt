package dev.mandel.layer.client

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

class LayerError(msg: String) : Exception(msg)

/**
 * The layer app's provider API (see LayerProvider in the layer app). Calls are
 * IPC and may block while the layer app starts, so make them off the main thread.
 */
class LayerClient(ctx: Context) {
    private val cr = ctx.applicationContext.contentResolver

    private fun call(method: String, arg: String?, extras: Bundle? = null): Bundle {
        val b = try {
            cr.call(PROVIDER, method, arg, extras)
        } catch (e: Exception) {
            throw LayerError("Layer app unavailable: ${e.message}")
        } ?: throw LayerError("Layer app unavailable")
        b.getString("error")?.let { throw LayerError(it) }
        return b
    }

    /** Every live record of a collection: {id: {field: value}}. */
    fun list(coll: String): JSONObject = JSONObject(call("list", coll).getString("json") ?: "{}")

    /** One sorted, byte-bounded page returned by [listPage]. */
    data class ListPage(
        val records: JSONObject,
        val nextAfterId: String?,
        val hasMore: Boolean,
    )

    /**
     * Fetch one deterministic, size-bounded page of live records in [coll] strictly after [afterId].
     * Keeps each Binder IPC well under Android's 1 MB transaction limit.
     */
    fun listPage(
        coll: String,
        afterId: String? = null,
        maxBytes: Int = DEFAULT_LIST_PAGE_BYTES,
    ): ListPage {
        val b = call(
            "list_page",
            coll,
            Bundle().apply {
                if (!afterId.isNullOrEmpty()) putString("afterId", afterId)
                putInt("maxBytes", maxBytes)
            },
        )
        val records = JSONObject(b.getString("json") ?: "{}")
        val hasMore = b.getBoolean("hasMore", false)
        val nextAfterId = b.getString("nextAfterId")?.takeIf { it.isNotEmpty() }
        return ListPage(
            records = records,
            nextAfterId = if (hasMore) nextAfterId else null,
            hasMore = hasMore,
        )
    }

    /**
     * Fetch every live record of [coll] across size-bounded Binder pages, merging them into one
     * `{id: {field: value}}` [JSONObject]. Falls back to legacy [list] on an older Layer app that
     * does not yet support `list_page`.
     */
    fun listAllPaged(coll: String, maxBytes: Int = DEFAULT_LIST_PAGE_BYTES): JSONObject {
        val all = JSONObject()
        var cursor: String? = null
        while (true) {
            val page = try {
                listPage(coll, afterId = cursor, maxBytes = maxBytes)
            } catch (e: LayerError) {
                if (cursor == null && e.message?.contains("unknown method") == true) {
                    return list(coll)
                }
                throw e
            }
            val keys = page.records.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                all.put(id, page.records.get(id))
            }
            val next = page.nextAfterId
            if (!page.hasMore || next == null || next == cursor) break
            cursor = next
        }
        return all
    }

    /**
     * Write fields of a record (others are left as they are).
     * When [lazy] is true, writes locally immediately without triggering an immediate radio sync.
     */
    fun set(coll: String, id: String, fields: JSONObject, lazy: Boolean = false) {
        call(
            "set",
            "$coll/$id",
            Bundle().apply {
                putString("json", fields.toString())
                if (lazy) putString("sync", "lazy")
            },
        )
    }

    fun delete(coll: String, id: String) {
        call("delete", "$coll/$id")
    }

    /** One write in a [batch]: set [fields] of a record, or delete it when [fields] is null. */
    data class Write(val coll: String, val id: String, val fields: JSONObject?)

    /**
     * Many writes as one change: one segment and one push per [BATCH_MAX] writes
     * instead of one per record. For bulk work (a first import, a whole queue).
     */
    fun batch(writes: List<Write>, lazy: Boolean = false) {
        for (chunk in writes.chunked(BATCH_MAX)) {
            val a = JSONArray()
            for (w in chunk) {
                val o = JSONObject().put("coll", w.coll).put("id", w.id)
                if (w.fields == null) o.put("delete", true) else o.put("fields", w.fields)
                a.put(o)
            }
            try {
                call(
                    "batch",
                    null,
                    Bundle().apply {
                        putString("json", a.toString())
                        if (lazy) putString("sync", "lazy")
                    },
                )
            } catch (e: LayerError) {
                // A layer app from before batch existed: one call per write.
                if (e.message?.contains("unknown method") != true) throw e
                for (w in chunk) if (w.fields == null) delete(w.coll, w.id) else set(w.coll, w.id, w.fields, lazy = lazy)
            }
        }
    }

    /** Deleted records with their last values, newest first, for undo / "recently deleted". */
    fun deleted(coll: String): List<Removed> {
        val a = JSONArray(call("deleted", coll).getString("json") ?: "[]")
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Removed(o.getString("id"), o.getJSONObject("at").getLong("w"), o.getJSONObject("fields"))
        }
    }

    /**
     * Describe a collection for the layer app's Trash: the app's name and which
     * fields name a record (first non-empty wins). Written only when it changed.
     */
    fun describe(coll: String, app: String, title: List<String>, subtitle: List<String>) {
        val want = JSONObject().put("app", app).put("title", JSONArray(title)).put("subtitle", JSONArray(subtitle))
        val have = call("get", "_meta.coll/$coll").getString("json")?.let(::JSONObject)
        if (have?.toString() != want.toString()) set("_meta.coll", coll, want, lazy = true)
    }

    data class Removed(val id: String, val deletedAt: Long, val fields: JSONObject)

    /** Restore a deleted record by writing its last values again. */
    fun restore(coll: String, r: Removed) = set(coll, r.id, r.fields)

    /** Sync with woodear now, waiting at most [timeoutMs]; throws [LayerError] if it fails. */
    fun syncNow(timeoutMs: Long = 5000) {
        call("sync", null, Bundle().apply { putLong("timeoutMs", timeoutMs) })
    }

    /**
     * Write a checkpoint now, so segments holding values an app just cleared
     * leave this phone at once (and peers once they adopt it). Returns the
     * number of segments folded. Throws [LayerError] ("unknown method") on a
     * layer app from before this existed.
     */
    fun compact(): Long = call("compact", null).getString("result")?.toLongOrNull() ?: 0

    /** When sync last worked, and the latest error if the last attempt failed. */
    fun status(): SyncStatus {
        val o = JSONObject(call("status", null).getString("json") ?: "{}")
        return SyncStatus(o.optLong("lastOkAt"), o.optLong("lastAttemptAt"), o.optString("error").takeIf { !o.isNull("error") && it.isNotEmpty() })
    }

    data class SyncStatus(val lastOkAt: Long, val lastAttemptAt: Long, val error: String?) {
        /** Worth telling the user: the latest attempt failed and nothing has worked for [quietMs]. */
        fun stale(now: Long, quietMs: Long = 30 * 60_000L) = error != null && now - lastOkAt > quietMs
    }

    internal fun watch(leaseMs: Long, syncNow: Boolean) {
        call("watch", null, Bundle().apply { putLong("leaseMs", leaseMs); putBoolean("syncNow", syncNow) })
    }

    internal fun unwatch() {
        call("unwatch", null)
    }

    /**
     * Ask the owner for access outside this app's namespaces (e.g. read another
     * app's collection, or only some of its fields). Nothing is granted until
     * the owner allows it in the layer app; open [accessIntent] to take them there.
     * [prefix] is "coll/" for one collection or "app." for all of an app's.
     */
    fun requestAccess(prefix: String, write: Boolean = false, fields: List<String> = emptyList(), reason: String = "") {
        call("request", null, Bundle().apply {
            putString("prefix", prefix); putBoolean("write", write)
            putString("fields", fields.joinToString(",")); putString("reason", reason)
        })
    }

    companion object {
        const val LAYER_PACKAGE = "dev.mandel.layer"

        /**
         * Fast PackageManager check for whether the Layer provider (`dev.mandel.layer`) is installed
         * on this device, without touching Binder IPC to Layer or waking its process.
         */
        fun isAvailable(ctx: Context): Boolean = runCatching {
            ctx.applicationContext.packageManager.resolveContentProvider(AUTHORITY, 0) != null
        }.getOrDefault(false)

        /** Opens the layer app's Trash, filtered to [colls]. Prefer [openTrash]. */
        fun trashIntent(colls: List<String>): android.content.Intent = android.content.Intent()
            .setClassName(LAYER_PACKAGE, "dev.mandel.layer.TrashActivity")
            .putExtra("colls", colls.joinToString(","))

        /**
         * Opens Trash filtered to [colls], sharing this app's identity (Android 14+)
         * so Trash can show what this app may read; without it Trash shows nothing.
         */
        fun openTrash(activity: android.app.Activity, colls: List<String>) {
            val opts = if (android.os.Build.VERSION.SDK_INT >= 34)
                android.app.ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle() else null
            activity.startActivity(trashIntent(colls), opts)
        }

        /** The layer app's "Apps with access" screen (pending requests, grants, log). */
        fun accessIntent(): android.content.Intent = android.content.Intent()
            .setClassName("dev.mandel.layer", "dev.mandel.layer.AccessActivity")

        /** Writes per batch call; keeps each IPC well under Binder's 1 MB limit. */
        const val BATCH_MAX = 200
        /** Default JSON byte budget per [listPage] IPC (well under Binder's 1 MB limit). */
        const val DEFAULT_LIST_PAGE_BYTES = 256 * 1024
        const val AUTHORITY = "dev.mandel.layer.provider"
        val PROVIDER: Uri = Uri.parse("content://$AUTHORITY")
        fun uri(coll: String): Uri = Uri.parse("content://$AUTHORITY/$coll")
    }
}
