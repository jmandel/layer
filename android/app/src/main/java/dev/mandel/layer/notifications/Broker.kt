package dev.mandel.layer.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Process
import android.os.UserHandle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.work.*
import dev.mandel.layer.AccessActivity
import dev.mandel.layer.client.notifications.ILayerNotifications
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject

private const val ACCESS = "dev.mandel.layer.ACCESS"
private const val RETRY = "notification-hints"

internal fun Context.verifyCaller() {
    val uid = Binder.getCallingUid()
    if (UserHandle.getUserHandleForUid(uid) != Process.myUserHandle() || packageManager.getPackagesForUid(uid)?.singleOrNull() != CLIENT)
        throw SecurityException("Unauthorized client")
}

private fun StatusBarNotification.extract(): Post? =
    runCatching {
            if (user != Process.myUserHandle() || !sourceAllowed(packageName)) return null
            val n = notification
            if (n.visibility == Notification.VISIBILITY_SECRET) return null
            fun field(k: String): String {
                val value = n.extras.get(k) ?: return ""
                require(value is CharSequence && value.length <= 16384)
                return value.toString()
            }
            val small = field(Notification.EXTRA_TEXT)
            val large = field(Notification.EXTRA_BIG_TEXT)
            if (n.channelId.isNullOrBlank() || n.channelId.length > 256 || (n.category?.length ?: 0) > 256) return null
            Post(
                    packageName,
                    key,
                    n.channelId,
                    n.category,
                    field(Notification.EXTRA_TITLE),
                    large.ifBlank { small },
                    postTime,
                    isOngoing,
                    n.flags and Notification.FLAG_GROUP_SUMMARY != 0)
                .safe(if (large.isNotBlank()) small else "")
        }
        .getOrNull()

internal class Broker private constructor(private val app: Context) {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val store by lazy { NotificationStore(File(app.noBackupFilesDir, "notifications.db")) }
    private val component = ComponentName(app, LayerNotificationListener::class.java)
    private var listener: LayerNotificationListener? = null
    private var connection = 0L
    private var reconnect = false
    private val baseline = Baseline()

    fun <T> call(block: Broker.() -> T): T = worker.submit<T> { block() }.get()

    private fun signer() =
        runCatching {
                val pm = app.packageManager
                check(pm.checkSignatures(CLIENT, app.packageName) == PackageManager.SIGNATURE_MATCH)
                val signatures = pm.getPackageInfo(CLIENT, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo!!.apkContentsSigners
                sha(signatures.map { it.toCharsString() }.sorted().joinToString())
            }
            .getOrNull()

    private fun granted() = app.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)

    fun system(): String {
        val on = granted()
        val signer = signer()
        for (g in store.grants()) if (g.state != "NONE" && (g.signer != signer || !on && g.state == "ALLOWED")) {
            store.change(g.pkg, g.scope, "NONE", signer.orEmpty())
            hint()
        }
        return if (!on) "OFF" else if (listener == null) "CONNECTING" else "ON"
    }

    fun status(pkg: String, scope: String, reason: String, request: Boolean): String {
        require(sourceAllowed(pkg) && scope in setOf("MATCH", "RECENT") && reason.length <= 240)
        val system = system()
        val signer = requireNotNull(signer())
        val old = store.grant(pkg, scope)
        val g = if (request) store.change(pkg, scope, "PENDING", signer, reason) else old
        if (g?.state == "PENDING" && old?.state != "PENDING") AccessActivity.notifyRequest(app, CLIENT, "$pkg notifications ($scope)")
        return JSONObject().put("v", 1).put("system", system).put("grant", g?.state ?: "NONE").put("epoch", g?.epoch ?: 0).toString()
    }

    fun snapshot() = Triple(system(), store.grants(), store.audit())

    fun decide(grant: Grant, state: String) {
        val status = system()
        check(state != "ALLOWED" || status != "OFF") { "Enable notification access first" }
        check(store.grant(grant.pkg, grant.scope) == grant)
        store.change(grant.pkg, grant.scope, state, requireNotNull(signer()))
        hint()
    }

    fun forget() {
        store.grants().filter { it.state != "NONE" }.forEach { store.change(it.pkg, it.scope, "NONE", "") }
        hint()
    }

    fun repair() =
        worker.execute {
            if (system() == "CONNECTING") {
                reconnect = true
                rebind(5)
            }
            hint()
        }

    fun connect(service: LayerNotificationListener, token: Long) =
        worker.execute {
            if (!granted()) return@execute
            system()
            val active = runCatching { service.activeNotifications.toList() }.getOrNull()
            if (active == null) {
                rebind(5)
                return@execute
            }
            baseline.connect(active.mapNotNull { it.extract() })
            listener = service
            connection = token
            if (reconnect) store.gap()
            reconnect = false
            hint()
        }

