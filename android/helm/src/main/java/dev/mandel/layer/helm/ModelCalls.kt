package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.Conversation
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Route
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class ModelRequest(
    val model: String,
    val prompt: String,
    val system: String? = null,
    val maxTokens: Int? = null,
    val timeoutMs: Long? = null,
)

internal data class ModelResult(
    val ok: Boolean,
    val model: String,
    val label: String,
    val text: String = "",
    val finishReason: String? = null,
    val usage: Usage? = null,
    val error: String? = null,
) {
    fun json() = JSONObject().apply {
        put("ok", ok)
        put("model", model)
        if (!ok) {
            put("error", error)
            return@apply
        }
        put("label", label)
        put("text", text)
        put("finishReason", finishReason ?: JSONObject.NULL)
        put("usage", usage?.let {
            JSONObject().put("inputTokens", it.inputTokens).put("outputTokens", it.outputTokens)
                .put("cachedTokens", it.cachedTokens).put("costMicrosUsd", it.costMicrosUsd)
                .put("costSource", it.costSource.name)
        } ?: JSONObject.NULL)
    }
}

internal class DirectModelCall(
    val model: ModelChoice,
    val route: Route?,
    val result: ModelResult,
    val startedAt: Long,
    val durationMs: Long,
) {
    fun charge(chat: Chat): Chat {
        val usage = result.usage ?: return chat
        return chat.copy(
            spent = chat.spent + (usage.costMicrosUsd ?: 0),
            tokensIn = chat.tokensIn + (usage.inputTokens ?: 0),
            tokensOut = chat.tokensOut + (usage.outputTokens ?: 0),
        )
    }

    fun trace(chatId: String, turnId: String) = TurnTrace.model(
        chatId, turnId, 1, startedAt, durationMs,
        outcome = when {
            result.finishReason == FinishReason.CANCELLED.wire -> "cancelled"
            !result.ok -> "error"
            result.finishReason == FinishReason.LENGTH.wire -> "length"
            else -> "ok"
        },
        provider = route?.provider?.wire,
        modelId = route?.modelId ?: model.modelId,
        finishReason = result.finishReason,
        usage = result.usage,
        offerId = model.modelId?.takeIf { it.startsWith("preset:") },
        upstream = route?.upstream,
    ).copy(kind = "direct_model", entryId = newId())
}

