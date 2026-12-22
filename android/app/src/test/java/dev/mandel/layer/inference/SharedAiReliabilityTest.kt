package dev.mandel.layer.inference

import android.app.Notification
import androidx.work.ForegroundInfo
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.inference.providers.ChatGptAuth
import dev.mandel.layer.inference.providers.ChatGptAuthException
import dev.mandel.layer.inference.providers.ChatGptSessionData
import dev.mandel.layer.inference.providers.OpenAiResponsesEngine
import dev.mandel.layer.inference.providers.OpenRouterEngine
import dev.mandel.layer.inference.providers.ResolvedInputPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Regression tests for Shared AI review items A5 (prompt cancellation), A7 (background download
 * state & foreground fallback), and A8 (ChatGPT OAuth error classification).
 */
class SharedAiReliabilityTest {

    // ---- A5: Prompt cancellation of OkHttp calls, streaming bodies, and ServerSocket.accept ----

    @Test
    fun cancellingSuspendedOkHttpAwaitResponseCancelsCallImmediately() = runBlocking(Dispatchers.Default) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val accepted = CompletableDeferred<Unit>()
        val serverThread = thread(isDaemon = true) {
            try {
                server.accept().use { sock ->
                    accepted.complete(Unit)
                    // Hold the connection open indefinitely without sending headers.
                    val buf = ByteArray(256)
                    while (sock.getInputStream().read(buf) >= 0) {
                        // keep draining until peer closes
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder().url("http://127.0.0.1:${server.localPort}/hang").get().build()
        val call = client.newCall(req)

        try {
            val job = launch(Dispatchers.IO) {
                call.awaitResponse().close()
            }

            withTimeout(2_000L) { accepted.await() }

            val startNs = System.nanoTime()
            job.cancelAndJoin()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

            assertTrue("OkHttp Call must be cancelled promptly", call.isCanceled())
            assertTrue("Cancellation must complete in <200ms (was ${elapsedMs}ms)", elapsedMs < 200L)
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun cancellingOpenRouterMidStreamUnwindsPromptly() = runBlocking(Dispatchers.Default) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            try {
                server.accept().use { sock ->
                    val input = sock.getInputStream()
                    // Drain HTTP request headers (minimal read)
                    val tmp = ByteArray(2048)
                    input.read(tmp)
                    val out = sock.getOutputStream()
                    val firstChunk = "data: {\"provider\":\"Test\",\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n"
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    out.write(firstChunk.toByteArray(Charsets.UTF_8))
                    out.flush()
                    // Stall stream indefinitely without sending [DONE] or closing socket.
                    while (input.read(tmp) >= 0) {
                        // wait until client closes socket
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val engine = OpenRouterEngine(
            http = client,
            chatUrl = "http://127.0.0.1:${server.localPort}/chat",
        )
        val account = CloudAccount(
            id = InferenceStore.ACCOUNT_OPENROUTER,
            provider = Provider.OPENROUTER,
            label = "OpenRouter",
            secret = "sk-or-test-key",
            meta = JSONObject(),
        )

        try {
            val sawDelta = CompletableDeferred<String>()
            val job = launch {
                engine.generate(
                    account = account,
                    modelId = OpenRouterEngine.DEFAULT_MODEL,
                    parts = listOf(ResolvedInputPart(text = "hello")),
                    temperature = 0.2f,
                    maxOutputTokens = 64,
                ).collect { ev ->
                    if (ev is InferenceEvent.Delta) {
                        sawDelta.complete(ev.text)
                    }
                }
            }

            assertEquals("hi", withTimeout(2_000L) { sawDelta.await() })

            val startNs = System.nanoTime()
            job.cancelAndJoin()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

            assertTrue("Cancelling mid-stream SSE must unwind in <200ms (was ${elapsedMs}ms)", elapsedMs < 200L)
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun cancellingStalledDownloadFileResumableUnwindsPromptly() = runBlocking(Dispatchers.Default) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val sentInitial = CompletableDeferred<Unit>()
        val serverThread = thread(isDaemon = true) {
            try {
                server.accept().use { sock ->
                    val input = sock.getInputStream()
                    val tmp = ByteArray(1024)
                    input.read(tmp)
                    val out = sock.getOutputStream()
                    val headers = "HTTP/1.1 200 OK\r\nContent-Length: 1048576\r\nETag: \"v1\"\r\n\r\n"
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    out.write(ByteArray(4096) { 0x42 })
                    out.flush()
                    sentInitial.complete(Unit)
                    while (input.read(tmp) >= 0) {
                        // stall remaining bytes until client cancels
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val tempPart = File.createTempFile("layer_dl_cancel_", ".part")
        tempPart.delete()

        try {
            val job = launch(Dispatchers.IO) {
                ModelDownloader.downloadFileResumable(
                    http = client,
                    url = "http://127.0.0.1:${server.localPort}/model.bin",
                    expectedBytes = 1048576L,
                    part = tempPart,
                    savedEtag = null,
                    onProgress = { _, _ -> },
                )
            }

            withTimeout(2_000L) { sentInitial.await() }
            // Give download loop a tiny moment to read the initial 4KB and block on next read()
            kotlinx.coroutines.delay(30L)

            val startNs = System.nanoTime()
            job.cancelAndJoin()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

            assertTrue("Stalled download cancellation must unwind in <200ms (was ${elapsedMs}ms)", elapsedMs < 200L)
        } finally {
            runCatching { server.close() }
            tempPart.delete()
            serverThread.interrupt()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun cancellingBlockedServerSocketAcceptUnwindsPromptly() = runBlocking(Dispatchers.Default) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val entered = CompletableDeferred<Unit>()
        try {
            val job = launch(Dispatchers.IO) {
                withImmediateCancelHook(onCancel = { runCatching { server.close() } }) {
                    entered.complete(Unit)
                    try {
                        server.accept().close()
                    } catch (se: SocketException) {
                        throw CancellationException("ServerSocket closed", se)
                    }
                }
            }

            withTimeout(2_000L) { entered.await() }
            kotlinx.coroutines.delay(20L)

            val startNs = System.nanoTime()
            job.cancelAndJoin()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

            assertTrue(server.isClosed)
            assertTrue("Blocked ServerSocket.accept() must cancel in <200ms (was ${elapsedMs}ms)", elapsedMs < 200L)
        } finally {
            runCatching { server.close() }
        }
    }

    // ---- A7: Foreground WorkManager fallback & stale download state cleanup ----

    @Test
    fun staleDownloadingRecordNeverWedgesInferenceServiceOrDiskReconcile() {
        val now = 1_750_000_000_000L
        val freshDownloading = ModelDownloadRecord(
            modelId = ModelCatalog.GEMMA_4_E2B_ID,
            status = ModelDownloader.STATUS_DOWNLOADING,
            bytesDownloaded = 500_000L,
            totalBytes = 2_481_831_936L,
            etag = "\"e1\"",
            error = null,
            updatedAtMs = now - 5_000L,
        )
        val staleDownloading = freshDownloading.copy(
            updatedAtMs = now - InferenceService.DOWNLOAD_STALE_MS - 1_000L,
        )
        val zeroTsDownloading = freshDownloading.copy(updatedAtMs = 0L)

        assertTrue(InferenceService.isActivelyDownloading(freshDownloading, now))
        assertFalse(InferenceService.isActivelyDownloading(staleDownloading, now))
        assertFalse(InferenceService.isActivelyDownloading(zeroTsDownloading, now))

        assertTrue(
            InferenceService.localModelMissingMessage("Gemma 4 E2B", freshDownloading, now)
                .contains("still downloading"),
        )
        assertTrue(
            InferenceService.localModelMissingMessage("Gemma 4 E2B", staleDownloading, now)
                .contains("isn't downloaded yet"),
        )

        // Disk reconciliation must repair stale DOWNLOADING rows when WorkManager job is dead.
        val e2b = ModelCatalog.byId(ModelCatalog.GEMMA_4_E2B_ID)!!
        val repairedPaused = ModelDownloader.reconcileSingleFileState(
            spec = e2b,
            prev = staleDownloading,
            active = false,
            installedExists = false,
            installedBytes = 0L,
            installedLastModified = 0L,
            partExists = true,
            partBytes = 500_000L,
            partLastModified = now - 10_000L,
        )
        assertEquals(ModelDownloader.STATUS_PAUSED, repairedPaused.status)
        assertEquals(500_000L, repairedPaused.bytesDownloaded)

        val repairedNone = ModelDownloader.reconcileSingleFileState(
            spec = e2b,
            prev = staleDownloading,
            active = false,
            installedExists = false,
            installedBytes = 0L,
            installedLastModified = 0L,
            partExists = false,
            partBytes = 0L,
            partLastModified = 0L,
        )
        assertEquals(ModelDownloader.STATUS_NONE, repairedNone.status)

        // While WorkManager job is active, DOWNLOADING state is preserved intact.
        val preservedActive = ModelDownloader.reconcileSingleFileState(
            spec = e2b,
            prev = freshDownloading,
            active = true,
            installedExists = false,
            installedBytes = 0L,
            installedLastModified = 0L,
            partExists = true,
            partBytes = 500_000L,
            partLastModified = now,
        )
        assertEquals(ModelDownloader.STATUS_DOWNLOADING, preservedActive.status)

        // Multi-file ASR model reconciliation behaves identically.
        val parakeet = ModelCatalog.byId(ModelCatalog.PARAKEET_TDT_V2_ID)!!
        val staleAsr = ModelDownloadRecord(
            modelId = parakeet.id,
            status = ModelDownloader.STATUS_VERIFYING,
            bytesDownloaded = 123_456L,
            totalBytes = parakeet.expectedBytes,
            etag = null,
            error = null,
            updatedAtMs = now - 300_000L,
        )
        val repairedAsr = ModelDownloader.reconcileMultiFileState(
            spec = parakeet,
            prev = staleAsr,
            active = false,
            installedReady = false,
            readyMarkerLastModified = 0L,
            stagedBytes = 123_456L,
            stagingLastModified = now - 300_000L,
        )
        assertEquals(ModelDownloader.STATUS_PAUSED, repairedAsr.status)
        assertEquals(123_456L, repairedAsr.bytesDownloaded)
    }

    @Test
    fun modelDownloadWorkerCatchesForegroundServiceRefusalGracefully() = runBlocking {
        val dummyInfo = ForegroundInfo(1, Notification())

        val ok = ModelDownloadWorker.promoteToForegroundSafely(
            setForegroundFn = { /* succeeds */ },
            info = dummyInfo,
        )
        assertTrue(ok)

        val fallbackOnIllegalState = ModelDownloadWorker.promoteToForegroundSafely(
            setForegroundFn = { throw IllegalStateException("FGS start not allowed in background") },
            info = dummyInfo,
        )
        assertFalse(fallbackOnIllegalState)

        val fallbackOnSecurity = ModelDownloadWorker.promoteToForegroundSafely(
            setForegroundFn = { throw SecurityException("Missing FGS permission") },
            info = dummyInfo,
        )
        assertFalse(fallbackOnSecurity)
    }

    // ---- A8: ChatGPT OAuth refresh error classification ----

    @Test
    fun chatGptAuthDistinguishesOAuthRevocationFromTransientServerAndOfflineErrors() {
        // Real OAuth token rejections -> requiresReauth = true -> SIGN_IN_REQUIRED
        val invalidGrant = ChatGptAuth.classifyRefreshHttpError(
            400,
            """{"error":"invalid_grant","error_description":"Refresh token is expired or revoked"}""",
        )
        assertTrue(invalidGrant.requiresReauth)
        assertEquals(InferenceErrorCode.SIGN_IN_REQUIRED, OpenAiResponsesEngine.classifyChatGptAuthError(invalidGrant).code)

        val nestedRevoked = ChatGptAuth.classifyRefreshHttpError(
            400,
            """{"error":{"code":"refresh_token_reused","message":"Token already rotated"}}""",
        )
        assertTrue(nestedRevoked.requiresReauth)
        assertEquals(InferenceErrorCode.SIGN_IN_REQUIRED, OpenAiResponsesEngine.classifyChatGptAuthError(nestedRevoked).code)

        val unauthorized = ChatGptAuth.classifyRefreshHttpError(401, """{"error":"invalid_token"}""")
        assertTrue(unauthorized.requiresReauth)
        assertEquals(InferenceErrorCode.SIGN_IN_REQUIRED, OpenAiResponsesEngine.classifyChatGptAuthError(unauthorized).code)

        // Transient 5xx -> requiresReauth = false -> PROVIDER_ERROR (never SIGN_IN_REQUIRED!)
        for (status in listOf(500, 502, 503, 504)) {
            val serverErr = ChatGptAuth.classifyRefreshHttpError(status, "<html>Bad Gateway</html>")
            assertFalse("HTTP $status must NOT require re-auth", serverErr.requiresReauth)
            assertEquals(
                InferenceErrorCode.PROVIDER_ERROR,
                OpenAiResponsesEngine.classifyChatGptAuthError(serverErr).code,
            )
        }

        // Rate limited 429 -> requiresReauth = false -> RATE_LIMITED (never SIGN_IN_REQUIRED!)
        val rateLimited = ChatGptAuth.classifyRefreshHttpError(429, """{"error":"rate_limit_exceeded"}""")
        assertFalse(rateLimited.requiresReauth)
        assertEquals(InferenceErrorCode.RATE_LIMITED, OpenAiResponsesEngine.classifyChatGptAuthError(rateLimited).code)

        // Proxy / WAF 403 HTML without OAuth rejection -> requiresReauth = false -> PROVIDER_ERROR
        val waf403 = ChatGptAuth.classifyRefreshHttpError(403, "<html>Cloudflare challenge</html>")
        assertFalse(waf403.requiresReauth)
        assertEquals(InferenceErrorCode.PROVIDER_ERROR, OpenAiResponsesEngine.classifyChatGptAuthError(waf403).code)

        // Offline IOException -> NETWORK (never SIGN_IN_REQUIRED!)
        val offlineAuth = ChatGptAuthException(
            requiresReauth = false,
            message = "Couldn't reach ChatGPT",
            isNetworkError = true,
            cause = IOException("Unable to resolve host"),
        )
        assertEquals(InferenceErrorCode.NETWORK, OpenAiResponsesEngine.classifyChatGptAuthError(offlineAuth).code)
        assertEquals(
            InferenceErrorCode.NETWORK,
            OpenAiResponsesEngine.classifyChatGptAuthError(IOException("Network unreachable")).code,
        )
    }

    @Test
    fun chatGptRefreshTokenEndToEndMaps503AndInvalidGrantProperly() = runBlocking(Dispatchers.Default) {
        suspend fun runRefreshAgainst(statusLine: String, body: String): ChatGptAuthException {
            val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            val serverThread = thread(isDaemon = true) {
                try {
                    server.accept().use { sock ->
                        val tmp = ByteArray(2048)
                        sock.getInputStream().read(tmp)
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 $statusLine\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                        sock.getOutputStream().write(bytes)
                        sock.getOutputStream().flush()
                    }
                } catch (_: Throwable) {
                }
            }
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val auth = ChatGptAuth(
                store = UnsafeNullStoreHelper.createNoOpStore(),
                http = client,
                tokenUrl = "http://127.0.0.1:${server.localPort}/oauth/token",
            )
            val session = ChatGptSessionData(
                clientId = "cid-1",
                accessToken = "expired-at",
                refreshToken = "rt-1",
                expiresAtMs = 0L,
                scopes = ChatGptAuth.SCOPE_DIRECT_PLAN,
                email = "u@example.com",
            )
            return try {
                auth.refreshToken(session)
                throw AssertionError("Expected ChatGptAuthException")
            } catch (e: ChatGptAuthException) {
                e
            } finally {
                runCatching { server.close() }
                serverThread.join(1_000L)
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

        val err503 = runRefreshAgainst("503 Service Unavailable", """{"error":"temporarily_unavailable"}""")
        assertFalse("503 must not force re-auth", err503.requiresReauth)
        assertEquals(503, err503.httpCode)
        assertEquals(InferenceErrorCode.PROVIDER_ERROR, OpenAiResponsesEngine.classifyChatGptAuthError(err503).code)

        val errInvalidGrant = runRefreshAgainst("400 Bad Request", """{"error":"invalid_grant"}""")
        assertTrue("400 invalid_grant must require re-auth", errInvalidGrant.requiresReauth)
        assertEquals(400, errInvalidGrant.httpCode)
        assertEquals(InferenceErrorCode.SIGN_IN_REQUIRED, OpenAiResponsesEngine.classifyChatGptAuthError(errInvalidGrant).code)
    }

    /** Allocates an [InferenceStore] shell without invoking Android Context APIs (only for tests that never touch SQLite). */
    private object UnsafeNullStoreHelper {
        fun createNoOpStore(): InferenceStore {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = field.get(null)
            val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
            return alloc.invoke(unsafe, InferenceStore::class.java) as InferenceStore
        }
    }
}
