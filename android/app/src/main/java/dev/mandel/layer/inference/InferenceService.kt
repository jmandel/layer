package dev.mandel.layer.inference

import android.app.ActivityManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.IInferenceCallback
import dev.mandel.layer.client.inference.ILayerInference
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.LiveAsrEvent
import dev.mandel.layer.client.inference.LiveAsrWire
import dev.mandel.layer.client.inference.LiveTtsEvent
import dev.mandel.layer.client.inference.LiveTtsVoice
import dev.mandel.layer.inference.tts.VoiceCloneStore
import dev.mandel.layer.client.inference.LiveTtsWire
import dev.mandel.layer.client.inference.SynthesisCapability
import dev.mandel.layer.inference.tts.TtsEngine
import dev.mandel.layer.client.inference.LiveVoiceChannel
import dev.mandel.layer.client.inference.LiveVoiceEvent
import dev.mandel.layer.client.inference.LiveVoiceWire
import dev.mandel.layer.client.inference.ModelInfo
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.SearchResult
import dev.mandel.layer.client.inference.SearchWire
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.client.inference.TranscriptionCapability
import dev.mandel.layer.client.inference.TranscriptionEvent
import dev.mandel.layer.client.inference.TranscriptionWire
import dev.mandel.layer.inference.asr.ActiveTranscriptionHandle
import dev.mandel.layer.inference.asr.LiveAsrEngine
import dev.mandel.layer.inference.asr.ParakeetRecognizer
import dev.mandel.layer.inference.asr.ThermalGovernor
import dev.mandel.layer.inference.asr.TranscriptionEngine
import dev.mandel.layer.inference.live.GeminiLiveBridge
import dev.mandel.layer.inference.live.GptLiveBridge
import dev.mandel.layer.inference.providers.ChatGptAuth
import dev.mandel.layer.inference.providers.GemmaEngine
import dev.mandel.layer.inference.providers.OpenAiResponsesEngine
import dev.mandel.layer.inference.providers.OpenRouterEngine
import dev.mandel.layer.inference.search.SearchProviders
import dev.mandel.layer.inference.providers.ResolvedConversation
import dev.mandel.layer.inference.providers.ResolvedInputPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated `:inference` bound AIDL service inside `dev.mandel.layer`.
 *
 * - Enforces single-package UID verification, per-app grants (`localAllowed`, `cloudAllowed`),
 *   and hard-coded cloud prohibition for Pass (`dev.mandel.layer.pass`) and Codes (`dev.mandel.layer.totp`).
 * - Gates cloud account reads & `SMART_CLOUD` defaults strictly behind `canUseCloud`.
 * - Dispatches Protocol v2 `task = "transcribe"` BEFORE `materializeParts()` so multi-hour podcast
 *   audio streams directly from a seekable read-only `ParcelFileDescriptor` (strictly `LOCAL_ONLY`).
 * - Coordinates Gemma 4 and the speech engines through [LocalInferenceScheduler] so they never hold
 *   resident native sessions concurrently, while allowing up to 2 concurrent cloud calls.
 * - Immediately cancels work on `cancel(requestId)` or client death (`linkToDeath`) without
 *   cross-cancelling unrelated local runtimes, and supports UID-authorized `reprioritize()`.
 * - Auto-unloads idle local models after 90 seconds and on `onTrimMemory` / `onLowMemory` / `onDestroy`.
 */
class InferenceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: InferenceStore
    private lateinit var gemma: GemmaEngine
    private lateinit var parakeet: ParakeetRecognizer
    private lateinit var thermalGovernor: ThermalGovernor
    private lateinit var localScheduler: LocalInferenceScheduler
    private lateinit var ttsEngine: TtsEngine
    private lateinit var liveAsrEngine: LiveAsrEngine
    private lateinit var transcriptionEngine: TranscriptionEngine
    private lateinit var openRouter: OpenRouterEngine
    private lateinit var chatGptAuth: ChatGptAuth
    private lateinit var openAi: OpenAiResponsesEngine

    private val cloudGate = Semaphore(8)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeGemmaJobs = ConcurrentHashMap<String, Boolean>()
    private val activeTranscriptions = ConcurrentHashMap<String, ActiveTranscriptionHandle>()
    private val catalogRefreshes = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Result<CachedCloudCatalog>>>()
    private val prewarmLock = Any()
    private var prewarmJob: Job? = null
    private var prewarmModelId: String? = null

    override fun onCreate() {
        super.onCreate()
        store = InferenceStore.shared(this)
        gemma = GemmaEngine(this)
        parakeet = ParakeetRecognizer(this)
        thermalGovernor = ThermalGovernor()
        localScheduler = LocalInferenceScheduler(
            unloadGemma = { gemma.unloadNow() },
            unloadAsr = { parakeet.unloadNow() },
            unloadTts = { ttsEngine.unloadNow() },
            canAdmit = ::hasSafeMemoryHeadroom,
            dwellMs = 20_000L,
            scope = scope,
        )
        ttsEngine = TtsEngine(
            context = this,
            scheduler = localScheduler,
            preferredTtsModelIdProvider = { store.getPreferredTtsModelId() },
            canAdmitModel = ::hasSafeTtsMemoryHeadroom,
        )
        liveAsrEngine = LiveAsrEngine(this, localScheduler, parakeet)
        transcriptionEngine = TranscriptionEngine(
            context = this,
            scheduler = localScheduler,
            thermalGovernor = thermalGovernor,
            recognizer = parakeet,
            preferredAsrModelIdProvider = { store.getPreferredAsrModelId() },
        )
        openRouter = OpenRouterEngine()
        chatGptAuth = ChatGptAuth(store)
        openAi = OpenAiResponsesEngine(chatGptAuth)

        // Periodic idle unload for local model weights (returns multi-GB RAM when unused).
        scope.launch {
            while (isActive) {
                delay(30_000L)
                runCatching {
                    gemma.unloadIfIdle(IDLE_UNLOAD_MS)
                    if (!gemma.isLoaded) localScheduler.markUnloaded(LocalModelSlot.GEMMA)
                }
                runCatching {
                    transcriptionEngine.unloadIfIdle(IDLE_UNLOAD_MS)
                }
                runCatching {
                    // Check live ASR under the same lock as eviction so a call cannot start in between.
                    localScheduler.unloadIfIdle(LocalModelSlot.TTS, skipDuringLiveAsr = true) {
                        ttsEngine.unloadIfIdle(IDLE_UNLOAD_MS)
                    }
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val critical = level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE
        val soft = level == TRIM_MEMORY_RUNNING_LOW ||
            level == TRIM_MEMORY_BACKGROUND ||
            level == TRIM_MEMORY_MODERATE
        if (!critical && !soft) return
        Log.i(TAG, "onTrimMemory level=$level critical=$critical loaded=${gemma.isLoaded}")
        scope.launch {
            runCatching {
                if (critical) {
                    localScheduler.unloadAllNow()
                } else {
                    // Never evict an actively used model mid-chat between tool calls; only trim after idle.
                    gemma.unloadIfIdle(SOFT_TRIM_IDLE_MS)
                    if (!gemma.isLoaded) localScheduler.markUnloaded(LocalModelSlot.GEMMA)
                    transcriptionEngine.unloadIfIdle(SOFT_TRIM_IDLE_MS)
                    localScheduler.unloadIfIdle(LocalModelSlot.TTS, skipDuringLiveAsr = true) {
                        ttsEngine.unloadIfIdle(SOFT_TRIM_IDLE_MS)
                    }
                }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.i(TAG, "onLowMemory loaded=${gemma.isLoaded}")
        scope.launch {
            runCatching { localScheduler.unloadAllNow() }
        }
    }

    override fun onDestroy() {
        for ((_, handle) in activeTranscriptions) handle.cancel()
        activeTranscriptions.clear()
        for ((_, job) in activeJobs) job.cancel()
        activeJobs.clear()
        activeGemmaJobs.clear()
        gemma.cancelActive()
        runBlocking {
            localScheduler.close()
            withTimeoutOrNull(3_000L) {
                runCatching { gemma.unloadNow() }
                runCatching { transcriptionEngine.unloadNow() }
                runCatching { ttsEngine.unloadNow() }
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private val binder = object : ILayerInference.Stub() {
        override fun getProtocolVersion(): Int = InferenceWire.PROTOCOL_VERSION

        override fun getCapabilities(callback: IInferenceCallback) {
            val callerPkg = resolveCallerPackage(Binder.getCallingUid())
            scope.launch {
                val caps = buildCapabilitiesFor(callerPkg)
                runCatching { callback.onEvent(InferenceWire.encodeCapabilities(caps)) }
            }
        }

        override fun submit(
            requestId: String,
            request: Bundle,
            fds: Array<ParcelFileDescriptor>?,
            callback: IInferenceCallback,
        ) {
            val uid = Binder.getCallingUid()
            val callerPkg = resolveCallerPackage(uid)
            val isTranscribe = runCatching { TranscriptionWire.isTranscribeRequest(request) }.getOrDefault(false)

            if (callerPkg == null) {
                closeAll(fds)
                failUnknownTask(
                    callback = callback,
                    isTranscribe = isTranscribe,
                    error = InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Caller identity couldn't be verified."),
                )
                return
            }

            if (requestId.isBlank() || requestId.length > MAX_REQUEST_ID_LEN) {
                closeAll(fds)
                failUnknownTask(
                    callback = callback,
                    isTranscribe = isTranscribe,
                    error = InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Invalid request ID."),
                )
                return
            }

            if (runCatching { SearchWire.isSearchRequest(request) }.getOrDefault(false)) {
                submitSearch("$uid:$requestId", callerPkg, request, fds, callback)
                return
            }

            // Protocol v2: dispatch transcription BEFORE generation decodeRequest() and materializeParts()
            // so multi-hour podcast files stream directly from their seekable read-only FD.
            if (runCatching { LiveVoiceWire.isLiveVoiceRequest(request) }.getOrDefault(false)) {
                submitLiveVoice("$uid:$requestId", callerPkg, request, fds, callback)
                return
            }
            if (runCatching { LiveTtsWire.isLiveTtsRequest(request) }.getOrDefault(false)) {
                submitLiveTts("$uid:$requestId", callerPkg, request, fds, callback)
                return
            }
            if (runCatching { LiveAsrWire.isLiveAsrRequest(request) }.getOrDefault(false)) {
                submitLiveAsr("$uid:$requestId", callerPkg, request, fds, callback)
                return
            }
            if (isTranscribe) {
                submitTranscription(
                    uid = uid,
                    callerPkg = callerPkg,
                    requestId = requestId,
                    request = request,
                    fds = fds,
                    callback = callback,
                )
                return
            }

            if ((fds?.size ?: 0) > MAX_PARTS) {
                closeAll(fds)
                sendEvent(
                    callback,
                    InferenceEvent.Failed(InferenceError(InferenceErrorCode.CONTEXT_TOO_LARGE, "Too many binary attachments.")),
                )
                return
            }

            val req = try {
                InferenceWire.decodeRequest(request, fds)
            } catch (_: Throwable) {
                closeAll(fds)
                sendEvent(
                    callback,
                    InferenceEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Malformed inference request.")),
                )
                return
            }

            val validationError = validateRequestMetadata(req)
            if (validationError != null) {
                closeAll(fds)
                sendEvent(callback, InferenceEvent.Failed(validationError))
                return
            }

            val scopedId = "$uid:$requestId"
            val deathRecipient = IBinder.DeathRecipient {
                cancelScoped(scopedId)
            }
            val cbBinder = callback.asBinder()
            try {
                cbBinder.linkToDeath(deathRecipient, 0)
            } catch (_: RemoteException) {
                closeAll(fds)
                return
            }

            val jobRef = AtomicReference<Job?>(null)
            val job = scope.launch(start = CoroutineStart.LAZY) {
                executeRequest(
                    scopedId = scopedId,
                    callerUid = uid,
                    callerPkg = callerPkg,
                    req = req,
                    fds = fds,
                    callback = callback,
                )
            }
            jobRef.set(job)

            if (activeJobs.putIfAbsent(scopedId, job) != null) {
                runCatching { cbBinder.unlinkToDeath(deathRecipient, 0) }
                closeAll(fds)
                sendEvent(
                    callback,
                    InferenceEvent.Failed(InferenceError(InferenceErrorCode.BUSY, "Duplicate active request ID.")),
                )
                return
            }

            job.invokeOnCompletion {
                closeAll(fds)
                jobRef.get()?.let { activeJobs.remove(scopedId, it) }
                activeGemmaJobs.remove(scopedId)
                runCatching { cbBinder.unlinkToDeath(deathRecipient, 0) }
            }
            job.start()
        }

        override fun cancel(requestId: String) {
            val scopedId = "${Binder.getCallingUid()}:$requestId"
            cancelScoped(scopedId)
        }

        override fun reprioritize(requestId: String, anchorMs: Long) {
            val scopedId = "${Binder.getCallingUid()}:$requestId"
            activeTranscriptions[scopedId]?.reprioritize(anchorMs)
        }

        override fun prewarm(modelId: String?, chat: Boolean) {
            val cleanId = modelId?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val uid = Binder.getCallingUid()
            val callerPkg = resolveSingleCallerPackage(packageManager.getPackagesForUid(uid)) ?: return
            if (!store.getGrant(callerPkg).localAllowed) return
            if (ModelCatalog.gemmaById(cleanId) == null) return
            synchronized(prewarmLock) {
                if (prewarmJob?.isActive == true && prewarmModelId == cleanId) return
                prewarmModelId = cleanId
                prewarmJob = scope.launch {
                    runCatching {
                        localScheduler.tryWithSlotIfIdle(LocalModelSlot.GEMMA) {
                            gemma.prewarm(cleanId, chat)
                        }
                    }
                }
            }
        }

        override fun searchCloudModels(query: Bundle?, callback: IInferenceCallback?) {
            if (callback == null) return
            val uid = Binder.getCallingUid()
            val callerPkg = resolveSingleCallerPackage(packageManager.getPackagesForUid(uid))
            if (callerPkg == null || callerPkg !in MODEL_MANAGEMENT_PACKAGES || InferenceStore.isCloudProhibited(callerPkg)) {
                sendBundle(
                    callback,
                    InferenceWire.encodeModelSearchResult(
                        dev.mandel.layer.client.inference.CloudModelSearchResult(
                            errorCode = "ACCESS_DENIED",
                            error = "This app isn't allowed to search Layer's cloud model catalog.",
                        ),
                    ),
                )
                return
            }
            val parsed = InferenceWire.decodeModelSearchQuery(query)
            scope.launch {
                val res = handleSearchCloudModels(callerPkg, parsed)
                sendBundle(callback, InferenceWire.encodeModelSearchResult(res))
            }
        }

        override fun setCloudModelOffered(accountId: String?, modelId: String?, offered: Boolean, callback: IInferenceCallback?) {
            if (callback == null) return
            val uid = Binder.getCallingUid()
            val callerPkg = resolveSingleCallerPackage(packageManager.getPackagesForUid(uid))
            val cleanAcc = accountId?.trim().orEmpty()
            val cleanModel = modelId?.trim().orEmpty()
            if (callerPkg == null || callerPkg !in MODEL_MANAGEMENT_PACKAGES || InferenceStore.isCloudProhibited(callerPkg)) {
                sendBundle(
                    callback,
                    InferenceWire.encodeModelOfferResult(
                        dev.mandel.layer.client.inference.CloudModelOfferResult(
                            accountId = cleanAcc,
                            modelId = cleanModel,
                            offered = false,
                            changed = false,
                            errorCode = "ACCESS_DENIED",
                            error = "This app isn't allowed to change Layer's offered models.",
                        ),
                    ),
                )
                return
            }
            scope.launch {
                val res = handleSetCloudModelOffer(
                    callerPkg,
                    dev.mandel.layer.client.inference.CloudModelOfferMutation(
                        accountId = cleanAcc,
                        operation = if (offered) "upsert" else "remove",
                        modelId = cleanModel,
                    ),
                )
                sendBundle(callback, InferenceWire.encodeModelOfferResult(res))
            }
        }

        override fun setCloudModelOffer(offer: Bundle?, callback: IInferenceCallback?) {
            if (callback == null) return
            val uid = Binder.getCallingUid()
            val callerPkg = resolveSingleCallerPackage(packageManager.getPackagesForUid(uid))
            val mutation = InferenceWire.decodeModelOfferMutation(offer)
            if (callerPkg == null || callerPkg !in MODEL_MANAGEMENT_PACKAGES || InferenceStore.isCloudProhibited(callerPkg)) {
                sendBundle(
                    callback,
                    InferenceWire.encodeModelOfferResult(
                        dev.mandel.layer.client.inference.CloudModelOfferResult(
                            accountId = mutation.accountId,
                            modelId = mutation.modelId,
                            offerId = mutation.presetId ?: mutation.modelId,
                            offered = false,
                            changed = false,
                            errorCode = "ACCESS_DENIED",
                            error = "This app isn't allowed to change Layer's offered models.",
                        ),
                    ),
                )
                return
            }
            scope.launch {
                val res = handleSetCloudModelOffer(callerPkg, mutation)
                sendBundle(callback, InferenceWire.encodeModelOfferResult(res))
            }
        }
    }

    private fun sendBundle(callback: IInferenceCallback, bundle: Bundle) {
        try {
            callback.onEvent(bundle)
        } catch (_: RemoteException) {
            // Client died; ignore.
        }
    }

    private fun validId(s: String): Boolean =
        s.isNotEmpty() && s.length <= 200 && s.none { it.code < 0x20 || it.code == 0x7f || it.isWhitespace() }

    private suspend fun coalescedCatalogRefresh(accountId: String): Result<CachedCloudCatalog> {
        val existing = catalogRefreshes[accountId]?.takeIf { it.isActive }
        if (existing != null) return existing.await()
        val deferred = kotlinx.coroutines.CompletableDeferred<Result<CachedCloudCatalog>>()
        val prev = catalogRefreshes.putIfAbsent(accountId, deferred)
        if (prev != null && prev.isActive) return prev.await()
        return try {
            val result = CloudModelCatalog.refreshCatalogOnly(store, chatGptAuth, accountId)
            deferred.complete(result)
            result
        } catch (t: Throwable) {
            if (t is CancellationException) {
                deferred.cancel(t)
                throw t
            }
            val failed = Result.failure<CachedCloudCatalog>(t)
            deferred.complete(failed)
            failed
        } finally {
            catalogRefreshes.remove(accountId, deferred)
        }
    }

    private suspend fun handleSearchCloudModels(
        callerPkg: String,
        q: dev.mandel.layer.client.inference.CloudModelSearchQuery,
    ): dev.mandel.layer.client.inference.CloudModelSearchResult {
        if (!store.getGrant(callerPkg).cloudAllowed) {
            return dev.mandel.layer.client.inference.CloudModelSearchResult(
                errorCode = "ACCESS_REQUIRED",
                error = "Allow cloud AI access for this app in Layer → AI & Models.",
            )
        }
        val accounts = store.listAccounts().filter { acc ->
            acc.provider in setOf(Provider.OPENROUTER, Provider.CHATGPT, Provider.OPENAI_API) &&
                (q.accountId == null || acc.id.equals(q.accountId, ignoreCase = true) || acc.provider.wire.equals(q.accountId, ignoreCase = true))
        }
        if (q.accountId != null && accounts.isEmpty()) {
            return dev.mandel.layer.client.inference.CloudModelSearchResult(
                errorCode = "ACCOUNT_NOT_CONNECTED",
                error = "Account '${q.accountId}' is not connected in Layer.",
            )
        }
        val nowMs = System.currentTimeMillis()
        val sources = ArrayList<CloudModelOffers.SearchSource>(accounts.size)
        val statuses = ArrayList<dev.mandel.layer.client.inference.CloudModelSearchAccountStatus>(accounts.size)
        for (acc in accounts) {
            val cached = store.getCachedCloudCatalog(acc.id)
            val stale = cached.models.isEmpty() || cached.updatedAtMs <= 0L || (nowMs - cached.updatedAtMs) >= CATALOG_TTL_MS
            var effective = cached
            var sourceLabel = "cache"
            var errMsg: String? = null
            if (q.refresh || stale) {
                val refreshed = coalescedCatalogRefresh(acc.id)
                refreshed.onSuccess {
                    effective = it
                    sourceLabel = "live"
                }.onFailure { t ->
                    sourceLabel = if (cached.models.isNotEmpty()) "stale_cache" else "error"
                    errMsg = (t.message ?: "Refresh failed").take(160)
                }
            }
            val activeId = resolveCloudModelId(acc.provider, acc.meta.optString("model"), effective.models)
            val projected = CloudModelOffers.projectOffers(
                account = acc,
                activeModelId = activeId,
                storedOffers = store.getOfferedModels(acc.id, acc.provider),
                catalog = effective.models,
            )
            val ordinaryOffered = projected.filter { it.id == it.modelId }.mapTo(HashSet()) { it.id }
            val presetsByModelId = projected
                .filter { it.id.startsWith(CloudModelOffer.PRESET_PREFIX) }
                .groupBy({ it.modelId }, { it.id })
            sources += CloudModelOffers.SearchSource(
                accountId = acc.id,
                provider = acc.provider,
                activeModelId = activeId,
                offeredIds = ordinaryOffered,
                catalog = effective.models,
                presetsByModelId = presetsByModelId,
            )
            statuses += dev.mandel.layer.client.inference.CloudModelSearchAccountStatus(
                accountId = acc.id,
                provider = acc.provider,
                source = sourceLabel,
                updatedAtMs = effective.updatedAtMs,
                error = errMsg,
            )
        }
        if (!store.getGrant(callerPkg).cloudAllowed) {
            return dev.mandel.layer.client.inference.CloudModelSearchResult(
                errorCode = "ACCESS_REQUIRED",
                error = "Allow cloud AI access for this app in Layer → AI & Models.",
            )
        }
        val (matches, more) = CloudModelOffers.search(q.query, sources, q.limit)
        return dev.mandel.layer.client.inference.CloudModelSearchResult(
            results = matches,
            more = more,
            accounts = statuses,
        )
    }

    private suspend fun handleSetCloudModelOffer(
        callerPkg: String,
        m: dev.mandel.layer.client.inference.CloudModelOfferMutation,
    ): dev.mandel.layer.client.inference.CloudModelOfferResult {
        val op = m.operation.trim().lowercase(java.util.Locale.US)
        val accountId = m.accountId.trim()
        val modelId = m.modelId.trim()
        val rawOfferId = m.presetId?.trim()?.takeIf { it.isNotEmpty() } ?: modelId
        if (op != "upsert" && op != "remove") {
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId, modelId, false, false, "INVALID_ARGUMENT", "Operation must be 'upsert' or 'remove'.", rawOfferId,
            )
        }
        if (!validId(accountId) || !validId(modelId)) {
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId, modelId, false, false, "INVALID_ARGUMENT", "Valid accountId and modelId are required.", rawOfferId,
            )
        }
        if (!store.getGrant(callerPkg).cloudAllowed) {
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId, modelId, false, false, "ACCESS_REQUIRED", "Allow cloud AI access for this app in Layer → AI & Models.", rawOfferId,
            )
        }
        val acc = store.getAccount(accountId)
            ?: return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId, modelId, false, false, "ACCOUNT_NOT_CONNECTED", "Account '$accountId' is not connected in Layer.", rawOfferId,
            )
        if (acc.provider !in setOf(Provider.OPENROUTER, Provider.CHATGPT, Provider.OPENAI_API)) {
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId, modelId, false, false, "UNSUPPORTED_PROVIDER", "Provider '${acc.provider.wire}' does not support offered cloud models.", rawOfferId,
            )
        }

        if (op == "remove") {
            val catalog = store.getCachedCloudModels(acc.id)
            val activeId = resolveCloudModelId(acc.provider, acc.meta.optString("model"), catalog)
            return store.removeModelOffer(
                accountId = acc.id,
                provider = acc.provider,
                activeModelId = activeId,
                offerId = modelId,
                catalog = catalog,
            )
        }

        if (modelId.startsWith(CloudModelOffer.PRESET_PREFIX)) {
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId, modelId, false, false, "INVALID_ARGUMENT",
                "modelId must be an upstream model ID, not a preset ID; pass presetId separately.",
                rawOfferId,
            )
        }
        val parsedOptions: CloudModelOptions? = if (m.hasOptions) {
            val rawJson = m.optionsJson
            if (rawJson == null) {
                CloudModelOptions()
            } else {
                try {
                    CloudModelOptionsCodec.parseStrict(rawJson, acc.provider)
                } catch (e: InvalidModelOptionException) {
                    return dev.mandel.layer.client.inference.CloudModelOfferResult(
                        accountId, modelId, false, false, "INVALID_OPTIONS", e.message, rawOfferId,
                    )
                }
            }
        } else {
            null
        }

        var catalog = store.getCachedCloudModels(acc.id)
        if (catalog.none { it.id == modelId }) {
            coalescedCatalogRefresh(acc.id).onSuccess { catalog = it.models }
        }
        // Recheck grant & account before committing mutation.
        val currentAcc = store.getAccount(acc.id)
        if (currentAcc == null || currentAcc.provider != acc.provider || !store.getGrant(callerPkg).cloudAllowed) {
            return dev.mandel.layer.client.inference.CloudModelOfferResult(
                accountId, modelId, false, false, "ACCESS_REQUIRED", "Cloud access or account changed before commit.", rawOfferId,
            )
        }
        val activeId = resolveCloudModelId(currentAcc.provider, currentAcc.meta.optString("model"), catalog)
        val res = store.upsertModelOffer(
            accountId = currentAcc.id,
            provider = currentAcc.provider,
            activeModelId = activeId,
            modelId = modelId,
            presetId = m.presetId,
            hasLabel = m.hasLabel,
            label = m.label,
            hasOptions = m.hasOptions,
            options = parsedOptions,
            catalog = catalog,
        )
        if (res.errorCode != null) return res
        val savedOpts = res.optionsJson?.let {
            runCatching { CloudModelOptionsCodec.parseStrict(it, currentAcc.provider) }.getOrNull()
        } ?: CloudModelOptions()
        val effectiveOpts = CloudModelOptionsCodec.enforceAccountPolicy(currentAcc, savedOpts)
        return res.copy(
            effectiveOptionsJson = CloudModelOptionsCodec.encodeJsonOrNull(effectiveOpts),
        )
    }

    private fun submitLiveVoice(
        scopedId: String,
        callerPkg: String,
        request: Bundle,
        fds: Array<ParcelFileDescriptor>?,
        callback: IInferenceCallback,
    ) {
        fun emit(event: LiveVoiceEvent) = callback.onEvent(LiveVoiceWire.encodeEvent(event))
        fun fail(code: InferenceErrorCode, message: String) {
            runCatching { emit(LiveVoiceEvent.Failed(InferenceError(code, message))) }
        }

        val req = try {
            LiveVoiceWire.decodeRequest(request, fds)
        } catch (_: Exception) {
            closeAll(fds)
            fail(InferenceErrorCode.UNSUPPORTED_INPUT, "Invalid live voice request.")
            return
        }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!store.getGrant(callerPkg).cloudAllowed || InferenceStore.isCloudProhibited(callerPkg)) {
                    fail(InferenceErrorCode.ACCESS_REQUIRED, "Allow cloud AI access in Layer → AI & Models.")
                    return@launch
                }
                val config = LiveVoiceWire.WireRequest(
                    req.providerKind, req.model, req.voice, req.instructions, req.optionsJson,
                )
                val bridge = when (req.providerKind) {
                    "gpt_live" -> {
                        val token = store.getAccount(InferenceStore.ACCOUNT_OPENAI_API)?.secret?.takeIf { it.isNotBlank() }
                            ?: chatGptAuth.getValidAccessToken().getOrNull()
                        if (token.isNullOrBlank()) {
                            fail(InferenceErrorCode.SIGN_IN_REQUIRED, "Connect OpenAI API or ChatGPT in Layer.")
                            return@launch
                        }
                        GptLiveBridge(config, token)
                    }
                    "gemini_live" -> {
                        val key = store.getAccount(InferenceStore.ACCOUNT_GEMINI_API)?.secret
                        if (key.isNullOrBlank()) {
                            fail(InferenceErrorCode.SIGN_IN_REQUIRED, "Connect Gemini API in Layer.")
                            return@launch
                        }
                        GeminiLiveBridge(config, key)
                    }
                    else -> error("Unsupported voice provider")
                }
                ensureActive()
                emit(bridge.run(LiveVoiceChannel(req.channelFd)))
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Provider exceptions can contain credential-bearing request URLs.
                fail(InferenceErrorCode.ENGINE_FAILED, "Live voice session failed.")
            }
        }
        registerLiveJob(scopedId, job, fds, callback, LiveVoiceWire.encodeEvent(LiveVoiceEvent.Closed("cancelled")), ::fail)
    }

    private fun submitLiveAsr(
        scopedId: String,
        callerPkg: String,
        request: Bundle,
        fds: Array<ParcelFileDescriptor>?,
        callback: IInferenceCallback,
    ) {
        fun fail(code: InferenceErrorCode, message: String) {
            val event = LiveAsrEvent.Failed(InferenceError(code, message))
            runCatching { callback.onEvent(LiveAsrWire.encodeEvent(event)) }
        }

        val (req, fd) = try {
            LiveAsrWire.decodeRequest(request, fds)
        } catch (t: Throwable) {
            closeAll(fds)
            fail(InferenceErrorCode.UNSUPPORTED_INPUT, t.message ?: "Invalid live ASR request.")
            return
        }

        // The shared job registry handles cancelScoped and service shutdown, including idle pipes.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (callerPkg != packageName && !store.getGrant(callerPkg).localAllowed) {
                    fail(InferenceErrorCode.ACCESS_REQUIRED, "Allow on-device AI access in Layer → AI & Models.")
                    return@launch
                }
                var failed = false
                liveAsrEngine.transcribe(req, fd) { event ->
                    failed = event is LiveAsrEvent.Failed
                    callback.onEvent(LiveAsrWire.encodeEvent(event))
                }
                ensureActive()
                if (!failed) {
                    callback.onEvent(Bundle().apply { putString(InferenceWire.KEY_TYPE, LiveAsrWire.TYPE_EOF) })
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Live ASR execution failed", t)
                fail(InferenceErrorCode.ENGINE_FAILED, "On-device live ASR failed.")
            }
        }
        registerLiveJob(scopedId, job, fds, callback, LiveAsrWire.encodeEvent(LiveAsrEvent.Cancelled), ::fail)
    }

    private fun canUseClone(caller: String?) = caller == packageName || caller == HELM_PACKAGE

    private fun submitLiveTts(
        scopedId: String,
        callerPkg: String,
        request: Bundle,
        fds: Array<ParcelFileDescriptor>?,
        callback: IInferenceCallback,
    ) {
        fun fail(code: InferenceErrorCode, message: String) {
            val event = LiveTtsEvent.Failed(InferenceError(code, message))
            runCatching { callback.onEvent(LiveTtsWire.encodeEvent(event)) }
        }

        val (req, fd) = try {
            LiveTtsWire.decodeRequest(request, fds)
        } catch (t: Throwable) {
            closeAll(fds)
            fail(InferenceErrorCode.UNSUPPORTED_INPUT, t.message ?: "Invalid speech synthesis request.")
            return
        }

        // The shared job registry handles cancelScoped and service shutdown, including idle pipes.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val checkAccess = {
                    (req.voice == LiveTtsVoice.BUILT_IN || canUseClone(callerPkg)) && store.getGrant(callerPkg).localAllowed
                }
                if (!checkAccess()) {
                    fail(InferenceErrorCode.ACCESS_REQUIRED, "On-device speech access required.")
                    return@launch
                }
                if (callerPkg != packageName && req.voice == LiveTtsVoice.SAVED_CLONE && req.savedVoiceId.isNullOrBlank()) {
                    fail(InferenceErrorCode.UNSUPPORTED_INPUT, "Saved voice ID required.")
                    return@launch
                }
                ttsEngine.synthesize(req, fd, checkAccess = checkAccess) { event ->
                    callback.onEvent(LiveTtsWire.encodeEvent(event))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Speech synthesis execution failed", t)
                fail(InferenceErrorCode.ENGINE_FAILED, "On-device speech synthesis failed.")
            }
        }
        registerLiveJob(scopedId, job, fds, callback, LiveTtsWire.encodeEvent(LiveTtsEvent.Cancelled), ::fail)
    }

    private val searches by lazy { SearchProviders(store) }

    private fun submitSearch(
        scopedId: String, callerPkg: String, request: Bundle,
        fds: Array<ParcelFileDescriptor>?, callback: IInferenceCallback,
    ) {
        fun fail(code: InferenceErrorCode, message: String) {
            runCatching { callback.onEvent(SearchWire.encodeResult(SearchResult.Failed(InferenceError(code, message)))) }
        }
        val parsed = runCatching {
            require(fds.isNullOrEmpty() && !request.hasFileDescriptors())
            SearchWire.decodeRequest(request)
        }.getOrNull()
        if (parsed == null) {
            closeAll(fds)
            return fail(InferenceErrorCode.UNSUPPORTED_INPUT, "Invalid search request.")
        }
        val sent = java.util.concurrent.atomic.AtomicBoolean()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val event = try {
                SearchWire.encodeResult(searches.search(parsed) {
                    ensureActive()
                    !InferenceStore.isCloudProhibited(callerPkg) && store.getGrant(callerPkg).cloudAllowed
                })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                SearchWire.encodeResult(SearchResult.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "Search failed.")))
            }
            ensureActive()
            sent.set(true)
            runCatching { callback.onEvent(event) }
        }
        // A cancelled job can also complete just after the terminal callback.
        registerLiveJob(scopedId, job, fds, callback, InferenceWire.encodeEvent(InferenceEvent.Cancelled), ::fail,
            cancellationPending = { !sent.get() })
    }

    private fun registerLiveJob(
        scopedId: String,
        job: Job,
        fds: Array<ParcelFileDescriptor>?,
        callback: IInferenceCallback,
        cancelled: Bundle,
        fail: (InferenceErrorCode, String) -> Unit,
        cancellationPending: () -> Boolean = { true },
    ) {
        if (activeJobs.putIfAbsent(scopedId, job) != null) {
            job.cancel()
            closeAll(fds)
            fail(InferenceErrorCode.BUSY, "Duplicate active request ID.")
            return
        }

        val binder = callback.asBinder()
        val deathRecipient = IBinder.DeathRecipient { job.cancel() }
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (_: Exception) {
            job.cancel()
        }
        job.invokeOnCompletion { cause ->
            closeAll(fds)
            activeJobs.remove(scopedId, job)
            runCatching { binder.unlinkToDeath(deathRecipient, 0) }
            if (cause is CancellationException && cancellationPending()) {
                runCatching { callback.onEvent(cancelled) }
            }
        }
        job.start()
    }

    private fun submitTranscription(
        uid: Int,
        callerPkg: String,
        requestId: String,
        request: Bundle,
        fds: Array<ParcelFileDescriptor>?,
        callback: IInferenceCallback,
    ) {
        val (wireReq, audioFd) = try {
            TranscriptionWire.decodeRequest(request, fds)
        } catch (t: Throwable) {
            closeAll(fds)
            val code = if (t.message?.contains("local_only") == true) {
                InferenceErrorCode.LOCAL_ONLY
            } else {
                InferenceErrorCode.UNSUPPORTED_INPUT
            }
            sendTranscriptionEvent(
                callback,
                TranscriptionEvent.Failed(
                    error = InferenceError(code, t.message ?: "Malformed transcription request."),
                    resumable = false,
                ),
            )
            return
        }

        // Strict privacy invariant: transcription has NO cloud route.
        if (wireReq.privacy != Privacy.LOCAL_ONLY) {
            closeAll(fds)
            sendTranscriptionEvent(
                callback,
                TranscriptionEvent.Failed(
                    error = InferenceError(InferenceErrorCode.LOCAL_ONLY, "Transcription runs strictly on device."),
                    resumable = false,
                ),
            )
            return
        }

        val scopedId = "$uid:$requestId"
        val deathRecipient = IBinder.DeathRecipient {
            cancelScoped(scopedId)
        }
        val cbBinder = callback.asBinder()
        try {
            cbBinder.linkToDeath(deathRecipient, 0)
        } catch (_: RemoteException) {
            closeAll(fds)
            return
        }

        val handle = ActiveTranscriptionHandle()
        val jobRef = AtomicReference<Job?>(null)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            executeTranscription(
                callerPkg = callerPkg,
                req = wireReq,
                audioFd = audioFd,
                handle = handle,
                callback = callback,
            )
        }
        jobRef.set(job)

        if (activeJobs.putIfAbsent(scopedId, job) != null) {
            runCatching { cbBinder.unlinkToDeath(deathRecipient, 0) }
            closeAll(fds)
            sendTranscriptionEvent(
                callback,
                TranscriptionEvent.Failed(
                    error = InferenceError(InferenceErrorCode.BUSY, "Duplicate active request ID."),
                    resumable = false,
                ),
            )
            return
        }
        activeTranscriptions[scopedId] = handle

        job.invokeOnCompletion {
            closeAll(fds)
            activeTranscriptions.remove(scopedId, handle)
            jobRef.get()?.let { activeJobs.remove(scopedId, it) }
            runCatching { cbBinder.unlinkToDeath(deathRecipient, 0) }
        }
        job.start()
    }

    private suspend fun executeTranscription(
        callerPkg: String,
        req: TranscriptionWire.WireRequest,
        audioFd: ParcelFileDescriptor,
        handle: ActiveTranscriptionHandle,
        callback: IInferenceCallback,
    ) {
        val grant = store.getGrant(callerPkg)
        if (!grant.localAllowed) {
            sendTranscriptionEvent(
                callback,
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        InferenceErrorCode.ACCESS_REQUIRED,
                        "Allow on-device AI access in Layer → AI & Models.",
                    ),
                    resumable = true,
                ),
            )
            return
        }

        var terminalSent = false
        try {
            transcriptionEngine.transcribe(
                req = req,
                fd = audioFd,
                handle = handle,
                closeFdOnFinish = false,
            ).collect { ev ->
                if (ev is TranscriptionEvent.Completed ||
                    ev is TranscriptionEvent.Failed ||
                    ev is TranscriptionEvent.Cancelled
                ) {
                    terminalSent = true
                }
                sendTranscriptionEvent(callback, ev)
            }
        } catch (ce: CancellationException) {
            if (!terminalSent) {
                sendTranscriptionEvent(callback, TranscriptionEvent.Cancelled)
            }
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Transcription execution failed", t)
            if (!terminalSent) {
                sendTranscriptionEvent(
                    callback,
                    TranscriptionEvent.Failed(
                        error = InferenceError(InferenceErrorCode.ENGINE_FAILED, "On-device transcription failed."),
                        resumable = true,
                    ),
                )
            }
        }
    }

    private fun cancelScoped(scopedId: String) {
        // ASR cancellation NEVER touches gemma.cancelActive(), and vice versa.
        activeTranscriptions.remove(scopedId)?.cancel()
        if (activeGemmaJobs.remove(scopedId) == true) {
            gemma.cancelActive(scopedId)
        }
        activeJobs.remove(scopedId)?.cancel()
    }

    private suspend fun executeRequest(
        scopedId: String,
        callerUid: Int,
        callerPkg: String,
        req: InferenceRequest,
        fds: Array<ParcelFileDescriptor>?,
        callback: IInferenceCallback,
    ) {
        val grant = store.getGrant(callerPkg)
        val resolved = resolveRoute(req, callerPkg, grant)
        if (resolved.error != null) {
            sendEvent(callback, InferenceEvent.Failed(resolved.error))
            return
        }

        val targetLocal = resolved.local
        val provider = resolved.provider!!
        val modelId = resolved.modelId!!
        val account = resolved.account
        val displayLabel = resolved.displayLabel

        // Defense-in-depth enforcement before materializing any input bytes.
        if (!targetLocal && InferenceStore.isCloudProhibited(callerPkg)) {
            sendEvent(
                callback,
                InferenceEvent.Failed(
                    InferenceError(InferenceErrorCode.LOCAL_ONLY, "This app is restricted to on-device inference only."),
                ),
            )
            return
        }
        if (!targetLocal && req.privacy == Privacy.LOCAL_ONLY) {
            sendEvent(
                callback,
                InferenceEvent.Failed(
                    InferenceError(InferenceErrorCode.LOCAL_ONLY, "Request requires on-device execution only."),
                ),
            )
            return
        }
        if (targetLocal && !grant.localAllowed) {
            sendEvent(
                callback,
                InferenceEvent.Failed(
                    InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Allow on-device AI access in Layer → AI & Models."),
                ),
            )
            return
        }
        if (!targetLocal && !grant.cloudAllowed) {
            sendEvent(
                callback,
                InferenceEvent.Failed(
                    InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Allow cloud AI access for this app in Layer → AI & Models."),
                ),
            )
            return
        }

        // Materialize binary inputs off the Binder thread with bounded size & read timeout.
        val parts = try {
            withTimeout(PART_READ_TIMEOUT_MS) {
                materializeParts(req.parts)
            }
        } catch (tce: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw tce
            sendEvent(
                callback,
                InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "Timed out reading input attachment.")),
            )
            return
        } catch (ce: CancellationException) {
            sendEvent(callback, InferenceEvent.Cancelled)
            throw ce
        } catch (t: Throwable) {
            sendEvent(
                callback,
                InferenceEvent.Failed(
                    InferenceError(
                        InferenceErrorCode.CONTEXT_TOO_LARGE,
                        t.message ?: "Input attachment exceeds size limits.",
                    ),
                ),
            )
            return
        } finally {
            closeAll(fds)
        }

        var outcome = "ok"
        var finalUsage: Usage? = null
        var finalCostSrc = if (targetLocal) CostSource.LOCAL else CostSource.UNKNOWN

        suspend fun runGenerationFlow() {
            val chat = if (req.conversation) ResolvedConversation.from(parts) else null
            val flow = when (provider) {
                Provider.GEMMA -> gemma.generate(
                    modelId = modelId,
                    parts = parts,
                    temperature = req.temperature,
                    maxOutputTokens = req.maxOutputTokens,
                    chat = chat,
                    callerUid = callerUid,
                    callerPackage = callerPkg,
                    cacheScope = req.cacheScope,
                    scopedId = scopedId,
                )
                Provider.OPENROUTER -> openRouter.generate(account!!, modelId, parts, req.temperature, req.maxOutputTokens, displayLabel, chat, resolved.options)
                Provider.OPENAI_API, Provider.CHATGPT -> openAi.generate(
                    account!!, modelId, parts, req.temperature, req.maxOutputTokens, displayLabel, chat, resolved.options,
                    cacheScope = req.cacheScope,
                )
                else -> {
                    sendEvent(
                        callback,
                        InferenceEvent.Failed(InferenceError(InferenceErrorCode.MODEL_MISSING, "Provider $provider isn't handled here.")),
                    )
                    return
                }
            }

            // Coalesce tiny streaming deltas (~40ms) to keep Binder IPC smooth.
            // Pieces of the same kind join up; anything else goes at once, in order.
            var held: InferenceEvent? = null
            var heldAt = 0L
            fun flushHeld() {
                held?.let { sendEvent(callback, it) }
                held = null
            }
            fun hold(ev: InferenceEvent) {
                val h = held
                held = when {
                    h is InferenceEvent.Thinking && ev is InferenceEvent.Thinking -> InferenceEvent.Thinking(h.text + ev.text)
                    h is InferenceEvent.ToolDelta && ev is InferenceEvent.ToolDelta && h.id == ev.id ->
                        h.copy(name = ev.name.ifEmpty { h.name }, arguments = h.arguments + ev.arguments)
                    else -> {
                        flushHeld()
                        heldAt = System.currentTimeMillis()
                        ev
                    }
                }
                if (System.currentTimeMillis() - heldAt >= 40L) flushHeld()
            }
            val deltaBuf = StringBuilder()
            var lastFlushMs = System.currentTimeMillis()
            fun flushDeltas() {
                if (deltaBuf.isNotEmpty()) {
                    sendEvent(callback, InferenceEvent.Delta(deltaBuf.toString()))
                    deltaBuf.setLength(0)
                    lastFlushMs = System.currentTimeMillis()
                }
            }

            flow.collect { ev ->
                if (ev is InferenceEvent.Thinking || ev is InferenceEvent.ToolDelta) {
                    flushDeltas()
                    hold(ev)
                    return@collect
                }
                flushHeld()
                when (ev) {
                    is InferenceEvent.Delta -> {
                        deltaBuf.append(ev.text)
                        val now = System.currentTimeMillis()
                        if (now - lastFlushMs >= 40L || deltaBuf.length >= 64) {
                            flushDeltas()
                        }
                    }
                    is InferenceEvent.Completed -> {
                        flushDeltas()
                        finalUsage = ev.usage
                        finalCostSrc = ev.usage.costSource
                        sendEvent(callback, ev)
                    }
                    is InferenceEvent.Failed -> {
                        flushDeltas()
                        outcome = ev.error.code.wire
                        ev.usage?.let { u ->
                            finalUsage = u
                            finalCostSrc = u.costSource
                        }
                        sendEvent(callback, ev)
                    }
                    else -> {
                        flushDeltas()
                        sendEvent(callback, ev)
                    }
                }
            }
            flushHeld()
            flushDeltas()
        }

        try {
            if (targetLocal) {
                val ahead = localScheduler.queuedAhead(LocalWorkPriority.INTERACTIVE)
                if (ahead > 0) {
                    sendEvent(callback, InferenceEvent.Queued(ahead = ahead))
                }
                localScheduler.withSlot(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE) {
                    activeGemmaJobs[scopedId] = true
                    try {
                        runGenerationFlow()
                    } finally {
                        activeGemmaJobs.remove(scopedId)
                    }
                }
            } else {
                if (cloudGate.availablePermits == 0) {
                    sendEvent(callback, InferenceEvent.Queued(ahead = 1))
                }
                cloudGate.withPermit {
                    runGenerationFlow()
                }
            }
        } catch (oom: LocalInferenceScheduler.InsufficientMemoryException) {
            outcome = InferenceErrorCode.BUSY.wire
            sendEvent(
                callback,
                InferenceEvent.Failed(InferenceError(InferenceErrorCode.BUSY, oom.message ?: "Not enough memory for on-device inference.")),
            )
        } catch (ce: CancellationException) {
            outcome = "cancelled"
            sendEvent(callback, InferenceEvent.Cancelled)
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Inference execution failed: ${t.javaClass.simpleName}")
            outcome = "error"
            sendEvent(
                callback,
                InferenceEvent.Failed(InferenceError(InferenceErrorCode.ENGINE_FAILED, "Inference failed.")),
            )
        } finally {
            runCatching {
                store.logUsage(
                    principal = callerPkg,
                    provider = provider,
                    modelId = modelId,
                    inputTokens = finalUsage?.inputTokens,
                    outputTokens = finalUsage?.outputTokens,
                    costMicrosUsd = finalUsage?.costMicrosUsd,
                    costSource = finalCostSrc,
                    outcome = outcome,
                    cachedTokens = finalUsage?.cachedTokens,
                    metrics = finalUsage?.metrics,
                )
            }
        }
    }

    private data class ResolvedRoute(
        val local: Boolean = true,
        val provider: Provider? = null,
        val modelId: String? = null,
        val offerId: String? = null,
        val account: CloudAccount? = null,
        val displayLabel: String? = null,
        val options: CloudModelOptions = CloudModelOptions(),
        val error: InferenceError? = null,
    )

    private fun resolveRoute(req: InferenceRequest, callerPkg: String, grant: InferenceGrant): ResolvedRoute {
        val dlStates = store.listDownloadStates()
        val installedGemma = ModelCatalog.LOCAL_MODELS.filter { ModelCatalog.isInstalled(this, it.id) }
        val prohibited = InferenceStore.isCloudProhibited(callerPkg)
        val canUseCloud = (callerPkg == packageName || (!prohibited && grant.cloudAllowed)) &&
            req.privacy == Privacy.ALLOW_CLOUD

        // Strictly gate cloud account decryption behind canUseCloud.
        val accounts: Map<String, CloudAccount> = if (canUseCloud) {
            store.listAccounts().filterNot { it.provider == Provider.GEMINI_API }.associateBy { it.id }
        } else {
            emptyMap()
        }

        fun cloudDeniedRoute(): ResolvedRoute = when {
            prohibited -> ResolvedRoute(
                error = InferenceError(InferenceErrorCode.LOCAL_ONLY, "This app is restricted to on-device inference only."),
            )
            req.privacy == Privacy.LOCAL_ONLY -> ResolvedRoute(
                error = InferenceError(InferenceErrorCode.LOCAL_ONLY, "Request requires on-device execution only."),
            )
            else -> ResolvedRoute(
                error = InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Allow cloud AI access for this app in Layer → AI & Models."),
            )
        }

        fun resolveLocalModelId(modelId: String): ResolvedRoute {
            val spec = ModelCatalog.gemmaById(modelId)
                ?: return ResolvedRoute(error = InferenceError(InferenceErrorCode.MODEL_MISSING, "Local model '$modelId' isn't available."))
            val installed = ModelCatalog.isInstalled(this, spec.id)
            return if (installed) {
                ResolvedRoute(local = true, provider = Provider.GEMMA, modelId = spec.id)
            } else {
                ResolvedRoute(
                    error = InferenceError(
                        InferenceErrorCode.MODEL_MISSING,
                        localModelMissingMessage(spec.label, dlStates[spec.id]),
                    ),
                )
            }
        }

        fun resolveCloudAccount(acc: CloudAccount, overrideModelId: String? = null): ResolvedRoute {
            val cachedModels = store.getCachedCloudModels(acc.id)
            val requestedId = overrideModelId?.trim()?.takeIf { it.isNotEmpty() }
                ?: resolveCloudModelId(acc.provider, acc.meta.optString("model"), cachedModels)
            val storedOffers = store.getOfferedModels(acc.id, acc.provider)
            val matchedOffer = storedOffers?.firstOrNull { it.id == requestedId }
            if (matchedOffer == null && requestedId.startsWith(CloudModelOffer.PRESET_PREFIX)) {
                return ResolvedRoute(
                    error = InferenceError(
                        InferenceErrorCode.MODEL_MISSING,
                        "Model preset '$requestedId' no longer exists on '${acc.id}'.",
                    ),
                )
            }
            val upstreamModelId = matchedOffer?.modelId ?: requestedId
            val label = matchedOffer?.label?.takeIf { it.isNotBlank() }
                ?: CloudModelCatalog.resolveLabel(upstreamModelId, cachedModels)
            val effectiveOptions = CloudModelOptionsCodec.enforceAccountPolicy(
                acc,
                matchedOffer?.options ?: CloudModelOptions(),
            )
            return ResolvedRoute(
                local = false,
                provider = acc.provider,
                modelId = upstreamModelId,
                offerId = requestedId,
                account = acc,
                displayLabel = label,
                options = effectiveOptions,
            )
        }

        fun resolveProfileId(profileId: String): ResolvedRoute {
            if (ModelCatalog.gemmaById(profileId) != null) {
                return resolveLocalModelId(profileId)
            }
            if (!canUseCloud) {
                return cloudDeniedRoute()
            }
            accounts[profileId]?.let { return resolveCloudAccount(it) }
            return ResolvedRoute(error = InferenceError(InferenceErrorCode.MODEL_MISSING, "Profile '$profileId' isn't configured."))
        }

        return when (val t = req.target) {
            is Target.Profile -> resolveProfileId(t.id)
            is Target.Model -> {
                if (t.accountId.isBlank() || t.accountId == "local") {
                    // Strictly local ModelCatalog lookup — never fall through to cloud accounts.
                    resolveLocalModelId(t.modelId)
                } else {
                    if (!canUseCloud) return cloudDeniedRoute()
                    val acc = accounts[t.accountId]
                        ?: return ResolvedRoute(error = InferenceError(InferenceErrorCode.SIGN_IN_REQUIRED, "Account '${t.accountId}' isn't connected in Layer."))
                    resolveCloudAccount(acc, overrideModelId = t.modelId)
                }
            }
            is Target.TierTarget -> when (t.tier) {
                Tier.FAST_LOCAL, Tier.VISION_LOCAL -> {
                    val preferred = store.getDefaultProfile(t.tier)
                    if (!preferred.isNullOrBlank() && ModelCatalog.gemmaById(preferred) != null && ModelCatalog.isInstalled(this, preferred)) {
                        ResolvedRoute(local = true, provider = Provider.GEMMA, modelId = preferred)
                    } else if (installedGemma.isNotEmpty()) {
                        ResolvedRoute(local = true, provider = Provider.GEMMA, modelId = installedGemma.first().id)
                    } else {
                        ResolvedRoute(
                            error = InferenceError(
                                InferenceErrorCode.MODEL_MISSING,
                                "No local Gemma 4 model downloaded yet. Open Layer → AI & Models to download Gemma 4 E2B.",
                            ),
                        )
                    }
                }
                Tier.SMART_CLOUD -> {
                    if (!canUseCloud) return cloudDeniedRoute()
                    val preferred = store.getDefaultProfile(Tier.SMART_CLOUD)
                    if (!preferred.isNullOrBlank() && accounts.containsKey(preferred)) {
                        resolveCloudAccount(accounts.getValue(preferred))
                    } else {
                        val firstAcc = accounts[InferenceStore.ACCOUNT_OPENROUTER]
                            ?: accounts[InferenceStore.ACCOUNT_CHATGPT]
                            ?: accounts[InferenceStore.ACCOUNT_OPENAI_API]
                            ?: return ResolvedRoute(
                                error = InferenceError(
                                    InferenceErrorCode.SIGN_IN_REQUIRED,
                                    "Connect OpenRouter, ChatGPT, or OpenAI API in Layer → AI & Models.",
                                ),
                            )
                        resolveCloudAccount(firstAcc)
                    }
                }
            }
        }
    }

    private fun buildCapabilitiesFor(callerPkg: String?): Capabilities {
        val grant = if (callerPkg.isNullOrBlank()) {
            InferenceGrant("", localAllowed = false, cloudAllowed = false)
        } else {
            store.getGrant(callerPkg)
        }
        val dlStates = store.listDownloadStates()
        val models = ArrayList<ModelInfo>()
        val profiles = ArrayList<Profile>()
        val defaults = LinkedHashMap<Tier, String>()
        val transcriptionCaps = ArrayList<TranscriptionCapability>()

        val nowMs = System.currentTimeMillis()

        for (spec in ModelCatalog.LOCAL_MODELS) {
            val installed = ModelCatalog.isInstalled(this, spec.id)
            val avail = when {
                installed -> Availability.READY
                isActivelyDownloading(dlStates[spec.id], nowMs) -> Availability.DOWNLOADING
                else -> Availability.DOWNLOADABLE
            }
            models += ModelInfo(
                id = spec.id,
                provider = Provider.GEMMA,
                accountId = "local",
                label = spec.label,
                inputs = spec.inputs,
                maxImages = 4,
                contextTokens = spec.contextTokens,
                maxOutputTokens = 2048,
                streaming = true,
                availability = avail,
            )
            if (installed) {
                profiles += Profile(
                    id = spec.id,
                    label = "${spec.label} · On device",
                    accountId = "local",
                    modelId = spec.id,
                    provider = Provider.GEMMA,
                    local = true,
                    inputs = spec.inputs,
                    availability = Availability.READY,
                )
            }
        }

        // Advertise shared on-device ASR capabilities ordered with the preferred/active installed model FIRST
        // so clients (e.g. Pods probeLayerReadiness) automatically select the user's active ASR model.
        val orderedAsr = ModelCatalog.orderedAsrModels(this, store.getPreferredAsrModelId())
        for (spec in orderedAsr) {
            val installed = ModelCatalog.isInstalled(this, spec.id)
            val avail = when {
                installed -> Availability.READY
                isActivelyDownloading(dlStates[spec.id], nowMs) -> Availability.DOWNLOADING
                else -> Availability.DOWNLOADABLE
            }
            transcriptionCaps += TranscriptionCapability(
                modelId = spec.id,
                revision = spec.revision,
                label = spec.label,
                languages = spec.languages,
                availability = avail,
                estimatedDownloadBytes = spec.expectedBytes,
                segmentTimestamps = spec.segmentTimestamps,
                wordTimestamps = spec.wordTimestamps,
            )
        }

        // Only expose cloud accounts, profiles, and SMART_CLOUD default if caller is NOT prohibited and has cloud access.
        val canSeeCloud = callerPkg == packageName ||
            (callerPkg != null && !InferenceStore.isCloudProhibited(callerPkg) && grant.cloudAllowed)

        val liveVoiceProviders = mutableSetOf<String>()
        if (canSeeCloud) {
            val accounts = store.listAccounts()
            if (grant.cloudAllowed) {
                if (accounts.any { it.provider == Provider.OPENAI_API || it.provider == Provider.CHATGPT }) {
                    liveVoiceProviders += "gpt_live"
                }
                if (accounts.any { it.provider == Provider.GEMINI_API }) liveVoiceProviders += "gemini_live"
            }
            fun suffix(provider: Provider) = when (provider) {
                Provider.OPENROUTER -> " · OpenRouter"
                Provider.CHATGPT -> " · ChatGPT plan"
                Provider.OPENAI_API -> " · OpenAI API"
                else -> ""
            }
            fun toModelInfo(acc: CloudAccount, p: CloudModelOffers.ProjectedOffer): ModelInfo {
                val label = when (acc.provider) {
                    Provider.OPENROUTER, Provider.CHATGPT, Provider.OPENAI_API, Provider.GEMINI_API -> p.label + suffix(acc.provider)
                    Provider.GEMMA, Provider.AICORE_PROMPT, Provider.AICORE_DESCRIPTION -> acc.label
                }
                val inputs = if (p.vision) setOf(InputModality.TEXT, InputModality.IMAGE) else setOf(InputModality.TEXT)
                return ModelInfo(
                    id = p.id,
                    provider = acc.provider,
                    accountId = acc.id,
                    label = label,
                    inputs = inputs,
                    maxImages = if (InputModality.IMAGE in inputs) 4 else 0,
                    contextTokens = p.contextTokens?.takeIf { it > 0 },
                    maxOutputTokens = 4096,
                    streaming = true,
                    availability = Availability.READY,
                    upstreamModelId = p.modelId.takeIf { it != p.id },
                    optionsJson = CloudModelOptionsCodec.encodeJsonOrNull(p.options),
                    effectiveOptionsJson = CloudModelOptionsCodec.encodeJsonOrNull(p.effectiveOptions),
                )
            }
            for (acc in accounts) {
                if (acc.provider == Provider.GEMINI_API) continue
                val cachedModels = store.getCachedCloudModels(acc.id)
                val modelId = resolveCloudModelId(acc.provider, acc.meta.optString("model"), cachedModels)
                if (modelId.isBlank()) continue
                val projected = CloudModelOffers.projectOffers(
                    account = acc,
                    activeModelId = modelId,
                    storedOffers = store.getOfferedModels(acc.id, acc.provider),
                    catalog = cachedModels,
                )
                val activeProjected = projected.first()
                val activeInfo = toModelInfo(acc, activeProjected)
                for (p in projected) models += toModelInfo(acc, p)
                profiles += Profile(
                    id = acc.id,
                    label = activeInfo.label,
                    accountId = acc.id,
                    modelId = activeProjected.id,
                    provider = acc.provider,
                    local = false,
                    inputs = activeInfo.inputs,
                    availability = Availability.READY,
                )
            }
        }

        for (tier in Tier.entries) {
            if (tier == Tier.SMART_CLOUD && !canSeeCloud) continue
            val explicit = store.getDefaultProfile(tier)
            if (explicit != null) {
                defaults[tier] = explicit
            } else if (tier == Tier.SMART_CLOUD) {
                val byId = profiles.filter { !it.local }.associateBy { it.id }
                val fallback = byId[InferenceStore.ACCOUNT_OPENROUTER]
                    ?: byId[InferenceStore.ACCOUNT_CHATGPT]
                    ?: byId[InferenceStore.ACCOUNT_OPENAI_API]
                    ?: profiles.firstOrNull { !it.local }
                fallback?.let { defaults[tier] = it.id }
            }
        }

        val defaultTts = if (!grant.localAllowed) null else ModelCatalog.resolvePreferredTts(store.getPreferredTtsModelId()) { id ->
            ModelCatalog.isInstalled(this, id) &&
                (id != ModelCatalog.ZONOS3_MINI_TTS_ID || dev.mandel.layer.inference.tts.Zonos3Native.isAvailable())
        }
        return Capabilities(
            ttsProtocolVersion = InferenceWire.TTS_PROTOCOL_VERSION,
            protocolVersion = InferenceWire.PROTOCOL_VERSION,
            models = models,
            profiles = profiles,
            defaults = defaults,
            localGranted = grant.localAllowed,
            cloudGranted = canSeeCloud && grant.cloudAllowed,
            transcription = transcriptionCaps,
            synthesis = if (!grant.localAllowed) emptyList() else ModelCatalog.TTS_MODELS
                .filter { it.id != ModelCatalog.ZONOS3_MINI_TTS_ID || dev.mandel.layer.inference.tts.Zonos3Native.isAvailable() }
                .map { spec ->
                    val availability = when {
                        ModelCatalog.isInstalled(this, spec.id) -> Availability.READY
                        isActivelyDownloading(dlStates[spec.id], nowMs) -> Availability.DOWNLOADING
                        else -> Availability.DOWNLOADABLE
                    }
                    val saved = if (spec.supportsCloning && canUseClone(callerPkg)) VoiceCloneStore.getMetadata(this) else null
                    SynthesisCapability(spec.id, spec.label, availability, voiceCount = 10, languages = spec.languages,
                        family = spec.family, isDefault = defaultTts?.id == spec.id, supportsCloning = spec.supportsCloning,
                        savedVoiceName = saved?.name, savedVoiceId = saved?.savedVoiceId)
                },
            liveVoiceProviders = liveVoiceProviders,
            searchProviders = if (canSeeCloud) searches.capabilities() else emptySet(),
        )
    }

    private fun hasSafeTtsMemoryHeadroom(modelId: String): Boolean {
        val am = getSystemService(ActivityManager::class.java) ?: return true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.lowMemory) return false
        val requiredHeadroom = if (modelId == ModelCatalog.ZONOS3_MINI_TTS_ID) {
            ZONOS3_MIN_FREE_BYTES
        } else {
            TTS_MIN_FREE_BYTES
        }
        return info.availMem >= info.threshold + requiredHeadroom
    }

    private fun hasSafeMemoryHeadroom(slot: LocalModelSlot): Boolean {
        val am = getSystemService(ActivityManager::class.java) ?: return true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.lowMemory) return false
        val requiredHeadroom = when (slot) {
            // Per-model TTS headroom (Supertonic vs ZONOS3-Mini) is enforced in TtsEngine for the
            // resolved requested model after any outgoing TTS model is unloaded.
            LocalModelSlot.TTS -> TTS_MIN_FREE_BYTES
            LocalModelSlot.ASR -> MIN_ASR_HEADROOM_BYTES
            LocalModelSlot.GEMMA -> MIN_GEMMA_HEADROOM_BYTES
            LocalModelSlot.EMPTY -> 0L
        }
        return info.availMem >= info.threshold + requiredHeadroom
    }

    private suspend fun materializeParts(parts: List<Part>): List<ResolvedInputPart> {
        val out = ArrayList<ResolvedInputPart>(parts.size)
        var totalBytes = 0L
        for (p in parts) {
            currentCoroutineContext().ensureActive()
            when (p) {
                is Part.Text -> {
                    require(p.text.length <= MAX_INLINE_TEXT_CHARS) { "Prompt text exceeds limit." }
                    totalBytes += p.text.length.toLong() * 2L
                    require(totalBytes <= MAX_TOTAL_BYTES) { "Total request size exceeds limit." }
                    out += ResolvedInputPart(text = p.text)
                }
                is Part.Image -> {
                    val remaining = (MAX_TOTAL_BYTES - totalBytes).coerceAtMost(MAX_IMAGE_BYTES.toLong()).toInt()
                    val bytes = readBounded(p.fd, remaining, "Image")
                    totalBytes += bytes.size
                    out += ResolvedInputPart(imageBytes = bytes, imageMime = p.mime)
                }
                is Part.Audio -> {
                    val remaining = (MAX_TOTAL_BYTES - totalBytes).coerceAtMost(MAX_AUDIO_BYTES.toLong()).toInt()
                    val bytes = readBounded(p.fd, remaining, "Audio")
                    totalBytes += bytes.size
                    out += ResolvedInputPart(audioBytes = bytes, audioMime = p.mime)
                }
                is Part.TextFile -> {
                    val remaining = (MAX_TOTAL_BYTES - totalBytes).coerceAtMost(MAX_TEXT_FILE_BYTES.toLong()).toInt()
                    val bytes = readBounded(p.fd, remaining, "Text file")
                    totalBytes += bytes.size
                    out += ResolvedInputPart(text = String(bytes, Charsets.UTF_8))
                }
            }
        }
        return out
    }

    private suspend fun readBounded(fd: ParcelFileDescriptor, maxBytes: Int, label: String): ByteArray {
        val buf = ByteArrayOutputStream()
        val tmp = ByteArray(64 * 1024)
        withImmediateCancelHook(onCancel = { runCatching { fd.close() } }) {
            // Single-owner AutoCloseInputStream closes the ParcelFileDescriptor itself (no raw FD double-close).
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                var total = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = try {
                        input.read(tmp)
                    } catch (io: java.io.IOException) {
                        if (!currentCoroutineContext().isActive) {
                            throw CancellationException("Input read cancelled", io)
                        }
                        throw io
                    }
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IllegalArgumentException("$label exceeds size limit.")
                    }
                    buf.write(tmp, 0, n)
                }
            }
        }
        return buf.toByteArray()
    }

    private fun resolveCallerPackage(uid: Int): String? {
        val pkgs = packageManager.getPackagesForUid(uid)
        return resolveSingleCallerPackage(pkgs)
    }

    private fun failUnknownTask(callback: IInferenceCallback, isTranscribe: Boolean, error: InferenceError) {
        if (isTranscribe) {
            sendTranscriptionEvent(callback, TranscriptionEvent.Failed(error = error, resumable = false))
        } else {
            sendEvent(callback, InferenceEvent.Failed(error))
        }
    }

    private fun sendEvent(cb: IInferenceCallback, event: InferenceEvent) {
        runCatching { cb.onEvent(InferenceWire.encodeEvent(event)) }
    }

    private fun sendTranscriptionEvent(cb: IInferenceCallback, event: TranscriptionEvent) {
        runCatching { cb.onEvent(TranscriptionWire.encodeEvent(event)) }
    }

    private fun closeAll(fds: Array<ParcelFileDescriptor>?) {
        if (fds == null) return
        for (fd in fds) runCatching { fd.close() }
    }

    companion object {
        private const val TAG = "LayerInferenceService"
        private const val MAX_REQUEST_ID_LEN = 128
        const val MAX_PARTS = 12
        private const val CATALOG_TTL_MS = 15 * 60_000L
        private const val HELM_PACKAGE = "dev.mandel.layer.helm"
        private val MODEL_MANAGEMENT_PACKAGES = setOf(
            "dev.mandel.layer",
            HELM_PACKAGE,
        )
        private const val MAX_INLINE_TEXT_CHARS = 200_000
        private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
        private const val MAX_AUDIO_BYTES = 20 * 1024 * 1024
        private const val MAX_TEXT_FILE_BYTES = 2 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 24L * 1024L * 1024L
        private const val PART_READ_TIMEOUT_MS = 10_000L
        private const val TTS_MIN_FREE_BYTES = 256L * 1024L * 1024L
        private const val ZONOS3_MIN_FREE_BYTES = 1_400L * 1024L * 1024L
        private const val MIN_ASR_HEADROOM_BYTES = 768L * 1024L * 1024L
        private const val MIN_GEMMA_HEADROOM_BYTES = 512L * 1024L * 1024L

        /**
         * Resolves the currently selected on-device ASR model ID for Layer's AI & Models UI and
         * capability ordering (`preferredAsrModelId` if installed -> first installed ASR model ->
         * `preferredAsrModelId` if valid -> fastest default `parakeet-tdt-ctc-110m-en-int8`).
         */
        fun selectedAsrModelId(context: android.content.Context, store: InferenceStore): String =
            ModelCatalog.resolvePreferredAsr(context, store.getPreferredAsrModelId()).id

        /**
         * Resolves the effective model ID for a cloud account:
         * 1. Explicit `meta.model` if non-blank.
         * 2. First model in the account's cached live catalog (`cachedModels.firstOrNull()?.id`).
         * 3. Provider fallback only if no live catalog has ever been cached yet.
         */
        internal fun resolveCloudModelId(
            provider: Provider,
            configuredModel: String?,
            cachedModels: List<CloudModelOption>,
        ): String {
            val explicit = configuredModel?.trim().orEmpty()
            if (explicit.isNotEmpty()) return explicit
            cachedModels.firstOrNull()?.id?.let { return it }
            return when (provider) {
                Provider.OPENROUTER -> OpenRouterEngine.DEFAULT_MODEL
                Provider.OPENAI_API -> OpenAiResponsesEngine.DEFAULT_API_MODEL
                Provider.CHATGPT -> OpenAiResponsesEngine.DEFAULT_CHATGPT_MODEL
                else -> ""
            }
        }

        /** Fail closed unless the calling UID resolves to exactly one package. */
        internal fun resolveSingleCallerPackage(pkgs: Array<String>?): String? {
            if (pkgs == null || pkgs.size != 1) return null
            return pkgs[0].takeIf { it.isNotBlank() }
        }

        internal const val DOWNLOAD_STALE_MS = 120_000L
        internal const val SOFT_TRIM_IDLE_MS = 120_000L
        internal const val IDLE_UNLOAD_MS = 180_000L

        /**
         * Returns true only when [rec] reports an in-progress download or verification whose
         * heartbeat timestamp is fresh within [DOWNLOAD_STALE_MS]. Prevents dead/killed downloads
         * from wedging capabilities or local model resolution as `DOWNLOADING`.
         */
        internal fun isActivelyDownloading(
            rec: ModelDownloadRecord?,
            nowMs: Long = System.currentTimeMillis(),
        ): Boolean {
            if (rec == null) return false
            val inProgress = rec.status == ModelDownloader.STATUS_DOWNLOADING ||
                rec.status == ModelDownloader.STATUS_VERIFYING
            if (!inProgress) return false
            return rec.updatedAtMs > 0L && (nowMs - rec.updatedAtMs) <= DOWNLOAD_STALE_MS
        }

        internal fun localModelMissingMessage(
            label: String,
            rec: ModelDownloadRecord?,
            nowMs: Long = System.currentTimeMillis(),
        ): String = if (isActivelyDownloading(rec, nowMs)) {
            "$label is still downloading in Layer."
        } else {
            "$label isn't downloaded yet in Layer → AI & Models."
        }

        internal fun validateRequestMetadata(req: InferenceRequest): InferenceError? {
            if (req.parts.isEmpty()) {
                return InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Request has no input parts.")
            }
            if (req.parts.size > MAX_PARTS) {
                return InferenceError(InferenceErrorCode.CONTEXT_TOO_LARGE, "Request exceeds $MAX_PARTS input parts.")
            }
            var totalDeclared = 0L
            for (p in req.parts) {
                when (p) {
                    is Part.Text -> {
                        if (p.text.length > MAX_INLINE_TEXT_CHARS) {
                            return InferenceError(InferenceErrorCode.CONTEXT_TOO_LARGE, "Prompt text exceeds limit.")
                        }
                        totalDeclared += p.text.length.toLong() * 2L
                    }
                    is Part.Image -> {
                        if (p.bytes < 0L || p.bytes > MAX_IMAGE_BYTES) {
                            return InferenceError(InferenceErrorCode.CONTEXT_TOO_LARGE, "Image exceeds 12 MB limit.")
                        }
                        totalDeclared += p.bytes
                    }
                    is Part.Audio -> {
                        if (p.bytes < 0L || p.bytes > MAX_AUDIO_BYTES) {
                            return InferenceError(InferenceErrorCode.CONTEXT_TOO_LARGE, "Audio exceeds 20 MB limit.")
                        }
                        totalDeclared += p.bytes
                    }
                    is Part.TextFile -> {
                        if (p.bytes < 0L || p.bytes > MAX_TEXT_FILE_BYTES) {
                            return InferenceError(InferenceErrorCode.CONTEXT_TOO_LARGE, "Text file exceeds 2 MB limit.")
                        }
                        totalDeclared += p.bytes
                    }
                }
                if (totalDeclared > MAX_TOTAL_BYTES) {
                    return InferenceError(InferenceErrorCode.CONTEXT_TOO_LARGE, "Total input size exceeds 24 MB limit.")
                }
            }
            return null
        }
    }
}
