package dev.mandel.layer.client.inference

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import dev.mandel.layer.client.LayerClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
        if (protoVersion < InferenceWire.MIN_PROTOCOL_VERSION) return@withContext null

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
            if (protoVersion < InferenceWire.MIN_PROTOCOL_VERSION) {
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

    /** Single-consumer PCM stream. Cancelling collection stops the remote session. */
    fun liveTranscribe(
        request: LiveAsrRequest,
        closeInputFdAfterSubmit: Boolean = true,
    ): Flow<LiveAsrEvent> = liveSession(
        label = "Live ASR",
        ownedFds = if (closeInputFdAfterSubmit) arrayOf(request.pcm16kFd) else emptyArray(),
        encode = { LiveAsrWire.encodeRequest(request) },
        decode = LiveAsrWire::decodeEvent,
        failed = { LiveAsrEvent.Failed(it) },
        isTerminal = { it is LiveAsrEvent.Failed || it is LiveAsrEvent.Cancelled },
        eofType = LiveAsrWire.TYPE_EOF,
    )

    /** Collect once to submit the socket and receive terminal status. Session traffic uses the peer socket. */
    fun openLiveVoice(
        request: LiveVoiceRequest,
        closeInputFdsAfterSubmit: Boolean = true,
    ): Flow<LiveVoiceEvent> = liveSession(
        label = "Live voice",
        ownedFds = if (closeInputFdsAfterSubmit) arrayOf(request.channelFd) else emptyArray(),
        encode = { LiveVoiceWire.encodeRequest(request) },
        decode = LiveVoiceWire::decodeEvent,
        failed = { LiveVoiceEvent.Failed(it) },
        isTerminal = { it is LiveVoiceEvent.Failed || it is LiveVoiceEvent.Closed },
    )

    /** Supply the pipe's write end and drain its read end concurrently until EOF. */
    fun synthesizeSpeech(
        request: LiveTtsRequest,
        closeInputFdAfterSubmit: Boolean = true,
    ): Flow<LiveTtsEvent> = liveSession(
        label = "on-device speech synthesis",
        ownedFds = if (closeInputFdAfterSubmit) listOfNotNull(request.pcm16kFd, request.referencePcm16kFd).toTypedArray() else emptyArray(),
        encode = { LiveTtsWire.encodeRequest(request) },
        decode = LiveTtsWire::decodeEvent,
        failed = { LiveTtsEvent.Failed(it) },
        isTerminal = { it is LiveTtsEvent.Completed || it is LiveTtsEvent.Failed || it is LiveTtsEvent.Cancelled },
        minProtocol = InferenceWire.TTS_PROTOCOL_VERSION,
    )

    suspend fun search(request: SearchRequest, timeoutMs: Long = 25_000L): SearchResult =
        withTimeoutOrNull(timeoutMs) {
            liveSession<SearchResult>(
                label = "web search",
                ownedFds = emptyArray(),
                encode = { SearchWire.encodeRequest(request) to emptyArray() },
                decode = SearchWire::decodeResult,
                failed = { SearchResult.Failed(it) },
                isTerminal = { true },
                minProtocol = InferenceWire.SEARCH_PROTOCOL_VERSION,
            ).first()
        } ?: SearchResult.Failed(InferenceError(InferenceErrorCode.NETWORK, "Search timed out."))

    private fun <E : Any> liveSession(
        label: String,
        ownedFds: Array<ParcelFileDescriptor>,
        encode: () -> Pair<Bundle, Array<ParcelFileDescriptor>>,
        decode: (Bundle) -> E?,
        failed: (InferenceError) -> E,
        isTerminal: (E) -> Boolean,
        eofType: String? = null,
        minProtocol: Int = InferenceWire.TRANSCRIPTION_PROTOCOL_VERSION,
    ): Flow<E> {
        val consumed = AtomicBoolean(false)
        return callbackFlow<E> {
            val terminal = AtomicBoolean(false)
            fun finish(event: E? = null) {
                if (terminal.compareAndSet(false, true)) {
                    if (event != null) trySend(event)
                    close()
                }
            }

            fun fail(code: InferenceErrorCode, message: String) =
                finish(failed(InferenceError(code, message)))

            if (!consumed.compareAndSet(false, true)) {
                fail(InferenceErrorCode.BUSY, "$label is single-consumer.")
                return@callbackFlow
            }

            val requestId = UUID.randomUUID().toString()
            var fdClosed = false
            fun closeInputOnce() {
                if (!fdClosed) {
                    fdClosed = true
                    ownedFds.forEach { runCatching { it.close() } }
                }
            }

            try {
                val svc = if (isAvailable(appContext)) bindOrNull(6_000L) else null
                if (svc == null) {
                    fail(InferenceErrorCode.LAYER_UNAVAILABLE, "Couldn't connect to Layer inference service.")
                    return@callbackFlow
                }
                val (bundle, fds) = try {
                    encode()
                } catch (t: Throwable) {
                    fail(InferenceErrorCode.UNSUPPORTED_INPUT, "Invalid $label request.")
                    return@callbackFlow
                }
                val binder = svc.asBinder()
                val deathRecipient = IBinder.DeathRecipient {
                    clearDeadService(svc)
                    fail(InferenceErrorCode.INTERRUPTED, "Layer inference process restarted.")
                }
                val cb = object : IInferenceCallback.Stub() {
                    override fun onEvent(event: Bundle) {
                        if (eofType != null && event.getString(InferenceWire.KEY_TYPE) == eofType) {
                            finish()
                            return
                        }
                        val decoded = runCatching { decode(event) }.getOrNull() ?: return
                        if (isTerminal(decoded)) {
                            finish(decoded)
                        } else if (!terminal.get()) {
                            trySend(decoded)
                        }
                    }
                }

                var submitted = false
                try {
                    if (svc.protocolVersion < minProtocol) {
                        fail(InferenceErrorCode.VERSION_UNSUPPORTED, "Update Layer to support $label.")
                        return@callbackFlow
                    }
                    binder.linkToDeath(deathRecipient, 0)
                    ensureActive()
                    svc.submit(requestId, bundle, fds, cb)
                    submitted = true
                    closeInputOnce()
                    awaitClose()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (t is DeadObjectException) clearDeadService(svc)
                    fail(InferenceErrorCode.INTERRUPTED, "Couldn't submit $label request.")
                } finally {
                    runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                    if (submitted && !terminal.get()) runCatching { svc.cancel(requestId) }
                }
            } finally {
                closeInputOnce()
            }
        }.buffer(Channel.UNLIMITED)
    }

    /**
     * Opens a Protocol v2 shared on-device transcription session backed by a read-only seekable
     * [ParcelFileDescriptor].
     *
     * Returns immediately; service binding and submission happen off the main thread when [TranscriptionSession.events]
     * is collected. Guarantees [request.audio] is closed on all paths when [closeAudioFdAfterSubmit] is true.
     * Supports live [TranscriptionSession.reprioritize] and [TranscriptionSession.cancel].
     */
    fun transcribe(
        request: TranscriptionRequest,
        closeAudioFdAfterSubmit: Boolean = true,
    ): TranscriptionSession {
        val requestId = UUID.randomUUID().toString()
        val fdLock = Any()
        val fdClosed = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val terminalSeen = AtomicBoolean(false)
        val consumed = AtomicBoolean(false)
        val activeService = AtomicReference<ILayerInference?>(null)
        val pendingAnchorMs = AtomicLong(Long.MIN_VALUE)
        val closeChannelFn = AtomicReference<(() -> Unit)?>(null)

        fun closeAudioFdOnce() {
            synchronized(fdLock) {
                if (closeAudioFdAfterSubmit && fdClosed.compareAndSet(false, true)) {
                    runCatching { request.audio.close() }
                }
            }
        }

        val flow: Flow<TranscriptionEvent> = callbackFlow {
            closeChannelFn.set {
                if (terminalSeen.compareAndSet(false, true)) {
                    trySend(TranscriptionEvent.Cancelled)
                    close()
                }
            }

            val claimedConsumer = synchronized(fdLock) {
                consumed.compareAndSet(false, true)
            }
            if (!claimedConsumer) {
                trySend(
                    TranscriptionEvent.Failed(
                        InferenceError(InferenceErrorCode.BUSY, "TranscriptionSession is single-consumer."),
                        resumable = false,
                    ),
                )
                close()
                return@callbackFlow
            }

            try {
                if (cancelled.get()) {
                    closeAudioFdOnce()
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(TranscriptionEvent.Cancelled)
                        close()
                    }
                    return@callbackFlow
                }

                if (!isAvailable(appContext)) {
                    closeAudioFdOnce()
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(
                            TranscriptionEvent.Failed(
                                InferenceError(InferenceErrorCode.LAYER_UNAVAILABLE, "Layer inference service isn't installed."),
                                resumable = true,
                            ),
                        )
                        close()
                    }
                    return@callbackFlow
                }

                val svc = bindOrNull(6_000L)
                if (svc == null) {
                    closeAudioFdOnce()
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(
                            TranscriptionEvent.Failed(
                                InferenceError(InferenceErrorCode.LAYER_UNAVAILABLE, "Couldn't connect to Layer inference service."),
                                resumable = true,
                            ),
                        )
                        close()
                    }
                    return@callbackFlow
                }

                if (cancelled.get()) {
                    closeAudioFdOnce()
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(TranscriptionEvent.Cancelled)
                        close()
                    }
                    return@callbackFlow
                }

                val protoVersion = runCatching { svc.protocolVersion }.getOrElse { t ->
                    if (t is DeadObjectException) clearDeadService(svc)
                    -1
                }
                if (protoVersion < InferenceWire.TRANSCRIPTION_PROTOCOL_VERSION) {
                    closeAudioFdOnce()
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(
                            TranscriptionEvent.Failed(
                                InferenceError(
                                    if (protoVersion < 0) InferenceErrorCode.INTERRUPTED else InferenceErrorCode.VERSION_UNSUPPORTED,
                                    if (protoVersion < 0) "Layer inference service disconnected."
                                    else "Update Layer to support on-device transcription (protocol v$protoVersion).",
                                ),
                                resumable = protoVersion < 0,
                            ),
                        )
                        close()
                    }
                    return@callbackFlow
                }

                val deathRecipient = IBinder.DeathRecipient {
                    clearDeadService(svc)
                    activeService.compareAndSet(svc, null)
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(
                            TranscriptionEvent.Failed(
                                InferenceError(InferenceErrorCode.INTERRUPTED, "Layer inference process restarted."),
                                resumable = true,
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
                    closeAudioFdOnce()
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(
                            TranscriptionEvent.Failed(
                                InferenceError(InferenceErrorCode.INTERRUPTED, "Layer inference service disconnected."),
                                resumable = true,
                            ),
                        )
                        close()
                    }
                    return@callbackFlow
                }

                val cb = object : IInferenceCallback.Stub() {
                    override fun onEvent(event: Bundle) {
                        val decoded = runCatching { TranscriptionWire.decodeEvent(event) }.getOrNull() ?: return
                        val isTerminal = decoded is TranscriptionEvent.Completed ||
                            decoded is TranscriptionEvent.Failed ||
                            decoded is TranscriptionEvent.Cancelled
                        if (isTerminal) {
                            activeService.compareAndSet(svc, null)
                            if (terminalSeen.compareAndSet(false, true)) {
                                trySend(decoded)
                                close()
                            }
                        } else if (!terminalSeen.get()) {
                            trySend(decoded)
                        }
                    }
                }

                val effectiveAnchor = pendingAnchorMs.getAndSet(Long.MIN_VALUE)
                    .let { if (it >= 0L) it else request.priorityAnchorMs }
                val effectiveReq = if (effectiveAnchor != request.priorityAnchorMs) {
                    request.copy(priorityAnchorMs = effectiveAnchor)
                } else {
                    request
                }

                val (wireBundle, fds) = try {
                    TranscriptionWire.encodeRequest(effectiveReq)
                } catch (t: Throwable) {
                    closeAudioFdOnce()
                    runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(
                            TranscriptionEvent.Failed(
                                InferenceError(
                                    InferenceErrorCode.UNSUPPORTED_INPUT,
                                    t.message ?: "Couldn't encode transcription request.",
                                ),
                                resumable = false,
                            ),
                        )
                        close()
                    }
                    return@callbackFlow
                }

                activeService.set(svc)
                try {
                    synchronized(fdLock) {
                        if (cancelled.get() || fdClosed.get()) {
                            activeService.compareAndSet(svc, null)
                            runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                            if (terminalSeen.compareAndSet(false, true)) {
                                trySend(TranscriptionEvent.Cancelled)
                                close()
                            }
                            return@callbackFlow
                        }
                        svc.submit(requestId, wireBundle, fds, cb)
                    }
                } catch (t: Throwable) {
                    activeService.compareAndSet(svc, null)
                    if (t is DeadObjectException) clearDeadService(svc)
                    runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(
                            TranscriptionEvent.Failed(
                                InferenceError(InferenceErrorCode.INTERRUPTED, "Couldn't submit transcription request."),
                                resumable = true,
                            ),
                        )
                        close()
                    }
                    return@callbackFlow
                } finally {
                    closeAudioFdOnce()
                }

                // Flush any reprioritize() call that raced with submit().
                val lateAnchor = pendingAnchorMs.getAndSet(Long.MIN_VALUE)
                if (lateAnchor >= 0L && !cancelled.get() && !terminalSeen.get()) {
                    runCatching { svc.reprioritize(requestId, lateAnchor) }
                }

                if (cancelled.get() && !terminalSeen.get()) {
                    runCatching { svc.cancel(requestId) }
                    if (terminalSeen.compareAndSet(false, true)) {
                        trySend(TranscriptionEvent.Cancelled)
                        close()
                    }
                    runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                    return@callbackFlow
                }

                awaitClose {
                    activeService.compareAndSet(svc, null)
                    closeAudioFdOnce()
                    runCatching { binder.unlinkToDeath(deathRecipient, 0) }
                    if (!terminalSeen.get()) {
                        runCatching { svc.cancel(requestId) }
                    }
                }
            } finally {
                closeAudioFdOnce()
            }
        }.buffer(Channel.UNLIMITED)

        return object : TranscriptionSession {
            override val events: Flow<TranscriptionEvent> = flow

            override suspend fun reprioritize(anchorMs: Long) {
                val clamped = anchorMs.coerceAtLeast(0L)
                if (cancelled.get() || terminalSeen.get()) return
                val svc = activeService.get()
                if (svc != null) {
                    withContext(Dispatchers.IO) {
                        runCatching { svc.reprioritize(requestId, clamped) }
                    }
                } else {
                    pendingAnchorMs.set(clamped)
                }
            }

            override fun cancel() {
                if (!cancelled.compareAndSet(false, true)) return
                if (!consumed.get()) {
                    synchronized(fdLock) {
                        if (!consumed.get()) {
                            closeAudioFdOnce()
                        }
                    }
                }
                val svc = activeService.getAndSet(null)
                if (svc != null && !terminalSeen.get()) {
                    runCatching { svc.cancel(requestId) }
                }
                closeChannelFn.get()?.invoke()
            }
        }
    }

    fun settingsIntent(): Intent = Intent()
        .setClassName(LayerClient.LAYER_PACKAGE, AI_SETTINGS_ACTIVITY)

    /** Best-effort hint to warm a local model into memory before the user hits Send. Never throws. */
    suspend fun prewarm(modelId: String, chat: Boolean = true) = withContext(Dispatchers.IO) {
        val cleanId = modelId.trim()
        if (cleanId.isEmpty() || !isAvailable(appContext)) return@withContext
        val svc = bindOrNull(timeoutMs = 3_000L) ?: return@withContext
        val protoVersion = runCatching { svc.protocolVersion }.getOrElse { t ->
            if (t is DeadObjectException) clearDeadService(svc)
            return@withContext
        }
        if (protoVersion < InferenceWire.PREWARM_PROTOCOL_VERSION) return@withContext
        runCatching { svc.prewarm(cleanId, chat) }.onFailure { t ->
            if (t is DeadObjectException) clearDeadService(svc)
        }
    }

    /** Searches Layer's cached/live catalogs across connected cloud accounts (protocol v5+). */
    suspend fun searchCloudModels(
        query: CloudModelSearchQuery = CloudModelSearchQuery(),
        timeoutMs: Long = 15_000L,
    ): CloudModelSearchResult = withContext(Dispatchers.IO) {
        if (!isAvailable(appContext)) {
            return@withContext CloudModelSearchResult(errorCode = "LAYER_UNAVAILABLE", error = "Layer inference service isn't installed.")
        }
        val svc = bindOrNull(timeoutMs.coerceAtMost(5_000L))
            ?: return@withContext CloudModelSearchResult(errorCode = "LAYER_UNAVAILABLE", error = "Couldn't connect to Layer inference service.")
        val protoVersion = runCatching { svc.protocolVersion }.getOrElse { t ->
            if (t is DeadObjectException) clearDeadService(svc)
            return@withContext CloudModelSearchResult(errorCode = "LAYER_UNAVAILABLE", error = "Layer inference service disconnected.")
        }
        if (protoVersion < InferenceWire.MODEL_CATALOG_PROTOCOL_VERSION) {
            return@withContext CloudModelSearchResult(errorCode = "VERSION_UNSUPPORTED", error = "Update Layer to search cloud model catalogs.")
        }
        val result = CompletableDeferred<CloudModelSearchResult>()
        val deathRecipient = IBinder.DeathRecipient {
            clearDeadService(svc)
            result.complete(CloudModelSearchResult(errorCode = "INTERRUPTED", error = "Layer inference service disconnected."))
        }
        val binder = svc.asBinder()
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (_: RemoteException) {
            clearDeadService(svc)
            return@withContext CloudModelSearchResult(errorCode = "LAYER_UNAVAILABLE", error = "Layer inference service disconnected.")
        }
        val cb = object : IInferenceCallback.Stub() {
            override fun onEvent(event: Bundle) {
                if (event.getString(InferenceWire.KEY_TYPE) == InferenceWire.TYPE_MODEL_SEARCH) {
                    runCatching { InferenceWire.decodeModelSearchResult(event) }
                        .onSuccess { result.complete(it) }
                        .onFailure { result.complete(CloudModelSearchResult(errorCode = "INVALID_RESPONSE", error = "Malformed model search response.")) }
                } else {
                    result.complete(CloudModelSearchResult(errorCode = "INVALID_RESPONSE", error = "Unexpected model search response."))
                }
            }
        }
        try {
            svc.searchCloudModels(InferenceWire.encodeModelSearchQuery(query), cb)
            withTimeout(timeoutMs) { result.await() }
        } catch (t: Throwable) {
            if (t is DeadObjectException) clearDeadService(svc)
            CloudModelSearchResult(errorCode = "FAILED", error = t.message ?: "Model search failed.")
        } finally {
            runCatching { binder.unlinkToDeath(deathRecipient, 0) }
        }
    }

    /** Adds or removes an offered model for a connected cloud account (protocol v5+). */
    suspend fun setCloudModelOffered(
        accountId: String,
        modelId: String,
        offered: Boolean,
        timeoutMs: Long = 15_000L,
    ): CloudModelOfferResult = withContext(Dispatchers.IO) {
        if (!isAvailable(appContext)) {
            return@withContext CloudModelOfferResult(accountId, modelId, offered, false, "LAYER_UNAVAILABLE", "Layer inference service isn't installed.")
        }
        val svc = bindOrNull(timeoutMs.coerceAtMost(5_000L))
            ?: return@withContext CloudModelOfferResult(accountId, modelId, offered, false, "LAYER_UNAVAILABLE", "Couldn't connect to Layer inference service.")
        val protoVersion = runCatching { svc.protocolVersion }.getOrElse { t ->
            if (t is DeadObjectException) clearDeadService(svc)
            return@withContext CloudModelOfferResult(accountId, modelId, offered, false, "LAYER_UNAVAILABLE", "Layer inference service disconnected.")
        }
        if (protoVersion < InferenceWire.MODEL_CATALOG_PROTOCOL_VERSION) {
            return@withContext CloudModelOfferResult(accountId, modelId, offered, false, "VERSION_UNSUPPORTED", "Update Layer to manage offered models.")
        }
        val result = CompletableDeferred<CloudModelOfferResult>()
        val deathRecipient = IBinder.DeathRecipient {
            clearDeadService(svc)
            result.complete(CloudModelOfferResult(accountId, modelId, offered, false, "INTERRUPTED", "Layer inference service disconnected."))
        }
        val binder = svc.asBinder()
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (_: RemoteException) {
            clearDeadService(svc)
            return@withContext CloudModelOfferResult(accountId, modelId, offered, false, "LAYER_UNAVAILABLE", "Layer inference service disconnected.")
        }
        val cb = object : IInferenceCallback.Stub() {
            override fun onEvent(event: Bundle) {
                if (event.getString(InferenceWire.KEY_TYPE) == InferenceWire.TYPE_MODEL_OFFER) {
                    runCatching { InferenceWire.decodeModelOfferResult(event) }
                        .onSuccess { result.complete(it) }
                        .onFailure { result.complete(CloudModelOfferResult(accountId, modelId, offered, false, "INVALID_RESPONSE", "Malformed model offer response.")) }
                } else {
                    result.complete(CloudModelOfferResult(accountId, modelId, offered, false, "INVALID_RESPONSE", "Unexpected model offer response."))
                }
            }
        }
        try {
            svc.setCloudModelOffered(accountId, modelId, offered, cb)
            withTimeout(timeoutMs) { result.await() }
        } catch (t: Throwable) {
            if (t is DeadObjectException) clearDeadService(svc)
            CloudModelOfferResult(accountId, modelId, offered, false, "FAILED", t.message ?: "Updating offered models failed.")
        } finally {
            runCatching { binder.unlinkToDeath(deathRecipient, 0) }
        }
    }

    /** Creates/updates/removes a configurable cloud model offer or named preset (protocol v6+). */
    suspend fun setCloudModelOffer(
        mutation: CloudModelOfferMutation,
        timeoutMs: Long = 15_000L,
    ): CloudModelOfferResult = withContext(Dispatchers.IO) {
        val needsV6 = mutation.presetId != null || mutation.hasLabel || mutation.hasOptions || mutation.modelId.startsWith("preset:")
        if (!isAvailable(appContext)) {
            return@withContext CloudModelOfferResult(mutation.accountId, mutation.modelId, false, false, "LAYER_UNAVAILABLE", "Layer inference service isn't installed.")
        }
        val svc = bindOrNull(timeoutMs.coerceAtMost(5_000L))
            ?: return@withContext CloudModelOfferResult(mutation.accountId, mutation.modelId, false, false, "LAYER_UNAVAILABLE", "Couldn't connect to Layer inference service.")
        val protoVersion = runCatching { svc.protocolVersion }.getOrElse { t ->
            if (t is DeadObjectException) clearDeadService(svc)
            return@withContext CloudModelOfferResult(mutation.accountId, mutation.modelId, false, false, "LAYER_UNAVAILABLE", "Layer inference service disconnected.")
        }
        if (protoVersion < InferenceWire.MODEL_PRESETS_PROTOCOL_VERSION) {
            if (!needsV6 && protoVersion >= InferenceWire.MODEL_CATALOG_PROTOCOL_VERSION && mutation.operation in setOf("upsert", "remove")) {
                return@withContext setCloudModelOffered(mutation.accountId, mutation.modelId, mutation.operation == "upsert", timeoutMs)
            }
            return@withContext CloudModelOfferResult(
                mutation.accountId, mutation.modelId, false, false, "VERSION_UNSUPPORTED",
                "Update Layer to configure model options or presets.",
            )
        }
        val result = CompletableDeferred<CloudModelOfferResult>()
        val deathRecipient = IBinder.DeathRecipient {
            clearDeadService(svc)
            result.complete(CloudModelOfferResult(mutation.accountId, mutation.modelId, false, false, "INTERRUPTED", "Layer inference service disconnected."))
        }
        val binder = svc.asBinder()
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (_: RemoteException) {
            clearDeadService(svc)
            return@withContext CloudModelOfferResult(mutation.accountId, mutation.modelId, false, false, "LAYER_UNAVAILABLE", "Layer inference service disconnected.")
        }
        val cb = object : IInferenceCallback.Stub() {
            override fun onEvent(event: Bundle) {
                if (event.getString(InferenceWire.KEY_TYPE) == InferenceWire.TYPE_MODEL_OFFER) {
                    runCatching { InferenceWire.decodeModelOfferResult(event) }
                        .onSuccess { result.complete(it) }
                        .onFailure { result.complete(CloudModelOfferResult(mutation.accountId, mutation.modelId, false, false, "INVALID_RESPONSE", "Malformed model offer response.")) }
                } else {
                    result.complete(CloudModelOfferResult(mutation.accountId, mutation.modelId, false, false, "INVALID_RESPONSE", "Unexpected model offer response."))
                }
            }
        }
        try {
            svc.setCloudModelOffer(InferenceWire.encodeModelOfferMutation(mutation), cb)
            withTimeout(timeoutMs) { result.await() }
        } catch (t: Throwable) {
            if (t is DeadObjectException) clearDeadService(svc)
            CloudModelOfferResult(mutation.accountId, mutation.modelId, false, false, "FAILED", t.message ?: "Updating model offer failed.")
        } finally {
            runCatching { binder.unlinkToDeath(deathRecipient, 0) }
        }
    }

    /** Deep-links into Layer's AI & Models 1-tap approval banner for [requestingPackage]. */
    fun requestAccessIntent(requestingPackage: String = appContext.packageName): Intent = Intent(ACTION_REQUEST_ACCESS)
        .setClassName(LayerClient.LAYER_PACKAGE, AI_SETTINGS_ACTIVITY)
        .putExtra(EXTRA_REQUESTING_PACKAGE, requestingPackage)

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
        val bindFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Context.BIND_AUTO_CREATE or Context.BIND_INCLUDE_CAPABILITIES
        } else {
            Context.BIND_AUTO_CREATE
        }
        val ok = runCatching {
            appContext.bindService(intent, conn, bindFlags)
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
        const val ACTION_REQUEST_ACCESS = "dev.mandel.layer.action.REQUEST_AI_ACCESS"
        const val EXTRA_REQUESTING_PACKAGE = "dev.mandel.layer.extra.REQUESTING_PACKAGE"

        /** Fast PackageManager check without starting or binding `:inference`. */
        fun isAvailable(ctx: Context): Boolean = runCatching {
            val intent = Intent().setClassName(LayerClient.LAYER_PACKAGE, SERVICE_CLASS)
            ctx.applicationContext.packageManager.resolveService(intent, 0) != null
        }.getOrDefault(false)
    }
}
