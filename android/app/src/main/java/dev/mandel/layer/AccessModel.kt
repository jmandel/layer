package dev.mandel.layer

import androidx.compose.runtime.Immutable
import dev.mandel.layer.notifications.CLIENT
import dev.mandel.layer.notifications.Grant
import org.json.JSONArray
import org.json.JSONObject

/**
 * The "Apps with access" screen as plain immutable values, built off the main
 * thread from `Layer.access.snapshot()` JSON. Everything a row shows (app label,
 * whether it's installed, the sentence describing a grant) is resolved here, so
 * composing and scrolling the list never touches JSON, the PackageManager or
 * the access store.
 */
@Immutable
data class AccessScreen(
    val requests: List<AccessRequest> = emptyList(),
    val apps: List<AccessApp> = emptyList(),
    /** Newest first, at most [RECENT_LIMIT]. */
    val recent: List<AccessLogRow> = emptyList(),
    val notificationSystem: String = "OFF",
    internal val helm: Map<String, dev.mandel.layer.client.appapi.AppApiAccess> = emptyMap(),
    val pendingApis: Set<String> = emptySet(),
) {
    companion object {
        const val RECENT_LIMIT = 60
        val EMPTY = AccessScreen()
    }
}

@Immutable
data class AccessRequest(val principal: String, val prefix: String, val question: String, val reason: String?, val notification: Grant? = null) {
    val key: String get() = "req:$principal\u0000$prefix"
}

@Immutable
data class AccessGrant(val prefix: String, val text: String, val notification: Grant? = null)

@Immutable
data class AccessApp(
    val principal: String,
    val label: String,
    /** "Owns a, b", or null when the app declares no visible namespaces. */
    val owns: String?,
    val grants: List<AccessGrant>,
    /** An app package that is no longer installed (offer "forget"). */
    val notInstalled: Boolean,
) {
    val key: String get() = "app:$principal"
}

@Immutable
data class AccessLogRow(val key: String, val text: String, val denied: Boolean, val at: Long)

/** What the screen needs to know about a principal, from the PackageManager. */
data class AppMeta(val label: String, val installed: Boolean)

object AccessModel {
    /**
     * Parse an access snapshot. [meta] is asked once per distinct principal
     * (it may do PackageManager IPC, so call this off the main thread).
     * Malformed entries are skipped rather than failing the whole screen.
     */
    fun parse(json: String, meta: (String) -> AppMeta): AccessScreen {
        val policy = JSONObject(json)
        val cache = HashMap<String, AppMeta>()
        fun metaOf(p: String): AppMeta = cache.getOrPut(p) {
            if (p.startsWith(HELPER)) AppMeta("Helper " + p.removePrefix(HELPER), installed = true) else meta(p)
        }

        val requests = policy.optJSONArray("requests").objects().mapNotNull { r ->
            val who = r.optString("principal").ifEmpty { return@mapNotNull null }
            val prefix = r.optString("prefix").ifEmpty { return@mapNotNull null }
            AccessRequest(
                principal = who,
                prefix = prefix,
                question = "Allow ${metaOf(who).label} to ${describe(prefix, r.optBoolean("write"), r.optJSONArray("fields"))}?",
                reason = r.optString("reason").takeIf { it.isNotEmpty() },
            )
        }.distinctBy { it.key }

        val grantsByWho = LinkedHashMap<String, MutableList<AccessGrant>>()
        for (g in policy.optJSONArray("grants").objects()) {
            val who = g.optString("principal")
            val prefix = g.optString("prefix")
            if (who.isEmpty() || prefix.isEmpty()) continue
            grantsByWho.getOrPut(who) { mutableListOf() } +=
                AccessGrant(prefix, "May " + describe(prefix, g.optBoolean("write"), g.optJSONArray("fields")))
        }

        val namespaces = policy.optJSONObject("namespaces") ?: JSONObject()
        val principals = (namespaces.keys().asSequence().toList() + grantsByWho.keys).distinct()
        val apps = principals.map { who ->
            val m = metaOf(who)
            val owns = namespaces.optJSONArray(who).strings()
                .filter { !it.startsWith("_") }
                .map { it.trimEnd('/', '.') }
                .takeIf { it.isNotEmpty() }
                ?.joinToString(", ", prefix = "Owns ")
            AccessApp(
                principal = who,
                label = m.label,
                owns = owns,
                grants = grantsByWho[who].orEmpty().distinctBy { it.prefix },
                notInstalled = !who.startsWith(HELPER) && !m.installed,
            )
        }.sortedWith(compareBy<AccessApp> { it.label.lowercase() }.thenBy { it.principal })

        val log = policy.optJSONArray("log") ?: JSONArray()
        val recent = ArrayList<AccessLogRow>(minOf(log.length(), AccessScreen.RECENT_LIMIT))
        var i = log.length() - 1
        while (i >= 0 && recent.size < AccessScreen.RECENT_LIMIT) {
            val e = log.optJSONObject(i)
            if (e != null) {
                val n = e.optInt("records")
                val denied = e.optBoolean("denied")
                val at = e.optLong("at")
                recent += AccessLogRow(
                    // The log only grows at the end, so an entry keeps its index.
                    key = "log:$i:$at",
                    text = "${metaOf(e.optString("principal")).label} ${if (denied) "was refused" else e.optString("op")} " +
                        e.optString("coll") + (if (n > 1) " ($n)" else ""),
                    denied = denied,
                    at = at,
                )
            }
            i--
        }

        return AccessScreen(requests, apps, recent)
    }

    internal fun merge(base: AccessScreen, snapshot: Triple<String,List<Grant>,List<JSONObject>>, meta: (String) -> AppMeta): AccessScreen {
        val (system,grants,audit) = snapshot
        val requests = base.requests.toMutableList()
        val apps = base.apps.associateByTo(linkedMapOf()) { it.principal }
        for (g in grants) {
            if (g.state !in setOf("PENDING", "ALLOWED", "DENIED")) continue
            val recipient = meta(CLIENT)
            val action = if (g.scope == "MATCH") "receive matching notifications" else "read currently active notifications"
            val description = "$action from ${g.pkg} and send their text to the selected model"
            val key = "notification/${g.scope}/${g.pkg}"
            if (g.state == "PENDING") requests += AccessRequest(CLIENT, key, "Allow ${recipient.label} ($CLIENT) to $description?", g.reason.ifBlank { null }, g)
            else {
                val app = apps[CLIENT] ?: AccessApp(CLIENT, recipient.label, null, emptyList(), !recipient.installed)
                val label = if (g.state == "DENIED") "Blocked from $description" else "May $description"
                apps[CLIENT] = app.copy(grants = app.grants + AccessGrant(key, label, g))
            }
        }
        val recent = audit.mapIndexed { i,o ->
            val at = o.getLong("at")
            val state = o.getString("operation")
            AccessLogRow("notifications:$at:$i","$CLIENT · ${o.getString("package")} · ${o.getString("scope")} · $state",state=="DENIED",at)
        }
        return AccessScreen(requests,apps.values.sortedBy { it.label.lowercase() },
            (base.recent + recent).sortedByDescending { it.at }.take(AccessScreen.RECENT_LIMIT),system)
    }

    fun describe(prefix: String, write: Boolean, fields: JSONArray?): String {
        val f = fields.strings()
        return (if (write) "read and write " else "read ") + prefix.trimEnd('/', '.') +
            (if (f.isEmpty()) "" else " (only ${f.joinToString(", ")})")
    }

    private const val HELPER = "helper:"

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotEmpty() } }
}
