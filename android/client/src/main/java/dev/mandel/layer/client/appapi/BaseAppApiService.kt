package dev.mandel.layer.client.appapi

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

internal class Requests {
    private val running = ConcurrentHashMap<Pair<Int, String>, Job>()
    fun start(uid: Int, id: String, job: Job) {
        val key = uid to id
        if (running.putIfAbsent(key, job) != null) return job.cancel()
        job.invokeOnCompletion { running.remove(key, job) }
        job.start()
    }
    fun cancel(uid: Int, id: String) { running[uid to id]?.cancel() }
}

internal fun trustedCaller(sameUser: Boolean, packages: Array<String>?, signed: Boolean) =
    sameUser && packages?.singleOrNull() == HELM_PACKAGE && signed

abstract class BaseAppApiService : Service() {
    protected abstract fun register(api: AppApiRegistry)
    private val registry by lazy { AppApiRegistry().also(::register) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = Requests()
    private val binder = object : ILayerAppApi.Stub() {
        override fun describe(id: String, reply: ILayerAppReply) =
            submit(Binder.getCallingUid(), id, null, null, reply)
        override fun invoke(id: String, json: String, input: ParcelFileDescriptor?, reply: ILayerAppReply) =
            submit(Binder.getCallingUid(), id, json, input, reply)
        override fun cancel(id: String) = requests.cancel(Binder.getCallingUid(), id)
    }

    private fun submit(uid: Int, id: String, json: String?, input: ParcelFileDescriptor?, reply: ILayerAppReply) {
        if (id.length !in 1..128) { input?.close(); return }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // Close a blocked reader on cancellation, even before the handler unwinds.
            val reader = input?.let { fd ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { runCatching { fd.close() } }
                }
            }
            fun send(body: JSONObject, fd: ParcelFileDescriptor? = null) {
                val wire = body.toString()
                if (wire.toByteArray().size > MAX_RESPONSE_BYTES)
                    throw AppApiError("TOO_LARGE", "Reduce limit or maxChars")
                reply.onResult(id, wire, fd)
            }
            try {
                check(!excluded(packageName) && trustedCaller(
                    UserHandle.getUserHandleForUid(uid) == android.os.Process.myUserHandle(),
                    packageManager.getPackagesForUid(uid),
                    packageManager.checkSignatures(packageName, HELM_PACKAGE) == PackageManager.SIGNATURE_MATCH))
                require(json == null || json.toByteArray().size <= MAX_REQUEST_BYTES)
                val request = json?.let(::JSONObject)
                val name = request?.getString("method")
                val method = name?.let { registry[it] }
                val access = if (method?.mutating == true) AppApiAccess.CHANGE else AppApiAccess.VIEW
                if (!LayerAppApiAuth.checkGrant(this@BaseAppApiService, HELM_PACKAGE, packageName, access, name))
                    throw AppApiError("ACCESS_DENIED", "Check permission in Layer → Apps with access")
                ensureActive()
                require(input == null || method?.acceptsInputFd == true)
                val result = if (method == null) AppApiResult(registry.describe())
                    else method.handler(request.getJSONObject("args"), input)
                result.output.use {
                    ensureActive()
                    require(it == null || method?.returnsOutputFd == true)
                    send(JSONObject().put("data", result.data), it)
                }
            } catch (e: Exception) {
                ensureActive()
                val error = e as? AppApiError
                runCatching { send(JSONObject().put("error", error?.code ?: "FAILED")
                    .put("message", error?.message?.take(500) ?: "App request failed")) }
            } finally {
                reader?.cancel()
            }
        }
        job.invokeOnCompletion { runCatching { input?.close() } }
        requests.start(uid, id, job)
    }

    final override fun onBind(intent: Intent) = binder
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