    private fun rebind(seconds: Long) {
        worker.schedule(
            {
                if (listener == null && granted()) {
                    runCatching { NotificationListenerService.requestRebind(component) }
                    rebind(minOf(seconds * 2, 900))
                }
            },
            seconds,
            TimeUnit.SECONDS)
    }

    fun disconnect(service: LayerNotificationListener) =
        worker.execute {
            if (listener !== service) return@execute
            listener = null
            if (system() != "OFF") {
                reconnect = true
                rebind(5)
            }
        }

    fun event(service: LayerNotificationListener, token: Long, sbn: StatusBarNotification, removed: Boolean) =
        worker.execute {
            if (service !== listener || token != connection || sbn.user != Process.myUserHandle() || !sourceAllowed(sbn.packageName))
                return@execute
            if (removed) {
                baseline.removed(sbn.key)
                return@execute
            }
            val post = sbn.extract() ?: return@execute
            if (!baseline.changed(post) || !store.interested(post.pkg) || store.matches(post).isEmpty()) return@execute
            if (system() == "ON" && store.post(post)) hint()
        }

    fun replace(generation: Long, raw: String) = store.replace(generation, raw, system())

    fun drain(limit: Int): JSONObject {
        system()
        return store.drain(limit)
    }

    fun ack(raw: String) = store.ack(raw)

    fun recent(pkg: String, limit: Int): JSONObject {
        if (system() != "ON") return errorReply(if (granted()) "DISCONNECTED" else "OFF")
        return store.recent(pkg, limit) { listener!!.activeNotifications.filter { it.packageName == pkg }.mapNotNull { it.extract() } }
    }

    fun hint(retry: Int = 0) {
        if (!store.pending()) return
        app.sendBroadcast(Intent("dev.mandel.layer.NOTIFICATIONS_READY").setClassName(CLIENT, "$CLIENT.NotificationReadyReceiver"), ACCESS)
        val delay =
            when (retry) {
                0 -> 30L
                1 -> 120L
                else -> 900L
            }
        val next =
            OneTimeWorkRequestBuilder<HintWorker>()
                .setInputData(workDataOf("retry" to retry + 1))
                .setInitialDelay(delay, TimeUnit.SECONDS)
                .build()
        WorkManager.getInstance(app)
            .enqueueUniqueWork(RETRY, if (retry == 0) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE, next)
    }

    companion object {
        private var instance: Broker? = null

        @Synchronized fun of(ctx: Context) = instance ?: Broker(ctx.applicationContext).also { instance = it }
    }
}

class HintWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork() =
        runCatching {
                Broker.of(applicationContext).call {
                    system()
                    hint(inputData.getInt("retry", 1))
                }
                Result.success()
            }
            .getOrElse { Result.retry() }
}

class NotificationPackages : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.data?.schemeSpecificPart != CLIENT ||
            intent.action == Intent.ACTION_PACKAGE_REMOVED && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false))
            return
        val pending = goAsync()
        kotlin.concurrent.thread {
            try {
                Broker.of(context).call { if (intent.action == Intent.ACTION_PACKAGE_REMOVED) forget() else system() }
            } finally {
                pending.finish()
            }
        }
    }
}

class LayerNotificationListener : NotificationListenerService() {
    private var token = 0L

    override fun onListenerConnected() = Broker.of(this).connect(this, ++token)

    override fun onListenerDisconnected() = Broker.of(this).disconnect(this)

    override fun onNotificationPosted(sbn: StatusBarNotification) = Broker.of(this).event(this, token, sbn, false)

    override fun onNotificationRemoved(sbn: StatusBarNotification) = Broker.of(this).event(this, token, sbn, true)

    override fun onDestroy() {
        Broker.of(this).disconnect(this)
        super.onDestroy()
    }
}

class NotificationBrokerService : Service() {
    private val binder =
        object : ILayerNotifications.Stub() {
            private fun request(action: Broker.() -> JSONObject): String {
                verifyCaller()
                val token = Binder.clearCallingIdentity()
                return try {
                    val raw = Broker.of(this@NotificationBrokerService).call(action).toString()
                    if (raw.toByteArray().size <= MAX) raw else errorReply("TOO_LARGE").toString()
                } catch (_: Exception) {
                    errorReply("INVALID").toString()
                } finally {
                    Binder.restoreCallingIdentity(token)
                }
            }

            override fun version(): Int {
                verifyCaller()
                return 1
            }

            override fun replace(generation: Long, subscriptionsJson: String) = request { replace(generation, subscriptionsJson) }

            override fun drain(limit: Int) = request { drain(limit) }

            override fun ack(eventIdsJson: String) = request { ack(eventIdsJson) }

            override fun recent(packageName: String, limit: Int) = request { recent(packageName, limit) }
        }

    override fun onBind(intent: Intent) = binder
}
