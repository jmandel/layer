package dev.mandel.layer.client.inference

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import dev.mandel.layer.client.LayerClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin consumer SDK for Personal Layer's shared inference service (`:inference` process).
 *
 * Keeps consumer apps free of provider SDKs, HTTP stacks, and multi-GB model storage.
 * If Layer isn't installed or is an older version without `InferenceService`, calls return
 * clean `LAYER_UNAVAILABLE` / null results so apps degrade seamlessly standalone (§11).
 */
class LayerInference(context: Context) {
    private val appContext = context.applicationContext
    private val bindLock = Mutex()

    @Volatile
    private var boundService: ILayerInference? = null
    @Volatile
    private var activeConn: ServiceConnection? = null

    suspend fun capabilities(timeoutMs: Long = 5_000L): Capabilities? = withContext(Dispatchers.IO) {
        if (!isAvailable(appContext)) return@withContext null
        val svc = bindOrNull(timeoutMs) ?: return@withContext null
        val protoVersion = runCatching { svc.protocolVersion }.getOrElse { t ->
            if (t is DeadObjectException) clearDeadService(svc)
            return@withContext null
        }
        if (protoVersion < InferenceWire.PROTOCOL_VERSION) return@withContext null

        val result = CompletableDeferred<Capabilities?>()
        val deathRecipient = IBinder.DeathRecipient {
            clearDeadService(svc)
            result.complete(null)
        }
        val binder = svc.asBinder()
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (_: RemoteException) {
            clearDeadService(svc)
            return@withContext null
        }

        val cb = object : IInferenceCallback.Stub() {
            override fun onEvent(event: Bundle) {
                if (event.getString(InferenceWire.KEY_TYPE) == InferenceWire.TYPE_CAPABILITIES) {
                    runCatching { InferenceWire.decodeCapabilities(event) }
                        .onSuccess { result.complete(it) }
                        .onFailure { result.complete(null) }
                } else {
                    result.complete(null)
                }
            }
        }
        try {
            svc.getCapabilities(cb)
            withTimeout(timeoutMs) { result.await() }
        } catch (t: Throwable) {
            if (t is DeadObjectException) clearDeadService(svc)
            null
        } finally {
            runCatching { binder.unlinkToDeath(deathRecipient, 0) }
        }
    }

    /**
     * Streams inference events from Layer's `:inference` process.
     * Cancelling flow collection immediately invokes remote `cancel(requestId)`.
     * When [closeInputFdsAfterSubmit] is true, input [Part] FDs are guaranteed to be closed even
     * on early returns, bind failures, encode failures, or cancellation.
     */
    fun generate(request: InferenceRequest, closeInputFdsAfterSubmit: Boolean = true): Flow<InferenceEvent> = callbackFlow {
        val inputFds = collectInputFds(request)
        val fdsClosed = AtomicBoolean(false)
        fun closeInputFdsOnce() {
            if (closeInputFdsAfterSubmit && fdsClosed.compareAndSet(false, true)) {
                for (fd in inputFds) runCatching { fd.close() }
            }
        }

        try {
            if (!isAvailable(appContext)) {
                closeInputFdsOnce()
                trySend(
                    InferenceEvent.Failed(
                        InferenceError(InferenceErrorCode.LAYER_UNAVAILABLE, "Layer inference service isn't installed."),
                    ),
                )
                close()
                return@callbackFlow
            }

            val svc = bindOrNull(6_000L)
            if (svc == null) {
                closeInputFdsOnce()
                trySend(
                    InferenceEvent.Failed(
                        InferenceError(InferenceErrorCode.LAYER_UNAVAILABLE, "Couldn't connect to Layer inference service."),
                    ),
                )
                close()
                return@callbackFlow
            }

            val protoVersion = runCatching { svc.protocolVersion }.getOrElse { t ->
                if (t is DeadObjectException) clearDeadService(svc)
                -1
            }
            if (protoVersion < InferenceWire.PROTOCOL_VERSION) {
                closeInputFdsOnce()
                trySend(
                    InferenceEvent.Failed(
                        InferenceError(
                            if (protoVersion < 0) InferenceErrorCode.INTERRUPTED else InferenceErrorCode.VERSION_UNSUPPORTED,
                            if (protoVersion < 0) "Layer inference service disconnected."
                            else "Layer inference protocol version ($protoVersion) is unsupported.",
                        ),
                    ),
                )
                close()
                return@callbackFlow
            }

            val requestId = UUID.randomUUID().toString()
            val terminalSeen = AtomicBoolean(false)
            val deathRecipient = IBinder.DeathRecipient {
                clearDeadService(svc)
                if (terminalSeen.compareAndSet(false, true)) {
                    trySend(
                        InferenceEvent.Failed(
                            InferenceError(InferenceErrorCode.INTERRUPTED, "Layer inference process restarted."),
                        ),
                    )
                    close()
                }
            }

            val binder = svc.asBinder()
            try {
                binder.linkToDeath(deathRecipient, 0)
            } catch (_: RemoteException) {
                clearDeadService(svc)
                closeInputFdsOnce()
                if (terminalSeen.compareAndSet(false, true)) {
                    trySend(
                        InferenceEvent.Failed(
                            InferenceError(InferenceErrorCode.INTERRUPTED, "Layer inference service disconnected."),
                        ),
                    )
                    close()
                }
                return@callbackFlow
            }

            val cb = object : IInferenceCallback.Stub() {
                override fun onEvent(event: Bundle) {
                    val decoded = runCatching { InferenceWire.decodeEvent(event) }.getOrNull() ?: return
                    val isTerminal = decoded is InferenceEvent.Completed ||
                        decoded is InferenceEvent.Failed ||
                        decoded is InferenceEvent.Cancelled
                    if (isTerminal) {
                        if (terminalSeen.compareAndSet(false, true)) {
                            trySend(decoded)
                            close()
                        }
                    } else if (!terminalSeen.get()) {
                        trySend(decoded)
                    }
                }
            }

            val (wireBundle, fds) = try {
                InferenceWire.encodeRequest(request)
            } catch (_: Throwable) {
                closeInputFdsOnce()
                runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                if (terminalSeen.compareAndSet(false, true)) {
                    trySend(
                        InferenceEvent.Failed(
                            InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Couldn't encode inference request."),
                        ),
                    )
                    close()
                }
                return@callbackFlow
            }

            try {
                svc.submit(requestId, wireBundle, fds, cb)
            } catch (t: Throwable) {
                if (t is DeadObjectException) clearDeadService(svc)
                runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                if (terminalSeen.compareAndSet(false, true)) {
                    trySend(
                        InferenceEvent.Failed(
                            InferenceError(InferenceErrorCode.INTERRUPTED, "Couldn't submit inference request."),
                        ),
                    )
                    close()
                }
                return@callbackFlow
            } finally {
                closeInputFdsOnce()
            }

            awaitClose {
                closeInputFdsOnce()
                runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                if (!terminalSeen.get()) {
                    runCatching { svc.cancel(requestId) }
                }
            }
        } finally {
            closeInputFdsOnce()
        }
    }.buffer(Channel.UNLIMITED)

