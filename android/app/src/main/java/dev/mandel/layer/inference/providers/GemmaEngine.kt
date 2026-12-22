package dev.mandel.layer.inference.providers

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Route
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.inference.ModelCatalog
import dev.mandel.layer.inference.withImmediateCancelHook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
 * loaded at a time, serializing generation, enforcing `maxOutputTokens`, and awaiting native
 * terminal callbacks before deleting `Conversation` handles to prevent JNI UAF.
 */
class GemmaEngine(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Mutex()
    private val convLock = Any()

    @Volatile
    private var loadedModelId: String? = null
    @Volatile
    private var engine: Engine? = null
    private var loadedTokens = 0
    private var activeConversation: Conversation? = null
    @Volatile
    var lastUsedAtMs: Long = 0L
        private set

    val isLoaded: Boolean
        get() = engine != null

    fun generate(
        modelId: String,
        parts: List<ResolvedInputPart>,
        temperature: Float,
        maxOutputTokens: Int,
        chat: ResolvedConversation? = null,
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
            val eng = try {
                if (loadedModelId != spec.id || engine == null) {
                    send(InferenceEvent.Progress(stage = "Opening ${spec.label}…"))
                }
                ensureEngineLocked(spec.id, if (chat != null) CHAT_TOKENS else MAX_NUM_TOKENS)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w(TAG, "Failed to initialize Gemma engine for ${spec.id}", t)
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

            val contentList = ArrayList<Content>()
            for (p in parts) {
                if (!p.text.isNullOrEmpty()) contentList += Content.Text(p.text)
                if (p.imageBytes != null && p.imageBytes.isNotEmpty()) contentList += Content.ImageBytes(p.imageBytes)
            }
            if (chat == null && contentList.isEmpty()) {
                send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, "Empty request.")))
                return@withLock
            }

            val sampler = SamplerConfig(
                topK = 40,
                topP = 0.95,
                temperature = temperature.toDouble().coerceIn(0.0, 2.0),
            )
            val history = chat?.let(GemmaChat::messages)
            val conv = try {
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
                Log.w(TAG, "createConversation failed", t)
                send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.ENGINE_FAILED, "Couldn't start ${spec.label} session.")))
                return@withLock
            }

            synchronized(convLock) {
                activeConversation = conv
            }
            lastUsedAtMs = System.currentTimeMillis()
            var emittedChars = 0L

            var called = false

            val deltaChannel = Channel<InferenceEvent>(Channel.UNLIMITED)
            val terminal = CompletableDeferred<Throwable?>()
            var streamStarted = false

            val callback = object : MessageCallback {
                override fun onMessage(message: Message) {
                    val chunk = message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                        .replace(GemmaChat.CHANNEL_END, "")
                    for (thought in message.channels.values) if (thought.isNotEmpty()) deltaChannel.trySend(InferenceEvent.Thinking(thought))
                    if (chunk.isNotEmpty()) {
                        deltaChannel.trySend(InferenceEvent.Delta(chunk))
                    }
                    for (c in message.toolCalls) deltaChannel.trySend(InferenceEvent.ToolCall(GemmaChat.use(c)))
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
                            is InferenceEvent.Delta -> emittedChars += ev.text.length
                            is InferenceEvent.ToolCall -> called = true
                            else -> {}
                        }
                        send(ev)
                    }

                    val err = terminal.await()
                    if (err != null) {
                        throw err
                    }
                }

                lastUsedAtMs = System.currentTimeMillis()
                send(
                    InferenceEvent.Completed(
                        usage = Usage(
                            outputTokens = (emittedChars / 4L).coerceAtLeast(1L),
                            costMicrosUsd = 0L,
                            costSource = CostSource.LOCAL,
                        ),
                        finishReason = if (called) FinishReason.TOOL_CALLS else FinishReason.STOP,
                    ),
                )
            } catch (ce: CancellationException) {
                synchronized(convLock) {
                    cancelConversationLocked(conv)
                }
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Gemma generation failed", t)
                send(
                    InferenceEvent.Failed(
                        InferenceError(InferenceErrorCode.ENGINE_FAILED, "On-device generation interrupted."),
                    ),
                )
            } finally {
                if (streamStarted && !terminal.isCompleted) {
                    synchronized(convLock) {
                        cancelConversationLocked(conv)
                    }
                    // Wait for native onDone/onError before nativeDeleteConversation to prevent UAF.
                    withContext(NonCancellable) {
                        withTimeoutOrNull(CANCEL_DRAIN_TIMEOUT_MS) {
                            terminal.await()
                        }
                    }
                }
                deltaChannel.close()
                synchronized(convLock) {
                    if (activeConversation === conv) {
                        activeConversation = null
                    }
                    closeConversationLocked(conv)
                }
                lastUsedAtMs = System.currentTimeMillis()
            }
        }
    }.flowOn(Dispatchers.Default)

    fun cancelActive() {
        synchronized(convLock) {
            cancelConversationLocked(activeConversation)
        }
    }

    suspend fun unloadIfIdle(idleMs: Long = 90_000L) {
        if (engine == null) return
        val now = System.currentTimeMillis()
        val hasActive = synchronized(convLock) { activeConversation != null }
        if (hasActive || now - lastUsedAtMs < idleMs) return
        lock.withLock {
            val stillActive = synchronized(convLock) { activeConversation != null }
            if (!stillActive && System.currentTimeMillis() - lastUsedAtMs >= idleMs) {
                unloadLocked()
            }
        }
    }

    suspend fun unloadNow() {
        lock.withLock { unloadLocked() }
    }

    private fun ensureEngineLocked(modelId: String, tokens: Int): Engine {
        val current = engine
        if (current != null && loadedModelId == modelId && loadedTokens >= tokens && current.isInitialized()) {
            return current
        }
        unloadLocked()

        val modelPath = ModelCatalog.installedFile(appContext, modelId).absolutePath
        val cacheDir = ModelCatalog.cacheRoot(appContext).absolutePath

        // Try GPU first (with GPU vision encoder), closing any failed GPU Engine before CPU fallback.
        var gpuEngine: Engine? = null
        val created = try {
            val gpuCfg = EngineConfig(
                modelPath = modelPath,
                backend = Backend.GPU(),
                visionBackend = Backend.GPU(),
                maxNumTokens = tokens,
                maxNumImages = 4,
                cacheDir = cacheDir,
            )
            Engine(gpuCfg).also { gpuEngine = it }.apply { initialize() }
        } catch (t: Throwable) {
            runCatching { gpuEngine?.close() }
            Log.w(TAG, "GPU backend init failed for $modelId, falling back to CPU", t)
            var cpuEngine: Engine? = null
            try {
                val cpuCfg = EngineConfig(
                    modelPath = modelPath,
                    backend = Backend.CPU(),
                    visionBackend = Backend.CPU(),
                    maxNumTokens = tokens,
                    maxNumImages = 4,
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
        loadedTokens = tokens
        lastUsedAtMs = System.currentTimeMillis()
        return created
    }

    private fun unloadLocked() {
        synchronized(convLock) {
            cancelConversationLocked(activeConversation)
            closeConversationLocked(activeConversation)
            activeConversation = null
        }
        runCatching { engine?.close() }
        engine = null
        loadedModelId = null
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
        const val MAX_NUM_TOKENS = 4096

        /** Room for a chat with tools: instructions, tool definitions and results. Costs memory, so only chats get it. */
        const val CHAT_TOKENS = 16_384
        private const val CANCEL_DRAIN_TIMEOUT_MS = 2_000L
    }
}
