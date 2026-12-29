package dev.mandel.layer.inference.providers

import android.util.Base64
import android.util.Log
import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Route
import dev.mandel.layer.client.inference.ServingInfo
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.inference.CloudAccount
import dev.mandel.layer.inference.CloudModelOption
import dev.mandel.layer.inference.CloudModelOptions
import dev.mandel.layer.inference.CloudModelOptionsCodec
import dev.mandel.layer.inference.awaitResponse
import dev.mandel.layer.inference.withImmediateCancelHook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Shared OpenAI `/v1/responses` streaming adapter supporting BOTH:
 * - Standard OpenAI API keys (`Provider.OPENAI_API`)
 * - Official Sign in with ChatGPT subscription tokens (`Provider.CHATGPT`, via [ChatGptAuth])
 *
 * Always sets `stream: true` and `store: false`, and never silently falls back between
 * ChatGPT subscription accounts and billed API keys.
 */
class OpenAiResponsesEngine(
    private val chatGptAuth: ChatGptAuth,
    private val http: OkHttpClient = sharedHttp,
    private val responsesUrl: String = RESPONSES_URL,
) {
    fun generate(
        account: CloudAccount,
        modelId: String,
        parts: List<ResolvedInputPart>,
        temperature: Float,
        maxOutputTokens: Int,
        displayLabel: String? = null,
        conversation: ResolvedConversation? = null,
        options: CloudModelOptions = CloudModelOptions(),
        cacheScope: String? = null,
    ): Flow<InferenceEvent> = channelFlow {
        if (parts.any { it.audioBytes != null && it.audioBytes.isNotEmpty() }) {
            send(
                InferenceEvent.Failed(
                    InferenceError(
                        InferenceErrorCode.UNSUPPORTED_INPUT,
                        "OpenAI Responses adapter does not support audio input here.",
                    ),
                ),
            )
            return@channelFlow
        }

        val isChatGptPlan = account.provider == Provider.CHATGPT
        val bearer = if (isChatGptPlan) {
            chatGptAuth.getValidAccessToken().getOrElse { e ->
                if (e is CancellationException) throw e
                send(InferenceEvent.Failed(classifyChatGptAuthError(e)))
                return@channelFlow
            }
        } else {
            OpenRouterEngine.sanitizeApiKey(account.secret) ?: run {
                send(
                    InferenceEvent.Failed(
                        InferenceError(
                            InferenceErrorCode.SIGN_IN_REQUIRED,
                            "Saved OpenAI API key is invalid — update it in Layer.",
                        ),
                    ),
                )
                return@channelFlow
            }
        }

        val shortLabel = displayLabel?.takeIf { it.isNotBlank() }
            ?: modelId.substringAfterLast('/').ifBlank { modelId }
        val route = Route(
            provider = account.provider,
            modelId = modelId,
            displayName = if (isChatGptPlan) "$shortLabel · ChatGPT plan" else "$shortLabel · OpenAI",
            local = false,
        )
        send(InferenceEvent.Started(route))

        val contentArr = JSONArray()
        for (p in parts) {
            if (!p.text.isNullOrEmpty()) {
                contentArr.put(JSONObject().put("type", "input_text").put("text", p.text))
            }
            if (p.imageBytes != null && p.imageBytes.isNotEmpty()) {
                val mime = p.imageMime?.ifBlank { "image/jpeg" } ?: "image/jpeg"
                val b64 = Base64.encodeToString(p.imageBytes, Base64.NO_WRAP)
                contentArr.put(
                    JSONObject()
                        .put("type", "input_image")
                        .put("image_url", "data:$mime;base64,$b64"),
                )
            }
        }

        val single = JSONObject()
            .put("model", modelId)
            .put("stream", true)
            .put("store", false)
            .put(
                "input",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", contentArr),
                ),
            )
        if (!isChatGptPlan && supportsTemperature(modelId)) {
            single.put("temperature", temperature.toDouble())
        }

        // A ChatGPT plan refuses max_output_tokens and temperature outright.
        if (!isChatGptPlan) single.put("max_output_tokens", maxOutputTokens)
        val payload = conversation?.let {
            ResponsesChat.payload(
                modelId, it, isChatGptPlan, maxOutputTokens,
                reasons = !supportsTemperature(modelId), cacheKey = cacheScope,
            )
        } ?: single
        val explicitReasoningEffort = options.reasoning?.effort != null
        CloudModelOptionsCodec.applyOpenAiOptions(payload, options, isChatGptPlan)
        val toolCalls = ResponsesChat.Reader()

        fun request() = http.newCall(
            Request.Builder()
                .url(responsesUrl)
                .header("Authorization", "Bearer $bearer")
                .header("Accept", "text/event-stream")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build(),
        )
        val refusedOptions = mutableListOf<String>()
        val started = System.nanoTime()
        fun elapsedMs() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        var ttftMs: Long? = null
        var call = request()

        var inTokens: Long? = null
        var outTokens: Long? = null
        var cachedTokens: Long? = null
        var finish = FinishReason.STOP
        var sawTerminal = false
        var servedTier: String? = null
        fun currentServing(): ServingInfo? = servedTier?.let { ServingInfo(serviceTier = it) }

        try {
            currentCoroutineContext().ensureActive()
            var earlyExit = false
            var answer = call.awaitResponse()
            // Nice to have, but not every model or plan takes them: drop what's refused and ask again.
            // Never silently strip explicit reasoning.effort or service_tier requested by a model preset.
            while (answer.code == 400) {
                val body = answer.peekBody(64 * 1024L).string()
                if (fallbackToInstructions(body, payload)) {
                    refusedOptions += "developer"
                    Log.w(TAG, "HTTP 400: retrying with top-level instructions instead of the developer prefix")
                } else {
                    val refused = refusedOption(body, payload, explicitReasoningEffort) ?: break
                    refusedOptions += refused
                    if (refused == "reasoning.summary") {
                        payload.optJSONObject("reasoning")?.remove("summary")
                    } else {
                        payload.remove(refused)
                    }
                }
                answer.close()
                call = request()
                answer = call.awaitResponse()
            }
            answer.use { res ->
                withImmediateCancelHook(onCancel = {
                    call.cancel()
                    runCatching { res.close() }
                }) {
                    currentCoroutineContext().ensureActive()
                    if (!res.isSuccessful) {
                        val errBody = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
                        send(InferenceEvent.Failed(classifyHttpError(res.code, errBody, isChatGptPlan)))
                        earlyExit = true
                        return@withImmediateCancelHook
                    }

                    val stream = res.body?.byteStream() ?: run {
                        send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "Empty response from OpenAI.")))
                        earlyExit = true
                        return@withImmediateCancelHook
                    }

                    var streamFailed = false
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        SseReader.read(
                            reader = reader,
                            checkActive = { currentCoroutineContext().ensureActive() },
                        ) { ev ->
                            val data = ev.data.trim()
                            if (data.isEmpty()) return@read true
                            if (data == "[DONE]") return@read false
                            val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@read true
                            val type = obj.optString("type").ifBlank { ev.event }

                            if (ttftMs == null && type.endsWith(".delta") && !obj.isNull("delta") && obj.optString("delta").isNotEmpty()) {
                                ttftMs = elapsedMs()
                            }
                            toolCalls.read(type, obj)?.let { send(it) }
                            when (type) {
                                "response.created" -> {
                                    (obj.optJSONObject("response")?.opt("service_tier") as? String)
                                        ?.trim()?.takeIf { it.isNotEmpty() }?.let { servedTier = it }
                                }
                                "response.output_text.delta" -> {
                                    val delta = if (obj.isNull("delta")) "" else obj.optString("delta")
                                    if (delta.isNotEmpty()) send(InferenceEvent.Delta(delta))
                                }
                                "response.completed" -> {
                                    val respObj = obj.optJSONObject("response")
                                    (respObj?.opt("service_tier") as? String)
                                        ?.trim()?.takeIf { it.isNotEmpty() }?.let { servedTier = it }
                                    val u = respObj?.optJSONObject("usage")
                                    if (u != null) {
                                        if (u.has("input_tokens") && !u.isNull("input_tokens")) inTokens = u.optLong("input_tokens")
                                        if (u.has("output_tokens") && !u.isNull("output_tokens")) outTokens = u.optLong("output_tokens")
                                        parseOpenAiCachedTokens(u)?.let { cachedTokens = it }
                                    }
                                    finish = FinishReason.STOP
                                    sawTerminal = true
                                }
                                "response.incomplete" -> {
                                    val respObj = obj.optJSONObject("response")
                                    (respObj?.opt("service_tier") as? String)
                                        ?.trim()?.takeIf { it.isNotEmpty() }?.let { servedTier = it }
                                    val u = respObj?.optJSONObject("usage")
                                    if (u != null) {
                                        if (u.has("input_tokens") && !u.isNull("input_tokens")) inTokens = u.optLong("input_tokens")
                                        if (u.has("output_tokens") && !u.isNull("output_tokens")) outTokens = u.optLong("output_tokens")
                                        parseOpenAiCachedTokens(u)?.let { cachedTokens = it }
                                    }
                                    finish = FinishReason.LENGTH
                                    sawTerminal = true
                                }
                                "response.failed", "error" -> {
                                    val respObj = obj.optJSONObject("response")
                                    (respObj?.opt("service_tier") as? String)
                                        ?.trim()?.takeIf { it.isNotEmpty() }?.let { servedTier = it }
                                    val errObj = obj.optJSONObject("error")
                                        ?: respObj?.optJSONObject("error")
                                    val errCodeStr = errObj?.optString("code").orEmpty()
                                    val errTypeStr = errObj?.optString("type").orEmpty()
                                    val errCode = if (
                                        errCodeStr.contains("quota", true) ||
                                        errTypeStr.contains("quota", true) ||
                                        errCodeStr.contains("limit", true)
                                    ) {
                                        InferenceErrorCode.QUOTA_EXCEEDED
                                    } else {
                                        InferenceErrorCode.PROVIDER_ERROR
                                    }
                                    val msg = errObj?.optString("message").orEmpty().ifBlank {
                                        if (isChatGptPlan) "ChatGPT plan request failed." else "OpenAI request failed."
                                    }
                                    send(InferenceEvent.Failed(InferenceError(errCode, msg), serving = currentServing()))
                                    streamFailed = true
                                    return@read false
                                }
                            }
                            true
                        }
                    }
                    if (streamFailed) earlyExit = true
                }
            }
            if (earlyExit) return@channelFlow

            currentCoroutineContext().ensureActive()
            if (!sawTerminal) {
                send(
                    InferenceEvent.Failed(
                        InferenceError(
                            InferenceErrorCode.PROVIDER_ERROR,
                            "OpenAI stream ended unexpectedly before completion.",
                        ),
                        serving = currentServing(),
                    ),
                )
                return@channelFlow
            }

            val wallMs = elapsedMs()
            val input = payload.getJSONArray("input")
            val devPrefix = input.optJSONObject(0)?.optString("role") == "developer"
            val carryIn = (0 until input.length()).count { input.optJSONObject(it)?.optString("type") == "reasoning" }
            val keyHash = (payload.opt("prompt_cache_key") as? String)?.let { fingerprint(it) } ?: "none"
            val prefixHash = fingerprint(payload.opt("tools"), input.opt(0), input.opt(1))
            Log.i(
                TAG,
                "model=$modelId plan=$isChatGptPlan devPrefix=$devPrefix cacheKeyHash=$keyHash " +
                    "refused=$refusedOptions carryIn=$carryIn carryOut=${toolCalls.carryCount} " +
                    "inputTokens=$inTokens cachedTokens=$cachedTokens outputTokens=$outTokens " +
                    "ttftMs=$ttftMs wallMs=$wallMs prefixHash=$prefixHash",
            )
            toolCalls.finish().forEach { send(it) }
            send(
                InferenceEvent.Completed(
                    usage = Usage(
                        inputTokens = inTokens,
                        outputTokens = outTokens,
                        cachedTokens = cachedTokens,
                        costMicrosUsd = null,
                        costSource = if (isChatGptPlan) CostSource.INCLUDED_IN_PLAN else CostSource.UNKNOWN,
                    ),
                    finishReason = endOf(toolCalls.calls > 0, finish),
                    serving = currentServing(),
                ),
            )
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (io: IOException) {
            if (call.isCanceled() || !currentCoroutineContext().isActive) {
                throw CancellationException("OpenAI request cancelled", io)
            }
            Log.w(TAG, "OpenAI Responses network failure", io)
            send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.NETWORK, "Couldn't reach OpenAI.")))
        } catch (t: Throwable) {
            Log.w(TAG, "OpenAI Responses request failed", t)
            send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "Couldn't reach OpenAI.")))
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        private const val TAG = "LayerOpenAiResponses"
        private const val RESPONSES_URL = "https://api.openai.com/v1/responses"
        private const val MODELS_URL = "https://api.openai.com/v1/models"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val sharedHttp: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()

        // Legacy fallbacks retained for backward compatibility until UI switches fully to live catalog.
        const val DEFAULT_API_MODEL = "gpt-5.4-mini"
        const val DEFAULT_CHATGPT_MODEL = "gpt-5.4-mini"

        val CURATED_MODELS: List<String> = listOf(
            "gpt-5.4-mini",
            "gpt-5.4",
            "gpt-4.1-mini",
            "gpt-4.1",
        )

        private val REASONING_SERIES_RE = Regex("^o\\d+([-.].*)?$")

        private val EXCLUDED_API_MODEL_SUBSTRINGS = listOf(
            "whisper",
            "tts",
            "dall-e",
            "embedding",
            "moderation",
            "babbage",
            "davinci",
            "curie",
            "sora",
            "realtime",
            "audio-preview",
            "-audio",
            "transcribe",
            "diarize",
            "-instruct",
            "gpt-image",
            "chatgpt-image",
        )

        /**
         * Fetches live models available to a Sign in with ChatGPT (SIWC) subscription token per
         * `developers.openai.com/siwc/token-sharing-open-source/models-and-inference`:
         * `GET https://api.openai.com/v1/models`, parsing `models[]` with `visibility == "list"`,
         * preserving exact server ordering (`slug` -> `id`, `display_name` fallback `slug` -> `label`),
         * with fallback support if OpenAI responds with a `data[]` list.
         */
        suspend fun fetchChatGptModels(accessToken: String): Result<List<CloudModelOption>> =
            fetchChatGptModels(accessToken = accessToken, http = sharedHttp, modelsUrl = MODELS_URL)

        internal suspend fun fetchChatGptModels(
            accessToken: String,
            http: OkHttpClient,
            modelsUrl: String = MODELS_URL,
        ): Result<List<CloudModelOption>> = fetchModelsRaw(
            bearerToken = accessToken,
            isChatGptPlan = true,
            http = http,
            modelsUrl = modelsUrl,
            parser = ::parseChatGptModelsJson,
        )

        /**
         * Fetches live chat/reasoning/responses models available to an OpenAI API key:
         * `GET https://api.openai.com/v1/models`, parsing `data[]`, excluding non-chat utility
         * models (`whisper`, `tts`, `dall-e`, `text-embedding`, `omni-moderation`, `babbage`,
         * `davinci`, `sora`, `realtime`, `audio-preview`, `transcribe`, etc.), and sorting newest
         * first (`created` desc).
         */
        suspend fun fetchOpenAiApiModels(apiKey: String): Result<List<CloudModelOption>> =
            fetchOpenAiApiModels(apiKey = apiKey, http = sharedHttp, modelsUrl = MODELS_URL)

        internal suspend fun fetchOpenAiApiModels(
            apiKey: String,
            http: OkHttpClient,
            modelsUrl: String = MODELS_URL,
        ): Result<List<CloudModelOption>> = fetchModelsRaw(
            bearerToken = apiKey,
            isChatGptPlan = false,
            http = http,
            modelsUrl = modelsUrl,
            parser = ::parseOpenAiApiModelsJson,
        )

        private suspend fun fetchModelsRaw(
            bearerToken: String,
            isChatGptPlan: Boolean,
            http: OkHttpClient,
            modelsUrl: String,
            parser: (String) -> List<CloudModelOption>,
        ): Result<List<CloudModelOption>> = withContext(Dispatchers.IO) {
            val cleanBearer = OpenRouterEngine.sanitizeApiKey(bearerToken)
                ?: return@withContext Result.failure(
                    IllegalArgumentException(
                        if (isChatGptPlan) "ChatGPT access token is invalid." else "OpenAI API key is invalid.",
                    ),
                )
            val client = http.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(modelsUrl)
                .header("Authorization", "Bearer $cleanBearer")
                .get()
                .build()
            val call = client.newCall(req)
            try {
                currentCoroutineContext().ensureActive()
                call.awaitResponse().use { res ->
                    withImmediateCancelHook(onCancel = {
                        call.cancel()
                        runCatching { res.close() }
                    }) {
                        val raw = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            val err = classifyHttpError(res.code, raw, isChatGptPlan)
                            return@withImmediateCancelHook Result.failure(IllegalStateException(err.message))
                        }
                        val parsed = parser(raw)
                        if (parsed.isEmpty()) {
                            val who = if (isChatGptPlan) "ChatGPT" else "OpenAI"
                            Result.failure(IllegalStateException("$who returned no available models."))
                        } else {
                            Result.success(parsed)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                call.cancel()
                throw ce
            } catch (io: IOException) {
                if (call.isCanceled() || !currentCoroutineContext().isActive) {
                    throw CancellationException("OpenAI model fetch cancelled", io)
                }
                Result.failure(io)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

        /**
         * Parses ChatGPT SIWC `GET /v1/models` JSON.
         * - Primary format: `models[]` with `visibility == "list"`, preserving exact server order,
         *   mapping `slug` -> `id` and `display_name` (fallback `slug`) -> `label`.
         * - Fallback format: `data[]` (`id` field) if OpenAI responds with a standard list payload.
         */
        internal fun parseChatGptModelsJson(rawJson: String): List<CloudModelOption> {
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
            val modelsArr = root.optJSONArray("models")
            if (modelsArr != null) {
                val out = ArrayList<CloudModelOption>(modelsArr.length())
                val seen = HashSet<String>(modelsArr.length())
                for (i in 0 until modelsArr.length()) {
                    val o = modelsArr.optJSONObject(i) ?: continue
                    val visibility = o.optString("visibility").trim()
                    if (!visibility.equals("list", ignoreCase = true)) continue
                    val id = o.optString("slug").trim().ifBlank { o.optString("id").trim() }
                    if (id.isEmpty() || !seen.add(id)) continue
                    val label = o.optString("display_name").trim()
                        .ifBlank { o.optString("name").trim() }
                        .ifBlank { id }
                    val vision = extractVisionFromModalities(o) ?: guessOpenAiVision(id)
                    val contextTokens = extractPositiveInt(o, "context_window")
                        ?: extractPositiveInt(o, "context_length")
                    out += CloudModelOption(
                        id = id,
                        label = label,
                        vision = vision,
                        contextTokens = contextTokens,
                    )
                }
                return out
            }

            // Fallback: handle standard `data[]` response shape just in case.
            val dataArr = root.optJSONArray("data") ?: return emptyList()
            val hasVisibilityField = (0 until dataArr.length()).any { idx ->
                dataArr.optJSONObject(idx)?.has("visibility") == true
            }
            if (hasVisibilityField) {
                val out = ArrayList<CloudModelOption>(dataArr.length())
                val seen = HashSet<String>(dataArr.length())
                for (i in 0 until dataArr.length()) {
                    val o = dataArr.optJSONObject(i) ?: continue
                    if (!o.optString("visibility").trim().equals("list", ignoreCase = true)) continue
                    val id = o.optString("slug").trim().ifBlank { o.optString("id").trim() }
                    if (id.isEmpty() || !seen.add(id)) continue
                    val label = o.optString("display_name").trim()
                        .ifBlank { o.optString("name").trim() }
                        .ifBlank { id }
                    val vision = extractVisionFromModalities(o) ?: guessOpenAiVision(id)
                    val contextTokens = extractPositiveInt(o, "context_window")
                        ?: extractPositiveInt(o, "context_length")
                    out += CloudModelOption(id = id, label = label, vision = vision, contextTokens = contextTokens)
                }
                return out
            }
            return parseOpenAiApiDataArray(dataArr)
        }

        /**
         * Parses OpenAI API `GET /v1/models` JSON (`data[]`), keeping chat/reasoning/responses
         * models and sorting newest first (`created` desc).
         */
        internal fun parseOpenAiApiModelsJson(rawJson: String): List<CloudModelOption> {
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
            val dataArr = root.optJSONArray("data") ?: return emptyList()
            return parseOpenAiApiDataArray(dataArr)
        }

        private fun parseOpenAiApiDataArray(dataArr: JSONArray): List<CloudModelOption> {
            data class Entry(val option: CloudModelOption, val created: Long)

            val entries = ArrayList<Entry>(dataArr.length())
            for (i in 0 until dataArr.length()) {
                val o = dataArr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                if (id.isEmpty() || !isEligibleOpenAiApiModel(id)) continue
                val label = o.optString("display_name").trim()
                    .ifBlank { o.optString("name").trim() }
                    .ifBlank { id }
                val created = o.optLong("created", 0L)
                val vision = extractVisionFromModalities(o) ?: guessOpenAiVision(id)
                val contextTokens = extractPositiveInt(o, "context_window")
                    ?: extractPositiveInt(o, "context_length")
                entries += Entry(
                    option = CloudModelOption(
                        id = id,
                        label = label,
                        vision = vision,
                        contextTokens = contextTokens,
                    ),
                    created = created,
                )
            }
            val sorted = entries.sortedByDescending { it.created }
            val out = ArrayList<CloudModelOption>(sorted.size)
            val seen = HashSet<String>(sorted.size)
            for (e in sorted) {
                if (seen.add(e.option.id)) {
                    out += e.option
                }
            }
            return out
        }

        /**
         * Returns true for chat/reasoning/responses OpenAI API models (`gpt-*`, `o1*`, `o3*`,
         * `o4*`, `chatgpt-*`, etc.) and excludes non-chat utility models (`whisper`, `tts`,
         * `dall-e`, `text-embedding`, `omni-moderation`, `babbage`, `davinci`, `sora`,
         * `realtime`, `audio-preview`, `transcribe`, etc.).
         */
        internal fun isEligibleOpenAiApiModel(modelId: String): Boolean {
            val m = modelId.trim().lowercase(Locale.ROOT)
            if (m.isEmpty()) return false
            if (EXCLUDED_API_MODEL_SUBSTRINGS.any { it in m }) return false
            if (m == "ada" || m.startsWith("ada-") || m.startsWith("text-ada")) return false
            return m.startsWith("gpt-") ||
                m.startsWith("chatgpt-") ||
                REASONING_SERIES_RE.matches(m) ||
                m.startsWith("codex-") ||
                m.startsWith("ft:gpt-")
        }

        private fun guessOpenAiVision(modelId: String): Boolean {
            val m = modelId.trim().lowercase(Locale.ROOT)
            return !(
                m.startsWith("gpt-3.5") ||
                    m == "o1-mini" || m.startsWith("o1-mini-") ||
                    m == "o3-mini" || m.startsWith("o3-mini-")
                )
        }

        private fun extractVisionFromModalities(obj: JSONObject): Boolean? {
            val mods = obj.optJSONArray("input_modalities") ?: return null
            if (mods.length() == 0) return null
            for (i in 0 until mods.length()) {
                if (mods.optString(i).trim().equals("image", ignoreCase = true)) return true
            }
            return false
        }

        private fun extractPositiveInt(obj: JSONObject, key: String): Int? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val v = obj.optInt(key, -1)
            return if (v > 0) v else null
        }

        private fun fingerprint(vararg parts: Any?): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (part in parts) digest.update(part.toString().toByteArray())
            return digest.digest().take(6).joinToString("") { "%02x".format(it) }
        }

        private fun errorFields(body: String): List<String> {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val error = root.optJSONObject("error") ?: root
            return listOf(error.optString("param"), error.optString("message"), root.optString("detail"))
        }

        internal fun fallbackToInstructions(errorBody: String, payload: JSONObject): Boolean {
            val input = payload.optJSONArray("input") ?: return false
            val first = input.optJSONObject(0) ?: return false
            if (first.optString("role") != "developer") return false
            val prefixField = Regex("""\b(instructions|developer)\b""", RegexOption.IGNORE_CASE)
            if (errorFields(errorBody).none(prefixField::containsMatchIn)) return false
            val text = first.getJSONArray("content").getJSONObject(0).getString("text")
            payload.put("instructions", text)
            input.remove(0)
            return true
        }

        /** The optional field an error 400 is about, if it's one we can do without. */
        internal fun refusedOption(
            errorBody: String,
            payload: JSONObject,
            explicitReasoningEffort: Boolean = false,
        ): String? {
            val about = errorFields(errorBody)
            val optional = listOf("prompt_cache_key", "include", "reasoning", "temperature", "max_output_tokens")
            // Prefer the named parameter over other fields mentioned in the explanation.
            val matched = about.firstNotNullOfOrNull { field ->
                optional.firstOrNull { payload.has(it) && field.contains(it, ignoreCase = true) }
            } ?: return null
            if (matched == "reasoning" && explicitReasoningEffort) {
                val reasoning = payload.optJSONObject("reasoning")
                val mentionsSummary = about.any { it.contains("summar", ignoreCase = true) }
                val mentionsEffort = about.any { it.contains("effort", ignoreCase = true) }
                return if (reasoning != null && reasoning.has("summary") && mentionsSummary && !mentionsEffort) {
                    "reasoning.summary"
                } else {
                    null
                }
            }
            return matched
        }

        internal fun supportsTemperature(modelId: String): Boolean {
            val m = modelId.trim().lowercase().substringAfterLast('/')
            return !(
                m == "o1" || m.startsWith("o1-") ||
                    m == "o3" || m.startsWith("o3-") ||
                    m == "o4" || m.startsWith("o4-") ||
                    m == "gpt-5" || m.startsWith("gpt-5-") || m.startsWith("gpt-5.") ||
                    m == "gpt-6" || m.startsWith("gpt-6-") || m.startsWith("gpt-6.")
                )
        }

        internal fun classifyChatGptAuthError(t: Throwable): InferenceError = when (t) {
            is ChatGptAuthException -> when {
                t.requiresReauth -> InferenceError(
                    InferenceErrorCode.SIGN_IN_REQUIRED,
                    t.message ?: "Sign in to ChatGPT again in Layer.",
                )
                t.isNetworkError -> InferenceError(
                    InferenceErrorCode.NETWORK,
                    t.message ?: "Couldn't reach ChatGPT — check your internet connection.",
                )
                t.httpCode == 429 -> InferenceError(
                    InferenceErrorCode.RATE_LIMITED,
                    t.message ?: "ChatGPT authentication is rate-limited — try again shortly.",
                )
                else -> InferenceError(
                    InferenceErrorCode.PROVIDER_ERROR,
                    t.message ?: "ChatGPT authentication service is temporarily unavailable.",
                )
            }
            is IOException -> InferenceError(
                InferenceErrorCode.NETWORK,
                "Couldn't reach ChatGPT — check your internet connection.",
            )
            else -> InferenceError(
                InferenceErrorCode.PROVIDER_ERROR,
                t.message?.takeIf { it.isNotBlank() } ?: "Couldn't refresh ChatGPT session.",
            )
        }

        internal fun classifyHttpError(httpCode: Int, errorBody: String, isChatGptPlan: Boolean): InferenceError {
            val errObj = runCatching { JSONObject(errorBody).optJSONObject("error") }.getOrNull()
            val errCodeStr = errObj?.optString("code").orEmpty()
            val errTypeStr = errObj?.optString("type").orEmpty()
            val isQuota = errCodeStr.equals("insufficient_quota", ignoreCase = true) ||
                errTypeStr.equals("insufficient_quota", ignoreCase = true)

            val code = when {
                httpCode == 401 || httpCode == 403 -> InferenceErrorCode.SIGN_IN_REQUIRED
                httpCode == 402 -> InferenceErrorCode.QUOTA_EXCEEDED
                httpCode == 429 && isQuota -> InferenceErrorCode.QUOTA_EXCEEDED
                httpCode == 429 -> InferenceErrorCode.RATE_LIMITED
                else -> InferenceErrorCode.PROVIDER_ERROR
            }
            val msg = when {
                httpCode == 401 || httpCode == 403 ->
                    if (isChatGptPlan) "ChatGPT session expired — sign in again in Layer."
                    else "OpenAI API key was rejected."
                httpCode == 429 && isQuota ->
                    if (isChatGptPlan) "ChatGPT plan usage limit reached — try again later or switch models."
                    else "OpenAI API quota exceeded — check your OpenAI billing settings."
                httpCode == 429 && isChatGptPlan ->
                    "ChatGPT plan usage limit reached — try again later or switch models."
                httpCode == 429 ->
                    "OpenAI rate limit reached — try again shortly."
                else -> listOfNotNull(
                    "OpenAI returned HTTP $httpCode.",
                    errObj?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: runCatching { JSONObject(errorBody).optString("detail") }.getOrNull()?.takeIf { it.isNotBlank() },
                    errObj?.optString("param")?.takeIf { it.isNotBlank() && it != "null" }?.let { "($it)" },
                ).joinToString(" ").take(400)
            }
            return InferenceError(code, msg)
        }
    }
}

internal fun parseOpenAiCachedTokens(u: JSONObject): Long? {
    fun nonNeg(obj: JSONObject?, key: String): Long? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        val v = obj.optLong(key, -1L)
        return if (v >= 0L) v else null
    }
    return nonNeg(u.optJSONObject("input_tokens_details"), "cached_tokens")
        ?: nonNeg(u.optJSONObject("prompt_tokens_details"), "cached_tokens")
        ?: nonNeg(u, "cached_tokens")
}
