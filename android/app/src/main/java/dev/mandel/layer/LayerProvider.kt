package dev.mandel.layer

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * How forked apps use the layer, via ContentResolver.call() on
 * content://dev.mandel.layer.provider. Only apps signed with the same key hold
 * the dev.mandel.layer.ACCESS permission. Methods (arg = "coll/id" or "coll"):
 *
 *   get     arg coll/id          → "json": record as JSON object, absent if none
 *   ids     arg coll             → "json": JSON array of record IDs
 *   list    arg coll             → "json": JSON object {id: record} for the collection
 *   set     arg coll/id, "json"  → write fields (JSON object); pushed ~5 s later
 *   delete  arg coll/id
 *   batch   extras "json"        → JSON array of {coll, id, fields} or {coll, id, delete: true},
 *                                   applied as one change (one segment, one push)
 *   sync    extras "timeoutMs"   → pull from woodear now, waiting at most
 *                                   timeoutMs (default 2500); "result" or "error"
 *   watch   extras "leaseMs", "syncNow"
 *                                → the caller is on screen: sync every 15 s until
 *                                   the lease (default 120000) lapses; renew on
 *                                   user activity. syncNow (default true) pulls at once.
 *   unwatch                      → the caller left the screen
 *   status                       → "json": {lastOkAt, lastAttemptAt, error}
 *   deleted arg coll             → "json": [{id, at, fields}] deleted records, newest first
 *
 * Changes: observe content://dev.mandel.layer.provider/<coll> with a
 * ContentObserver. It fires when another device's changes to <coll> arrive,
 * and when any app writes <coll> through this provider. The pseudo-collection
 * "_sync" is notified after every sync attempt (read "status" then). Apps never need to
 * schedule syncs themselves.
 */
class LayerProvider : ContentProvider() {
    private val pool = Executors.newSingleThreadExecutor()

    override fun onCreate(): Boolean {
        Layer.init(context!!)
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val out = Bundle()
        try {
            val node = Layer.node()
            when (method) {
                "get" -> {
                    val (coll, id) = split(arg)
                    node.get(coll, id).takeIf { it.isNotEmpty() }?.let { out.putString("json", it) }
                }
                "ids" -> out.putString("json", node.iDs(arg ?: error("collection required")))
                "list" -> {
                    val coll = arg ?: error("collection required")
                    val ids = org.json.JSONArray(node.iDs(coll))
                    val all = org.json.JSONObject()
                    for (i in 0 until ids.length()) {
                        val id = ids.getString(i)
                        node.get(coll, id).takeIf { it.isNotEmpty() }?.let { all.put(id, org.json.JSONObject(it)) }
                    }
                    out.putString("json", all.toString())
                }
                "set" -> {
                    val (coll, id) = split(arg)
                    node.set(coll, id, extras?.getString("json") ?: error("json required"))
                    node.flush()
                    Layer.onChange()
                    context!!.contentResolver.notifyChange(Layer.uriFor(coll), null)
                }
                "delete" -> {
                    val (coll, id) = split(arg)
                    node.delete(coll, id)
                    node.flush()
                    Layer.onChange()
                    context!!.contentResolver.notifyChange(Layer.uriFor(coll), null)
                }
                "batch" -> {
                    val writes = org.json.JSONArray(extras?.getString("json") ?: error("json required"))
                    val colls = mutableSetOf<String>()
                    for (i in 0 until writes.length()) {
                        val w = writes.getJSONObject(i)
                        val coll = w.getString("coll")
                        val id = w.getString("id")
                        require(coll.isNotEmpty() && '/' !in coll && id.isNotEmpty()) { "bad record $coll/$id" }
                        if (w.optBoolean("delete")) node.delete(coll, id)
                        else node.set(coll, id, w.getJSONObject("fields").toString())
                        colls += coll
                    }
                    node.flush()
                    Layer.onChange()
                    for (c in colls) context!!.contentResolver.notifyChange(Layer.uriFor(c), null)
                }
                "sync" -> {
                    val timeout = extras?.getLong("timeoutMs", 2500) ?: 2500
                    val f = pool.submit<Result<String>> { Layer.syncNow() }
                    val r = runCatching { f.get(timeout, TimeUnit.MILLISECONDS) }.getOrElse { Result.failure(it) }
                    r.onSuccess { out.putString("result", it) }.onFailure { out.putString("error", it.toString()) }
                }
                "watch" -> Layer.watch(extras?.getLong("leaseMs", 120_000) ?: 120_000, extras?.getBoolean("syncNow", true) ?: true)
                "unwatch" -> Layer.unwatch()
                "status" -> out.putString("json", Layer.syncStatus().toString())
                "deleted" -> out.putString("json", node.deleted(arg ?: error("collection required")))
                else -> out.putString("error", "unknown method $method")
            }
        } catch (e: Exception) {
            out.putString("error", e.toString())
        }
        return out
    }

    private fun split(arg: String?): Pair<String, String> {
        val a = arg ?: error("coll/id required")
        val i = a.indexOf('/')
        require(i > 0 && i < a.length - 1) { "expected coll/id, got $a" }
        return a.substring(0, i) to a.substring(i + 1)
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