/** Shared by all programs on the agent. Queue time counts against the request deadline. */
internal class ModelCalls(
    private val resolve: suspend (String) -> ModelChoice,
    private val textPart: (ByteArray) -> Part,
    private val generate: (InferenceRequest) -> Flow<InferenceEvent>,
) {
    private val cloud = Semaphore(4)
    private val local = Semaphore(1)

    class Context(
        val budget: ProgramBudget? = null,
        val record: (DirectModelCall) -> Unit = {},
    )

    suspend fun ask(ctx: Context, req: ModelRequest): ModelResult {
        currentCoroutineContext().ensureActive()
        val start = System.currentTimeMillis()
        val mono = System.nanoTime()
        var choice: ModelChoice? = null
        var route: Route? = null
        fun record(result: ModelResult) {
            choice?.let { ctx.record(DirectModelCall(it, route, result, start, (System.nanoTime() - mono) / 1_000_000)) }
        }
        fun failure(message: String, usage: Usage? = null, reason: FinishReason? = null) =
            ModelResult(false, req.model, choice?.label.orEmpty(), finishReason = reason?.wire, usage = usage, error = message)

        val result = try {
            require(req.model.isNotBlank() && req.prompt.isNotBlank()) { "model and prompt must be non-blank" }
            val timeout = req.timeoutMs ?: 90_000L
            require(timeout > 0) { "timeoutMs must be positive" }
            require(req.prompt.toByteArray().size + (req.system?.toByteArray()?.size ?: 0) <= 200 * 1024) {
                "prompt and system exceed 200 KiB"
            }
            withTimeoutOrNull(minOf(timeout, 300_000L, ctx.budget?.left() ?: Long.MAX_VALUE)) {
                val model = resolve(req.model)
                choice = model
                (if (model.onPhone) local else cloud).withPermit {
                    val request = inferenceRequest(model, req)
                    val text = StringBuilder()
                    val terminal = generate(request).firstOrNull {
                        if (it is InferenceEvent.Started) route = it.route
                        if (it is InferenceEvent.Delta) text.append(it.text)
                        it is InferenceEvent.Completed || it is InferenceEvent.Failed ||
                            it is InferenceEvent.Cancelled || it is InferenceEvent.ToolCall
                    }
                    when (terminal) {
                        is InferenceEvent.Completed -> when {
                            terminal.finishReason == FinishReason.LENGTH && text.isBlank() -> failure(
                                "Output token limit reached before any answer text was produced. " +
                                    "Reasoning may have used the budget. Increase maxTokens or reduce reasoning.",
                                terminal.usage, terminal.finishReason,
                            )
                            terminal.finishReason == FinishReason.TOOL_CALLS -> failure("Unexpected tool call", terminal.usage)
                            terminal.finishReason == FinishReason.ERROR || terminal.finishReason == FinishReason.CANCELLED ->
                                failure(terminal.finishReason.wire, terminal.usage, terminal.finishReason)
                            else -> ModelResult(true, model.selector(), model.label, text.toString(),
                                terminal.finishReason.wire, terminal.usage)
                        }
                        is InferenceEvent.Failed -> failure(terminal.error.message, terminal.usage)
                        InferenceEvent.Cancelled -> failure("Model call cancelled", reason = FinishReason.CANCELLED)
                        is InferenceEvent.ToolCall -> failure("Unexpected tool call")
                        else -> failure("Model stream closed without completion")
                    }
                }
            } ?: failure("Model call timed out")
        } catch (e: CancellationException) {
            record(failure("Cancelled", reason = FinishReason.CANCELLED))
            throw e
        } catch (e: Exception) {
            failure(e.message ?: e.toString())
        }
        record(result)
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun inferenceRequest(model: ModelChoice, req: ModelRequest): InferenceRequest {
        val body = req.system?.let {
            Conversation(it, listOf(ChatMessage.User(req.prompt)), emptyList()).encode()
        } ?: req.prompt
        val defaultTokens = if (model.onPhone) 2_048 else 4_096
        val maxTokens = if (model.onPhone) 4_096 else 16_000
        return InferenceRequest(
            target = targetFor(model),
            parts = listOf(textPart(body.toByteArray())),
            privacy = privacyFor(model),
            maxOutputTokens = (req.maxTokens ?: defaultTokens).coerceIn(1, maxTokens),
            conversation = req.system != null,
        )
    }

    suspend fun askAll(ctx: Context, requests: List<ModelRequest>): List<ModelResult> = coroutineScope {
        require(requests.size <= 64) { "llm.askAll accepts at most 64 requests" }
        val batchGate = Semaphore(5)
        requests.map { async { batchGate.withPermit { ask(ctx, it) } } }.awaitAll()
    }

    suspend fun call(ctx: Context, op: String, args: JSONObject): String {
        if (op == "llmAsk") return ask(ctx, request(args)).json().toString()
        validateKeys(args, setOf("requests", "system", "maxTokens", "timeoutMs"))
        val items = args.optJSONArray("requests") ?: error("requests must be an array")
        require(items.length() <= 64) { "llm.askAll accepts at most 64 requests" }
        val requests = List(items.length()) { i ->
            request(items.optJSONObject(i) ?: error("requests[$i] must be an object"), args)
        }
        return JSONArray(askAll(ctx, requests).map { it.json() }).toString()
    }

    private fun validateKeys(a: JSONObject, allowed: Set<String>) {
        for (key in a.keys()) require(key in allowed) { "Unknown llm option: $key" }
    }

    private fun request(a: JSONObject, defaults: JSONObject? = null): ModelRequest {
        validateKeys(a, setOf("model", "prompt", "system", "maxTokens", "timeoutMs"))
        fun option(key: String) = (if (a.has(key)) a else defaults)?.opt(key)?.takeUnless { it === JSONObject.NULL }
        fun integer(key: String) = option(key)?.let {
            require(it is Number && it.toLong().toDouble() == it.toDouble()) { "$key must be an integer" }
            it.toLong()
        }
        return ModelRequest(
            a.opt("model") as? String ?: error("model must be a string"),
            a.opt("prompt") as? String ?: error("prompt must be a string"),
            option("system")?.let { it as? String ?: error("system must be a string") },
            integer("maxTokens")?.coerceIn(1, 16_000)?.toInt(),
            integer("timeoutMs"),
        )
    }
}

internal fun targetFor(model: ModelChoice) =
    model.modelId?.let { Target.Model(model.accountId.orEmpty(), it) } ?: Target.TierTarget(Tier.SMART_CLOUD)

internal fun privacyFor(model: ModelChoice) = if (model.onPhone) Privacy.LOCAL_ONLY else Privacy.ALLOW_CLOUD
