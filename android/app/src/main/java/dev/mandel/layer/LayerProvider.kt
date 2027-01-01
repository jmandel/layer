package dev.mandel.layer
import dev.mandel.layer.appapi.appApiCall
import dev.mandel.layer.notifications.Broker
import dev.mandel.layer.notifications.verifyCaller

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import dev.mandel.layer.client.feedback.LayerFeedback
import dev.mandel.layer.feedback.FeedbackStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * How forked apps use the layer, via ContentResolver.call() on
 * content://dev.mandel.layer.provider. Only apps signed with the same key hold
 * the dev.mandel.layer.ACCESS permission. Methods (arg = "coll/id" or "coll"):
 *
 *   get       arg coll/id          → "json": record as JSON object, absent if none
 *   ids       arg coll             → "json": JSON array of record IDs
 *   list      arg coll             → "json": JSON object {id: record} for the collection
 *   list_page arg coll, extras "afterId" (optional), "maxBytes" (optional, default 256 KiB)
 *                                  → "json": JSON object {id: record} sorted by id,
 *                                     "hasMore": boolean, "nextAfterId": last id when hasMore
 *   set       arg coll/id, "json"  → write fields (JSON object); pushed ~5 s later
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
 *   compact                      → write a checkpoint now ("result": segments folded): old
 *                                   segments leave this phone at once and peers once they
 *                                   adopt it (after an app cleared secrets, e.g. Codes' migration)
 *   request extras "prefix", "write", "fields", "reason"
 *                                → ask the owner for access outside the caller's namespaces;
 *                                   the layer app shows "Allow <app> to read <prefix>?"
 *
 * Access (core/access): every call is checked against this phone's policy,
 * with the calling package as principal. An app owns the prefixes it declares
 * in its manifest (meta-data dev.mandel.layer.namespaces) plus what the owner
 * granted it. Reads outside that fail, listings are filtered, field-scoped
 * grants return only their fields. Observers aren't filtered: a change
 * notification carries only the collection name.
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
        // Verified by the platform (AppOps) to belong to the calling uid.
        val who = callingPackage ?: return out.apply { putString("error", "access denied: unknown caller") }
        if (method.startsWith("app_api_")) return context!!.appApiCall(who, method, extras ?: Bundle.EMPTY)
        if (method == LayerFeedback.PROVIDER_METHOD_FEEDBACK_ENABLED) {
            out.putBoolean(LayerFeedback.BUNDLE_KEY_ENABLED, FeedbackStore.isShakeEnabled(context!!))
            return out
        }
        if (method == "notificationStatus" || method == "requestNotificationAccess") {
            context!!.verifyCaller()
            return out.apply {
                runCatching { Broker.of(context!!).call {
                    status(requireNotNull(arg),requireNotNull(extras?.getString("scope")),extras?.getString("reason").orEmpty(),method == "requestNotificationAccess")
                } }.onSuccess { putString("json",it) }.onFailure { putString("error","INVALID") }
            }
        }
        if (method.startsWith("personal_")) {
            context!!.verifyCaller()
            return handlePersonalRead(method, arg, extras ?: Bundle.EMPTY)
        }
        val acl = Layer.access
        try {
            Layer.declareFrom(who)
            val node = Layer.node()
            when (method) {
                "get" -> {
                    val (coll, id) = split(arg)
                    acl.checkRead(who, coll, id)
                    node.get(coll, id).takeIf { it.isNotEmpty() }
                        ?.let { acl.filterRecord(who, coll, id, it) }?.takeIf { it.isNotEmpty() }
                        ?.let { out.putString("json", it) }
                    acl.record(who, coll, "read", 1, false)
                }
                "ids" -> {
                    val coll = visible(who, arg)
                    val ids = acl.filterIDs(who, coll, node.iDs(coll))
                    out.putString("json", ids)
                    acl.record(who, coll, "read", org.json.JSONArray(ids).length().toLong(), false)
                }
                "list" -> {
                    val coll = visible(who, arg)
                    val ids = org.json.JSONArray(acl.filterIDs(who, coll, node.iDs(coll)))
                    val all = org.json.JSONObject()
                    for (i in 0 until ids.length()) {
                        val id = ids.getString(i)
                        node.get(coll, id).takeIf { it.isNotEmpty() }
                            ?.let { acl.filterRecord(who, coll, id, it) }?.takeIf { it.isNotEmpty() }
                            ?.let { all.put(id, org.json.JSONObject(it)) }
                    }
                    out.putString("json", all.toString())
                    acl.record(who, coll, "read", all.length().toLong(), false)
                }
                "list_page" -> {
                    val coll = visible(who, arg)
                    val afterId = extras?.getString("afterId")?.takeIf { it.isNotEmpty() }
                    val requestedMax = extras?.getInt("maxBytes", DEFAULT_LIST_PAGE_BYTES) ?: DEFAULT_LIST_PAGE_BYTES
                    val maxBytes = requestedMax.coerceIn(1, MAX_LIST_PAGE_BYTES)
                    val ids = org.json.JSONArray(acl.filterIDs(who, coll, node.iDs(coll)))
                    val idList = ArrayList<String>(ids.length()).apply {
                        for (i in 0 until ids.length()) add(ids.getString(i))
                    }
                    val page = buildListPage(idList, afterId, maxBytes) { id ->
                        node.get(coll, id).takeIf { it.isNotEmpty() }
                            ?.let { acl.filterRecord(who, coll, id, it) }?.takeIf { it.isNotEmpty() }
                    }
                    out.putString("json", page.records.toString())
                    out.putBoolean("hasMore", page.hasMore)
                    page.nextAfterId?.let { out.putString("nextAfterId", it) }
                    acl.record(who, coll, "read", page.records.length().toLong(), false)
                }
                "set" -> {
                    val (cleanArg, querySyncHint) = SyncFlushPolicy.stripSyncQuery(arg)
                    val (coll, id) = split(cleanArg)
                    val json = extras?.getString("json") ?: error("json required")
                    val syncHint = extras?.getString(SyncFlushPolicy.EXTRA_SYNC) ?: querySyncHint
                    acl.checkWrite(who, coll, id, json)
                    node.set(coll, id, json)
                    node.flush()
                    recordIfLocalVaultMember(coll, id, json)
                    acl.record(who, coll, "write", 1, false)
                    Layer.onChange(SyncFlushPolicy.forWrite(coll, syncHint))
                    context!!.contentResolver.notifyChange(Layer.uriFor(coll), null)
                }
                "delete" -> {
                    val (cleanArg, querySyncHint) = SyncFlushPolicy.stripSyncQuery(arg)
                    val (coll, id) = split(cleanArg)
                    val syncHint = extras?.getString(SyncFlushPolicy.EXTRA_SYNC) ?: querySyncHint
                    acl.checkWrite(who, coll, id, "")
                    node.delete(coll, id)
                    node.flush()
                    acl.record(who, coll, "delete", 1, false)
                    Layer.onChange(SyncFlushPolicy.forWrite(coll, syncHint))
                    context!!.contentResolver.notifyChange(Layer.uriFor(coll), null)
                }
                "batch" -> {
                    val (_, querySyncHint) = SyncFlushPolicy.stripSyncQuery(arg)
                    val syncHint = extras?.getString(SyncFlushPolicy.EXTRA_SYNC) ?: querySyncHint
                    val writes = org.json.JSONArray(extras?.getString("json") ?: error("json required"))
                    // Check every write before applying any: all or nothing.
                    for (i in 0 until writes.length()) {
                        val w = writes.getJSONObject(i)
                        val coll = w.getString("coll")
                        val id = w.getString("id")
                        require(coll.isNotEmpty() && '/' !in coll && id.isNotEmpty()) { "bad record $coll/$id" }
                        acl.checkWrite(who, coll, id, if (w.optBoolean("delete")) "" else w.getJSONObject("fields").toString())
                    }
                    val colls = mutableMapOf<String, Long>()
                    for (i in 0 until writes.length()) {
                        val w = writes.getJSONObject(i)
                        val coll = w.getString("coll")
                        val id = w.getString("id")
                        if (w.optBoolean("delete")) node.delete(coll, id)
                        else {
                            val fieldsJson = w.getJSONObject("fields").toString()
                            node.set(coll, id, fieldsJson)
                            recordIfLocalVaultMember(coll, id, fieldsJson)
                        }
                        colls[coll] = (colls[coll] ?: 0) + 1
                    }
                    node.flush()
                    for ((c, n) in colls) acl.record(who, c, "write", n, false)
                    Layer.onChange(SyncFlushPolicy.forBatch(colls.keys, syncHint))
                    for (c in colls.keys) context!!.contentResolver.notifyChange(Layer.uriFor(c), null)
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
                "compact" -> {
                    out.putString("result", node.checkpoint().toString())
                    Layer.onChange()
                }
                "deleted" -> {
                    val coll = visible(who, arg)
                    out.putString("json", acl.filterDeleted(who, coll, node.deleted(coll)))
                    acl.record(who, coll, "read", 0, false)
                }
                "request" -> {
                    val prefix = extras?.getString("prefix") ?: error("prefix required")
                    acl.ask(who, prefix, extras.getBoolean("write"), extras.getString("fields").orEmpty(), extras.getString("reason").orEmpty())
                    AccessActivity.notifyRequest(context!!, who, prefix)
                }
                else -> out.putString("error", "unknown method $method")
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.toString()
            if (msg.contains("access denied")) acl.record(who, arg?.substringBefore('/') ?: "", method, 0, true)
            out.putString("error", msg)
        }
        return out
    }

    private fun handlePersonalRead(method: String, arg: String?, extras: Bundle): Bundle {
        val out = Bundle()
        try {
            val node = Layer.node()
            fun allReadableCollections(): List<String> {
                val arr = org.json.JSONArray(node.collections())
                return (0 until arr.length()).map(arr::getString).filter(::isPersonalReadAllowed).sorted()
            }
            val reply = when (method) {
                "personal_collections" -> {
                    val colls = allReadableCollections()
                    val items = org.json.JSONArray()
                    for (c in colls) {
                        val ids = org.json.JSONArray(node.iDs(c))
                        val meta = node.get("_meta.coll", c).takeIf { it.isNotEmpty() }?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                        items.put(org.json.JSONObject().put("name", c).put("count", ids.length()).apply {
                            meta?.optString("description")?.takeIf { it.isNotBlank() }?.let { put("description", it) }
                        })
                    }
                    org.json.JSONObject().put("ok", true).put("collections", org.json.JSONArray(colls)).put("details", items)
                }
                "personal_schema" -> {
                    val coll = arg?.trim().orEmpty()
                    require(coll.isNotEmpty() && isPersonalReadAllowed(coll)) { "collection not readable: $coll" }
                    val meta = node.get("_meta.coll", coll).takeIf { it.isNotEmpty() }?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                    val ids = org.json.JSONArray(node.iDs(coll))
                    val sampleFields = linkedSetOf<String>()
                    for (i in 0 until minOf(ids.length(), 10)) {
                        val raw = node.get(coll, ids.getString(i))
                        if (raw.isNotEmpty()) {
                            runCatching { org.json.JSONObject(raw) }.getOrNull()?.keys()?.forEach { sampleFields += it }
                        }
                    }
                    org.json.JSONObject().put("ok", true).put("collection", coll).put("count", ids.length())
                        .put("meta", meta ?: org.json.JSONObject.NULL)
                        .put("sampleFields", org.json.JSONArray(sampleFields.toList().sorted()))
                }
                "personal_list" -> {
                    val coll = arg?.trim().orEmpty()
                    require(coll.isNotEmpty() && isPersonalReadAllowed(coll)) { "collection not readable: $coll" }
                    val afterId = extras.getString("afterId")?.takeIf { it.isNotEmpty() }
                    val limit = extras.getInt("limit", 50).coerceIn(1, 200)
                    val ids = org.json.JSONArray(node.iDs(coll))
                    val sorted = (0 until ids.length()).map(ids::getString).sorted()
                        .filter { afterId == null || it > afterId }
                    val items = org.json.JSONArray()
                    var lastId: String? = null
                    var bytes = 0
                    var hasMore = false
                    for (id in sorted) {
                        if (items.length() >= limit) {
                            hasMore = true
                            break
                        }
                        val raw = node.get(coll, id)
                        if (raw.isEmpty()) continue
                        val entryBytes = id.length + raw.length + 16
                        if (items.length() > 0 && bytes + entryBytes > DEFAULT_LIST_PAGE_BYTES) {
                            hasMore = true
                            break
                        }
                        items.put(org.json.JSONObject().put("id", id).put("fields", org.json.JSONObject(raw)))
                        bytes += entryBytes
                        lastId = id
                    }
                    org.json.JSONObject().put("ok", true).put("collection", coll).put("items", items)
                        .put("hasMore", hasMore).apply {
                            if (hasMore && lastId != null) put("nextAfterId", lastId)
                        }
                }
                "personal_get" -> {
                    val (coll, id) = split(arg)
                    require(isPersonalReadAllowed(coll)) { "collection not readable: $coll" }
                    val raw = node.get(coll, id)
                    if (raw.isEmpty()) org.json.JSONObject().put("ok", true).put("found", false)
                    else {
                        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_LIST_PAGE_BYTES) { "record exceeds page limit" }
                        org.json.JSONObject().put("ok", true).put("found", true).put("collection", coll)
                            .put("id", id).put("fields", org.json.JSONObject(raw))
                    }
                }
                "personal_search" -> {
                    val q = extras.getString("query")?.trim().orEmpty()
                    require(q.isNotEmpty()) { "query required" }
                    val limit = extras.getInt("limit", 50).coerceIn(1, 200)
                    val targetColl = arg?.trim()?.takeIf { it.isNotEmpty() }
                    val colls = if (targetColl != null) {
                        require(isPersonalReadAllowed(targetColl)) { "collection not readable: $targetColl" }
                        listOf(targetColl)
                    } else allReadableCollections()
                    val terms = q.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val hits = org.json.JSONArray()
                    var bytes = 0
                    var truncated = false
                    outer@ for (c in colls) {
                        val ids = org.json.JSONArray(node.iDs(c))
                        for (i in 0 until ids.length()) {
                            val id = ids.getString(i)
                            val raw = node.get(c, id)
                            if (raw.isEmpty()) continue
                            val hay = "$c $id $raw".lowercase()
                            if (terms.all { it in hay }) {
                                val entryBytes = c.length + id.length + raw.toByteArray(Charsets.UTF_8).size + 32
                                if (hits.length() >= limit || (hits.length() > 0 && bytes + entryBytes > DEFAULT_LIST_PAGE_BYTES)) {
                                    truncated = true
                                    break@outer
                                }
                                hits.put(org.json.JSONObject().put("collection", c).put("id", id)
                                    .put("fields", org.json.JSONObject(raw)))
                                bytes += entryBytes
                            }
                        }
                    }
                    org.json.JSONObject().put("ok", true).put("items", hits).put("truncated", truncated)
                }
                else -> org.json.JSONObject().put("ok", false).put("error", "unknown method $method")
            }
            out.putString("json", reply.toString())
        } catch (e: Exception) {
            out.putString("error", e.message ?: e.toString())
        }
        return out
    }

    /** A collection the caller may see at least part of; refused otherwise (listings never leak names). */
    private fun visible(who: String, arg: String?): String {
        val coll = arg ?: error("collection required")
        if (!Layer.access.canSeeCollection(who, coll)) error("access denied: $who may not read $coll")
        return coll
    }

    private fun split(arg: String?): Pair<String, String> {
        val a = arg ?: error("coll/id required")
        val i = a.indexOf('/')
        require(i > 0 && i < a.length - 1) { "expected coll/id, got $a" }
        return a.substring(0, i) to a.substring(i + 1)
    }

    private fun recordIfLocalVaultMember(coll: String, id: String, json: String) {
        if (!coll.endsWith(".member")) return
        runCatching {
            val o = org.json.JSONObject(json)
            if (o.optString("recipient").isNotEmpty() && !o.optBoolean("removed", false)) {
                Layer.recordLocalVaultMember(coll.removeSuffix("member"), id)
            }
        }
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    internal data class PagedListResult(
        val records: org.json.JSONObject,
        val hasMore: Boolean,
        val nextAfterId: String?,
    )

    companion object {
        internal const val DEFAULT_LIST_PAGE_BYTES = 256 * 1024
        internal const val MAX_LIST_PAGE_BYTES = 384 * 1024

        private val EXCLUDED_PREFIXES = setOf("pass", "totp", "vault", "secret", "secrets", "auth", "cred", "creds")
        private val EXCLUDED_SEGMENTS = setOf("wrap", "member", "key", "keys", "secret", "secrets", "vault", "vaults", "token", "tokens", "password", "passwords", "credential", "credentials", "private_key")

        /**
         * Ordinary synced Layer collections are readable by same-signature personal agents (Helm).
         * Internal metadata (`_*`), Pass, Codes/TOTP, and any vault/key/secret collections are always excluded.
         */
        internal fun isPersonalReadAllowed(collection: String): Boolean {
            val c = collection.trim().lowercase()
            if (c.isEmpty() || c.startsWith("_")) return false
            val segments = c.split('.', '/', '-', ':', '_').filter { it.isNotEmpty() }
            if (segments.isEmpty()) return false
            if (segments.first() in EXCLUDED_PREFIXES) return false
            return segments.none { it in EXCLUDED_SEGMENTS }
        }

        internal fun buildListPage(
            ids: List<String>,
            afterId: String?,
            maxBytes: Int,
            readFilteredJson: (String) -> String?,
        ): PagedListResult {
            val sorted = ids.sorted()
            val records = org.json.JSONObject()
            var approxBytes = 2 // "{}"
            var lastId: String? = null
            var hasMore = false
            for (id in sorted) {
                if (afterId != null && id <= afterId) continue
                val recJson = readFilteredJson(id) ?: continue
                val entryBytes = id.toByteArray(Charsets.UTF_8).size + recJson.toByteArray(Charsets.UTF_8).size + 6
                if (records.length() > 0 && approxBytes + entryBytes > maxBytes) {
                    hasMore = true
                    break
                }
                records.put(id, org.json.JSONObject(recJson))
                approxBytes += entryBytes
                lastId = id
            }
            return PagedListResult(
                records = records,
                hasMore = hasMore,
                nextAfterId = if (hasMore) lastId else null,
            )
        }
    }
}
