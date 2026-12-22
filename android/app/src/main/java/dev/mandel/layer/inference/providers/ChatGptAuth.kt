package dev.mandel.layer.inference.providers

import android.net.Uri
import android.util.Base64
import android.util.Log
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.inference.CloudAccount
import dev.mandel.layer.inference.InferenceStore
import dev.mandel.layer.inference.awaitResponse
import dev.mandel.layer.inference.withImmediateCancelHook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ChatGptSessionData(
    val clientId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
    val scopes: String,
    val email: String?,
)

/**
 * Typed error from [ChatGptAuth] distinguishing genuine OAuth rejection / missing credentials
 * ([requiresReauth] == true) from transient network, rate-limit, or 5xx auth-server errors.
 */
class ChatGptAuthException(
    val requiresReauth: Boolean,
    message: String,
    val httpCode: Int? = null,
    val oauthError: String? = null,
    val isNetworkError: Boolean = false,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Official OpenAI "Sign in with ChatGPT" (SIWC) OAuth PKCE flow for open-source / local personal tools
 * (`developers.openai.com/siwc/token-sharing-open-source`):
 * - Uses dynamic client registration (`client_id=dynamic_agent_client`) + persistent `ext_agent_host_id`.
 * - Runs a temporary loopback `127.0.0.1` callback listener during sign-in.
 * - Requests `openid profile email offline_access resource.invoke chatgpt.tokens.use.direct`
 *   for resource `https://api.openai.com/v1`.
 * - Performs cross-process single-flight atomic refresh-token rotation per device (never synced across devices).
 */
class ChatGptAuth(
    private val store: InferenceStore,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build(),
    private val tokenUrl: String = TOKEN_URL,
) {
    private val refreshLock = Mutex()

    fun getOrCreateHostId(): String {
        val existing = store.getSetting(KEY_HOST_ID)?.trim()
        if (!existing.isNullOrBlank() && isValidHostId(existing)) return existing
        val fresh = "urn:uuid:${UUID.randomUUID()}"
        store.setSetting(KEY_HOST_ID, fresh)
        return fresh
    }

    /**
     * Starts a loopback callback listener, invokes [onLaunchBrowser] with the OpenAI authorize URI,
     * waits for the browser redirect, exchanges the code, validates `chatgpt.tokens.use.direct` and
     * `id_token` `nonce`, and saves the encrypted session to [InferenceStore].
     */
    suspend fun signInInteractive(
        onLaunchBrowser: suspend (Uri) -> Unit,
    ): Result<ChatGptSessionData> = withContext(Dispatchers.IO) {
        val verifier = randomBase64Url(32)
        val challenge = sha256Base64Url(verifier)
        val state = randomBase64Url(16)
        val nonce = randomBase64Url(16)
        val hostId = getOrCreateHostId()
        val savedClientId = store.getSetting(KEY_CLIENT_ID)?.takeIf { it.isNotBlank() }

        val server = try {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        } catch (t: Throwable) {
            return@withContext Result.failure(t)
        }

        try {
            val port = server.localPort
            val redirectUri = "http://127.0.0.1:$port/callback"

            val authUri = Uri.parse(AUTHORIZE_URL).buildUpon()
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("client_id", savedClientId ?: DYNAMIC_CLIENT_ID)
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("scope", SCOPES)
                .appendQueryParameter("resource", RESOURCE_API)
                .appendQueryParameter("state", state)
                .appendQueryParameter("nonce", nonce)
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("ext_agent_host_id", hostId)
                .appendQueryParameter("agent_name_hint", "Personal Layer")
                .build()

            onLaunchBrowser(authUri)
            val callbackParams = withImmediateCancelHook(onCancel = { runCatching { server.close() } }) {
                acceptLoopbackCallback(server, expectedState = state)
            }
            val error = callbackParams["error"]
            if (!error.isNullOrBlank()) {
                val desc = callbackParams["error_description"].orEmpty()
                return@withContext Result.failure(
                    IllegalStateException("ChatGPT sign-in cancelled ($error${if (desc.isNotBlank()) ": $desc" else ""})."),
                )
            }
            if (callbackParams["state"] != state) {
                return@withContext Result.failure(
                    IllegalStateException("ChatGPT sign-in state mismatch — please try again."),
                )
            }
            val code = callbackParams["code"]?.takeIf { it.isNotBlank() }
                ?: return@withContext Result.failure(IllegalStateException("No authorization code returned from ChatGPT."))
            val issuedClientId = callbackParams["client_id"]?.takeIf { it.isNotBlank() }
                ?: savedClientId
                ?: DYNAMIC_CLIENT_ID

            val session = exchangeCode(
                clientId = issuedClientId,
                code = code,
                verifier = verifier,
                redirectUri = redirectUri,
                expectedNonce = nonce,
            )
            persistNewSession(session)
            // Best-effort live model catalog fetch so the server's first model is selected
            // immediately after connecting (never failing OAuth if /v1/models has a transient blip).
            OpenAiResponsesEngine.fetchChatGptModels(session.accessToken).onSuccess { models ->
                if (models.isNotEmpty()) {
                    store.applyLiveCloudModels(InferenceStore.ACCOUNT_CHATGPT, models)
                }
            }
            Result.success(session)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            runCatching { server.close() }
        }
    }

    /**
     * Returns a valid access token for the connected ChatGPT account, atomically rotating
     * the refresh token across processes if within 2 minutes of expiry.
     */
    suspend fun getValidAccessToken(): Result<String> = refreshLock.withLock {
        withContext(Dispatchers.IO) {
            try {
                val token = withCrossProcessRefreshLock {
                    val acc = store.getAccount(InferenceStore.ACCOUNT_CHATGPT)
                        ?: throw ChatGptAuthException(
                            requiresReauth = true,
                            message = "Not signed in to ChatGPT.",
                        )
                    val session = decodeSession(acc.secret)
                    val now = System.currentTimeMillis()
                    if (session.accessToken.isNotBlank() && now < session.expiresAtMs - 120_000L) {
                        return@withCrossProcessRefreshLock session.accessToken
                    }
                    if (session.refreshToken.isBlank()) {
                        throw ChatGptAuthException(
                            requiresReauth = true,
                            message = "ChatGPT session expired — sign in again in Layer.",
                        )
                    }
                    val refreshed = refreshToken(session)
                    persistRefreshedSession(acc, session, refreshed).accessToken
                }
                Result.success(token)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    fun signOut() {
        store.deleteAccount(InferenceStore.ACCOUNT_CHATGPT)
    }

    private inline fun <T> withCrossProcessRefreshLock(block: () -> T): T {
        val lockFile = File(store.lockDir(), ".chatgpt_refresh.lock")
        RandomAccessFile(lockFile, "rw").use { raf ->
            raf.channel.lock().use {
                return block()
            }
        }
    }

    private suspend fun exchangeCode(
        clientId: String,
        code: String,
        verifier: String,
        redirectUri: String,
        expectedNonce: String,
    ): ChatGptSessionData {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", clientId)
            .add("code", code)
            .add("code_verifier", verifier)
            .add("redirect_uri", redirectUri)
            .add("resource", RESOURCE_API)
            .build()
        val req = Request.Builder().url(tokenUrl).post(form).build()
        val call = http.newCall(req)
        try {
            currentCoroutineContext().ensureActive()
            return call.awaitResponse().use { res ->
                withImmediateCancelHook(onCancel = {
                    call.cancel()
                    runCatching { res.close() }
                }) {
                    val raw = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        Log.w(TAG, "ChatGPT token exchange HTTP ${res.code}")
                        throw IllegalStateException("ChatGPT sign-in failed (HTTP ${res.code}).")
                    }
                    parseTokenResponse(
                        o = JSONObject(raw),
                        fallbackClientId = clientId,
                        fallbackRefresh = "",
                        fallbackEmail = null,
                        fallbackScopes = "",
                        expectedNonce = expectedNonce,
                    )
                }
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (io: IOException) {
            if (call.isCanceled() || !currentCoroutineContext().isActive) {
                throw CancellationException("ChatGPT token exchange cancelled", io)
            }
            throw io
        }
    }

    internal suspend fun refreshToken(cur: ChatGptSessionData): ChatGptSessionData {
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", cur.clientId)
            .add("refresh_token", cur.refreshToken)
            .add("resource", RESOURCE_API)
            .build()
        val req = Request.Builder().url(tokenUrl).post(form).build()
        val call = http.newCall(req)
        try {
            currentCoroutineContext().ensureActive()
            return call.awaitResponse().use { res ->
                withImmediateCancelHook(onCancel = {
                    call.cancel()
                    runCatching { res.close() }
                }) {
                    val raw = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        Log.w(TAG, "ChatGPT token refresh HTTP ${res.code}")
                        throw classifyRefreshHttpError(res.code, raw)
                    }
                    parseTokenResponse(
                        o = JSONObject(raw),
                        fallbackClientId = cur.clientId,
                        fallbackRefresh = cur.refreshToken,
                        fallbackEmail = cur.email,
                        fallbackScopes = cur.scopes,
                        expectedNonce = null,
                    )
                }
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (auth: ChatGptAuthException) {
            throw auth
        } catch (io: IOException) {
            if (call.isCanceled() || !currentCoroutineContext().isActive) {
                throw CancellationException("ChatGPT token refresh cancelled", io)
            }
            throw ChatGptAuthException(
                requiresReauth = false,
                message = "Couldn't reach ChatGPT to refresh session — check your connection.",
                isNetworkError = true,
                cause = io,
            )
        }
    }

    private fun persistNewSession(session: ChatGptSessionData) {
        if (session.clientId.isNotBlank() && session.clientId != DYNAMIC_CLIENT_ID) {
            store.setSetting(KEY_CLIENT_ID, session.clientId)
        }
        val prevMeta = store.getAccount(InferenceStore.ACCOUNT_CHATGPT)?.meta ?: JSONObject()
        session.email?.let { prevMeta.put("email", it) }

        store.saveAccount(
            id = InferenceStore.ACCOUNT_CHATGPT,
            provider = Provider.CHATGPT,
            label = session.email?.let { "ChatGPT ($it)" } ?: "ChatGPT plan",
            secret = encodeSession(session),
            meta = prevMeta,
        )
    }

    private fun persistRefreshedSession(
        prevAcc: CloudAccount,
        prevSession: ChatGptSessionData,
        refreshed: ChatGptSessionData,
    ): ChatGptSessionData {
        if (refreshed.clientId.isNotBlank() && refreshed.clientId != DYNAMIC_CLIENT_ID) {
            store.setSetting(KEY_CLIENT_ID, refreshed.clientId)
        }
        val secretJson = encodeSession(refreshed)
        val label = refreshed.email?.let { "ChatGPT ($it)" } ?: "ChatGPT plan"
        val metaPatch: (JSONObject) -> Unit = { meta ->
            refreshed.email?.let { meta.put("email", it) }
        }

        if (store.updateAccountSecretIfUnchanged(
                id = InferenceStore.ACCOUNT_CHATGPT,
                expectedUpdatedAtMs = prevAcc.updatedAtMs,
                newSecret = secretJson,
                newLabel = label,
                metaPatch = metaPatch,
            )
        ) {
            return refreshed
        }

        // Row changed or was deleted while refresh HTTP call was in flight.
        val latest = store.getAccount(InferenceStore.ACCOUNT_CHATGPT)
            ?: throw ChatGptAuthException(requiresReauth = true, message = "Signed out of ChatGPT.")
        val latestSession = decodeSession(latest.secret)
        if (latestSession.refreshToken != prevSession.refreshToken) {
            // A fresh sign-in replaced the account — keep the new session.
            return latestSession
        }
        // Only meta_json (e.g. model selection) changed while refreshing — apply conditional update cleanly.
        if (store.updateAccountSecretIfUnchanged(
                id = InferenceStore.ACCOUNT_CHATGPT,
                expectedUpdatedAtMs = latest.updatedAtMs,
                newSecret = secretJson,
                newLabel = label,
                metaPatch = metaPatch,
            )
        ) {
            return refreshed
        }
        throw ChatGptAuthException(
            requiresReauth = false,
            message = "ChatGPT account state changed during token refresh.",
        )
    }

    private fun encodeSession(session: ChatGptSessionData): String = JSONObject()
        .put("clientId", session.clientId)
        .put("accessToken", session.accessToken)
        .put("refreshToken", session.refreshToken)
        .put("expiresAtMs", session.expiresAtMs)
        .put("scopes", session.scopes)
        .put("email", session.email ?: JSONObject.NULL)
        .toString()

    private fun decodeSession(secretJson: String): ChatGptSessionData {
        val o = JSONObject(secretJson)
        return ChatGptSessionData(
            clientId = o.optString("clientId", DYNAMIC_CLIENT_ID),
            accessToken = o.optString("accessToken"),
            refreshToken = o.optString("refreshToken"),
            expiresAtMs = o.optLong("expiresAtMs", 0L),
            scopes = o.optString("scopes"),
            email = if (o.isNull("email")) null else o.optString("email"),
        )
    }

    private suspend fun acceptLoopbackCallback(
        server: ServerSocket,
        expectedState: String,
    ): Map<String, String> {
        val deadlineMs = System.currentTimeMillis() + CALLBACK_TIMEOUT_MS
        while (true) {
            currentCoroutineContext().ensureActive()
            val remainingMs = (deadlineMs - System.currentTimeMillis()).toInt()
            if (remainingMs <= 0) {
                throw SocketTimeoutException("ChatGPT sign-in timed out.")
            }
            server.soTimeout = remainingMs.coerceAtLeast(1_000)

            val sock = try {
                server.accept()
            } catch (se: SocketException) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("ChatGPT sign-in cancelled", se)
                }
                throw se
            }

            sock.use { s ->
                s.soTimeout = 5_000
                val headers = readHttpHeadBounded(s.getInputStream()) ?: return@use
                val requestLine = headers.firstOrNull()?.trim().orEmpty()
                if (requestLine.isEmpty()) return@use

                val target = requestLine.split(' ').getOrNull(1).orEmpty()
                val path = target.substringBefore('?')
                if (path != "/callback") {
                    writeHttpResponse(s.getOutputStream(), "404 Not Found", "text/plain; charset=utf-8", "Not found")
                    return@use
                }

                val params = parseQueryParams(target.substringAfter('?', ""))
                if (!params["error"].isNullOrBlank()) {
                    writeHtmlResponse(
                        s.getOutputStream(),
                        status = "200 OK",
                        title = "Sign-in cancelled",
                        body = "You can close this tab and return to Layer.",
                    )
                    return params
                }

                if (params["state"] != expectedState) {
                    writeHtmlResponse(
                        s.getOutputStream(),
                        status = "400 Bad Request",
                        title = "Invalid sign-in callback",
                        body = "State validation failed. Please return to Layer and try again.",
                    )
                    return@use
                }

                if (params["code"].isNullOrBlank()) {
                    writeHtmlResponse(
                        s.getOutputStream(),
                        status = "400 Bad Request",
                        title = "Missing authorization code",
                        body = "Please return to Layer and try again.",
                    )
                    return@use
                }

                writeHtmlResponse(
                    s.getOutputStream(),
                    status = "200 OK",
                    title = "Connected to Layer",
                    body = "Returning to Layer…",
                    returnToLayer = true,
                )
                return params
            }
        }
    }

    private fun readHttpHeadBounded(input: InputStream): List<String>? {
        val lines = ArrayList<String>()
        val lineBuf = ByteArrayOutputStream()
        var totalBytes = 0
        while (lines.size < MAX_HEADER_LINES) {
            val b = try {
                input.read()
            } catch (_: IOException) {
                return if (lines.isEmpty()) null else lines
            }
            if (b < 0) {
                if (lineBuf.size() > 0) lines += lineBuf.toString(Charsets.UTF_8.name())
                return if (lines.isEmpty()) null else lines
            }
            totalBytes++
            if (totalBytes > MAX_HEADER_BYTES) {
                return null
            }
            if (b == '\n'.code) {
                val raw = lineBuf.toByteArray()
                val len = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                val line = String(raw, 0, len, Charsets.UTF_8)
                lineBuf.reset()
                if (line.isEmpty()) {
                    return if (lines.isEmpty()) null else lines
                }
                lines += line
            } else {
                lineBuf.write(b)
            }
        }
        return lines
    }

    private fun writeHtmlResponse(
        out: java.io.OutputStream,
        status: String,
        title: String,
        body: String,
        returnToLayer: Boolean = false,
    ) {
        val redirect = if (returnToLayer) {
            """<p><a href="layer://auth/openrouter?done=1" style="color:#a8c7fa">Return to Layer</a></p><script>setTimeout(function(){location.href='layer://auth/openrouter?done=1';},250);</script>"""
        } else {
            ""
        }
        val html = """
            <!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Layer</title><style>body{font-family:system-ui,sans-serif;padding:2rem;text-align:center;background:#111;color:#eee}</style></head>
            <body><h2>$title</h2><p>$body</p>$redirect</body></html>
        """.trimIndent()
        writeHttpResponse(out, status, "text/html; charset=utf-8", html)
    }

    private fun writeHttpResponse(out: java.io.OutputStream, status: String, contentType: String, body: String) {
        runCatching {
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val resp = "HTTP/1.1 $status\r\nContent-Type: $contentType\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.write(bodyBytes)
            out.flush()
        }
    }

    private fun randomBase64Url(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        SecureRandom().nextBytes(bytes)
        return encodeBase64Url(bytes)
    }

    private fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        return encodeBase64Url(digest)
    }

    companion object {
        private const val TAG = "LayerChatGptAuth"
        private const val AUTHORIZE_URL = "https://auth.openai.com/api/accounts/authorize"
        private const val TOKEN_URL = "https://auth.openai.com/api/accounts/oauth/token"
        private const val DYNAMIC_CLIENT_ID = "dynamic_agent_client"
        private const val RESOURCE_API = "https://api.openai.com/v1"
        const val SCOPE_DIRECT_PLAN = "chatgpt.tokens.use.direct"
        private const val SCOPES = "openid profile email offline_access resource.invoke $SCOPE_DIRECT_PLAN"
        private const val KEY_HOST_ID = "chatgpt_ext_agent_host_id"
        private const val KEY_CLIENT_ID = "chatgpt_issued_client_id"
        private const val CALLBACK_TIMEOUT_MS = 180_000L
        private const val MAX_HEADER_LINES = 64
        private const val MAX_HEADER_BYTES = 16 * 1024

        /** OpenAI SIWC accepted `ext_agent_host_id` formats (developers.openai.com/siwc/token-sharing-open-source). */
        internal fun isValidHostId(id: String): Boolean =
            id.startsWith("urn:uuid:") ||
                id.startsWith("urn:ietf:params:oauth:jwk-thumbprint:") ||
                id.startsWith("did:key:")

        private val REAUTH_OAUTH_ERRORS = setOf(
            "invalid_grant",
            "invalid_token",
            "invalid_client",
            "unauthorized_client",
            "access_denied",
            "token_revoked",
            "refresh_token_reused",
            "refresh_token_expired",
            "invalid_refresh_token",
        )

        /**
         * Classifies a non-2xx HTTP response from the OAuth token refresh endpoint.
         * Only genuine token/grant rejection (HTTP 401, or HTTP 400/403 carrying `invalid_grant` /
         * revoked / expired token errors) sets `requiresReauth = true`. Transient 5xx, 429, or
         * proxy/gateway errors set `requiresReauth = false` so credentials stay intact.
         */
        internal fun classifyRefreshHttpError(httpCode: Int, responseBody: String): ChatGptAuthException {
            val obj = runCatching { JSONObject(responseBody) }.getOrNull()
            val nestedErr = obj?.optJSONObject("error")
            val oauthError = (
                nestedErr?.optString("code")?.takeIf { it.isNotBlank() }
                    ?: nestedErr?.optString("type")?.takeIf { it.isNotBlank() }
                    ?: obj?.optString("error")?.takeIf { it.isNotBlank() && !it.startsWith("{") }
                    ?: ""
                ).trim().lowercase()
            val errorDesc = (
                obj?.optString("error_description")?.takeIf { it.isNotBlank() }
                    ?: nestedErr?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: ""
                ).trim().lowercase()

            val indicatesRevokedOrInvalidGrant = oauthError in REAUTH_OAUTH_ERRORS ||
                oauthError.contains("revoked") ||
                oauthError.contains("expired") ||
                errorDesc.contains("invalid_grant") ||
                errorDesc.contains("revoked") ||
                errorDesc.contains("refresh token") && (errorDesc.contains("invalid") || errorDesc.contains("expired"))

            return when {
                httpCode == 401 -> ChatGptAuthException(
                    requiresReauth = true,
                    message = "ChatGPT session expired — sign in again in Layer.",
                    httpCode = httpCode,
                    oauthError = oauthError.ifBlank { null },
                )
                (httpCode == 400 || httpCode == 403) && indicatesRevokedOrInvalidGrant -> ChatGptAuthException(
                    requiresReauth = true,
                    message = "ChatGPT session expired — sign in again in Layer.",
                    httpCode = httpCode,
                    oauthError = oauthError.ifBlank { null },
                )
                httpCode == 429 -> ChatGptAuthException(
                    requiresReauth = false,
                    message = "ChatGPT authentication is rate-limited — try again shortly.",
                    httpCode = httpCode,
                    oauthError = oauthError.ifBlank { null },
                )
                httpCode in 500..599 -> ChatGptAuthException(
                    requiresReauth = false,
                    message = "ChatGPT authentication service is temporarily unavailable (HTTP $httpCode).",
                    httpCode = httpCode,
                    oauthError = oauthError.ifBlank { null },
                )
                else -> ChatGptAuthException(
                    requiresReauth = false,
                    message = "ChatGPT authentication failed (HTTP $httpCode) — try again shortly.",
                    httpCode = httpCode,
                    oauthError = oauthError.ifBlank { null },
                )
            }
        }

        internal fun parseQueryParams(query: String): Map<String, String> {
            val params = LinkedHashMap<String, String>()
            if (query.isEmpty()) return params
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrNull() ?: continue
                    val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrNull() ?: continue
                    params[k] = v
                }
            }
            return params
        }

        internal fun decodeJwtPayload(jwt: String): JSONObject? {
            if (jwt.isBlank()) return null
            val parts = jwt.split('.')
            if (parts.size < 2) return null
            return runCatching {
                val decoded = decodeBase64Url(parts[1])
                JSONObject(String(decoded, Charsets.UTF_8))
            }.getOrNull()
        }

        internal fun extractScopeTokensFromJwt(jwt: String): Set<String> {
            val payload = decodeJwtPayload(jwt) ?: return emptySet()
            val out = LinkedHashSet<String>()
            val scopeStr = payload.optString("scope").trim()
            if (scopeStr.isNotBlank()) {
                out.addAll(scopeStr.split(Regex("\\s+")))
            }
            val scpArr = payload.optJSONArray("scp")
            if (scpArr != null) {
                for (i in 0 until scpArr.length()) {
                    val s = scpArr.optString(i).trim()
                    if (s.isNotBlank()) out.add(s)
                }
            } else {
                val scpStr = payload.optString("scp").trim()
                if (scpStr.isNotBlank()) {
                    out.addAll(scpStr.split(Regex("\\s+")))
                }
            }
            return out
        }

        internal fun parseTokenResponse(
            o: JSONObject,
            fallbackClientId: String,
            fallbackRefresh: String,
            fallbackEmail: String?,
            fallbackScopes: String = "",
            expectedNonce: String? = null,
            nowMs: Long = System.currentTimeMillis(),
        ): ChatGptSessionData {
            val access = o.optString("access_token")
            if (access.isBlank()) throw IllegalStateException("ChatGPT returned no access token.")
            val refresh = o.optString("refresh_token").ifBlank { fallbackRefresh }
            val expiresIn = o.optLong("expires_in", 3600L).coerceAtLeast(60L)
            val rawScopes = o.optString("scope").trim()
            val clientId = o.optString("client_id").ifBlank { fallbackClientId }
            val idToken = o.optString("id_token")
            val idPayload = decodeJwtPayload(idToken)
            val email = idPayload?.optString("email")?.takeIf { it.isNotBlank() } ?: fallbackEmail

            // Validate OIDC nonce if id_token is present on initial authorization code exchange.
            if (expectedNonce != null && idToken.isNotBlank()) {
                val claimNonce = idPayload?.optString("nonce").orEmpty()
                if (claimNonce != expectedNonce) {
                    throw IllegalStateException("ChatGPT sign-in nonce mismatch — please try again.")
                }
            }

            // Never fabricate SCOPES when omitted: require explicit scope or valid JWT access_token claim
            // (or previously verified scopes during refresh per RFC 6749 §5.1).
            val effectiveScopes: String = when {
                rawScopes.isNotBlank() -> {
                    val tokens = rawScopes.split(Regex("\\s+"))
                    if (SCOPE_DIRECT_PLAN !in tokens) {
                        throw ChatGptAuthException(
                            requiresReauth = true,
                            message = "ChatGPT plan token sharing ($SCOPE_DIRECT_PLAN) wasn't granted for this account.",
                        )
                    }
                    rawScopes
                }
                else -> {
                    val jwtScopes = extractScopeTokensFromJwt(access)
                    when {
                        SCOPE_DIRECT_PLAN in jwtScopes -> jwtScopes.joinToString(" ")
                        jwtScopes.isNotEmpty() -> throw ChatGptAuthException(
                            requiresReauth = true,
                            message = "ChatGPT plan token sharing ($SCOPE_DIRECT_PLAN) wasn't granted for this account.",
                        )
                        fallbackScopes.split(Regex("\\s+")).contains(SCOPE_DIRECT_PLAN) -> fallbackScopes
                        else -> throw ChatGptAuthException(
                            requiresReauth = true,
                            message = "ChatGPT plan token sharing ($SCOPE_DIRECT_PLAN) wasn't confirmed in the token response.",
                        )
                    }
                }
            }

            return ChatGptSessionData(
                clientId = clientId,
                accessToken = access,
                refreshToken = refresh,
                expiresAtMs = nowMs + expiresIn * 1000L,
                scopes = effectiveScopes,
                email = email,
            )
        }

        private fun encodeBase64Url(bytes: ByteArray): String = try {
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } catch (_: Throwable) {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        private fun decodeBase64Url(input: String): ByteArray = try {
            Base64.decode(input, Base64.URL_SAFE or Base64.NO_PADDING)
        } catch (_: Throwable) {
            java.util.Base64.getUrlDecoder().decode(input)
        }
    }
}
