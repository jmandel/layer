package dev.mandel.layer.appapi

import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import dev.mandel.layer.AccessActivity
import dev.mandel.layer.AccessLogRow
import dev.mandel.layer.client.appapi.*
import org.json.*
import java.security.MessageDigest

internal val targets = mapOf("dev.mandel.layer.pods" to "Pods", "dev.mandel.layer.leaf" to "Leaf")
internal data class Grant(val level: AppApiAccess, val pending: Boolean, val denied: Boolean, val epoch: Long)

// One principal, one record per target. Serialize provider calls and owner edits across instances.
internal class AppApiGrantStore(
    private val read: (String) -> JSONObject,
    private val save: (String, JSONObject) -> Unit,
    private val signer: (String) -> String?
) {
    constructor(ctx: Context) : this(
        { JSONObject(ctx.getSharedPreferences("app-api", 0).getString(it, "{}")!!) },
        { key, value -> check(ctx.getSharedPreferences("app-api", 0).edit().putString(key, value.toString()).commit()) },
        { target -> digest(ctx, target) }
    )

    private fun key(target: String): String {
        require(target in targets && !excluded(target))
        return "$HELM_PACKAGE/$target"
    }

    fun grant(target: String): Grant = synchronized(lock) {
        val record = read(key(target))
        val digest = signer(target) ?: return Grant(AppApiAccess.OFF, false, record.optBoolean("denied"), record.optLong("epoch"))
        // Same-signature Layer apps default to CHANGE unless the owner explicitly set a lower level.
        if (!record.has("level")) return Grant(AppApiAccess.CHANGE, false, false, maxOf(1L, record.optLong("epoch")))
        val valid = digest == record.optString("signer")
        Grant(if (valid) AppApiAccess.parse(record.optString("level")) else AppApiAccess.OFF,
            valid && record.optBoolean("pending"), record.optBoolean("denied"), record.optLong("epoch"))
    }

    fun set(target: String, level: AppApiAccess, pending: Boolean = false) = synchronized(lock) {
        val key = key(target)
        val digest = signer(target)
        check(digest != null || level == AppApiAccess.OFF && !pending)
        save(key, JSONObject().put("level", level.wire).put("pending", pending)
            .put("denied", !pending && level == AppApiAccess.OFF).put("signer", digest)
            .put("epoch", read(key).optLong("epoch") + 1).put("changedAt", System.currentTimeMillis()))
    }

    fun request(target: String): Pair<Boolean, Boolean> = synchronized(lock) {
        val state = grant(target)
        val ask = state.level == AppApiAccess.OFF && !state.denied && !state.pending
        if (ask) set(target, AppApiAccess.OFF, pending = true)
        ask to state.denied
    }

    fun checkAccess(target: String, scope: AppApiAccess, method: String?): Pair<Grant, Boolean> = synchronized(lock) {
        require(scope != AppApiAccess.OFF)
        val state = grant(target)
        val allowed = state.level >= scope
        if (method != null) {
            require(method.matches(Regex("[A-Za-z][A-Za-z0-9_.]{0,79}")))
            val events = read("audit").optJSONArray("events") ?: JSONArray()
            val summary = "Helm · ${targets[target]}.$method" + if (allowed) "" else " · denied"
            events.put(JSONObject().put("timestamp", System.currentTimeMillis()).put("caller", HELM_PACKAGE)
                .put("target", target).put("method", method).put("mutating", scope == AppApiAccess.CHANGE)
                .put("allowed", allowed).put("summary", summary))
            while (events.length() > 60) events.remove(0)
            save("audit", JSONObject().put("events", events))
        }
        state to allowed
    }

    fun recent(): List<AccessLogRow> = synchronized(lock) {
        val events = read("audit").optJSONArray("events") ?: JSONArray()
        (0 until events.length()).map {
            val event = events.getJSONObject(it)
            val at = event.getLong("timestamp")
            AccessLogRow("api:$at:$it", event.getString("summary"), !event.getBoolean("allowed"), at)
        }
    }

    companion object {
        private val lock = Any()
        private fun digest(ctx: Context, target: String): String? {
            val pm = ctx.packageManager
            return runCatching {
                listOf(HELM_PACKAGE, target).joinToString("/") { pkg ->
                    check(pm.checkSignatures(ctx.packageName, pkg) == PackageManager.SIGNATURE_MATCH)
                    val cert = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                        .signingInfo!!.apkContentsSigners.single()
                    MessageDigest.getInstance("SHA-256").digest(cert.toByteArray()).joinToString("") { "%02x".format(it) }
                }
            }.getOrNull()
        }
    }
}

internal fun Context.appApiCall(who: String, method: String, args: Bundle): Bundle {
    val target = args.getString("targetPackage") ?: who
    when (method) {
        "app_api_list_grants" -> require(who == HELM_PACKAGE)
        "app_api_request_access" -> require(who == HELM_PACKAGE && target in targets)
        "app_api_check_grant", "app_api_log_access" -> require(who == target && who in targets &&
            args.getString("callerPackage") == HELM_PACKAGE)
        else -> error("Unknown app API operation")
    }
    val uid = Binder.getCallingUid()
    check(UserHandle.getUserHandleForUid(uid) == android.os.Process.myUserHandle() &&
        packageManager.getPackagesForUid(uid)?.singleOrNull() == who &&
        packageManager.checkSignatures(packageName, who) == PackageManager.SIGNATURE_MATCH)
    val token = Binder.clearCallingIdentity()
    try {
        val store = AppApiGrantStore(this)
        return Bundle().apply {
            when (method) {
                "app_api_list_grants" -> {
                    val states = targets.keys.associate { it.substringAfterLast('.') to store.grant(it) }
                    putBundle("grants", Bundle().apply {
                        states.forEach { (id, grant) -> putString(id, grant.level.wire) }
                    })
                    putStringArray("requestable", states.filterValues {
                        it.level == AppApiAccess.OFF && !it.denied && !it.pending
                    }.keys.toTypedArray())
                }
                "app_api_request_access" -> {
                    val (requested, denied) = store.request(target)
                    if (requested) AccessActivity.notifyRequest(this@appApiCall, who, targets.getValue(target))
                    putBoolean("requested", requested)
                    putBoolean("deniedPreviously", denied)
                }
                else -> {
                    val (grant, allowed) = store.checkAccess(target, AppApiAccess.parse(args.getString("scope")), args.getString("method"))
                    putBoolean("allowed", allowed)
                    putString("level", grant.level.wire)
                    putLong("epoch", grant.epoch)
                }
            }
        }
    } finally { Binder.restoreCallingIdentity(token) }
}
