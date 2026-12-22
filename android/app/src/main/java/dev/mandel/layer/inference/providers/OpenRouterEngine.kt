package dev.mandel.layer.inference.providers

import android.net.Uri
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
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

data class OpenRouterModelOption(
    val id: String,
    val label: String,
    val supportsVision: Boolean,
)

data class OpenRouterPkceSession(
    val authUrl: Uri,
    val codeVerifier: String,
    val state: String = "",
    val expiresAtMs: Long = 0L,
)

internal data class OpenRouterPkceSpec(
    val authUrlString: String,
    val codeVerifier: String,
    val state: String,
    val expiresAtMs: Long,
)

sealed interface PkceValidationResult {
    data class Valid(val codeVerifier: String) : PkceValidationResult
    data object StateMismatch : PkceValidationResult
    data object Expired : PkceValidationResult
    data object Missing : PkceValidationResult
}

/**
 * OpenRouter client supporting both OAuth PKCE (`layer://auth/openrouter`) and pasted API keys,
 * multimodal SSE streaming, optional Zero Data Retention (`data_collection: "deny"`,
 * `allow_fallbacks: false`, `zdr: true`), and provider-reported usage/cost accounting.
 */
class OpenRouterEngine(
    private val http: OkHttpClient = sharedHttp,
    private val chatUrl: String = CHAT_URL,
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
                        "OpenRouter chat completions does not support audio input here.",
                    ),
                ),
            )
            return@channelFlow
        }

        val apiKey = sanitizeApiKey(account.secret)
        if (apiKey == null) {
            send(
                InferenceEvent.Failed(
                    InferenceError(
                        InferenceErrorCode.SIGN_IN_REQUIRED,
                        "Saved OpenRouter key is invalid — reconnect in Layer.",
                    ),
                ),
            )
            return@channelFlow
        }

        val zdrOnly = account.meta.optBoolean("zdr_only", false)
        val displayLabel = CURATED_MODELS.firstOrNull { it.id == modelId }?.label
            ?: modelId.substringAfterLast('/')
        val baseRoute = Route(
            provider = Provider.OPENROUTER,
            modelId = modelId,
            displayName = "$displayLabel · OpenRouter",
            local = false,
        )

        val contentArr = JSONArray()
        for (p in parts) {
            if (!p.text.isNullOrEmpty()) {
                contentArr.put(JSONObject().put("type", "text").put("text", p.text))
            }
            if (p.imageBytes != null && p.imageBytes.isNotEmpty()) {
                val mime = p.imageMime?.ifBlank { "image/jpeg" } ?: "image/jpeg"
                val b64 = Base64.encodeToString(p.imageBytes, Base64.NO_WRAP)
                contentArr.put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:$mime;base64,$b64")),
                )
            }
        }
        val payload = JSONObject()
            .put("model", modelId)
            .put("stream", true)
            .put("stream_options", JSONObject().put("include_usage", true))
            .put("max_tokens", maxOutputTokens)
            .put("temperature", temperature.toDouble())
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", contentArr),
                ),
            )
        if (zdrOnly) {
            payload.put(
                "provider",
                JSONObject()
                    .put("data_collection", "deny")
                    .put("allow_fallbacks", false)
                    .put("zdr", true),
            )
        }

        val req = Request.Builder()
            .url(chatUrl)
            .header("Authorization", "Bearer $apiKey")
            .header("HTTP-Referer", "https://layer.mandel.dev")
            .header("X-Title", "Personal Layer")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val call = http.newCall(req)

        var inTokens: Long? = null
        var outTokens: Long? = null
        var costMicros: Long? = null
        var finish = FinishReason.STOP
        var sawTerminal = false
        var startedSent = false
        var upstreamProvider: String? = null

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
                        val code = when (res.code) {
                            401, 403 -> InferenceErrorCode.SIGN_IN_REQUIRED
                            402 -> InferenceErrorCode.QUOTA_EXCEEDED
                            429 -> InferenceErrorCode.RATE_LIMITED
                            else -> InferenceErrorCode.PROVIDER_ERROR
                        }
                        val msg = when (res.code) {
                            401, 403 -> "OpenRouter rejected the saved key — reconnect in Layer."
                            402 -> "OpenRouter credits exhausted."
                            429 -> "OpenRouter rate-limited this request — try again shortly."
                            else -> "OpenRouter returned HTTP ${res.code}."
                        }
                        send(InferenceEvent.Failed(InferenceError(code, msg)))
                        earlyExit = true
                        return@withImmediateCancelHook
                    }

                    val stream = res.body?.byteStream() ?: run {
                        send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "Empty response from OpenRouter.")))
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
                            if (data == "[DONE]") {
                                sawTerminal = true
                                return@read false
                            }
                            val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@read true

                            obj.optJSONObject("error")?.let { err ->
                                val msg = err.optString("message").ifBlank { "OpenRouter stream error." }
                                send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, msg)))
                                streamFailed = true
                                return@read false
                            }

                            if (upstreamProvider == null) {
                                upstreamProvider = obj.optString("provider").takeIf { it.isNotBlank() }
                            }
                            if (!startedSent) {
                                startedSent = true
                                send(InferenceEvent.Started(baseRoute.copy(upstream = upstreamProvider)))
                            }

                            obj.optJSONObject("usage")?.let { u ->
                                if (u.has("prompt_tokens")) inTokens = u.optLong("prompt_tokens")
                                if (u.has("completion_tokens")) outTokens = u.optLong("completion_tokens")
                                if (u.has("cost") && !u.isNull("cost")) {
                                    costMicros = (u.optDouble("cost") * 1_000_000.0).roundToLong()
                                }
                            }

                            val choices = obj.optJSONArray("choices") ?: return@read true
                            if (choices.length() == 0) return@read true
                            val c0 = choices.optJSONObject(0) ?: return@read true
                            val delta = c0.optJSONObject("delta")
                            val content = delta?.optString("content").orEmpty()
                            if (content.isNotEmpty()) {
                                send(InferenceEvent.Delta(content))
                            }
                            val fr = c0.optString("finish_reason")
                            if (fr.isNotBlank() && fr != "null") {
                                sawTerminal = true
                                finish = when (fr) {
                                    "length" -> FinishReason.LENGTH
                                    else -> FinishReason.STOP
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
                            "OpenRouter stream ended unexpectedly before completion.",
                        ),
                    ),
                )
                return@channelFlow
            }

            if (!startedSent) {
                send(InferenceEvent.Started(baseRoute.copy(upstream = upstreamProvider)))
            }
            send(
                InferenceEvent.Completed(
                    usage = Usage(
                        inputTokens = inTokens,
                        outputTokens = outTokens,
                        costMicrosUsd = costMicros,
                        costSource = if (costMicros != null) CostSource.PROVIDER_REPORTED else CostSource.UNKNOWN,
                    ),
                    finishReason = finish,
                ),
            )
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (io: IOException) {
            if (call.isCanceled() || !currentCoroutineContext().isActive) {
                throw CancellationException("OpenRouter request cancelled", io)
            }
            Log.w(TAG, "OpenRouter network failure", io)
            send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.NETWORK, "Couldn't reach OpenRouter.")))
        } catch (t: Throwable) {
            Log.w(TAG, "OpenRouter request failed", t)
            send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "Couldn't reach OpenRouter.")))
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        private const val TAG = "LayerOpenRouter"
        private const val CHAT_URL = "https://openrouter.ai/api/v1/chat/completions"
        private const val AUTH_KEYS_URL = "https://openrouter.ai/api/v1/auth/keys"
        private const val MODELS_URL = "https://openrouter.ai/api/v1/models"
        const val CALLBACK_URL = "layer://auth/openrouter"
        const val PKCE_TTL_MS = 5 * 60 * 1000L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val sharedHttp: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()

        const val DEFAULT_MODEL = "anthropic/claude-sonnet-4.6"

        val CURATED_MODELS: List<OpenRouterModelOption> = listOf(
            OpenRouterModelOption("anthropic/claude-sonnet-4.6", "Claude Sonnet 4.6", true),
            OpenRouterModelOption("google/gemini-2.5-flash", "Gemini 2.5 Flash", true),
            OpenRouterModelOption("openai/gpt-5.4-mini", "GPT-5.4 mini", true),
            OpenRouterModelOption("anthropic/claude-haiku-4.5", "Claude Haiku 4.5", true),
            OpenRouterModelOption("qwen/qwen2.5-vl-72b-instruct", "Qwen 2.5 VL 72B", true),
        )

        /** Rejects CR/LF/control characters in pasted API keys before storing or sending in HTTP headers. */
        fun sanitizeApiKey(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.any { it == '\r' || it == '\n' || it.code < 0x20 || it.code == 0x7f }) return null
            return trimmed
        }

        internal fun createPkceSessionSpec(nowMs: Long = System.currentTimeMillis()): OpenRouterPkceSpec {
            val verifierBytes = ByteArray(32)
            val stateBytes = ByteArray(16)
            val rng = SecureRandom()
            rng.nextBytes(verifierBytes)
            rng.nextBytes(stateBytes)

            val verifier = encodeBase64Url(verifierBytes)
            val state = encodeBase64Url(stateBytes)
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            val challenge = encodeBase64Url(digest)
            val callbackWithState = "$CALLBACK_URL?state=$state"
            val authUrlString = "https://openrouter.ai/auth" +
                "?callback_url=${URLEncoder.encode(callbackWithState, "UTF-8")}" +
                "&code_challenge=${URLEncoder.encode(challenge, "UTF-8")}" +
                "&code_challenge_method=S256"
            return OpenRouterPkceSpec(
                authUrlString = authUrlString,
                codeVerifier = verifier,
                state = state,
                expiresAtMs = nowMs + PKCE_TTL_MS,
            )
        }

        fun createPkceSession(nowMs: Long = System.currentTimeMillis()): OpenRouterPkceSession {
            val spec = createPkceSessionSpec(nowMs)
            return OpenRouterPkceSession(
                authUrl = Uri.parse(spec.authUrlString),
                codeVerifier = spec.codeVerifier,
                state = spec.state,
                expiresAtMs = spec.expiresAtMs,
            )
        }

        /** Encodes a pending PKCE session (`verifier`, `state`, `expiresAtMs`) for SQLite `settings` storage. */
        fun encodePendingPkce(session: OpenRouterPkceSession): String =
            encodePendingPkce(session.codeVerifier, session.state, session.expiresAtMs)

        internal fun encodePendingPkce(codeVerifier: String, state: String, expiresAtMs: Long): String =
            JSONObject()
                .put("verifier", codeVerifier)
                .put("state", state)
                .put("expiresAtMs", expiresAtMs)
                .toString()

        /**
         * Validates an OpenRouter OAuth callback against stored pending PKCE JSON.
         * Callers MUST NOT clear the stored session on [PkceValidationResult.StateMismatch] so
         * spoofed/unsolicited intents cannot DoS an active login.
         */
        fun validatePkceCallback(
            storedJson: String?,
            callbackState: String?,
            nowMs: Long = System.currentTimeMillis(),
        ): PkceValidationResult {
            if (storedJson.isNullOrBlank()) return PkceValidationResult.Missing
            val obj = runCatching { JSONObject(storedJson) }.getOrNull() ?: return PkceValidationResult.Missing
            val verifier = obj.optString("verifier")
            val expectedState = obj.optString("state")
            val expiresAtMs = obj.optLong("expiresAtMs", 0L)
            if (verifier.isBlank() || expectedState.isBlank()) return PkceValidationResult.Missing
            if (nowMs > expiresAtMs) return PkceValidationResult.Expired
            if (callbackState.isNullOrBlank() || callbackState != expectedState) {
                return PkceValidationResult.StateMismatch
            }
            return PkceValidationResult.Valid(verifier)
        }

        suspend fun exchangePkceCode(code: String, codeVerifier: String): Result<String> = withContext(Dispatchers.IO) {
            val client = sharedHttp.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
            val body = JSONObject()
                .put("code", code)
                .put("code_verifier", codeVerifier)
                .put("code_challenge_method", "S256")
                .toString()
                .toRequestBody(JSON_MEDIA)
            val req = Request.Builder().url(AUTH_KEYS_URL).post(body).build()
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
                            Result.failure(IllegalStateException("OpenRouter sign-in failed (HTTP ${res.code})"))
                        } else {
                            val key = sanitizeApiKey(JSONObject(raw).optString("key"))
                            if (key == null) {
                                Result.failure(IllegalStateException("OpenRouter didn't return a valid API key"))
                            } else {
                                Result.success(key)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                call.cancel()
                throw ce
            } catch (io: IOException) {
                if (call.isCanceled() || !currentCoroutineContext().isActive) {
                    throw CancellationException("OpenRouter PKCE exchange cancelled", io)
                }
                Result.failure(io)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

        suspend fun fetchVisionModels(apiKey: String): List<OpenRouterModelOption> = withContext(Dispatchers.IO) {
            val cleanKey = sanitizeApiKey(apiKey) ?: return@withContext CURATED_MODELS
            val client = sharedHttp.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(MODELS_URL)
                .header("Authorization", "Bearer $cleanKey")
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
                        if (!res.isSuccessful) return@withImmediateCancelHook CURATED_MODELS
                        val arr = JSONObject(res.body?.string().orEmpty()).optJSONArray("data")
                            ?: return@withImmediateCancelHook CURATED_MODELS
                        val live = ArrayList<OpenRouterModelOption>()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val id = o.optString("id")
                            val name = o.optString("name").ifBlank { id }
                            val arch = o.optJSONObject("architecture")
                            val mods = arch?.optJSONArray("input_modalities")
                            var hasImg = false
                            if (mods != null) {
                                for (j in 0 until mods.length()) {
                                    if (mods.optString(j) == "image") hasImg = true
                                }
                            }
                            if (id.isNotBlank() && hasImg) {
                                live += OpenRouterModelOption(id, name, true)
                            }
                        }
                        if (live.isEmpty()) CURATED_MODELS else live
                    }
                }
            } catch (ce: CancellationException) {
                call.cancel()
                throw ce
            } catch (io: IOException) {
                if (call.isCanceled() || !currentCoroutineContext().isActive) {
                    throw CancellationException("OpenRouter model fetch cancelled", io)
                }
                CURATED_MODELS
            } catch (_: Throwable) {
                CURATED_MODELS
            }
        }

        private fun encodeBase64Url(bytes: ByteArray): String = try {
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } catch (_: Throwable) {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
