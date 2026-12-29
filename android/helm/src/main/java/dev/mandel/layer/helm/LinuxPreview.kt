package dev.mandel.layer.helm

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class ExposedPort(
    val id: String, val chatId: String, val guestPort: Int, val localPort: Int,
    val title: String, internal val token: String, val expiresAt: Long, val guestBootId: String,
    val activeConnections: Int = 0,
) {
    val url get() = "http://127.0.0.1:$localPort/_helm_auth/$token"
    override fun toString() = "ExposedPort(id=$id, guestPort=$guestPort, expiresAt=$expiresAt)"
}

private class PreviewGuest(val input: InputStream, val output: OutputStream, val owner: Closeable) : Closeable by owner

class LinuxPortManager private constructor(
    private val file: File?,
    private val now: () -> Long,
    private val dial: (Int) -> PreviewGuest?,
) {
    constructor(file: File, dialGuest: (Int) -> ParcelFileDescriptor?, now: () -> Long = System::currentTimeMillis) :
        this(file, now, { port ->
            dialGuest(port)?.let { fd ->
                val raw = fd.fileDescriptor
                PreviewGuest(FileInputStream(raw), FileOutputStream(raw)) {
                    kotlin.runCatching { Os.shutdown(raw, OsConstants.SHUT_RDWR) }
                    fd.close()
                }
            }
        })

    companion object {
        internal fun forSockets(now: () -> Long = System::currentTimeMillis, file: File? = null, dial: (Int) -> Socket?) =
            LinuxPortManager(file, now) { port ->
                dial(port)?.let { PreviewGuest(it.getInputStream(), it.getOutputStream(), it) }
            }

        private val timer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "preview-expiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val random = SecureRandom()
        private fun hex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    }

    private class Preview(var info: ExposedPort) {
        var listener: ServerSocket? = null
        val sockets = mutableMapOf<Socket, PreviewGuest?>()
        lateinit var expiry: ScheduledFuture<*>
        fun matches(value: String) = MessageDigest.isEqual(info.token.toByteArray(), value.toByteArray())
    }

    // Pending registrations can be revoked even before Layer answers status().
    private val previews = mutableMapOf<String, Preview>()
    private val current = MutableStateFlow<List<ExposedPort>>(emptyList())
    val active: StateFlow<List<ExposedPort>> = current.asStateFlow()
    private fun publish() {
        current.value = previews.values.filter { it.listener != null }.map { it.info.copy(activeConnections = it.sockets.size) }
    }

    init {
        val savedFile = file
        if (savedFile != null && savedFile.exists()) synchronized(this) {
            val saved = runCatching {
                val array = JSONArray(savedFile.readText())
                List(array.length()) { i ->
                    with(array.getJSONObject(i)) {
                        ExposedPort(getString("id"), getString("chatId"), getInt("guestPort"), getInt("localPort"),
                            getString("title"), getString("token"), getLong("expiresAt"), getString("guestBootId"))
                    }
                }
            }.getOrDefault(emptyList())
            saved.filter { it.expiresAt > now() }.forEach { register(it) }
            if (saved.isEmpty() || saved.size != previews.size) persist()
        }
    }

    private fun persist() {
        val target = file ?: return
        if (previews.isEmpty()) {
            Files.deleteIfExists(target.toPath())
            return
        }
        val data = JSONArray(previews.values.map { p ->
            with(p.info) {
                JSONObject().put("id", id).put("chatId", chatId).put("guestPort", guestPort).put("localPort", localPort)
                    .put("token", token).put("title", title).put("expiresAt", expiresAt).put("guestBootId", guestBootId)
            }
        })
        val tmp = File.createTempFile("previews", ".tmp", target.parentFile)
        try {
            Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-------"))
            tmp.outputStream().use { it.write(data.toString().toByteArray()); it.fd.sync() }
            check(tmp.renameTo(target)) { "Could not save previews" }
        } finally {
            tmp.delete()
        }
    }

    private fun register(info: ExposedPort): Preview {
        val p = Preview(info)
        previews[info.id] = p
        p.expiry = timer.scheduleWithFixedDelay({ synchronized(this) { live(p) } }, 1, 1, TimeUnit.SECONDS)
        return p
    }

    private fun listen(p: Preview) {
        fun bind(port: Int) = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
        val server = try { bind(p.info.localPort) } catch (_: BindException) { bind(0) }
        p.listener = server
        p.info = p.info.copy(localPort = server.localPort)
        thread(isDaemon = true, name = "preview-listen") { accept(p, server) }
    }

    @Synchronized
    internal fun hasRegistrations() = previews.isNotEmpty()

    /** Only a confirmed stopped guest or changed boot invalidates a saved link. */
    @Synchronized
    internal fun restore(bootId: String?) {
        for (p in previews.values.toList()) {
            if (!live(p)) continue
            if (p.info.guestBootId != bootId) close(p.info.id)
            else if (p.listener == null) {
                val savedPort = p.info.localPort
                listen(p)
                if (savedPort != p.info.localPort) persist()
            }
        }
        publish()
    }

    @Synchronized
    fun expose(chatId: String, guestPort: Int, title: String = "", expiresInSeconds: Int = 3600,
               guestBootId: String): ExposedPort {
        require(guestPort in 1..65535) { "Expected a port from 1 to 65535" }
        require(guestBootId.isNotBlank())
        restore(guestBootId)
        val end = now() + expiresInSeconds.coerceIn(60, 14_400) * 1000L
        val p = previews.values.find { it.info.chatId == chatId && it.info.guestPort == guestPort } ?: run {
            check(previews.size < 8) { "Stop a live preview first (maximum 8)" }
            val id = generateSequence { "p" + hex(4) }.first { it !in previews }
            register(ExposedPort(id, chatId, guestPort, 0, title, hex(16), end, guestBootId))
        }
        p.info = p.info.copy(title = title, expiresAt = end)
        try {
            if (p.listener == null) listen(p)
            persist()
        } catch (e: Exception) {
            close(p.info.id)
            throw e
        }
        publish()
        return p.info.copy(activeConnections = p.sockets.size)
    }

    private fun live(p: Preview): Boolean {
        if (previews[p.info.id] !== p) return false
        if (now() < p.info.expiresAt) return true
        close(p.info.id)
        return false
    }

    @Synchronized
    fun close(id: String, chatId: String? = null): Boolean {
        val p = previews[id] ?: return false
        if (chatId != null && p.info.chatId != chatId) return false
        previews.remove(id)
        p.expiry.cancel(false)
        publish()
        runCatching { p.listener?.close() }
        p.sockets.forEach { (client, guest) ->
            runCatching { client.close() }
            runCatching { guest?.close() }
        }
        p.sockets.clear()
        persist()
        return true
    }

    @Synchronized
    fun closeForChat(chatId: String) {
        previews.values.filter { it.info.chatId == chatId }.forEach { close(it.info.id) }
    }

    @Synchronized
    fun closeAll() = previews.keys.toList().forEach { close(it) }

    private fun accept(p: Preview, server: ServerSocket) {
        try {
            while (true) {
                val client = server.accept()
                synchronized(this) {
                    if (!live(p) || previews.values.sumOf { it.sockets.size } >= 64 || p.sockets.size >= 32) client.close()
                    else {
                        p.sockets[client] = null
                        publish()
                        thread(isDaemon = true, name = "preview-request") {
                            try {
                                serve(p, client)
                            } catch (_: IOException) {
                                // Interrupted stream or revoked capability.
                            } catch (_: IllegalArgumentException) {
                                // Malformed request.
                            } finally {
                                finish(p, client)
                            }
                        }
                    }
                }
            }
        } catch (_: IOException) {
            synchronized(this) { if (live(p)) close(p.info.id) }
        }
    }

    @Synchronized
    private fun finish(p: Preview, client: Socket) {
        runCatching { client.close() }
        runCatching { p.sockets.remove(client)?.close() }
        publish()
    }

    private fun serve(p: Preview, client: Socket) {
        client.soTimeout = 15_000
        val input = client.getInputStream().buffered()
        val output = client.getOutputStream()
        fun respond(status: String, headers: String = "") {
            output.http("HTTP/1.1 $status\r\n${headers}Cache-Control: no-store\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
        }
        val lines = input.head()
        if (lines.isEmpty()) return
        val request = lines.first().split(' ')
        require(request.size == 3 && request[1].startsWith('/') && request[2] in listOf("HTTP/1.0", "HTTP/1.1"))
        val target = request[1]
        val info = synchronized(this) { if (!live(p)) return else p.info }
        val cookie = "__helm_p_${info.id}"
        if (target.startsWith("/_helm_auth/")) {
            if (request[0] != "GET" || !p.matches(target.substringBefore('?').removePrefix("/_helm_auth/")))
                return respond("403 Forbidden")
            val next = target.substringAfter('?', "").split('&').find { it.startsWith("next=") }
                ?.let { runCatching { URLDecoder.decode(it.drop(5), "UTF-8") }.getOrNull() }
                ?.takeIf { it.startsWith('/') && !it.startsWith("//") && '\\' !in it && it.all { c -> c in '!'..'~' } } ?: "/"
            // SameSite=Lax is required so Chrome sends the auth cookie on the 302 redirect from an Android ACTION_VIEW intent,
            // while still blocking cross-site POST/subresource requests (and foreign Origins are rejected below).
            return respond("302 Found", "Location: $next\r\nSet-Cookie: $cookie=${info.token}; Path=/; HttpOnly; SameSite=Lax\r\nReferrer-Policy: no-referrer\r\n")
        }

        var authorized = false
        var websocket = false
        var foreign = false
        var length: Long? = null
        var chunked = false
        val headers = mutableListOf("Host: 127.0.0.1:${info.guestPort}")
        for (line in lines.drop(1)) {
            val name = line.substringBefore(':')
            require(':' in line && name.matches(HEADER_NAME))
            val value = line.substringAfter(':').trim()
            when (name.lowercase()) {
                "host", "connection", "proxy-connection" -> continue
                "cookie" -> {
                    val keep = value.split(';').map { it.trim() }.filter {
                        if (it.startsWith("$cookie=") && p.matches(it.substringAfter('='))) authorized = true
                        !it.startsWith("__helm_p_")
                    }
                    if (keep.isNotEmpty()) headers += "Cookie: " + keep.joinToString("; ")
                    continue
                }
                "authorization" -> if (value.startsWith("Bearer ", true) && p.matches(value.drop(7))) {
                    authorized = true
                    continue
                }
                "origin" -> if (value !in listOf("http://127.0.0.1:${info.localPort}", "http://localhost:${info.localPort}")) foreign = true
                "upgrade" -> {
                    require(value.equals("websocket", true))
                    websocket = true
                }
                "content-length" -> {
                    require(length == null && value.all { it in '0'..'9' })
                    length = value.toLong()
                }
                "transfer-encoding" -> {
                    require(!chunked && value.equals("chunked", true))
                    chunked = true
                }
                "referer" -> if ("/_helm_auth/" in value) continue
            }
            headers += line
        }
        if (!authorized || foreign) return respond("403 Forbidden")
        require(!(chunked && length != null))
        require(!websocket || (!chunked && (length ?: 0) == 0L))
        // One authenticated HTTP exchange per connection. Only a successful
        // WebSocket handshake may switch to unrestricted duplex forwarding.
        headers += if (websocket) "Connection: Upgrade" else "Connection: close"
        val guest = try { dial(info.guestPort) } catch (_: IOException) { null }
            ?: return respond("502 Bad Gateway")
        synchronized(this) {
            if (!live(p)) return guest.close()
            p.sockets[client] = guest
        }
        client.soTimeout = 0
        guest.output.http((listOf(lines.first()) + headers).joinToString("\r\n", postfix = "\r\n\r\n"))
        val response = guest.input.buffered()
        if (websocket) {
            val reply = response.head()
            if (reply.isEmpty()) return
            output.http(reply.joinToString("\r\n", postfix = "\r\n\r\n"))
            if (reply.first().substringAfter(' ').substringBefore(' ') != "101") {
                response.copyTo(output)
                return
            }
        }
        thread(isDaemon = true, name = "preview-upload") {
            try {
                if (websocket) input.copyTo(guest.output, 65536)
                else {
                    if (chunked) input.chunksTo(guest.output)
                    else if (length != null && length > 0) input.exactly(guest.output, length)
                    // Notice a browser abandoning an otherwise silent event stream.
                    input.read()
                }
            } catch (_: Exception) {
                // The other direction may have already finished.
            } finally {
                finish(p, client)
            }
        }
        response.copyTo(output, 65536)
    }
}

private val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9a-zA-Z-]+")
private fun OutputStream.http(text: String) = write(text.toByteArray(Charsets.ISO_8859_1))

