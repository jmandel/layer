package dev.mandel.layer.inference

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
import dev.mandel.layer.client.inference.ModelInfo
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.inference.providers.ChatGptAuth
import dev.mandel.layer.inference.providers.GemmaEngine
import dev.mandel.layer.inference.providers.OpenAiResponsesEngine
import dev.mandel.layer.inference.providers.OpenRouterEngine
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
 * - Materializes FD parts off the Binder thread with bounded size & timeout limits and single-owner FD cleanup.
 * - Serializes local Gemma 4 execution (`Semaphore(1)`) while allowing up to 2 concurrent cloud calls.
 * - Coalesces streaming deltas (~40 ms) to minimize Binder overhead.
 * - Immediately cancels work on `cancel(requestId)` or client death (`linkToDeath`).
 * - Auto-unloads idle local Gemma engines after 90 seconds and on `onTrimMemory` / `onLowMemory` / `onDestroy`.
 */
class InferenceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var store: InferenceStore
    private lateinit var gemma: GemmaEngine
    private lateinit var openRouter: OpenRouterEngine
    private lateinit var chatGptAuth: ChatGptAuth
    private lateinit var openAi: OpenAiResponsesEngine

    private val localGate = Semaphore(1)
    private val cloudGate = Semaphore(2)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeLocals = ConcurrentHashMap<String, Boolean>()

    override fun onCreate() {
        super.onCreate()
        store = InferenceStore(this)
        gemma = GemmaEngine(this)
        openRouter = OpenRouterEngine()
        chatGptAuth = ChatGptAuth(store)
        openAi = OpenAiResponsesEngine(chatGptAuth)

        // Periodic idle unload for local Gemma weights (returns multi-GB RAM when unused).
        scope.launch {
            while (isActive) {
                delay(30_000L)
                runCatching { gemma.unloadIfIdle(90_000L) }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW ||
            level == TRIM_MEMORY_UI_HIDDEN ||
            level >= TRIM_MEMORY_BACKGROUND
        ) {
            scope.launch { runCatching { gemma.unloadIfIdle(idleMs = 0L) } }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        scope.launch { runCatching { gemma.unloadIfIdle(idleMs = 0L) } }
    }

    override fun onDestroy() {
        for ((_, job) in activeJobs) job.cancel()
        activeJobs.clear()
        activeLocals.clear()
        gemma.cancelActive()
        runBlocking {
            withTimeoutOrNull(3_000L) {
                runCatching { gemma.unloadNow() }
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
            if (callerPkg == null) {
                closeAll(fds)
                sendEvent(
                    callback,
                    InferenceEvent.Failed(InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Caller identity couldn't be verified.")),
                )
                return
            }

            if (requestId.isBlank() || requestId.length > MAX_REQUEST_ID_LEN) {
                closeAll(fds)
                sendEvent(
                    callback,
                    InferenceEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Invalid request ID.")),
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
                activeLocals.remove(scopedId)
                runCatching { cbBinder.unlinkToDeath(deathRecipient, 0) }
            }
            job.start()
        }

        override fun cancel(requestId: String) {
            val scopedId = "${Binder.getCallingUid()}:$requestId"
            cancelScoped(scopedId)
        }
    }

    private fun cancelScoped(scopedId: String) {
        if (activeLocals.remove(scopedId) == true) {
            gemma.cancelActive()
        }
        activeJobs.remove(scopedId)?.cancel()
    }

    private suspend fun executeRequest(
        scopedId: String,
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

        val gate = if (targetLocal) localGate else cloudGate
        if (gate.availablePermits == 0) {
            sendEvent(callback, InferenceEvent.Queued(ahead = 1))
        }

        var outcome = "ok"
        var finalIn: Long? = null
        var finalOut: Long? = null
        var finalCost: Long? = null
        var finalCostSrc = if (targetLocal) CostSource.LOCAL else CostSource.UNKNOWN

        try {
            gate.withPermit {
                if (targetLocal) activeLocals[scopedId] = true

                val flow = when (provider) {
                    Provider.GEMMA -> gemma.generate(modelId, parts, req.temperature, req.maxOutputTokens)
                    Provider.OPENROUTER -> openRouter.generate(account!!, modelId, parts, req.temperature, req.maxOutputTokens)
                    Provider.OPENAI_API, Provider.CHATGPT -> openAi.generate(account!!, modelId, parts, req.temperature, req.maxOutputTokens)
                    else -> {
                        sendEvent(
                            callback,
                            InferenceEvent.Failed(InferenceError(InferenceErrorCode.MODEL_MISSING, "Provider $provider isn't handled here.")),
                        )
                        return
                    }
                }

                // Coalesce tiny streaming deltas (~40ms) to keep Binder IPC smooth.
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
                            finalIn = ev.usage.inputTokens
                            finalOut = ev.usage.outputTokens
                            finalCost = ev.usage.costMicrosUsd
                            finalCostSrc = ev.usage.costSource
                            sendEvent(callback, ev)
                        }
                        is InferenceEvent.Failed -> {
                            flushDeltas()
                            outcome = ev.error.code.wire
                            sendEvent(callback, ev)
                        }
                        else -> {
                            flushDeltas()
                            sendEvent(callback, ev)
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            outcome = "cancelled"
            sendEvent(callback, InferenceEvent.Cancelled)
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Inference execution failed", t)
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
                    inputTokens = finalIn,
                    outputTokens = finalOut,
                    costMicrosUsd = finalCost,
                    costSource = finalCostSrc,
                    outcome = outcome,
                )
            }
        }
    }

    private data class ResolvedRoute(
        val local: Boolean = true,
        val provider: Provider? = null,
        val modelId: String? = null,
        val account: CloudAccount? = null,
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
            store.listAccounts().associateBy { it.id }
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
            val spec = ModelCatalog.byId(modelId)
                ?: return ResolvedRoute(error = InferenceError(InferenceErrorCode.MODEL_MISSING, "Local model '$modelId' isn't available."))
            val installed = ModelCatalog.isInstalled(this, spec.id)
            return if (installed) {
                ResolvedRoute(local = true, provider = Provider.GEMMA, modelId = spec.id)
            } else {
                val downloading = dlStates[spec.id]?.status == ModelDownloader.STATUS_DOWNLOADING
                ResolvedRoute(
                    error = InferenceError(
                        InferenceErrorCode.MODEL_MISSING,
                        if (downloading) "${spec.label} is still downloading in Layer."
                        else "${spec.label} isn't downloaded yet in Layer → AI & Models.",
                    ),
                )
            }
        }

        fun resolveCloudAccount(acc: CloudAccount, overrideModelId: String? = null): ResolvedRoute {
            val defaultModel = overrideModelId?.takeIf { it.isNotBlank() } ?: when (acc.provider) {
                Provider.OPENROUTER -> acc.meta.optString("model").ifBlank { OpenRouterEngine.DEFAULT_MODEL }
                Provider.OPENAI_API -> acc.meta.optString("model").ifBlank { OpenAiResponsesEngine.DEFAULT_API_MODEL }
                Provider.CHATGPT -> acc.meta.optString("model").ifBlank { OpenAiResponsesEngine.DEFAULT_CHATGPT_MODEL }
                else -> ""
            }
            return ResolvedRoute(local = false, provider = acc.provider, modelId = defaultModel, account = acc)
        }

        fun resolveProfileId(profileId: String): ResolvedRoute {
            if (ModelCatalog.byId(profileId) != null) {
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
                    if (!preferred.isNullOrBlank() && ModelCatalog.byId(preferred) != null && ModelCatalog.isInstalled(this, preferred)) {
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

        for (spec in ModelCatalog.LOCAL_MODELS) {
            val installed = ModelCatalog.isInstalled(this, spec.id)
            val avail = when {
                installed -> Availability.READY
                dlStates[spec.id]?.status == ModelDownloader.STATUS_DOWNLOADING -> Availability.DOWNLOADING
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

        // Only expose cloud accounts, profiles, and SMART_CLOUD default if caller is NOT prohibited and has cloud access.
        val canSeeCloud = callerPkg == packageName ||
            (callerPkg != null && !InferenceStore.isCloudProhibited(callerPkg) && grant.cloudAllowed)

        if (canSeeCloud) {
            for (acc in store.listAccounts()) {
                val modelId = when (acc.provider) {
                    Provider.OPENROUTER -> acc.meta.optString("model").ifBlank { OpenRouterEngine.DEFAULT_MODEL }
                    Provider.OPENAI_API -> acc.meta.optString("model").ifBlank { OpenAiResponsesEngine.DEFAULT_API_MODEL }
                    Provider.CHATGPT -> acc.meta.optString("model").ifBlank { OpenAiResponsesEngine.DEFAULT_CHATGPT_MODEL }
                    else -> continue
                }
                val shortModel = OpenRouterEngine.CURATED_MODELS.firstOrNull { it.id == modelId }?.label
                    ?: modelId.substringAfterLast('/')
                val label = when (acc.provider) {
                    Provider.OPENROUTER -> "$shortModel · OpenRouter"
                    Provider.CHATGPT -> "$shortModel · ChatGPT plan"
                    Provider.OPENAI_API -> "$shortModel · OpenAI API"
                    Provider.GEMMA, Provider.AICORE_PROMPT, Provider.AICORE_DESCRIPTION -> acc.label
                }
                val inputs = setOf(InputModality.TEXT, InputModality.IMAGE)
                models += ModelInfo(
                    id = modelId,
                    provider = acc.provider,
                    accountId = acc.id,
                    label = label,
                    inputs = inputs,
                    maxImages = 4,
                    contextTokens = 128_000,
                    maxOutputTokens = 4096,
                    streaming = true,
                    availability = Availability.READY,
                )
                profiles += Profile(
                    id = acc.id,
                    label = label,
                    accountId = acc.id,
                    modelId = modelId,
                    provider = acc.provider,
                    local = false,
                    inputs = inputs,
                    availability = Availability.READY,
                )
            }
        }

        for (tier in Tier.entries) {
            if (tier == Tier.SMART_CLOUD && !canSeeCloud) continue
            store.getDefaultProfile(tier)?.let { defaults[tier] = it }
        }

        return Capabilities(
            protocolVersion = InferenceWire.PROTOCOL_VERSION,
            models = models,
            profiles = profiles,
            defaults = defaults,
            localGranted = grant.localAllowed,
            cloudGranted = canSeeCloud && grant.cloudAllowed,
        )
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
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { fd.close() }
        }
        try {
            // Single-owner AutoCloseInputStream closes the ParcelFileDescriptor itself (no raw FD double-close).
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                var total = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(tmp)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IllegalArgumentException("$label exceeds size limit.")
                    }
                    buf.write(tmp, 0, n)
                }
            }
        } finally {
            cancelHandle?.dispose()
        }
        return buf.toByteArray()
    }

    private fun resolveCallerPackage(uid: Int): String? {
        val pkgs = packageManager.getPackagesForUid(uid)
        return resolveSingleCallerPackage(pkgs)
    }

    private fun sendEvent(cb: IInferenceCallback, event: InferenceEvent) {
        runCatching { cb.onEvent(InferenceWire.encodeEvent(event)) }
    }

    private fun closeAll(fds: Array<ParcelFileDescriptor>?) {
        if (fds == null) return
        for (fd in fds) runCatching { fd.close() }
    }

    companion object {
        private const val TAG = "LayerInferenceService"
        private const val MAX_REQUEST_ID_LEN = 128
        const val MAX_PARTS = 12
        private const val MAX_INLINE_TEXT_CHARS = 200_000
        private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
        private const val MAX_AUDIO_BYTES = 20 * 1024 * 1024
        private const val MAX_TEXT_FILE_BYTES = 2 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 24L * 1024L * 1024L
        private const val PART_READ_TIMEOUT_MS = 10_000L

        /** Fail closed unless the calling UID resolves to exactly one package. */
        internal fun resolveSingleCallerPackage(pkgs: Array<String>?): String? {
            if (pkgs == null || pkgs.size != 1) return null
            return pkgs[0].takeIf { it.isNotBlank() }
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
