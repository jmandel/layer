package dev.mandel.layer.helm.web

import java.io.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CdpTest {
    private fun http(body: String, chunked: Boolean = false) = CdpTransport {
        val response = if (chunked) "Transfer-Encoding: chunked\r\n\r\n$body"
            else "content-length: ${body.toByteArray().size}\r\n\r\n$body"
        object : CdpStream {
            override val input = object : ByteArrayInputStream(
                "HTTP/1.1 200 OK\r\nConnection: keep-alive\r\n$response".toByteArray()) {
                override fun read(): Int = super.read().also { check(it >= 0) { "Read past body" } }
                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, len).also { check(it >= 0) { "Read past body" } }
            }
            override val output = ByteArrayOutputStream()
            override fun close() {}
        }
    }

    @Test fun keepAliveAndChunked() {
        assertEquals("café", CdpHttp.fetchJson(http("café"), "/json"))
        assertEquals("abcde", CdpHttp.fetchJson(http("2;foo=1\r\nab\r\n3\r\ncde\r\n0\r\n\r\n", true), "/json"))
    }

    @Test fun pagesOnly() {
        val targets = CdpHttp.listPageTargets(http("""[
          {"id":"1","type":"page","url":"https://ok.com","webSocketDebuggerUrl":"ws://localhost/page/1?a=b"},
          {"id":"2","type":"worker","webSocketDebuggerUrl":"ws://localhost/worker"},
          {"id":"3","type":"page","url":"https://a.b.helm.invalid/path","webSocketDebuggerUrl":"ws://localhost/private"},
          {"id":"4","type":"page","webSocketDebuggerUrl":" "}
        ]"""))
        assertEquals("/page/1?a=b", targets.single().wsPath)
    }

    private class Peer(val socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(socket.getOutputStream())
        fun upgrade() {
            val reader = input.bufferedReader()
            assertEquals("GET /test HTTP/1.1", reader.readLine())
            val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            val key = headers.single { it.startsWith("Sec-WebSocket-Key:") }.substringAfter(": ")
            val digest = MessageDigest.getInstance("SHA-1").digest(
                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            out.writeBytes("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${Base64.getEncoder().encodeToString(digest)}\r\n\r\n")
        }

        fun receive(op: Int = 1): String {
            assertEquals(128 or op, input.readUnsignedByte())
            val header = input.readUnsignedByte()
            assertTrue(header >= 128)
            val size = when (val n = header and 127) {
                126 -> input.readUnsignedShort()
                127 -> input.readLong().toInt()
                else -> n
            }
            val mask = ByteArray(4).also { input.readFully(it) }
            val bytes = ByteArray(size).also { input.readFully(it) }
            return ByteArray(size) { (bytes[it].toInt() xor mask[it % 4].toInt()).toByte() }.decodeToString()
        }

        fun send(op: Int, text: String) {
            out.writeByte(op)
            out.writeByte(text.length)
            out.writeBytes(text)
        }
    }

    private fun exchange(server: Peer.() -> Unit, blockWrites: CompletableDeferred<Unit>? = null,
                         client: suspend CoroutineScope.(CdpConnection, MutableList<String>) -> Unit) =
        runBlocking {
            val address = InetAddress.getLoopbackAddress()
            ServerSocket(0, 1, address).use { listener ->
                val peer = async(Dispatchers.IO) {
                    listener.accept().use {
                        it.soTimeout = 5000
                        Peer(it).apply { upgrade(); server() }
                    }
                }
                val events = mutableListOf<String>()
                val transport = CdpTransport {
                    val socket = Socket(address, listener.localPort)
                    object : CdpStream {
                        override val input = socket.getInputStream()
                        private var upgraded = false
                        override fun upgraded() { upgraded = true }
                        override val output = object : FilterOutputStream(socket.getOutputStream()) {
                            override fun write(b: Int) {
                                if (upgraded && blockWrites != null) {
                                    blockWrites.complete(Unit)
                                    while (!socket.isClosed) Thread.sleep(5)
                                }
                                super.write(b)
                            }
                        }
                        override fun close() = socket.close()
                    }
                }
                val closed = CompletableDeferred<Unit>()
                CdpConnection(transport, "/test", onClosed = { closed.complete(Unit) }) { method, _ -> events.add(method) }.use {
                    withTimeout(5000) { client(it, events) }
                }
                withTimeout(1000) { closed.await() }
                peer.await()
                Unit
            }
        }

    @Test fun concurrentMaskedFragmentedAndControlFrames() = exchange({
        val calls = List(2) { JSONObject(receive()) }
        send(129, """{"method":"Page.frameNavigated","params":{}}""")
        for (call in calls.reversed()) {
            send(1, """{"id":${call.getLong("id")},"result":""")
            send(137, "hi")
            assertEquals("hi", receive(10))
            send(128, """{"name":"${call.getString("method")}"}}""")
        }
        send(136, "")
        assertEquals("", receive(8))
    }) { session, events ->
        val names = listOf("first", "second")
        val replies = names.map { async { session.call(it, json("long" to "x".repeat(256))).getString("name") } }
        assertEquals(names, replies.awaitAll())
        while (session.isOpen) delay(5)
        assertEquals(listOf("Page.frameNavigated"), events)
    }

    private val secondRequest = CompletableDeferred<Unit>()

    @Test fun timeoutAndCancellationLeaveConnectionUsable() = exchange({
        receive()
        receive()
        secondRequest.complete(Unit)
        val id = JSONObject(receive()).getLong("id")
        send(129, """{"id":$id,"result":{"ok":true}}""")
        receive(8)
    }) { session, _ ->
        assertTrue(runCatching { session.call("slow", timeoutMs = 150) }.exceptionOrNull() is TimeoutCancellationException)
        val request = launch { session.call("cancel") }
        secondRequest.await()
        request.cancelAndJoin()
        assertTrue(session.call("last").getBoolean("ok"))
    }

    @Test fun drainsOversizedResponseAndKeepsOtherRequestsAlive() = exchange({
        val ids = List(2) { JSONObject(receive()) }.associate { it.getString("method") to it.getLong("id") }
        val prefix = """{"id":${ids.getValue("large")},"result":{"data":" """
        out.writeByte(1)
        out.writeByte(127)
        out.writeLong(16L * 1024 * 1024 + prefix.length)
        out.writeBytes(prefix)
        val chunk = ByteArray(65536) { 65 }
        repeat(256) { out.write(chunk) }
        send(137, "ping")
        assertEquals("ping", receive(10))
        send(128, "\"}}")
        send(129, """{"id":${ids.getValue("other")},"result":{"ok":true}}""")
        val last = JSONObject(receive()).getLong("id")
        send(129, """{"id":$last,"result":{"ok":true}}""")
        receive(8)
    }) { session, _ ->
        val other = async { session.call("other") }
        val e = runCatching { session.call("large") }.exceptionOrNull()
        assertTrue(e is CdpError)
        assertEquals("CDP response exceeds 16 MiB", e?.message)
        assertTrue(other.await().getBoolean("ok"))
        assertTrue(session.call("last").getBoolean("ok"))
    }

    @Test fun closeDoesNotWaitForBlockedWriter() {
        val writing = CompletableDeferred<Unit>()
        exchange({ assertEquals(-1, input.read()) }, writing) { session, _ ->
            val pending = async { runCatching { session.call("blocked") } }
            writing.await()
            session.close()
            assertTrue(pending.await().exceptionOrNull() is EOFException)
        }
    }

    @Test fun missingUpgradeIsRetryable() {
        assertThrows(IOException::class.java) { CdpConnection(http("missing"), "/test") }
    }

    @Test fun badHandshakeClosesStream() {
        var closed = false
        val transport = CdpTransport {
            object : CdpStream {
                override val input = ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                    "Connection: Upgrade\r\nSec-WebSocket-Accept: invalid\r\n\r\n").byteInputStream()
                override val output = ByteArrayOutputStream()
                override fun close() { closed = true }
            }
        }
        assertThrows(IOException::class.java) { CdpConnection(transport, "/test") }
        assertTrue(closed)
    }

    @Test fun remoteCloseFailsPendingCalls() = exchange({
        receive()
        send(136, "")
        assertEquals("", receive(8))
    }) { session, _ ->
        assertTrue(runCatching { session.call("pending") }.exceptionOrNull() is EOFException)
        assertFalse(session.isOpen)
    }
}
