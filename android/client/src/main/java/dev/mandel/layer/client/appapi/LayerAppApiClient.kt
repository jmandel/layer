package dev.mandel.layer.client.appapi

import android.content.*
import android.content.pm.PackageManager
import android.os.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException

class LayerAppApiClient(private val context: Context) {
    class App internal constructor(val id: String, val component: ComponentName) {
        val pkg get() = component.packageName
    }

    fun discover(): List<App> {
        val pm = context.packageManager
        return pm.queryIntentServices(Intent(ACTION_APP_API), PackageManager.GET_META_DATA).mapNotNull {
            val s = it.serviceInfo ?: return@mapNotNull null
            val id = s.metaData?.getString(META_API_ID) ?: return@mapNotNull null
            if (excluded(s.packageName) || !s.exported || s.permission != "dev.mandel.layer.ACCESS" ||
                !id.matches(Regex("[a-z][a-z0-9_]{0,31}")) || s.packageName != "dev.mandel.layer.$id" ||
                s.metaData.get(META_API_VERSION)?.toString() != "1" ||
                pm.checkSignatures(context.packageName, s.packageName) != PackageManager.SIGNATURE_MATCH) null
            else App(id, ComponentName(s.packageName, s.name))
        }.groupBy { it.id }.values.mapNotNull { it.singleOrNull() }
    }

    data class Grants(val levels: Map<String, AppApiAccess>, val requestable: Set<String>)

    fun grants(): Grants {
        val response = LayerAppApiAuth.call(context, "app_api_list_grants")
        val b = checkNotNull(response.getBundle("grants"))
        return Grants(b.keySet().associateWith { AppApiAccess.parse(b.getString(it)) },
            response.getStringArray("requestable").orEmpty().toSet())
    }

    fun requestAccess(app: App) = LayerAppApiAuth.call(context, "app_api_request_access",
        Bundle().apply { putString("targetPackage", app.pkg) })

    suspend fun describe(app: App, timeoutMs: Long): JSONObject =
        exchange(app, null, null, false, timeoutMs).data

    // Input is borrowed until return. The caller owns the returned descriptor.
    suspend fun invoke(app: App, method: JSONObject, args: JSONObject, input: ParcelFileDescriptor?, timeoutMs: Long) =
        exchange(app, JSONObject().put("method", method.getString("name")).put("args", args).toString(),
            input, method.getBoolean("network"), timeoutMs)

    private suspend fun exchange(app: App, json: String?, input: ParcelFileDescriptor?, network: Boolean,
                                 timeoutMs: Long): AppApiResult {
        require(json == null || json.toByteArray().size <= MAX_REQUEST_BYTES) { "Request too large" }
        val id = UUID.randomUUID().toString()
        val remote = AtomicReference<ILayerAppApi>()
        val output = AtomicReference<ParcelFileDescriptor>()
        val done = AtomicBoolean()
        var bound = false
        lateinit var connection: ServiceConnection
        lateinit var death: IBinder.DeathRecipient
        try {
            val data = withTimeout(timeoutMs) {
                suspendCancellableCoroutine<JSONObject> { cont ->
                    fun fail(e: Exception) {
                        if (done.compareAndSet(false, true)) cont.resumeWithException(e)
                    }
                    fun lost() = fail(IllegalStateException("App service unavailable"))
                    death = IBinder.DeathRecipient { lost() }
                    val reply = object : ILayerAppReply.Stub() {
                        override fun onResult(requestId: String, wire: String, fd: ParcelFileDescriptor?) {
                            if (id != requestId || !done.compareAndSet(false, true)) { fd?.close(); return }
                            output.set(fd)
                            if (!cont.isActive) { output.getAndSet(null)?.close(); return }
                            cont.resumeWith(runCatching {
                                require(wire.toByteArray().size <= MAX_RESPONSE_BYTES)
                                val body = JSONObject(wire)
                                if (body.has("error")) throw AppApiError(body.getString("error"), body.optString("message"))
                                if (json == null) require(fd == null)
                                body.getJSONObject("data")
                            })
                        }
                    }
                    connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                            if (!cont.isActive || done.get()) return
                            try {
                                val api = ILayerAppApi.Stub.asInterface(binder)
                                binder.linkToDeath(death, 0)
                                remote.set(api)
                                if (!cont.isActive) {
                                    binder.unlinkToDeath(death, 0)
                                    return
                                }
                                if (json == null) api.describe(id, reply) else api.invoke(id, json, input, reply)
                                if (!cont.isActive && !done.get()) api.cancel(id)
                            } catch (e: Exception) { fail(e) }
                        }
                        override fun onServiceDisconnected(name: ComponentName) = lost()
                        override fun onBindingDied(name: ComponentName) = lost()
                        override fun onNullBinding(name: ComponentName) = lost()
                    }
                    cont.invokeOnCancellation { runCatching { remote.get()?.cancel(id) } }
                    bound = context.bindService(Intent(ACTION_APP_API).setComponent(app.component), connection,
                        Context.BIND_AUTO_CREATE or (if (network) Context.BIND_INCLUDE_CAPABILITIES else 0))
                    if (!bound) lost()
                }
            }
            return AppApiResult(data, output.getAndSet(null))
        } finally {
            output.getAndSet(null)?.close()
            runCatching { remote.get()?.asBinder()?.unlinkToDeath(death, 0) }
            if (bound) runCatching { context.unbindService(connection) }
        }
    }
}
