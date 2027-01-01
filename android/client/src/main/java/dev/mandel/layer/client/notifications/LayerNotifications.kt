package dev.mandel.layer.client.notifications

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

class LayerNotifications(context: Context) {
    private val app = context.applicationContext

    enum class Scope {
        MATCH,
        RECENT
    }

    suspend fun notificationStatus(packageName: String, scope: Scope) = status(packageName, scope, null, false)

    suspend fun requestNotificationAccess(packageName: String, scope: Scope, reason: String? = null) =
        status(packageName, scope, reason, true)

    private suspend fun status(pkg: String, scope: Scope, reason: String?, request: Boolean): JSONObject {
        require(reason == null || reason.length <= 240)
        return withTimeoutOrNull(5000) {
            suspendCancellableCoroutine { c ->
                pool.execute {
                    c.resume(
                        runCatching {
                                val extras =
                                    Bundle().apply {
                                        putString("scope", scope.name)
                                        putString("reason", reason)
                                    }
                                val result =
                                    app.contentResolver.call(
                                        Uri.parse("content://dev.mandel.layer.provider"),
                                        if (request) "requestNotificationAccess" else "notificationStatus",
                                        pkg,
                                        extras)
                                decode(result?.getString("json") ?: error("Unavailable"))
                            }
                            .getOrElse { disconnected() })
                }
            }
        } ?: disconnected()
    }

    suspend fun replace(generation: Long, subscriptions: JSONArray): JSONObject {
        val json = subscriptions.toString()
        if (json.toByteArray().size > MAX) return failure("TOO_LARGE")
        return call { replace(generation, json) }
    }

    suspend fun drain(limit: Int = 32) = call { drain(limit) }

    suspend fun ack(eventIds: List<String>): JSONObject {
        val json = JSONArray(eventIds).toString()
        if (json.toByteArray().size > MAX) return failure("TOO_LARGE")
        return call { ack(json) }
    }

    suspend fun recent(packageName: String, limit: Int = 10) = call { recent(packageName, limit) }

    suspend fun reply(
        packageName: String,
        notificationKey: String,
        text: String,
        contentHash: String = "",
        actionId: String = "",
    ) = call(minVersion = 2) { reply(packageName, notificationKey, contentHash, actionId, text) }

    suspend fun act(
        packageName: String,
        notificationKey: String,
        actionId: String,
        contentHash: String = "",
    ) = call(minVersion = 2) { act(packageName, notificationKey, contentHash, actionId) }

    suspend fun dismiss(packageName: String, notificationKey: String) =
        call(minVersion = 2) { dismiss(packageName, notificationKey) }

    private suspend fun call(minVersion: Int = 1, block: ILayerNotifications.() -> String): JSONObject =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            withTimeoutOrNull(5000) {
                repeat(2) {
                    var conn: ServiceConnection? = null
                    val reply =
                        try {
                            suspendCancellableCoroutine<JSONObject> { c ->
                                val connection =
                                    object : ServiceConnection {
                                        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                                            pool.execute {
                                                val result =
                                                    runCatching {
                                                            val remote = ILayerNotifications.Stub.asInterface(binder)
                                                            require(remote.version() >= minVersion)
                                                            decode(remote.block())
                                                        }
                                                        .getOrElse { disconnected() }
                                                synchronized(this) { if (c.isActive) c.resume(result) }
                                            }
                                        }

                                        @Synchronized
                                        override fun onServiceDisconnected(name: ComponentName) {
                                            if (c.isActive) c.resume(disconnected())
                                        }

                                        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)

                                        override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
                                    }
                                val intent =
                                    Intent().setClassName("dev.mandel.layer", "dev.mandel.layer.notifications.NotificationBrokerService")
                                if (runCatching { app.bindService(intent, connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false))
                                    conn = connection
                                else c.resume(disconnected())
                            }
                        } finally {
                            conn?.let { app.unbindService(it) }
                        }
                    if (reply.optString("error") != "DISCONNECTED") return@withTimeoutOrNull reply
                }
                disconnected()
            } ?: disconnected()
        }

    internal companion object {
        private val pool = Executors.newFixedThreadPool(3)
        const val MAX = 65536

        fun decode(json: String) = if (json.toByteArray().size > MAX) failure("TOO_LARGE") else JSONObject(json)

        fun failure(code: String) = JSONObject().put("ok", false).put("error", code)

        fun disconnected() = failure("DISCONNECTED")
    }
}
