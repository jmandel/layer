package dev.mandel.layer.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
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
private const val RECONNECT_GAP_THRESHOLD_MS = 60_000L

internal fun Context.verifyCaller() {
    val uid = Binder.getCallingUid()
    if (UserHandle.getUserHandleForUid(uid) != Process.myUserHandle() || packageManager.getPackagesForUid(uid)?.singleOrNull() != CLIENT)
        throw SecurityException("Unauthorized client")
}

private fun StatusBarNotification.extract(): Post? =
    runCatching {
            if (user != Process.myUserHandle() || !sourceAllowed(packageName)) return null
            val n = notification
            fun field(k: String): String {
                val value = n.extras.get(k) ?: return ""
                if (value !is CharSequence) return ""
                return value.toString().take(16384)
            }
            val small = field(Notification.EXTRA_TEXT)
            val large = field(Notification.EXTRA_BIG_TEXT)
            if (n.channelId.isNullOrBlank() || n.channelId.length > 256 || (n.category?.length ?: 0) > 256) return null
            val rawMessages =
                @Suppress("DEPRECATION")
                (n.extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: emptyArray()).mapNotNull { p ->
                    val b = p as? Bundle ?: return@mapNotNull null
                    val body = (b.getCharSequence("text")?.toString() ?: "").trim().take(1024)
                    if (body.isEmpty()) return@mapNotNull null
                    val sender =
                        @Suppress("DEPRECATION")
                        (b.getParcelable("sender_person") as? Person)?.name?.toString()
                            ?: b.getCharSequence("sender")?.toString()
                            ?: ""
                    JSONObject()
                        .put("sender", sender.trim().take(128))
                        .put("text", body)
                        .put("time", b.getLong("time", postTime))
                }.takeLast(12)
            val rawLines =
                (n.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) ?: emptyArray())
                    .mapNotNull { it?.toString()?.trim()?.take(256)?.takeIf(String::isNotEmpty) }
                    .take(16)
            val rawActions =
                (n.actions ?: emptyArray()).mapIndexedNotNull { idx, a ->
                    val title = a.title?.toString()?.trim().orEmpty().take(80)
                    if (title.isEmpty() || a.actionIntent == null) return@mapIndexedNotNull null
                    val hasReply = a.remoteInputs?.any { it.allowFreeFormInput } == true
                    JSONObject()
                        .put("id", "action-$idx")
                        .put("title", title)
                        .put("reply", hasReply)
                        .put("opensApp", if (hasReply) false else a.actionIntent.isActivity)
                }
            val body = large.ifBlank { small }.ifBlank { rawMessages.lastOrNull()?.optString("text").orEmpty() }
                .ifBlank { rawLines.joinToString("\n") }
            Post(
                    packageName,
                    key,
                    n.channelId,
                    n.category,
                    field(Notification.EXTRA_TITLE),
                    body,
                    postTime,
                    isOngoing,
                    n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
                    rawMessages,
                    rawLines,
                    rawActions)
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
    private var disconnectedAt = 0L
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
        for (g in store.grants()) if (g.state != "NONE" && g.signer != signer) {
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
        val g = when {
            old?.state == "DENIED" -> old
            system != "OFF" -> store.ensureAllowed(pkg, scope, signer, reason)
            else -> old
        }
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
                if (!reconnect) disconnectedAt = System.currentTimeMillis()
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
            val posts = active.mapNotNull { it.extract() }
            baseline.connect(posts)
            listener = service
            connection = token
            store.reconcile(posts)
            val gapMs = if (reconnect && disconnectedAt > 0L) (System.currentTimeMillis() - disconnectedAt).coerceAtLeast(0L) else 0L
            if (reconnect && gapMs >= RECONNECT_GAP_THRESHOLD_MS) store.gap(gapMs)
            reconnect = false
            disconnectedAt = 0L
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
                if (!reconnect) disconnectedAt = System.currentTimeMillis()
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

    private fun findActive(pkg: String, keyHash: String): StatusBarNotification? =
        listener?.activeNotifications?.firstOrNull {
            it.user == Process.myUserHandle() && it.packageName == pkg && sha(it.key) == keyHash
        }

    fun reply(pkg: String, keyHash: String, contentHash: String, actionId: String, text: String): JSONObject {
        require(sourceAllowed(pkg) && keyHash.isNotBlank() && text.isNotBlank() && text.length <= 4000)
        if (system() != "ON") return errorReply(if (granted()) "DISCONNECTED" else "OFF")
        if (store.grant(pkg, "RECENT")?.state == "DENIED" || store.grant(pkg, "MATCH")?.state == "DENIED")
            return errorReply("DENIED")
        val sbn = findActive(pkg, keyHash)
            ?: return errorReply("GONE").put("state", "gone")
        val post = sbn.extract()
            ?: return errorReply("UNSUPPORTED").put("state", "unsupported")
        if (contentHash.isNotBlank() && post.hash != contentHash) {
            return errorReply("STALE").put("state", "stale").put("currentHash", post.hash)
        }
        val actions = sbn.notification.actions ?: emptyArray()
        val chosen = if (actionId.isBlank()) {
            actions.withIndex().firstOrNull { (_, a) -> a.actionIntent != null && a.remoteInputs?.any { it.allowFreeFormInput } == true }
        } else {
            val idx = actionId.removePrefix("action-").toIntOrNull()
            actions.withIndex().firstOrNull { (i, a) ->
                (idx != null && i == idx || a.title?.toString()?.trim().equals(actionId.trim(), ignoreCase = true)) &&
                    a.actionIntent != null && a.remoteInputs?.any { it.allowFreeFormInput } == true
            }
        } ?: return errorReply("NO_REPLY_ACTION").put("state", "unsupported")
        val remoteInput = chosen.value.remoteInputs!!.first { it.allowFreeFormInput }
        val fillIn = Intent()
        val results = Bundle().apply { putCharSequence(remoteInput.resultKey, text) }
        RemoteInput.addResultsToIntent(arrayOf(remoteInput), fillIn, results)
        return runCatching {
            chosen.value.actionIntent.send(app, 0, fillIn)
            ok().put("state", "submitted")
                .put("deliveryVerified", false)
                .put("actionId", "action-${chosen.index}")
                .put("title", chosen.value.title?.toString().orEmpty())
        }.getOrElse {
            errorReply("SEND_FAILED").put("state", "failed").put("message", it.message.orEmpty().take(200))
        }
    }

    fun act(pkg: String, keyHash: String, contentHash: String, actionId: String): JSONObject {
        require(sourceAllowed(pkg) && keyHash.isNotBlank() && actionId.isNotBlank())
        if (system() != "ON") return errorReply(if (granted()) "DISCONNECTED" else "OFF")
        if (store.grant(pkg, "RECENT")?.state == "DENIED" || store.grant(pkg, "MATCH")?.state == "DENIED")
            return errorReply("DENIED")
        val sbn = findActive(pkg, keyHash)
            ?: return errorReply("GONE").put("state", "gone")
        val post = sbn.extract()
            ?: return errorReply("UNSUPPORTED").put("state", "unsupported")
        if (contentHash.isNotBlank() && post.hash != contentHash) {
            return errorReply("STALE").put("state", "stale").put("currentHash", post.hash)
        }
        val actions = sbn.notification.actions ?: emptyArray()
        val idx = actionId.removePrefix("action-").toIntOrNull()
        val chosen = actions.withIndex().firstOrNull { (i, a) ->
            a.actionIntent != null &&
                (idx != null && i == idx || a.title?.toString()?.trim().equals(actionId.trim(), ignoreCase = true))
        } ?: return errorReply("NO_ACTION").put("state", "unsupported")
        if (chosen.value.remoteInputs?.any { it.allowFreeFormInput } == true) {
            return errorReply("USE_REPLY").put("state", "unsupported")
        }
        return runCatching {
            chosen.value.actionIntent.send()
            ok().put("state", "submitted")
                .put("actionId", "action-${chosen.index}")
                .put("title", chosen.value.title?.toString().orEmpty())
        }.getOrElse {
            errorReply("SEND_FAILED").put("state", "failed").put("message", it.message.orEmpty().take(200))
        }
    }

    fun dismiss(pkg: String, keyHash: String): JSONObject {
        require(sourceAllowed(pkg) && keyHash.isNotBlank())
        if (system() != "ON") return errorReply(if (granted()) "DISCONNECTED" else "OFF")
        if (store.grant(pkg, "RECENT")?.state == "DENIED" || store.grant(pkg, "MATCH")?.state == "DENIED")
            return errorReply("DENIED")
        val sbn = findActive(pkg, keyHash)
            ?: return ok().put("state", "gone")
        return runCatching {
            listener!!.cancelNotification(sbn.key)
            ok().put("state", "dismissed")
        }.getOrElse {
            errorReply("DISMISS_FAILED").put("state", "failed")
        }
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
                } catch (e: Exception) {
                    android.util.Log.w("NotificationBroker", "Notification broker request failed", e)
                    errorReply("INVALID").toString()
                } finally {
                    Binder.restoreCallingIdentity(token)
                }
            }

            override fun version(): Int {
                verifyCaller()
                return 2
            }

            override fun replace(generation: Long, subscriptionsJson: String) = request { replace(generation, subscriptionsJson) }

            override fun drain(limit: Int) = request { drain(limit) }

            override fun ack(eventIdsJson: String) = request { ack(eventIdsJson) }

            override fun recent(packageName: String, limit: Int) = request { recent(packageName, limit) }

            override fun reply(packageName: String, notificationKey: String, contentHash: String, actionId: String, text: String) =
                request { reply(packageName, notificationKey, contentHash, actionId, text) }

            override fun act(packageName: String, notificationKey: String, contentHash: String, actionId: String) =
                request { act(packageName, notificationKey, contentHash, actionId) }

            override fun dismiss(packageName: String, notificationKey: String) =
                request { dismiss(packageName, notificationKey) }
        }

    override fun onBind(intent: Intent) = binder
}