    fun settingsIntent(): Intent = Intent()
        .setClassName(LayerClient.LAYER_PACKAGE, AI_SETTINGS_ACTIVITY)

    fun accessIntent(): Intent = LayerClient.accessIntent()

    fun unbind() {
        val conn = activeConn
        activeConn = null
        boundService = null
        if (conn != null) {
            runCatching { appContext.unbindService(conn) }
        }
    }

    private fun clearDeadService(svc: ILayerInference) {
        if (boundService === svc) {
            boundService = null
        }
    }

    private fun collectInputFds(request: InferenceRequest): List<ParcelFileDescriptor> = buildList {
        for (p in request.parts) {
            when (p) {
                is Part.Image -> add(p.fd)
                is Part.Audio -> add(p.fd)
                is Part.TextFile -> add(p.fd)
                is Part.Text -> Unit
            }
        }
    }

    private suspend fun bindOrNull(timeoutMs: Long): ILayerInference? = bindLock.withLock {
        val existing = boundService
        if (existing != null && existing.asBinder().isBinderAlive) return existing

        // Always unbind any stale ServiceConnection before rebinding.
        unbind()

        val deferred = CompletableDeferred<ILayerInference?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (activeConn !== this) return
                val iface = ILayerInference.Stub.asInterface(service)
                boundService = iface
                if (!deferred.isCompleted) deferred.complete(iface)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (activeConn !== this) return
                boundService = null
            }

            override fun onBindingDied(name: ComponentName?) {
                if (activeConn !== this) return
                boundService = null
                if (!deferred.isCompleted) deferred.complete(null)
            }

            override fun onNullBinding(name: ComponentName?) {
                if (activeConn !== this) return
                boundService = null
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }

        activeConn = conn
        val intent = Intent().setClassName(LayerClient.LAYER_PACKAGE, SERVICE_CLASS)
        val ok = runCatching {
            appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!ok) {
            if (activeConn === conn) activeConn = null
            runCatching { appContext.unbindService(conn) }
            return null
        }
        try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (_: Throwable) {
            if (activeConn === conn) unbind()
            null
        }
    }

    companion object {
        const val SERVICE_CLASS = "dev.mandel.layer.inference.InferenceService"
        const val AI_SETTINGS_ACTIVITY = "dev.mandel.layer.inference.ui.AiModelsActivity"

        /** Fast PackageManager check without starting or binding `:inference`. */
        fun isAvailable(ctx: Context): Boolean = runCatching {
            val intent = Intent().setClassName(LayerClient.LAYER_PACKAGE, SERVICE_CLASS)
            ctx.applicationContext.packageManager.resolveService(intent, 0) != null
        }.getOrDefault(false)
    }
}