private fun InputStream.line(limit: Int): String = buildString {
    while (length + 2 <= limit) {
        val c = read()
        if (c == 13) {
            require(read() == 10)
            return@buildString
        }
        require(c == 9 || c in 32..255)
        append(c.toChar())
    }
    throw IOException("Header too large")
}

private fun InputStream.head(): List<String> = buildList {
    var left = 65536
    while (true) {
        val line = line(left)
        if (line.isEmpty()) break
        add(line)
        left -= line.length + 2
    }
}

private fun InputStream.exactly(out: OutputStream, size: Long, buffer: ByteArray = ByteArray(65536)) {
    var left = size
    while (left > 0) {
        val count = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
        if (count < 0) throw IOException("Incomplete body")
        out.write(buffer, 0, count)
        left -= count
    }
}

private fun InputStream.chunksTo(out: OutputStream) {
    val buffer = ByteArray(65536)
    while (true) {
        val size = line(8192).substringBefore(';').toLong(16)
        require(size >= 0)
        out.http("${size.toString(16)}\r\n")
        if (size == 0L) {
            head() // Discard trailers, which could reintroduce credentials.
            out.http("\r\n")
            return
        }
        exactly(out, size, buffer)
        require(line(2).isEmpty())
        out.http("\r\n")
    }
}
