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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

/** Backward-compatible alias unified onto [CloudModelOption]. */
typealias OpenRouterModelOption = CloudModelOption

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
    private val progressTimeoutMs: Long = PROGRESS_TIMEOUT_MS,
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

        val effectiveOptions = CloudModelOptionsCodec.enforceAccountPolicy(account, options)
        val resolvedLabel = displayLabel?.takeIf { it.isNotBlank() }
            ?: modelId.substringAfterLast('/').ifBlank { modelId }
        val baseRoute = Route(
            provider = Provider.OPENROUTER,
            modelId = modelId,
            displayName = "$resolvedLabel · OpenRouter",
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
        val payload = conversation?.let { CompletionsChat.payload(modelId, it, maxOutputTokens) } ?: JSONObject()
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
        val toolCalls = CompletionsChat.Reader()
        CloudModelOptionsCodec.applyOpenRouterOptions(payload, effectiveOptions)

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
        var cachedTokens: Long? = null
        var costMicros: Long? = null
        var finish = FinishReason.STOP
        var sawTerminal = false
        var startedSent = false
        var upstreamProvider: String? = null
        var servedTier: String? = null
        val lastProgressNanos = AtomicLong(System.nanoTime())
        val progressTimedOut = AtomicBoolean(false)
        fun currentServing(): ServingInfo? =
            ServingInfo(upstream = upstreamProvider, serviceTier = servedTier)
                .takeIf { it.upstream != null || it.serviceTier != null }

        // SSE keepalive comments (e.g. ": OPENROUTER PROCESSING") reset OkHttp's socket readTimeout,
        // so guard against stalled upstream providers with an independent generation-progress watchdog.
        val watchdog = if (progressTimeoutMs > 0L) {
            val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(progressTimeoutMs)
            val pollMs = (progressTimeoutMs / 4L).coerceIn(25L, 1_000L)
            launch(Dispatchers.IO) {
                while (isActive) {
                    delay(pollMs)
                    if (System.nanoTime() - lastProgressNanos.get() >= timeoutNanos) {
                        progressTimedOut.set(true)
                        call.cancel()
                        break
                    }
                }
            }
        } else null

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
                            else -> {
                                val body = runCatching { res.body?.string() }.getOrNull().orEmpty()
                                val why = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull().orEmpty()
                                "OpenRouter returned HTTP ${res.code}. $why".trim().take(400)
                            }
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
                                lastProgressNanos.set(System.nanoTime())
                                sawTerminal = true
                                return@read false
                            }
                            val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@read true

                            (obj.opt("provider") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                upstreamProvider = it
                            }
                            (obj.opt("service_tier") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                servedTier = it
                            }

                            obj.optJSONObject("error")?.let { err ->
                                val msg = err.optString("message").ifBlank { "OpenRouter stream error." }
                                send(
                                    InferenceEvent.Failed(
                                        InferenceError(InferenceErrorCode.PROVIDER_ERROR, msg),
                                        serving = currentServing(),
                                    ),
                                )
                                streamFailed = true
                                return@read false
                            }

                            if (!startedSent) {
                                startedSent = true
                                send(InferenceEvent.Started(baseRoute.copy(upstream = upstreamProvider)))
                            }

                            obj.optJSONObject("usage")?.let { u ->
                                if (u.has("prompt_tokens") && !u.isNull("prompt_tokens")) inTokens = u.optLong("prompt_tokens")
                                if (u.has("completion_tokens") && !u.isNull("completion_tokens")) outTokens = u.optLong("completion_tokens")
                                parseOpenRouterCachedTokens(u)?.let { cachedTokens = it }
                                if (u.has("cost") && !u.isNull("cost")) {
                                    costMicros = (u.optDouble("cost") * 1_000_000.0).roundToLong()
                                }
                            }

                            val choices = obj.optJSONArray("choices") ?: return@read true
                            if (choices.length() == 0) return@read true
                            val c0 = choices.optJSONObject(0) ?: return@read true
                            val delta = c0.optJSONObject("delta")
                            if (delta != null) {
                                val toolEvents = toolCalls.read(delta)
                                if (toolEvents.isNotEmpty() || (delta.optJSONArray("reasoning_details")?.length() ?: 0) > 0) {
                                    lastProgressNanos.set(System.nanoTime())
                                }
                                for (e in toolEvents) send(e)
                            }
                            val content = if (delta == null || delta.isNull("content")) "" else delta.optString("content")
                            if (content.isNotEmpty()) {
                                lastProgressNanos.set(System.nanoTime())
                                send(InferenceEvent.Delta(content))
                            }
                            val fr = c0.optString("finish_reason")
                            if (fr.isNotBlank() && fr != "null") {
                                lastProgressNanos.set(System.nanoTime())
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
                            InferenceErrorCode.INTERRUPTED,
                            "OpenRouter stream ended unexpectedly before completion.",
                        ),
                        serving = currentServing(),
                    ),
                )
                return@channelFlow
            }

            if (!startedSent) {
                send(InferenceEvent.Started(baseRoute.copy(upstream = upstreamProvider)))
            }
            for (e in toolCalls.finish()) send(e)
            send(
                InferenceEvent.Completed(
                    usage = Usage(
                        inputTokens = inTokens,
                        outputTokens = outTokens,
                        cachedTokens = cachedTokens,
                        costMicrosUsd = costMicros,
                        costSource = if (costMicros != null) CostSource.PROVIDER_REPORTED else CostSource.UNKNOWN,
                    ),
                    finishReason = endOf(toolCalls.any, finish),
                    serving = currentServing(),
                ),
            )
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (io: IOException) {
            if (progressTimedOut.get()) {
                Log.w(TAG, "OpenRouter stream stalled for ${progressTimeoutMs}ms without output")
                send(
                    InferenceEvent.Failed(
                        InferenceError(
                            InferenceErrorCode.NETWORK,
                            "OpenRouter stream stalled — timed out waiting for output.",
                        ),
                        serving = currentServing(),
                    ),
                )
                return@channelFlow
            }
            if (call.isCanceled() || !currentCoroutineContext().isActive) {
                throw CancellationException("OpenRouter request cancelled", io)
            }
            Log.w(TAG, "OpenRouter network failure", io)
            send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.NETWORK, "Couldn't reach OpenRouter."), serving = currentServing()))
        } catch (t: Throwable) {
            Log.w(TAG, "OpenRouter request failed", t)
            send(InferenceEvent.Failed(InferenceError(InferenceErrorCode.PROVIDER_ERROR, "Couldn't reach OpenRouter."), serving = currentServing()))
        } finally {
            watchdog?.cancel()
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        private const val TAG = "LayerOpenRouter"
        private const val CHAT_URL = "https://openrouter.ai/api/v1/chat/completions"
        private const val AUTH_KEYS_URL = "https://openrouter.ai/api/v1/auth/keys"
        private const val MODELS_URL = "https://openrouter.ai/api/v1/models"
        const val CALLBACK_URL = "layer://auth/openrouter"
        const val PKCE_TTL_MS = 5 * 60 * 1000L
        const val PROGRESS_TIMEOUT_MS = 60_000L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val sharedHttp: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()

        const val DEFAULT_MODEL = "anthropic/claude-sonnet-5.6"

        val CURATED_MODELS: List<OpenRouterModelOption> = listOf(
            OpenRouterModelOption("anthropic/claude-sonnet-5.6", "Claude Sonnet 5.6", true),
            OpenRouterModelOption("deepseek/deepseek-v4.1-flash-1214", "DeepSeek V4.1 Flash 1214", true),
            OpenRouterModelOption("anthropic/claude-opus-5.6", "Claude Opus 5.6", true),
            OpenRouterModelOption("anthropic/claude-haiku-5.5", "Claude Haiku 5.5", true),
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

        internal fun createLoopbackPkceSpec(port: Int, nowMs: Long = System.currentTimeMillis()): OpenRouterPkceSpec {
            val verifierBytes = ByteArray(32)
            val stateBytes = ByteArray(16)
            val rng = SecureRandom()
            rng.nextBytes(verifierBytes)
            rng.nextBytes(stateBytes)

            val verifier = encodeBase64Url(verifierBytes)
            val state = encodeBase64Url(stateBytes)
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            val challenge = encodeBase64Url(digest)
            // OpenRouter's /auth page accepts http://127.0.0.1:<port> (and rejects custom URI schemes).
            // Embedding the CSRF nonce in the path avoids `?` query collisions when OpenRouter appends `?code=...`.
            val callbackUrl = "http://127.0.0.1:$port/callback/$state"
            val authUrlString = "https://openrouter.ai/auth" +
                "?callback_url=${URLEncoder.encode(callbackUrl, "UTF-8")}" +
                "&code_challenge=${URLEncoder.encode(challenge, "UTF-8")}" +
                "&code_challenge_method=S256"
            return OpenRouterPkceSpec(
                authUrlString = authUrlString,
                codeVerifier = verifier,
                state = state,
                expiresAtMs = nowMs + PKCE_TTL_MS,
            )
        }

        /**
         * Interactive OpenRouter OAuth PKCE flow over a temporary `127.0.0.1` loopback callback listener
         * (OpenRouter requires `http://127.0.0.1` / `http://localhost` / `https://` for `callback_url`).
         */
        suspend fun signInInteractive(
            onLaunchBrowser: suspend (Uri) -> Unit,
        ): Result<String> = withContext(Dispatchers.IO) {
            val server = try {
                java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            } catch (t: Throwable) {
                return@withContext Result.failure(t)
            }
            try {
                val spec = createLoopbackPkceSpec(server.localPort)
                val expectedPath = "/callback/${spec.state}"
                onLaunchBrowser(Uri.parse(spec.authUrlString))

                val code = withImmediateCancelHook(onCancel = { runCatching { server.close() } }) {
                    acceptOpenRouterLoopback(server, expectedPath)
                }
                exchangePkceCode(code, spec.codeVerifier)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                runCatching { server.close() }
            }
        }

        private suspend fun acceptOpenRouterLoopback(
            server: java.net.ServerSocket,
            expectedPath: String,
        ): String {
            val deadlineMs = System.currentTimeMillis() + PKCE_TTL_MS
            while (true) {
                currentCoroutineContext().ensureActive()
                val remainingMs = (deadlineMs - System.currentTimeMillis()).toInt()
                if (remainingMs <= 0) {
                    throw java.net.SocketTimeoutException("OpenRouter sign-in timed out.")
                }
                server.soTimeout = remainingMs.coerceAtLeast(1_000)

                val sock = try {
                    server.accept()
                } catch (se: java.net.SocketException) {
                    if (!currentCoroutineContext().isActive) {
                        throw CancellationException("OpenRouter sign-in cancelled", se)
                    }
                    throw se
                }

                sock.use { s ->
                    s.soTimeout = 5_000
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    val requestLine = try {
                        reader.readLine()?.trim().orEmpty()
                    } catch (_: IOException) {
                        ""
                    }
                    if (requestLine.isEmpty()) return@use
                    // Drain remaining headers (bounded).
                    var headerCount = 0
                    while (headerCount < 64) {
                        val h = try { reader.readLine() } catch (_: IOException) { null }
                        if (h.isNullOrEmpty()) break
                        headerCount++
                    }

                    val target = requestLine.split(' ').getOrNull(1).orEmpty()
                    val path = target.substringBefore('?')
                    if (path != expectedPath) {
                        writeSimpleResponse(s.getOutputStream(), "404 Not Found", "text/plain; charset=utf-8", "Not found")
                        return@use
                    }

                    val params = ChatGptAuth.parseQueryParams(target.substringAfter('?', ""))
                    val err = params["error"]
                    if (!err.isNullOrBlank()) {
                        writeSimpleResponse(
                            s.getOutputStream(),
                            "200 OK",
                            "text/html; charset=utf-8",
                            """<!doctype html><html><body style="font-family:system-ui,sans-serif;padding:2rem;text-align:center;background:#111;color:#eee"><h2>Sign-in cancelled</h2><p>You can close this tab and return to Layer.</p></body></html>""",
                        )
                        throw IllegalStateException("OpenRouter sign-in cancelled ($err).")
                    }

                    val code = params["code"]?.takeIf { it.isNotBlank() }
                    if (code == null) {
                        writeSimpleResponse(
                            s.getOutputStream(),
                            "400 Bad Request",
                            "text/html; charset=utf-8",
                            """<!doctype html><html><body style="font-family:system-ui,sans-serif;padding:2rem;text-align:center;background:#111;color:#eee"><h2>Missing authorization code</h2><p>Please return to Layer and try again.</p></body></html>""",
                        )
                        return@use
                    }

                    writeSimpleResponse(
                        s.getOutputStream(),
                        "200 OK",
                        "text/html; charset=utf-8",
                        """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Layer</title></head><body style="font-family:system-ui,sans-serif;padding:2rem;text-align:center;background:#111;color:#eee"><h2>Connected to Layer</h2><p>Returning to Layer…</p><p><a href="layer://auth/openrouter?done=1" style="color:#a8c7fa">Return to Layer</a></p><script>setTimeout(function(){location.href='layer://auth/openrouter?done=1';},250);</script></body></html>""",
                    )
                    return code
                }
            }
        }

        private fun writeSimpleResponse(out: java.io.OutputStream, status: String, contentType: String, body: String) {
            runCatching {
                val bytes = body.toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 $status\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray(Charsets.US_ASCII))
                out.write(bytes)
                out.flush()
            }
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

        /**
         * Fetches the complete live model catalog from OpenRouter (`GET /api/v1/models`),
         * preserving OpenRouter's ordering and returning ALL models (no cap) with vision
         * detection and context window length.
         */
        suspend fun fetchAllModels(apiKey: String? = null): Result<List<CloudModelOption>> =
            fetchAllModels(apiKey = apiKey, http = sharedHttp, modelsUrl = MODELS_URL)

        internal suspend fun fetchAllModels(
            apiKey: String?,
            http: OkHttpClient,
            modelsUrl: String = MODELS_URL,
        ): Result<List<CloudModelOption>> = withContext(Dispatchers.IO) {
            val cleanKey = apiKey?.let { sanitizeApiKey(it) }
            val client = http.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
            val reqBuilder = Request.Builder()
                .url(modelsUrl)
                .get()
            if (cleanKey != null) {
                reqBuilder.header("Authorization", "Bearer $cleanKey")
            }
            val call = client.newCall(reqBuilder.build())
            try {
                currentCoroutineContext().ensureActive()
                call.awaitResponse().use { res ->
                    withImmediateCancelHook(onCancel = {
                        call.cancel()
                        runCatching { res.close() }
                    }) {
                        val raw = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            val msg = when (res.code) {
                                401, 403 -> "OpenRouter rejected the saved key (HTTP ${res.code})."
                                else -> "OpenRouter models request failed (HTTP ${res.code})."
                            }
                            return@withImmediateCancelHook Result.failure(IllegalStateException(msg))
                        }
                        val parsed = parseModelsJson(raw)
                        if (parsed.isEmpty()) {
                            Result.failure(IllegalStateException("OpenRouter returned an empty model list."))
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
                    throw CancellationException("OpenRouter model fetch cancelled", io)
                }
                Result.failure(io)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

        /**
         * Parses OpenRouter `/api/v1/models` JSON (`data[]`), preserving server order and
         * returning all models without truncating.
         */
        internal fun parseModelsJson(rawJson: String): List<CloudModelOption> {
            val arr = runCatching { JSONObject(rawJson).optJSONArray("data") }.getOrNull()
                ?: return emptyList()
            val live = ArrayList<CloudModelOption>(arr.length())
            val seen = HashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                if (id.isEmpty() || !seen.add(id)) continue
                val label = o.optString("name").trim().ifBlank { id }
                val arch = o.optJSONObject("architecture")
                val hasVision = detectOpenRouterVision(arch)
                val contextTokens = extractPositiveInt(o, "context_length")
                    ?: o.optJSONObject("top_provider")?.let { extractPositiveInt(it, "context_length") }
                live += CloudModelOption(
                    id = id,
                    label = label,
                    vision = hasVision,
                    contextTokens = contextTokens,
                )
            }
            return live
        }

        private fun detectOpenRouterVision(arch: JSONObject?): Boolean {
            if (arch == null) return false
            val mods = arch.optJSONArray("input_modalities")
            if (mods != null) {
                for (j in 0 until mods.length()) {
                    if (mods.optString(j).trim().equals("image", ignoreCase = true)) {
                        return true
                    }
                }
                // input_modalities was explicitly provided and didn't include "image"
                if (mods.length() > 0) return false
            }
            val modality = arch.optString("modality").trim().lowercase(Locale.ROOT)
            if (modality.isEmpty()) return false
            // Check input side (before "->") so text-to-image generators aren't marked as vision input.
            val inputPart = modality.substringBefore("->")
            return "image" in inputPart
        }

        private fun extractPositiveInt(obj: JSONObject, key: String): Int? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val v = obj.optInt(key, -1)
            return if (v > 0) v else null
        }

        suspend fun fetchVisionModels(apiKey: String): List<OpenRouterModelOption> {
            val all = fetchAllModels(apiKey).getOrNull() ?: return CURATED_MODELS
            val visionOnly = all.filter { it.vision }
            return if (visionOnly.isEmpty()) CURATED_MODELS else visionOnly
        }

        private fun encodeBase64Url(bytes: ByteArray): String = try {
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } catch (_: Throwable) {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}

internal fun parseOpenRouterCachedTokens(u: JSONObject): Long? {
    fun nonNeg(obj: JSONObject?, key: String): Long? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        val v = obj.optLong(key, -1L)
        return if (v >= 0L) v else null
    }
    return nonNeg(u.optJSONObject("prompt_tokens_details"), "cached_tokens")
        ?: nonNeg(u.optJSONObject("input_tokens_details"), "cached_tokens")
        ?: nonNeg(u, "prompt_cache_hit_tokens")
        ?: nonNeg(u, "cache_read_input_tokens")
        ?: nonNeg(u, "cached_tokens")
}
