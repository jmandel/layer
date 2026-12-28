package dev.mandel.layer.helm

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class LinuxPreviewTest {
    private val host = InetAddress.getByName("127.0.0.1")
    private val server = ServerSocket(0, 8, host).apply { soTimeout = 3000 }
    private val clock = AtomicLong(1000)
    private val manager = LinuxPortManager.forSockets(clock::get) { Socket(host, it) }
    private val port = manager.expose("chat", server.localPort)
    private val ExposedPort.token get() = url.substringAfterLast('/')
    private val ExposedPort.cookie get() = "__helm_p_$id=$token"

    @After fun shutdown() {
        manager.closeAll()
        server.close()
    }

    private fun Socket.send(data: String) = getOutputStream().write(data.toByteArray())
    private fun Socket.read(size: Int) = getInputStream().readNBytes(size).decodeToString()
    private fun Socket.head(): String = buildString {
        while (!endsWith("\r\n\r\n")) {
            val c = getInputStream().read()
            check(c >= 0 && length < 65536)
            append(c.toChar())
        }
    }

    private fun ExposedPort.request(path: String = "/", headers: String = "", method: String = "GET", body: String = "") =
        Socket(host, localPort).apply {
            soTimeout = 3000
            send("$method $path HTTP/1.1\r\nHost: 127.0.0.1:${this@request.localPort}\r\n$headers\r\n$body")
        }

    private fun upstream() = server.accept().apply { soTimeout = 3000 }

    @Test fun rejectsMissingWrongOrOtherPreviewCredentials() {
        val other = manager.expose("other", server.localPort)
        assertNotEquals(port.id, other.id)
        assertNotEquals(port.token, other.token)
        for (client in listOf(port.request(), port.request("/_helm_auth/no"),
            other.request(headers = "Cookie: ${port.cookie}\r\n"),
            port.request(headers = "Authorization: Bearer wrong\r\n"))) {
            client.use { assertTrue(it.head().startsWith("HTTP/1.1 403")) }
        }
    }

    @Test fun bootstrapRedirectsOnlyToLocalPaths() {
        assertTrue(port.token.matches(Regex("[0-9a-f]{32}")))
        for ((query, expected) in listOf("" to "/", "?next=/dash" to "/dash", "?next=//evil.example" to "/",
            "?next=/%5Cevil.example" to "/", "?next=/%0d%0aBad" to "/")) {
            port.request("/_helm_auth/${port.token}$query").use {
                val response = it.head()
                assertTrue(response.startsWith("HTTP/1.1 302 Found"))
                assertTrue(response.contains("Location: $expected\r\n"))
                assertTrue(response.contains("Set-Cookie: ${port.cookie}; Path=/; HttpOnly; SameSite=Strict"))
                assertTrue(response.contains("Referrer-Policy: no-referrer"))
                assertTrue(response.contains("Cache-Control: no-store"))
            }
        }
    }

    @Test fun forwardsMethodsAndBodiesWithoutLoopbackSecrets() {
        val other = manager.expose("other", server.localPort)
        for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) {
            val body = if (method == "GET") "" else """{"text":"hello"}"""
            val headers = "Cookie: ${port.cookie}; theme=blue; ${other.cookie}\r\n" +
                "Content-Type: application/json\r\nContent-Length: ${body.length}\r\nAuthorization: Basic app\r\n"
            port.request("/api?q=1", headers, method, body).use { client ->
                upstream().use { guest ->
                    val head = guest.head()
                    assertTrue(head.startsWith("$method /api?q=1 HTTP/1.1\r\n"))
                    assertTrue(head.contains("Host: 127.0.0.1:${port.guestPort}\r\n"))
                    assertTrue(head.contains("Cookie: theme=blue\r\n"))
                    assertTrue(head.contains("Content-Type: application/json"))
                    assertTrue(head.contains("Authorization: Basic app"))
                    assertFalse(head.contains(port.token) || head.contains(other.token))
                    assertEquals(body, guest.read(body.length))
                    guest.send("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
                    assertTrue(client.head().startsWith("HTTP/1.1 200"))
                    assertEquals("ok", client.read(2))
                }
            }
        }
    }

    @Test fun streamsChunkedBodyAndStripsBearer() {
        val body = "3\r\nabc\r\n0\r\n\r\n"
        port.request("/", "Authorization: Bearer ${port.token}\r\nTransfer-Encoding: chunked\r\n", "POST", body).use {
            upstream().use { guest ->
                val head = guest.head()
                assertFalse(head.contains("Authorization"))
                assertTrue(head.contains("Transfer-Encoding: chunked"))
                assertEquals(body, guest.read(body.length))
            }
        }
    }

    @Test fun stopCutsEventStreamAndClosesListener() {
        port.request("/events", "Cookie: ${port.cookie}\r\n").use { client ->
            upstream().use { guest ->
                guest.head()
                guest.send("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: a\n\n")
                assertTrue(client.head().contains("text/event-stream"))
                assertEquals("data: a\n\n", client.read(9))
                guest.send("data: b\n\n")
                assertEquals("data: b\n\n", client.read(9))
                assertEquals(1, manager.active.value.single().activeConnections)
                assertTrue(manager.close(port.id))
                assertEquals(-1, client.getInputStream().read())
                assertEquals(-1, guest.getInputStream().read())
                assertTrue(runCatching { Socket(host, port.localPort).close() }.isFailure)
                assertFalse(manager.close(port.id))
            }
        }
    }

    @Test fun checksWebSocketOriginAndRelaysFramesUntilStop() {
        val headers = "Upgrade: websocket\r\nConnection: Upgrade\r\nCookie: ${port.cookie}\r\n" +
            "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
        port.request("/ws", headers + "Origin: https://evil.example\r\n").use {
            assertTrue(it.head().startsWith("HTTP/1.1 403"))
        }
        port.request("/ws", headers + "Origin: http://localhost:${port.localPort}\r\n").use { client ->
            upstream().use { guest ->
                val head = guest.head()
                assertTrue(head.contains("Upgrade: websocket") && head.contains("Connection: Upgrade"))
                guest.send("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n")
                assertTrue(client.head().startsWith("HTTP/1.1 101"))
                val frame = byteArrayOf(-127, -126, 1, 2, 3, 4, 105, 107)
                client.getOutputStream().write(frame)
                assertArrayEquals(frame, guest.getInputStream().readNBytes(frame.size))
                val reply = byteArrayOf(-127, 2, 104, 105)
                guest.getOutputStream().write(reply)
                assertArrayEquals(reply, client.getInputStream().readNBytes(4))
                manager.closeForChat("chat")
                assertEquals(-1, client.getInputStream().read())
                assertEquals(-1, guest.getInputStream().read())
            }
        }
    }

    @Test fun stopWhileDialingClosesTheLateGuestBeforeAnyRequest() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val delayed = LinuxPortManager.forSockets {
            val guest = Socket(host, it)
            entered.countDown()
            resume.await(3, TimeUnit.SECONDS)
            guest
        }
        try {
            val preview = delayed.expose("chat", server.localPort)
            preview.request(headers = "Cookie: ${preview.cookie}\r\n").use { client ->
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                upstream().use { guest ->
                    delayed.closeAll()
                    assertEquals(-1, client.getInputStream().read())
                    resume.countDown()
                    assertEquals(-1, guest.getInputStream().read())
                }
            }
        } finally {
            resume.countDown()
            delayed.closeAll()
        }
    }

    @Test fun expiryInterruptsSilentStream() {
        port.request("/events", "Cookie: ${port.cookie}\r\n").use { client ->
            upstream().use { guest ->
                guest.head()
                guest.send("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n")
                client.head()
                clock.set(port.expiresAt)
                assertEquals(-1, client.getInputStream().read())
                assertEquals(-1, guest.getInputStream().read())
                assertTrue(manager.active.value.isEmpty())
            }
        }
    }

    @Test fun renewsCapsAndExpires() {
        val renewed = manager.expose("chat", server.localPort, "app", 1)
        assertEquals(port.url, renewed.url)
        assertEquals("app", renewed.title)
        assertEquals(61_000L, renewed.expiresAt)
        for (invalid in listOf(0, 65536)) assertThrows(IllegalArgumentException::class.java) {
            manager.expose("chat", invalid)
        }
        repeat(7) { assertEquals(14_401_000L, manager.expose("other$it", server.localPort, "", 15000).expiresAt) }
        assertThrows(IllegalStateException::class.java) { manager.expose("overflow", 80) }
        clock.set(renewed.expiresAt)
        val deadline = System.nanoTime() + 3_000_000_000
        while (manager.active.value.size == 8 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(7, manager.active.value.size)
        assertNotEquals(port.url, manager.expose("chat", server.localPort).url)
        manager.closeAll()
        assertTrue(manager.active.value.isEmpty())
    }
}
