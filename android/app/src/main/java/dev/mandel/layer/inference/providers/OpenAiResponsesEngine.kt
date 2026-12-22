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
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.inference.CloudAccount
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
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

        val route = Route(
            provider = account.provider,
            modelId = modelId,
            displayName = if (isChatGptPlan) "$modelId · ChatGPT plan" else "$modelId · OpenAI",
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

        val payload = JSONObject()
            .put("model", modelId)
            .put("stream", true)
            .put("store", false)
            .put("max_output_tokens", maxOutputTokens)
            .put(
                "input",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", contentArr),
                ),
            )
        if (supportsTemperature(modelId)) {
            payload.put("temperature", temperature.toDouble())
        }

        val req = Request.Builder()
            .url(responsesUrl)
            .header("Authorization", "Bearer $bearer")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val call = http.newCall(req)

        var inTokens: Long? = null
        var outTokens: Long? = null
        var finish = FinishReason.STOP
        var sawTerminal = false

        try {
            currentCoroutineContext().ensureActive()
            var earlyExit = false
            call.awaitResponse().use { res ->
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

                            when (type) {
                                "response.output_text.delta" -> {
                                    val delta = obj.optString("delta")
                                    if (delta.isNotEmpty()) send(InferenceEvent.Delta(delta))
                                }
                                "response.completed" -> {
                                    val u = obj.optJSONObject("response")?.optJSONObject("usage")
                                    if (u != null) {
                                        if (u.has("input_tokens")) inTokens = u.optLong("input_tokens")
                                        if (u.has("output_tokens")) outTokens = u.optLong("output_tokens")
                                    }
                                    finish = FinishReason.STOP
                                    sawTerminal = true
                                }
                                "response.incomplete" -> {
                                    val u = obj.optJSONObject("response")?.optJSONObject("usage")
                                    if (u != null) {
                                        if (u.has("input_tokens")) inTokens = u.optLong("input_tokens")
                                        if (u.has("output_tokens")) outTokens = u.optLong("output_tokens")
                                    }
                                    finish = FinishReason.LENGTH
                                    sawTerminal = true
                                }
                                "response.failed", "error" -> {
                                    val errObj = obj.optJSONObject("error")
                                        ?: obj.optJSONObject("response")?.optJSONObject("error")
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
                                    send(InferenceEvent.Failed(InferenceError(errCode, msg)))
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
                    ),
                )
                return@channelFlow
            }

            send(
                InferenceEvent.Completed(
                    usage = Usage(
                        inputTokens = inTokens,
                        outputTokens = outTokens,
                        costMicrosUsd = null,
                        costSource = if (isChatGptPlan) CostSource.INCLUDED_IN_PLAN else CostSource.UNKNOWN,
                    ),
                    finishReason = finish,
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
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val sharedHttp: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()

        const val DEFAULT_API_MODEL = "gpt-5.4-mini"
        const val DEFAULT_CHATGPT_MODEL = "gpt-5.4-mini"

        val CURATED_MODELS: List<String> = listOf(
            "gpt-5.4-mini",
            "gpt-5.4",
            "gpt-4.1-mini",
            "gpt-4.1",
        )

        /** Reasoning models (`o1`, `o3`, `o4`, `gpt-5*`) reject `temperature` on `/v1/responses`. */
        internal fun supportsTemperature(modelId: String): Boolean {
            val m = modelId.trim().lowercase().substringAfterLast('/')
            return !(
                m == "o1" || m.startsWith("o1-") ||
                    m == "o3" || m.startsWith("o3-") ||
                    m == "o4" || m.startsWith("o4-") ||
                    m == "gpt-5" || m.startsWith("gpt-5-") || m.startsWith("gpt-5.")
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
                else -> "OpenAI returned HTTP $httpCode."
            }
            return InferenceError(code, msg)
        }
    }
}
