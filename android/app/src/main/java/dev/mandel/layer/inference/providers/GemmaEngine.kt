package dev.mandel.layer.inference.providers

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceMetrics
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Route
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.inference.ModelCatalog
import dev.mandel.layer.inference.withImmediateCancelHook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ResolvedInputPart(
    val text: String? = null,
    val imageBytes: ByteArray? = null,
    val imageMime: String? = null,
    val audioBytes: ByteArray? = null,
    val audioMime: String? = null,
)

/**
 * Local Gemma 4 E2B / E4B inference engine backed by LiteRT-LM (`litertlm-android:0.21.0`).
 *
 * Runs exclusively inside Layer's isolated `:inference` process, keeping one resident model
 * loaded at a time, retaining at most one idle native `Conversation` for exact prefix KV-cache
 * reuse, collecting `BenchmarkInfo` + token counts, and awaiting native terminal callbacks
 * before closing handles to prevent JNI UAF.
 */
class GemmaEngine(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Mutex()
    private val convLock = Any()

    private class ActiveGeneration(
        val scopedId: String?,
        val conversation: Conversation,
    )

    @Volatile
    private var loadedModelId: String? = null
    @Volatile
    private var loadedBackend: String? = null
    @Volatile
    private var engine: Engine? = null
    private var loadedTokens = 0
    private var loadedVision = false
    private var engineGeneration = 0L
    @Volatile
    private var quarantined = false
    private var activeGeneration: ActiveGeneration? = null
    private val reusableCache = GemmaConversationCache.Slot<Conversation>(
        isAlive = { it.isAlive },
        closeHandle = { closeConversationLocked(it) },
    )
    @Volatile
    var lastUsedElapsedMs: Long = 0L
        private set

    val isLoaded: Boolean
        get() = engine != null

    @OptIn(ExperimentalApi::class)
    fun generate(
        modelId: String,
        parts: List<ResolvedInputPart>,
        temperature: Float,
        maxOutputTokens: Int,
        chat: ResolvedConversation? = null,
        callerUid: Int = -1,
        callerPackage: String = "",
        cacheScope: String? = null,
        scopedId: String? = null,
    ): Flow<InferenceEvent> = channelFlow {
        if (parts.any { it.audioBytes != null && it.audioBytes.isNotEmpty() }) {
            send(
                InferenceEvent.Failed(
                    InferenceError(
                        InferenceErrorCode.UNSUPPORTED_INPUT,
                        "On-device Gemma 4 audio input isn't supported yet.",
                    ),
                ),
            )
            return@channelFlow
        }

        val spec = ModelCatalog.byId(modelId)
        if (spec == null || !ModelCatalog.isInstalled(appContext, modelId)) {
            send(
                InferenceEvent.Failed(
                    InferenceError(
                        InferenceErrorCode.MODEL_MISSING,
                        "${spec?.label ?: modelId} isn't downloaded yet. Open Layer → AI & Models to download it.",
                    ),
                ),
            )
            return@channelFlow
        }

        if (chat != null && GemmaChat.tooLong(chat, CHAT_TOKENS - maxOutputTokens)) {
            send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.CONTEXT_TOO_LARGE, "This chat has grown too long for ${spec.label}. Pick another model.")))
            return@channelFlow
        }

        val route = Route(
            provider = Provider.GEMMA,
            modelId = spec.id,
            displayName = spec.label,
            local = true,
        )
        send(InferenceEvent.Started(route))

        lock.withLock {
            if (quarantined) {
                send(
                    InferenceEvent.Failed(
                        InferenceError(
                            InferenceErrorCode.ENGINE_FAILED,
                            "On-device runtime needs restart after an interrupted generation.",
                        ),
                    ),
                )
                return@withLock
            }

            val requestedTokens = if (chat != null) CHAT_TOKENS else MAX_NUM_TOKENS
            val withVision = needsVision(parts, chat)
            val wasResident = isLoadedForLocked(spec.id, requestedTokens, withVision)
            val loadStart = SystemClock.elapsedRealtime()
            val eng = try {
                if (!wasResident) {
                    send(InferenceEvent.Progress(stage = "Opening ${spec.label}…"))
                }
                ensureEngineLocked(spec.id, requestedTokens, withVision)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w(TAG, "Failed to initialize Gemma engine for ${spec.id}: ${t.javaClass.simpleName}")
                send(
                    InferenceEvent.Failed(
                        InferenceError(
                            InferenceErrorCode.ENGINE_FAILED,
                            "Couldn't initialize ${spec.label} on this device.",
                        ),
                    ),
                )
                return@withLock
            }
            val loadMs = if (wasResident) 0L else (SystemClock.elapsedRealtime() - loadStart).coerceAtLeast(0L)
            val backend = loadedBackend

            val contentList = ArrayList<Content>()
            for (p in parts) {
                if (!p.text.isNullOrEmpty()) contentList += Content.Text(p.text)
                if (p.imageBytes != null && p.imageBytes.isNotEmpty()) contentList += Content.ImageBytes(p.imageBytes)
            }
            if (chat == null && contentList.isEmpty()) {
                send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Empty request.")))
                return@withLock
            }

            val effectiveTemp = temperature.toDouble().coerceIn(0.0, 2.0)
            val sampler = SamplerConfig(
                topK = TOP_K,
                topP = TOP_P,
                temperature = effectiveTemp,
            )
            val history = chat?.let(GemmaChat::messages)
            val fingerprints = chat?.let(GemmaConversationCache::fingerprintMessages)
            val cacheKey = if (chat != null && history != null && fingerprints != null) {
                GemmaConversationCache.buildKey(
                    callerUid = callerUid,
                    callerPackage = callerPackage,
                    scope = cacheScope,
                    engineGeneration = engineGeneration,
                    modelId = spec.id,
                    contextTokens = loadedTokens,
                    chat = chat,
                    temperature = temperature,
                    topK = TOP_K,
                    topP = TOP_P,
                    maxOutputTokens = maxOutputTokens,
                )
            } else null

            val takeResult = if (chat != null && history != null) {
                reusableCache.takeIfReusable(cacheKey, fingerprints)
            } else {
                reusableCache.clear()
                GemmaConversationCache.TakeResult.Miss("unsupported")
            }

            lastUsedElapsedMs = SystemClock.elapsedRealtime()
            val genStart = lastUsedElapsedMs
            var kvCacheHit = false
            var cacheMissReason: String? = null
            // Note: do not use Conversation.clone() for cross-chat preface caching on litertlm-android:0.21.0;
            // on GPU it causes a ~16–32s (2.2 tok/s) stall on the first turn after clone vs ~3.3s (235 tok/s) fresh prefill.
            val conv = when (takeResult) {
                is GemmaConversationCache.TakeResult.Hit -> {
                    kvCacheHit = true
                    takeResult.entry.handle
                }
                is GemmaConversationCache.TakeResult.Miss -> {
                    cacheMissReason = takeResult.reason
                    try {
                        eng.createConversation(
                            if (chat == null || history == null) ConversationConfig(samplerConfig = sampler)
                            else ConversationConfig(
                                systemInstruction = Contents.of(chat.chat.system),
                                initialMessages = history.dropLast(1),
                                tools = GemmaChat.tools(chat),
                                samplerConfig = sampler,
                                automaticToolCalling = false, // the app runs them
                            ),
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "createConversation failed: ${t.javaClass.simpleName}")
                        send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.ENGINE_FAILED, "Couldn't start ${spec.label} session.")))
                        return@withLock
                    }
                }
            }

            synchronized(convLock) {
                activeGeneration = ActiveGeneration(scopedId, conv)
            }
            val firstTokenAt = AtomicLong(-1L)
            val sawChannelContent = AtomicBoolean(false)
            val cancelRequested = AtomicBoolean(false)

            var emittedChars = 0L
            var called = false
            val generatedText = StringBuilder()
            val generatedCalls = ArrayList<Pair<String, String>>()
            var retained = false

            val deltaChannel = Channel<InferenceEvent>(Channel.UNLIMITED)
            val terminal = CompletableDeferred<Throwable?>()
            var streamStarted = false

            val callback = object : MessageCallback {
                override fun onMessage(message: Message) {
                    val rawChunk = message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                    if (GemmaChat.CHANNEL_END in rawChunk) sawChannelContent.set(true)
                    val chunk = rawChunk.replace(GemmaChat.CHANNEL_END, "")
                    val hasThought = message.channels.values.any { it.isNotEmpty() }
                    if (hasThought) sawChannelContent.set(true)
                    if (chunk.isNotEmpty() || hasThought || message.toolCalls.isNotEmpty()) {
                        firstTokenAt.compareAndSet(-1L, SystemClock.elapsedRealtime())
                    }
                    for (thought in message.channels.values) if (thought.isNotEmpty()) deltaChannel.trySend(InferenceEvent.Thinking(thought))
                    if (chunk.isNotEmpty()) {
                        deltaChannel.trySend(InferenceEvent.Delta(chunk))
                    }
                    for (c in message.toolCalls) {
                        val use = GemmaChat.use(c)
                        deltaChannel.trySend(InferenceEvent.ToolCall(use))
                    }
                }

                override fun onDone() {
                    deltaChannel.close()
                    terminal.complete(null)
                }

                override fun onError(throwable: Throwable) {
                    deltaChannel.close()
                    terminal.complete(throwable)
                }
            }

            try {
                withImmediateCancelHook(onCancel = {
                    cancelRequested.set(true)
                    synchronized(convLock) {
                        cancelConversationLocked(conv)
                    }
                }) {
                    conv.sendMessageStream(
                        message = history?.last() ?: Message.user(Contents.of(contentList)),
                        callback = callback,
                        maxOutputToken = maxOutputTokens.coerceAtLeast(1),
                    )
                    streamStarted = true

                    for (ev in deltaChannel) {
                        when (ev) {
                            is InferenceEvent.Delta -> {
                                emittedChars += ev.text.length
                                generatedText.append(ev.text)
                            }
                            is InferenceEvent.ToolCall -> {
                                called = true
                                val canon = GemmaConversationCache.canonicalizeJsonObject(ev.call.arguments)
                                if (canon != null) generatedCalls += ev.call.name to canon
                                else sawChannelContent.set(true) // force miss rather than guess
                            }
                            else -> {}
                        }
                        send(ev)
                    }

                    val err = terminal.await()
                    if (err != null) {
                        throw err
                    }
                }

                val finishedAt = SystemClock.elapsedRealtime()
                lastUsedElapsedMs = finishedAt
                val totalMs = (finishedAt - genStart).coerceAtLeast(0L)
                val ttftMs = firstTokenAt.get().takeIf { it >= genStart }?.let { it - genStart }
                val bench = runCatching { conv.getBenchmarkInfo() }.getOrNull()
                val contextAfter = runCatching { conv.getTokenCount() }.getOrNull()?.takeIf { it > 0 }?.toLong()

                val decodeTokens = bench?.lastDecodeTokenCount?.takeIf { it > 0 }?.toLong()
                    ?: if (emittedChars > 0L) (emittedChars / 4L).coerceAtLeast(1L) else null
                val prefillTokens = bench?.lastPrefillTokenCount?.takeIf { it > 0 }?.toLong()
                val prefillTps = bench?.lastPrefillTokensPerSecond?.takeIf { it.isFinite() && it > 0.0 }
                val decodeTps = bench?.lastDecodeTokensPerSecond?.takeIf { it.isFinite() && it > 0.0 }
                val prefillMs = if (prefillTokens != null && prefillTps != null) {
                    ((prefillTokens * 1000.0) / prefillTps).toLong().coerceAtLeast(0L)
                } else null

                val logicalInputTokens = when {
                    contextAfter != null && decodeTokens != null && contextAfter >= decodeTokens -> contextAfter - decodeTokens
                    prefillTokens != null -> prefillTokens
                    else -> null
                }
                val cachedTokens = when {
                    kvCacheHit && logicalInputTokens != null && prefillTokens != null && logicalInputTokens >= prefillTokens ->
                        logicalInputTokens - prefillTokens
                    !kvCacheHit -> 0L
                    else -> null
                }

                val hitOutputCap = decodeTokens != null && decodeTokens >= maxOutputTokens.toLong()
                val canRetain = chat != null && cacheKey != null && fingerprints != null &&
                    !cancelRequested.get() && !sawChannelContent.get() && !hitOutputCap && conv.isAlive

                if (canRetain) {
                    val assistantFp = GemmaConversationCache.fingerprintAssistant(generatedText.toString(), generatedCalls)
                    reusableCache.put(
                        GemmaConversationCache.Entry(
                            key = cacheKey,
                            handle = conv,
                            prefix = fingerprints + assistantFp,
                            tokenCount = contextAfter?.toInt(),
                            lastUsedElapsedMs = finishedAt,
                        ),
                    )
                    retained = true
                } else if (sawChannelContent.get()) {
                    reusableCache.recordDiscardReason("channels")
                }

                val metrics = InferenceMetrics(
                    loadMs = loadMs,
                    prefillMs = prefillMs,
                    ttftMs = ttftMs,
                    totalMs = totalMs,
                    prefillTokens = prefillTokens,
                    prefillTokPerSec = prefillTps,
                    decodeTokPerSec = decodeTps,
                    backend = backend,
                    kvCacheHit = if (chat != null) kvCacheHit else null,
                    contextTokensAfter = contextAfter,
                    cacheMissReason = if (chat != null && !kvCacheHit) cacheMissReason else null,
                )

                Log.i(
                    TAG,
                    "local model=${spec.id} backend=$backend kvHit=$kvCacheHit miss=$cacheMissReason " +
                        "loadMs=$loadMs prefillMs=$prefillMs ttftMs=$ttftMs totalMs=$totalMs " +
                        "in=$logicalInputTokens cached=$cachedTokens prefill=$prefillTokens out=$decodeTokens " +
                        "prefillTps=${prefillTps?.let { "%.1f".format(it) }} decodeTps=${decodeTps?.let { "%.1f".format(it) }}",
                )

                send(
                    InferenceEvent.Completed(
                        usage = Usage(
                            inputTokens = logicalInputTokens,
                            outputTokens = decodeTokens,
                            cachedTokens = cachedTokens,
                            costMicrosUsd = 0L,
                            costSource = CostSource.LOCAL,
                            metrics = metrics,
                        ),
                        finishReason = if (called) FinishReason.TOOL_CALLS else if (hitOutputCap) FinishReason.LENGTH else FinishReason.STOP,
                    ),
                )
            } catch (ce: CancellationException) {
                cancelRequested.set(true)
                synchronized(convLock) {
                    cancelConversationLocked(conv)
                }
                throw ce
            } catch (t: Throwable) {
                val totalMs = (SystemClock.elapsedRealtime() - genStart).coerceAtLeast(0L)
                Log.w(TAG, "Gemma generation failed: ${t.javaClass.simpleName} totalMs=$totalMs")
                send(
                    InferenceEvent.Failed(
                        InferenceError(InferenceErrorCode.ENGINE_FAILED, "On-device generation interrupted."),
                        usage = Usage(
                            costMicrosUsd = 0L,
                            costSource = CostSource.LOCAL,
                            metrics = InferenceMetrics(
                                loadMs = loadMs,
                                totalMs = totalMs,
                                backend = backend,
                                kvCacheHit = if (chat != null) kvCacheHit else null,
                                cacheMissReason = if (chat != null && !kvCacheHit) cacheMissReason else null,
                            ),
                        ),
                    ),
                )
            } finally {
                if (streamStarted && !terminal.isCompleted) {
                    synchronized(convLock) {
                        cancelConversationLocked(conv)
                    }
                    // Wait for native onDone/onError before closing. Never call nativeDeleteConversation on a live stream.
                    val drained = withContext(NonCancellable) {
                        withTimeoutOrNull(CANCEL_DRAIN_TIMEOUT_MS) {
                            terminal.await()
                            true
                        } == true
                    }
                    if (!drained) {
                        quarantined = true
                        Log.e(TAG, "Native Gemma stream failed to drain within ${CANCEL_DRAIN_TIMEOUT_MS}ms; quarantining runtime")
                    }
                }
                deltaChannel.close()
                synchronized(convLock) {
                    if (activeGeneration?.conversation === conv) {
                        activeGeneration = null
                    }
                    if (!retained && !quarantined) {
                        closeConversationLocked(conv)
                    }
                }
                lastUsedElapsedMs = SystemClock.elapsedRealtime()
            }
        }
    }.flowOn(Dispatchers.Default)

    fun cancelActive(scopedId: String? = null) {
        synchronized(convLock) {
            val active = activeGeneration ?: return
            if (scopedId == null || active.scopedId == scopedId) {
                cancelConversationLocked(active.conversation)
            }
        }
    }

    suspend fun unloadIfIdle(idleMs: Long = 90_000L) {
        if (engine == null || quarantined) return
        val now = SystemClock.elapsedRealtime()
        val hasActive = synchronized(convLock) { activeGeneration != null }
        if (hasActive || now - lastUsedElapsedMs < idleMs) return
        lock.withLock {
            if (quarantined) return@withLock
            val stillActive = synchronized(convLock) { activeGeneration != null }
            if (!stillActive && SystemClock.elapsedRealtime() - lastUsedElapsedMs >= idleMs) {
                unloadLocked("idle_${idleMs}ms")
            }
        }
    }

    /**
     * Best-effort background warm-up (text-only so load time and GPU memory stay lean until an image is sent).
     * If already loaded for [modelId] at sufficient token capacity, simply refreshes [lastUsedElapsedMs].
     */
    suspend fun prewarm(modelId: String, chat: Boolean = true) {
        if (quarantined) return
        val spec = ModelCatalog.byId(modelId) ?: return
        if (!ModelCatalog.isInstalled(appContext, spec.id)) return
        val requestedTokens = if (chat) CHAT_TOKENS else MAX_NUM_TOKENS
        lock.withLock {
            if (quarantined) return@withLock
            if (isLoadedForLocked(spec.id, requestedTokens, withVision = false)) {
                lastUsedElapsedMs = SystemClock.elapsedRealtime()
                return@withLock
            }
            val start = SystemClock.elapsedRealtime()
            runCatching {
                ensureEngineLocked(spec.id, requestedTokens, withVision = false)
            }.onSuccess {
                val loadMs = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
                Log.i(TAG, "prewarm model=${spec.id} backend=$loadedBackend vision=false tokens=$requestedTokens loadMs=$loadMs")
            }.onFailure { t ->
                if (t is CancellationException) throw t
                Log.w(TAG, "prewarm failed for ${spec.id}: ${t.javaClass.simpleName}")
            }
        }
    }

    suspend fun unloadNow() {
        lock.withLock { unloadLocked("unloadNow") }
    }

    private fun needsVision(parts: List<ResolvedInputPart>, chat: ResolvedConversation?): Boolean {
        if (parts.any { it.imageBytes != null && it.imageBytes.isNotEmpty() }) return true
        return chat?.chat?.messages?.any { it is ChatMessage.User && it.images.isNotEmpty() } == true
    }

    private fun isLoadedForLocked(modelId: String, tokens: Int, withVision: Boolean): Boolean {
        val current = engine ?: return false
        return loadedModelId == modelId && loadedTokens >= tokens && (!withVision || loadedVision) && current.isInitialized()
    }

    @OptIn(ExperimentalApi::class)
    private fun ensureEngineLocked(modelId: String, tokens: Int, withVision: Boolean): Engine {
        val current = engine
        if (current != null && loadedModelId == modelId && loadedTokens >= tokens && (!withVision || loadedVision) && current.isInitialized()) {
            return current
        }
        if (current != null) {
            unloadLocked(if (withVision && !loadedVision && loadedModelId == modelId) "upgrade_vision" else "reconfigure")
        }
        enableBenchmarkFlagOnce()
        // Reclaim legacy cacheDir copy once we switch to persistent noBackupFilesDir cache.
        runCatching { java.io.File(appContext.cacheDir, "inference_rt").takeIf { it.exists() }?.deleteRecursively() }

        val modelPath = ModelCatalog.installedFile(appContext, modelId).absolutePath
        val cacheDir = ModelCatalog.cacheRoot(appContext).absolutePath

        // Try GPU first (initializing vision encoder lazily only when images are present), closing failed Engine before CPU fallback.
        var gpuEngine: Engine? = null
        var chosenBackend = "gpu"
        val created = try {
            val gpuCfg = EngineConfig(
                modelPath = modelPath,
                backend = Backend.GPU(),
                visionBackend = if (withVision) Backend.GPU() else null,
                maxNumTokens = tokens,
                maxNumImages = if (withVision) 4 else null,
                cacheDir = cacheDir,
            )
            Engine(gpuCfg).also { gpuEngine = it }.apply { initialize() }
        } catch (t: Throwable) {
            runCatching { gpuEngine?.close() }
            Log.w(TAG, "GPU backend init failed for $modelId (${t.javaClass.simpleName}), falling back to CPU")
            chosenBackend = "cpu"
            var cpuEngine: Engine? = null
            try {
                val cpuCfg = EngineConfig(
                    modelPath = modelPath,
                    backend = Backend.CPU(),
                    visionBackend = if (withVision) Backend.CPU() else null,
                    maxNumTokens = tokens,
                    maxNumImages = if (withVision) 4 else null,
                    cacheDir = cacheDir,
                )
                Engine(cpuCfg).also { cpuEngine = it }.apply { initialize() }
            } catch (cpuErr: Throwable) {
                runCatching { cpuEngine?.close() }
                throw cpuErr
            }
        }

        engine = created
        loadedModelId = modelId
        loadedBackend = chosenBackend
        loadedTokens = tokens
        loadedVision = withVision
        engineGeneration++
        lastUsedElapsedMs = SystemClock.elapsedRealtime()
        return created
    }

    private fun unloadLocked(reason: String) {
        if (quarantined) {
            throw IllegalStateException("Gemma runtime is quarantined after an unconfirmed cancellation.")
        }
        val hadEngine = engine != null
        val hadReusable = reusableCache.hasResident
        if (hadEngine || hadReusable) {
            val idleMs = if (lastUsedElapsedMs > 0L) (SystemClock.elapsedRealtime() - lastUsedElapsedMs).coerceAtLeast(0L) else -1L
            Log.i(TAG, "unload reason=$reason hadEngine=$hadEngine hadReusable=$hadReusable idleMs=$idleMs")
        }
        if (hadReusable) {
            reusableCache.clear("evicted")
        }
        synchronized(convLock) {
            val active = activeGeneration
            cancelConversationLocked(active?.conversation)
            closeConversationLocked(active?.conversation)
            activeGeneration = null
        }
        runCatching { engine?.close() }
        engine = null
        loadedModelId = null
        loadedBackend = null
        loadedTokens = 0
        loadedVision = false
    }

    private fun cancelConversationLocked(conv: Conversation?) {
        if (conv != null && conv.isAlive) {
            runCatching { conv.cancelProcess() }
        }
    }

    private fun closeConversationLocked(conv: Conversation?) {
        if (conv != null && conv.isAlive) {
            runCatching { conv.close() }
        }
    }

    companion object {
        private const val TAG = "LayerGemmaEngine"
        private const val TOP_K = 40
        private const val TOP_P = 0.95
        const val MAX_NUM_TOKENS = 4096

        /** Room for a chat with tools: instructions, tool definitions and results. Costs memory, so only chats get it. */
        const val CHAT_TOKENS = 16_384
        private const val CANCEL_DRAIN_TIMEOUT_MS = 5_000L

        private val flagsConfigured = AtomicBoolean(false)

        @OptIn(ExperimentalApi::class)
        private fun enableBenchmarkFlagOnce() {
            if (flagsConfigured.compareAndSet(false, true)) {
                runCatching { ExperimentalFlags.enableBenchmark = true }
            }
        }
    }
}
