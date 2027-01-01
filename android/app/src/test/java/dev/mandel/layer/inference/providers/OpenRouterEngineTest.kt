package dev.mandel.layer.inference.providers

import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.inference.CloudAccount
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class OpenRouterEngineTest {

    private fun testAccount() = CloudAccount(
        id = "openrouter",
        provider = Provider.OPENROUTER,
        label = "OpenRouter",
        secret = "sk-or-test-key",
        meta = JSONObject(),
    )

    private suspend fun withMockSseServer(
        writer: (out: java.io.OutputStream) -> Unit,
        block: suspend (url: String) -> Unit,
    ) {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            runCatching {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) {
                        val buf = CharArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = reader.read(buf, read, contentLen - read)
                            if (n <= 0) break
                            read += n
                        }
                    }
                    val out = sock.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(),
                    )
                    out.flush()
                    writer(out)
                }
            }
        }
        try {
            block("http://127.0.0.1:${server.localPort}/chat")
        } finally {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    @Test
    fun endlessKeepaliveCommentsTriggerProgressWatchdog() = runBlocking {
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        withMockSseServer(
            writer = { out ->
                repeat(40) {
                    out.write(": OPENROUTER PROCESSING\n\n".toByteArray())
                    out.flush()
                    Thread.sleep(60)
                }
            },
        ) { url ->
            val engine = OpenRouterEngine(http = client, chatUrl = url, progressTimeoutMs = 250L)
            val start = System.nanoTime()
            val events = engine.generate(
                account = testAccount(),
                modelId = "deepseek/deepseek-v4.1-flash-1214",
                parts = listOf(ResolvedInputPart(text = "hi")),
                temperature = 0.2f,
                maxOutputTokens = 128,
            ).toList()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

            val failed = events.filterIsInstance<InferenceEvent.Failed>().singleOrNull()
            assertTrue("Expected stalled NETWORK failure, got $events", failed != null)
            assertEquals(InferenceErrorCode.NETWORK, failed!!.error.code)
            assertTrue(failed.error.message.contains("stalled", ignoreCase = true))
            assertTrue("Watchdog should abort promptly, took ${elapsedMs}ms", elapsedMs < 2_000L)
        }
    }

    @Test
    fun healthyStreamLongerThanProgressTimeoutCompletesCleanly() = runBlocking {
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        withMockSseServer(
            writer = { out ->
                val chunks = listOf("Hello", " from", " Modal", "!")
                for (piece in chunks) {
                    Thread.sleep(100)
                    out.write("data: {\"choices\":[{\"delta\":{\"content\":\"$piece\"}}]}\n\n".toByteArray())
                    out.flush()
                }
                Thread.sleep(100)
                out.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n".toByteArray())
                out.write("data: [DONE]\n\n".toByteArray())
                out.flush()
            },
        ) { url ->
            // Total stream takes ~500ms (> 250ms timeout), but each chunk arrives within 100ms.
            val engine = OpenRouterEngine(http = client, chatUrl = url, progressTimeoutMs = 250L)
            val events = engine.generate(
                account = testAccount(),
                modelId = "deepseek/deepseek-v4.1-flash-1214",
                parts = listOf(ResolvedInputPart(text = "hi")),
                temperature = 0.2f,
                maxOutputTokens = 128,
            ).toList()

            val text = events.filterIsInstance<InferenceEvent.Delta>().joinToString("") { it.text }
            assertEquals("Hello from Modal!", text)
            assertTrue("Expected Completed event, got $events", events.any { it is InferenceEvent.Completed })
        }
    }
}
