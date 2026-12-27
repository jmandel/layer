package dev.mandel.layer.helm

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import dev.mandel.layer.client.notifications.LayerNotifications
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

internal const val HOUR = 3600000L
internal val Plan.notification
    get() = if (spec.phased) phaseSpec?.notification else (spec.trigger as? Trigger.Notification)?.filter
internal val Plan.packages
    get() = if (spec.phased) spec.notificationPackages else setOfNotNull(notification?.packageName)
internal val Plan.subscription
    get() = if (spec.phased) "$id/$armGeneration" else "$id/$revision"

internal fun batchInput(events: List<JSONObject>, count: Int, manual: Boolean) =
    JSONObject().put("events", JSONArray(events)).put("count", count).put("omitted", count - events.size).put("manual", manual).toString()

internal object DrainHints {
    private var dirty = false

    @Synchronized
    fun signal() {
        dirty = true
    }

    @Synchronized fun consume() = dirty.also { dirty = false }
}

class NotificationReadyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "dev.mandel.layer.NOTIFICATIONS_READY") return
        val uid = sentFromUid
        val pending = goAsync()
        context.jobs.scope.launch {
            try {
                if (uid >= 0 && uid != context.packageManager.getPackageUid("dev.mandel.layer", 0)) return@launch
                synchronized(DrainHints) {
                    DrainHints.signal()
                    val scheduler = context.getSystemService(JobScheduler::class.java)
                    if (scheduler.getPendingJob(JobAlarms.DRAIN) == null)
                        check(
                            scheduler.schedule(
                                JobInfo.Builder(JobAlarms.DRAIN, ComponentName(context, DispatchService::class.java))
                                    .setMinimumLatency(0)
                                    .build()) == JobScheduler.RESULT_SUCCESS)
                }
            } catch (e: Exception) {
                context.jobs.failed(e)
            } finally {
                pending.finish()
            }
        }
    }
}

internal interface LiveNotifications {
    fun resolve(name: String): String
    fun subscribeLive(token: String, filter: NotificationFilter, expires: Long, deliver: (JSONObject?) -> Unit)
    fun unsubscribeLive(token: String)
    suspend fun recent(args: JSONObject): String
}

/** Called under JobAlarms' IO lock, outside SQLite transactions. */
internal class NotificationConsumer(
    private val db: JobStore,
    private val stop: (String) -> Unit,
    private val statusOf: suspend (String) -> JSONObject,
    private val replace: suspend (Long, JSONArray) -> JSONObject
) {
    constructor(
        client: LayerNotifications,
        db: JobStore,
        stop: (String) -> Unit
    ) : this(db, stop, { client.notificationStatus(it, LayerNotifications.Scope.MATCH) }, client::replace)

    private class Live(val id: String, val filter: NotificationFilter, val epoch: Long,
        val expires: Long, val deliver: (JSONObject?) -> Unit) {
        val seen = mutableSetOf<String>()
    }

    private var live: Live? = null
    private var installed: List<String>? = null

    fun subscribe(token: String, filter: NotificationFilter, expires: Long, deliver: (JSONObject?) -> Unit) {
        check(live == null)
        check(desired(null).size < 64) { "No free Layer notification subscriptions" }
        val epoch = try { checkAccess(filter.packageName) } catch (_: AccessLost) {
            error("Enable notification access and grant Helm MATCH access for ${filter.packageName} in Layer")
        }
        live = Live("$token/1", filter, epoch, expires, deliver)
        try {
            sync()
            check(live != null) { "Grant Helm MATCH access in Layer and retry" }
        } catch (e: Exception) {
            live = null
            installed = null
            throw e
        }
    }

    fun unsubscribe(token: String) {
        if (live?.id != "$token/1") return
        live = null
        sync()
    }

    private fun revokeLive() {
        val old = live ?: return
        live = null
        old.deliver(null)
    }

    fun deliver(events: JSONArray) {
        val sub = live ?: return
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            val pkg = e.optString("packageName")
            if (e.optString("kind") == "REVOKED" && (pkg.isEmpty() || pkg == sub.filter.packageName) &&
                e.optLong("epoch") >= sub.epoch) return revokeLive()
            if (e.optString("kind") == "MATCH" && e.optString("id") == sub.id &&
                pkg == sub.filter.packageName && e.optLong("epoch") == sub.epoch &&
                e.getLong("observedAt") <= sub.expires && sub.seen.add(e.getString("eventId"))) {
                if (sub.seen.size > 512) sub.seen.remove(sub.seen.first())
                sub.deliver(e)
            }
        }
    }

    private fun desired(candidate: Plan?) = (db.plans().filterNot { it.id == candidate?.id } + listOfNotNull(candidate))
        .filter { it.wakeable && it.notification != null }.also { require(it.size <= 64) { "Too many notification subscriptions" } }

    private class AccessLost : IllegalStateException("Review access")

    fun checkAccess(p: Plan) = checkAccess(requireNotNull(p.notification).packageName, p.epoch)

    fun checkAccess(pkg: String, expected: Long? = null): Long {
        val status = runBlocking { statusOf(pkg) }
        check(status.has("system")) { "Layer unavailable. Retry." }
        val epoch = status.getLong("epoch")
        if (status.optString("grant") != "ALLOWED" || status.getString("system") == "OFF" || expected != null && epoch != expected)
            throw AccessLost()
        if (expected == null) check(status.getString("system") == "ON") { "Layer is connecting. Retry." }
        return epoch
    }

    fun verify(p: Plan) {
        if (p.notification == null) return
        try {
            checkAccess(p)
        } catch (e: AccessLost) {
            if (db.revoke(p)) stop(p.id)
            throw e
        }
    }

    fun repair() {
        installed = null
        db.plans()
            .filter { it.wakeable && it.notification != null && it.epoch != null }
            .forEach { p -> runCatching { verify(p) }.onFailure { if (it !is AccessLost) throw it } }
        sync()
    }

    fun sync(candidate: Plan? = null) {
        var floor = 0L
        repeat(3) {
            val plans = desired(candidate)
            // Durable changes always have priority over the ephemeral slot.
            if (plans.size == 64) revokeLive()
            val sub = live
            val ids = (plans.map { it.subscription } + listOfNotNull(sub?.id)).sorted()
            if (installed == ids || ids.isEmpty() && db.generationValue() == 0L) return
            installed = null
            val subscriptions =
                JSONArray(
                    plans.map { p ->
                        p.notification!!
                            .json()
                            .put("id", p.subscription)
                            .put("epoch", requireNotNull(p.epoch))
                            .put("expiresAt", p.spec.until)
                    })
            if (sub != null) subscriptions.put(sub.filter.json().put("id", sub.id)
                .put("epoch", sub.epoch).put("expiresAt", sub.expires))
            val generation = db.generation(floor)
            val result = runBlocking { replace(generation, subscriptions) }
            if (result.optString("error") == "STALE") {
                floor = result.getLong("generation")
                return@repeat
            }
            check(result.optBoolean("ok")) { "Layer registration failed. Retry." }
            val blocked = result.getJSONArray("blocked")
            for (i in 0 until blocked.length()) {
                val row = blocked.getJSONObject(i)
                if (row.getString("id") == sub?.id) {
                    revokeLive()
                    continue
                }
                val p = plans.single { it.subscription == row.getString("id") }
                if (p == candidate) error("Review access")
                if (row.getString("error") in setOf("DENIED", "OFF")) {
                    if (db.revoke(p)) stop(p.id)
                }
            }
            installed = ids
            return
        }
        error("Layer changed. Retry.")
    }
}
