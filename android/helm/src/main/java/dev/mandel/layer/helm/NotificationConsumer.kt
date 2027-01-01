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
/** Grace past a watch's cutoff so Layer keeps last-second notifications long enough for Helm to drain them. */
internal const val WATCH_DRAIN_GRACE = 5 * 60_000L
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
        val tasks = intent.action == "dev.mandel.layer.TASKS_READY"
        if (!tasks && intent.action != "dev.mandel.layer.NOTIFICATIONS_READY") return
        val uid = sentFromUid
        val pending = goAsync()
        context.jobs.scope.launch {
            try {
                if (uid >= 0 && uid != context.packageManager.getPackageUid("dev.mandel.layer", 0)) return@launch
                if (tasks) {
                    context.agent.awaitRecovered()
                    context.agent.linuxTasks.reconcile()
                    return@launch
                }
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

/** Called under JobAlarms' IO lock, outside SQLite transactions. */
internal class NotificationConsumer(
    private val db: JobStore,
    private val stop: (String) -> Unit,
    private val statusOf: suspend (String) -> JSONObject,
    private val requestOf: suspend (String, String) -> JSONObject = { pkg, _ -> statusOf(pkg) },
    private val replace: suspend (Long, JSONArray) -> JSONObject
) {
    constructor(
        client: LayerNotifications,
        db: JobStore,
        stop: (String) -> Unit
    ) : this(
        db,
        stop,
        { client.notificationStatus(it, LayerNotifications.Scope.MATCH) },
        { pkg, reason -> client.requestNotificationAccess(pkg, LayerNotifications.Scope.MATCH, reason) },
        client::replace,
    )

    private var installed: List<String>? = null

    fun watchEpoch(pkg: String, reason: String = ""): Long {
        check(desired(null).size + subscriptions().size < 64) { "No free Layer notification subscriptions" }
        return try { checkAccess(pkg) } catch (_: AccessLost) {
            val current = runCatching { runBlocking { statusOf(pkg) } }.getOrNull()
            val grant = current?.optString("grant").orEmpty()
            val why = reason.trim().ifEmpty { "Watch matching notifications for $pkg in Helm" }.take(240)
            val after = if (grant != "ALLOWED" && grant != "PENDING") {
                runCatching { runBlocking { requestOf(pkg, why) } }.getOrNull() ?: current
            } else current
            if (after?.optString("grant") == "PENDING") {
                error("Requested MATCH notification access for $pkg in Layer — open Layer → Apps with access → Allow (or tap the Layer notification), then retry.")
            }
            error("Enable notification access and grant Helm MATCH access for $pkg in Layer → Apps with access.")
        }
    }

    private fun subscriptions() = db.watches.list().filter {
        it.spec.on is WatchTrigger.Notification && (it.active || it.status == WatchStatus.Installing)
    }

    fun verifyWatch(r: WatchRecord): Boolean {
        val filter = r.spec.on.notification ?: return true
        return try {
            checkAccess(filter.packageName, requireNotNull(r.epoch))
            true
        } catch (_: AccessLost) {
            db.watches.stop(r.id)
            false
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
        subscriptions().forEach { verifyWatch(it) }
        db.plans()
            .filter { it.wakeable && it.notification != null && it.epoch != null }
            .forEach { p -> runCatching { verify(p) }.onFailure { if (it !is AccessLost) throw it } }
        sync()
    }

    fun sync(candidate: Plan? = null) {
        var floor = 0L
        repeat(3) {
            val plans = desired(candidate)
            val watches = subscriptions()
            require(plans.size + watches.size <= 64) { "Too many notification subscriptions" }
            val ids = (plans.map { it.subscription } + watches.map { it.subscription }).sorted()
            if (installed == ids || ids.isEmpty() && db.generationValue() == 0L) return
            installed = null
            val subscriptions =
                JSONArray(
                    plans.map { p ->
                        p.notification!!
                            .json()
                            .put("id", p.subscription)
                            .put("epoch", requireNotNull(p.epoch))
                    })
            for (watch in watches) {
                val layerExpires = if (watch.expiresAt > Long.MAX_VALUE - WATCH_DRAIN_GRACE) Long.MAX_VALUE
                else watch.expiresAt + WATCH_DRAIN_GRACE
                subscriptions.put(requireNotNull(watch.spec.on.notification).json()
                    .put("id", watch.subscription).put("epoch", requireNotNull(watch.epoch)).put("expiresAt", layerExpires))
            }
            val generation = db.generation(floor)
            val result = runBlocking { replace(generation, subscriptions) }
            if (result.optString("error") == "STALE") {
                floor = result.getLong("generation")
                return@repeat
            }
            check(result.optBoolean("ok")) { "Layer registration failed (${result.optString("error", "unknown")}). Retry." }
            val blocked = result.getJSONArray("blocked")
            for (i in 0 until blocked.length()) {
                val row = blocked.getJSONObject(i)
                val watch = watches.find { it.subscription == row.getString("id") }
                if (watch != null) {
                    if (watch.status == WatchStatus.Installing) {
                        db.watches.stop(watch.id)
                        error("Grant Helm MATCH access in Layer and retry")
                    }
                    // Natural subscription expiry (STALE) settles via WatchStore.expire() so already-queued events survive.
                    if (row.optString("error") != "STALE") db.watches.stop(watch.id)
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
