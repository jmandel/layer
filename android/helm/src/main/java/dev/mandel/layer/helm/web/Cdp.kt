package dev.mandel.layer.helm.web

import java.io.*
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject

internal fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply {
    for ((key, value) in fields) put(key, value)
}

internal interface CdpStream : Closeable {
    val input: InputStream
    val output: OutputStream
    fun upgraded() {}
}

internal fun interface CdpTransport {
    fun connect(timeoutMs: Int): CdpStream
}

internal data class CdpTarget(val id: String, val url: String, val title: String, val wsPath: String)

private const val INBOUND_LIMIT = 16 * 1024 * 1024
private const val OUTBOUND_LIMIT = 4 * 1024 * 1024
private fun InputStream.byte() = read().also { if (it < 0) throw EOFException() }
private fun InputStream.exact(n: Int) = ByteArray(n).also { DataInputStream(this).readFully(it) }
private fun InputStream.line() = buildString {
    while (true) {
        val c = byte()
        if (c == 13) {
            require(byte() == 10)
            break
        }
        require(length < 8192)
        append(c.toChar())
    }
}

private fun CdpStream.request(path: String, status: Int, headers: String = ""): Map<String, String> {
    require(path.startsWith("/") && path.none { it <= ' ' })
    output.write("GET $path HTTP/1.1\r\nHost: localhost\r\n$headers\r\n".toByteArray())
    output.flush()
    val response = input.line()
    if (!response.startsWith("HTTP/1.1 ") || response.split(' ').getOrNull(1) != status.toString())
        throw IOException(response)
    return buildMap {
        repeat(128) {
            val line = input.line()
            if (line.isEmpty()) return@buildMap
            require(':' in line)
            put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
        }
        throw IOException("Too many HTTP headers")
    }
}

internal object CdpHttp {
    fun fetchJson(transport: CdpTransport, path: String, timeoutMs: Int = 3000): String =
        transport.connect(timeoutMs).use { stream ->
            val headers = stream.request(path, 200)
            val input = stream.input
            if (headers["transfer-encoding"].equals("chunked", true)) {
                val data = ByteArrayOutputStream()
                while (true) {
                    val n = input.line().substringBefore(';').trim().toInt(16)
                    if (n == 0) break
                    require(n in 1..INBOUND_LIMIT - data.size())
                    data.write(input.exact(n))
                    require(input.line().isEmpty())
                }
                data.toString("UTF-8")
            } else {
                val n = headers["content-length"]?.toInt() ?: error("Missing Content-Length")
                require(n in 0..INBOUND_LIMIT)
                input.exact(n).decodeToString()
            }
        }

    fun listPageTargets(transport: CdpTransport): List<CdpTarget> {
        val list = JSONArray(fetchJson(transport, "/json/list"))
        return (0 until list.length()).mapNotNull {
            val item = list.getJSONObject(it)
            val url = item.optString("url")
            val ws = item.optString("webSocketDebuggerUrl")
            val host = runCatching { URI(url).host }.getOrNull()?.trimEnd('.')
            if (item.optString("type") != "page" || ws.isBlank() ||
                host?.endsWith(".helm.invalid", true) == true) return@mapNotNull null
            val uri = URI(ws)
            CdpTarget(item.getString("id"), url, item.optString("title"),
                uri.rawPath + (uri.rawQuery?.let { q -> "?$q" } ?: ""))
        }
    }
}

internal interface CdpSession : Closeable {
    val isOpen: Boolean
    suspend fun call(method: String, params: JSONObject = JSONObject(), timeoutMs: Long = 10_000): JSONObject
}

internal class CdpError(message: String) : IOException(message)

private val PAGE_EVENTS = setOf(
    "Page.frameNavigated", "Page.domContentEventFired", "Page.loadEventFired", "Page.navigatedWithinDocument",
)

internal class CdpConnection(
    transport: CdpTransport, wsPath: String,
    private val allEvents: Boolean = false,
    private val onClosed: () -> Unit = {},
    private val onEvent: (String, JSONObject) -> Unit = { _, _ -> }
) : CdpSession {
    private val writeLock = ReentrantLock()
    private val random = SecureRandom()
    private val stream = transport.connect(3000)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    // A blocked socket write must not hold the caller past its monotonic withTimeout deadline.
    private val outgoing = Channel<Pair<Long, ByteArray>>(Channel.RENDEZVOUS)
    private val sequence = AtomicLong()
    private val open = AtomicBoolean(true)
    override val isOpen get() = open.get()

    init {
        try {
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
            val headers = stream.request(wsPath, 101, "Connection: Upgrade\r\nUpgrade: websocket\r\n" +
                "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: $key\r\n")
            val hash = MessageDigest.getInstance("SHA-1").digest(
                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            require(headers["upgrade"].equals("websocket", true) &&
                headers["connection"]?.split(',')?.any { it.trim().equals("upgrade", true) } == true &&
                headers["sec-websocket-accept"] == Base64.getEncoder().encodeToString(hash))
            stream.upgraded()
        } catch (e: Throwable) {
            stream.close()
            if (e is IllegalArgumentException) throw IOException("Invalid WebSocket handshake", e)
            throw e
        }
        val io = CoroutineScope(Dispatchers.IO)
        io.launch {
            try {
                for ((id, bytes) in outgoing) if (pending.containsKey(id)) send(1, bytes)
            } catch (e: Throwable) {
                finish(e as? Exception ?: IOException("CDP writer failed", e))
            }
        }
        io.launch {
            try {
                readLoop()
            } catch (e: Throwable) {
                finish(e as? Exception ?: IOException("CDP reader failed", e))
            }
        }
    }

    override suspend fun call(method: String, params: JSONObject, timeoutMs: Long) = withTimeout(timeoutMs) {
        val id = sequence.incrementAndGet()
        val reply = CompletableDeferred<JSONObject>()
        pending[id] = reply
        try {
            if (!isOpen) throw IOException("CDP closed")
            val data = json("id" to id, "method" to method, "params" to params).toString().toByteArray()
            require(data.size <= OUTBOUND_LIMIT)
            outgoing.send(id to data)
            reply.await()
        } finally {
            pending.remove(id)
            reply.cancel()
        }
    }

    private fun send(op: Int, data: ByteArray) = writeLock.withLock {
        require(data.size <= OUTBOUND_LIMIT)
        val out = DataOutputStream(stream.output)
        out.writeByte(128 or op)
        when {
            data.size < 126 -> out.writeByte(128 or data.size)
            data.size <= 65535 -> {
                out.writeByte(254)
                out.writeShort(data.size)
            }
            else -> {
                out.writeByte(255)
                out.writeLong(data.size.toLong())
            }
        }
        val mask = ByteArray(4).also(random::nextBytes)
        out.write(mask)
        for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
        out.write(data)
        out.flush()
    }

    private fun readLoop() {
        val input = DataInputStream(stream.input.buffered())
        val chunk = ByteArray(16384)
        val prefix = ByteArray(256)
        var prefixSize = 0
        var message: ByteArrayOutputStream? = null
        var draining = false
        while (isOpen) {
            val first = input.byte()
            val second = input.byte()
            val final = first and 128 != 0
            val op = first and 15
            require(first and 112 == 0 && second < 128)
            val size = when (second) {
                126 -> input.readUnsignedShort().toLong()
                127 -> input.readLong()
                else -> second.toLong()
            }
            if (op >= 8) {
                require(final && size in 0..125)
                val data = input.exact(size.toInt())
                when (op) {
                    8 -> return finish(EOFException("CDP closed"), data)
                    9 -> send(10, data)
                    10 -> Unit
                    else -> error("Invalid control frame")
                }
                continue
            }
            require(size >= 0)
            require(if (message == null && !draining) op == 1 else op == 0)
            if (!draining && size > INBOUND_LIMIT - (message?.size() ?: 0)) {
                draining = true
                message = null
            }
            if (!draining && message == null) message = ByteArrayOutputStream(size.toInt())
            var remaining = size
            while (remaining > 0) {
                val n = minOf(remaining, chunk.size.toLong()).toInt()
                input.readFully(chunk, 0, n)
                if (prefixSize < prefix.size) {
                    val count = minOf(n, prefix.size - prefixSize)
                    chunk.copyInto(prefix, prefixSize, 0, count)
                    prefixSize += count
                }
                message?.write(chunk, 0, n)
                remaining -= n
            }
            if (!final) continue
            val buffer = message
            message = null
            val length = prefixSize
            prefixSize = 0
            if (buffer == null) {
                draining = false
                // Chromium puts the response id first. Ignore nested ids in oversized events.
                val id = Regex("""^\s*\{\s*"id"\s*:\s*(\d+)\s*[,}]""")
                    .find(prefix.decodeToString(0, length))?.groupValues?.get(1)?.toLongOrNull()
                if (id != null) pending.remove(id)?.completeExceptionally(CdpError("CDP response exceeds 16 MiB"))
                continue
            }
            val packet = JSONObject(buffer.toByteArray().decodeToString(throwOnInvalidSequence = true))
            if (packet.has("id")) {
                val reply = pending.remove(packet.getLong("id")) ?: continue
                if (packet.has("error")) reply.completeExceptionally(CdpError(packet.optString("error")))
                else reply.complete(packet.optJSONObject("result") ?: JSONObject())
            } else {
                val name = packet.optString("method")
                if (name.isNotEmpty() && (allEvents || name in PAGE_EVENTS)) {
                    onEvent(name, packet.optJSONObject("params") ?: JSONObject())
                }
            }
        }
    }

    private fun finish(error: Exception, closeData: ByteArray? = null) {
        if (!open.compareAndSet(true, false)) return
        outgoing.close(error)
        pending.values.forEach { it.completeExceptionally(error) }
        try {
            if (closeData != null && writeLock.tryLock()) {
                try { runCatching { send(8, closeData) } } finally { writeLock.unlock() }
            }
        } finally {
            try { stream.close() } finally { onClosed() }
        }
    }

    override fun close() = finish(EOFException("CDP closed"), byteArrayOf(3, -24))
}
