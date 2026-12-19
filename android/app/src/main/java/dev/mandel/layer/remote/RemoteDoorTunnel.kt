package dev.mandel.layer.remote

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory

private const val TAG = "RemoteDoorTunnel"

/**
 * Outbound reverse-tunnel client: dials OUT from Layer on the phone to `woodear`'s
 * `/v1/agent-tunnel` endpoint (zero listening ports on phone), authenticates with
 * Ed25519 + ML-DSA-65 via `Layer.node().signRequest(...)`, upgrades to `layer-agent-door/1`,
 * and multiplexes incoming RPC streams to the local 127.0.0.1 uid 2000 helper.
 */
class RemoteDoorTunnel(
    private val peerUrls: List<String>,
    private val deviceId: String,
    private val signRequest: (method: String, target: String, whenMs: String) -> String,
    private val helperEndpoint: () -> Pair<Int, String>?, // (port, 192-bit token) or null
    private val checkHelperAlive: () -> Boolean = { helperEndpoint() != null },
    private val expiresAtMs: () -> Long,
    private val isDoorStillOpen: () -> Boolean,
    private val onTunnelStatus: (TunnelStatus) -> Unit,
    private val onActivity: (summary: String, activeCount: Int) -> Unit,
    private val onHelperDead: () -> Unit = {},
) {
    private val stopped = AtomicBoolean(false)
    private val wakeLock = Any()
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeStatusSender: ((Boolean?) -> Unit)? = null
    @Volatile private var networkBump = false
    private val workerPool = Executors.newCachedThreadPool()
    private val rng = SecureRandom()

    fun notifyNetworkChanged() {
        networkBump = true
        synchronized(wakeLock) { (wakeLock as Object).notifyAll() }
    }

    /** Immediately pushes updated helper_ready / expires_at_ms to woodear if a tunnel session is active. */
    fun notifyStatusChanged(helperReadyOverride: Boolean? = null) {
        val sender = activeStatusSender ?: return
        workerPool.execute {
            runCatching { sender(helperReadyOverride) }
        }
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            runCatching { activeSocket?.close() }
            synchronized(wakeLock) { (wakeLock as Object).notifyAll() }
            workerPool.shutdownNow()
        }
    }

    /** Blocking reconnect loop; call from a dedicated background thread inside RemoteDoorService. */
    fun runLoop() {
        var attempt = 0
        while (!stopped.get() && isDoorStillOpen()) {
            val exp = expiresAtMs()
            if (exp > 0L && System.currentTimeMillis() >= exp) break
            if (!checkHelperAlive()) {
                onHelperDead()
                break
            }

            attempt++
            var lastErr = "No reachable peer"
            var lastPeerLabel = peerLabel(peerUrls.firstOrNull().orEmpty())
            var connectedOnce = false

            for (rawUrl in peerUrls) {
                if (stopped.get() || !isDoorStillOpen()) break
                val label = peerLabel(rawUrl)
                lastPeerLabel = label
                onTunnelStatus(TunnelStatus.Connecting(label, attempt))
                try {
                    runSingleSession(rawUrl, label)
                    connectedOnce = true
                    attempt = 0 // reset backoff after a healthy session
                    lastErr = "Connection closed"
                    break
                } catch (e: Exception) {
                    if (stopped.get() || !isDoorStillOpen()) break
                    lastErr = e.message?.take(120) ?: e.javaClass.simpleName
                    Log.w(TAG, "tunnel to $rawUrl failed: $lastErr")
                }
            }

            if (stopped.get() || !isDoorStillOpen()) break
            val delayMs = if (connectedOnce) 1_000L else DoorStateMachine.reconnectBackoffMs(attempt.coerceAtLeast(1))
            val nextAt = System.currentTimeMillis() + delayMs
            onTunnelStatus(TunnelStatus.Reconnecting(lastPeerLabel, attempt.coerceAtLeast(1), nextAt, lastErr))
            waitOrWake(delayMs)
        }
        onTunnelStatus(TunnelStatus.Off)
    }

    private fun waitOrWake(delayMs: Long) {
        val deadline = System.currentTimeMillis() + delayMs
        synchronized(wakeLock) {
            while (!stopped.get() && isDoorStillOpen()) {
                if (networkBump) {
                    networkBump = false
                    return
                }
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0L) return
                try {
                    (wakeLock as Object).wait(rem.coerceAtMost(500L))
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun runSingleSession(baseUrl: String, label: String) {
        val uri = URI(baseUrl.trimEnd('/'))
        val scheme = uri.scheme?.lowercase() ?: "http"
        val host = uri.host ?: throw IOException("Bad peer URL: $baseUrl")
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80

        val sock = Socket()
        sock.connect(InetSocketAddress(host, port), 5_000)
        sock.tcpNoDelay = true
        sock.keepAlive = true
        val conn: Socket = if (scheme == "https") {
            (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(sock, host, port, true)
        } else {
            sock
        }
        activeSocket = conn

        try {
            conn.soTimeout = 10_000
            val nonceBytes = ByteArray(12)
            rng.nextBytes(nonceBytes)
            val nonce = nonceBytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val target = "/v1/agent-tunnel?nonce=$nonce"
            val whenMs = System.currentTimeMillis().toString()
            val sigB64 = signRequest("POST", target, whenMs)

            val hostHeader = if ((scheme == "http" && port == 80) || (scheme == "https" && port == 443)) host else "$host:$port"
            val req = buildString {
                append("POST ").append(target).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Connection: Upgrade\r\n")
                append("Upgrade: ").append(DoorFrame.UPGRADE_PROTOCOL).append("\r\n")
                append("X-Layer-Device: ").append(deviceId).append("\r\n")
                append("X-Layer-Time: ").append(whenMs).append("\r\n")
                append("X-Layer-Sig: ").append(sigB64).append("\r\n")
                append("Content-Length: 0\r\n\r\n")
            }
            val rawOut = conn.getOutputStream()
            rawOut.write(req.toByteArray(StandardCharsets.US_ASCII))
            rawOut.flush()

            val bin = BufferedInputStream(conn.getInputStream())
            val statusLine = readHttpUpgradeResponse(bin)
            if (!statusLine.contains(" 101 ")) {
                throw IOException("Server rejected tunnel: $statusLine")
            }

            conn.soTimeout = 60_000 // Server pings every 25s; 60s catches silent drops fast.
            val writeLock = Any()
            val sendFrame: (DoorFrame) -> Unit = { f ->
                synchronized(writeLock) {
                    DoorFrame.write(rawOut, f)
                }
            }

            val initialHelperReady = checkHelperAlive()
            if (!initialHelperReady) {
                onHelperDead()
                return
            }
            val initialExpiresAt = expiresAtMs()
            val helloJson = JSONObject()
                .put("version", DoorFrame.PROTOCOL_VERSION)
                .put("helper_ready", true)
                .put("expires_at_ms", initialExpiresAt)
                .toString()
            sendFrame(DoorFrame(DoorFrame.TYPE_HELLO, 0, helloJson.toByteArray(StandardCharsets.UTF_8)))
            onTunnelStatus(TunnelStatus.Connected(label, System.currentTimeMillis()))

            val statusLock = Any()
            var lastReportedExpiresAt = initialExpiresAt
            val sendStatusIfChanged: (Boolean?) -> Unit = { readyOverride ->
                val ready = readyOverride ?: checkHelperAlive()
                if (!ready) {
                    onHelperDead()
                    runCatching { conn.close() }
                } else {
                    val exp = expiresAtMs()
                    val changed: Boolean
                    synchronized(statusLock) {
                        changed = exp != lastReportedExpiresAt
                        if (changed) {
                            lastReportedExpiresAt = exp
                        }
                    }
                    if (changed) {
                        val statusJson = JSONObject()
                            .put("helper_ready", true)
                            .put("expires_at_ms", exp)
                            .toString()
                        sendFrame(DoorFrame(DoorFrame.TYPE_STATUS, 0, statusJson.toByteArray(StandardCharsets.UTF_8)))
                    }
                }
            }
            activeStatusSender = sendStatusIfChanged

            val activeStreams = ConcurrentHashMap<Int, LocalBridge>()
            val din = DataInputStream(bin)

            // Client-side heartbeat every 25s in case NAT drops silently; also verifies local helper liveness.
            val sessionDone = AtomicBoolean(false)
            workerPool.execute {
                while (!sessionDone.get() && !stopped.get() && isDoorStillOpen()) {
                    try {
                        Thread.sleep(25_000L)
                        if (sessionDone.get() || stopped.get()) break
                        if (!checkHelperAlive()) {
                            onHelperDead()
                            runCatching { conn.close() }
                            break
                        }
                        sendFrame(DoorFrame(DoorFrame.TYPE_PING, 0))
                        sendStatusIfChanged(true)
                    } catch (_: Exception) {
                        runCatching { conn.close() }
                        break
                    }
                }
            }

            try {
                while (!stopped.get() && isDoorStillOpen()) {
                    val exp = expiresAtMs()
                    if (exp > 0L && System.currentTimeMillis() >= exp) break

                    val f = DoorFrame.read(din)
                    when (f.type) {
                        DoorFrame.TYPE_PING -> sendFrame(DoorFrame(DoorFrame.TYPE_PONG, 0, f.payload))
                        DoorFrame.TYPE_PONG -> Unit
                        DoorFrame.TYPE_REQ_OPEN -> handleReqOpen(f, activeStreams, sendFrame)
                        DoorFrame.TYPE_STDIN -> activeStreams[f.streamId]?.sendToHelper(f)
                        DoorFrame.TYPE_STDIN_EOF -> activeStreams[f.streamId]?.sendToHelper(f)
                        DoorFrame.TYPE_CANCEL -> activeStreams.remove(f.streamId)?.cancel()
                    }
                }
            } finally {
                sessionDone.set(true)
                activeStatusSender = null
                for (b in activeStreams.values) b.cancel()
                activeStreams.clear()
                onActivity("", 0)
            }
        } finally {
            activeSocket = null
            runCatching { conn.close() }
        }
    }

    private fun handleReqOpen(
        openFrame: DoorFrame,
        activeStreams: ConcurrentHashMap<Int, LocalBridge>,
        sendTunnelFrame: (DoorFrame) -> Unit,
    ) {
        val streamId = openFrame.streamId
        val sendCloseErr: (String) -> Unit = { msg ->
            val payload = JSONObject().put("exit", 1).put("error", msg).toString().toByteArray(StandardCharsets.UTF_8)
            runCatching { sendTunnelFrame(DoorFrame(DoorFrame.TYPE_CLOSE, streamId, payload)) }
        }

        if (!isDoorStillOpen()) {
            sendCloseErr("remote agent door is closed")
            return
        }
        val ep = helperEndpoint()
        if (ep == null) {
            sendCloseErr("uid 2000 helper stopped; closing remote access")
            onHelperDead()
            stop()
            return
        }

        val summary = parseSummary(openFrame.payload)
        val helperSock = try {
            HelperBootstrap.openAuthenticatedSocket(ep.first, ep.second, connectTimeoutMs = 1_500, readTimeoutMs = 0)
        } catch (e: IOException) {
            sendCloseErr("local helper unreachable: ${e.message}")
            workerPool.execute {
                if (!stopped.get() && !checkHelperAlive()) {
                    onHelperDead()
                    stop()
                }
            }
            return
        }

        val bridge = LocalBridge(streamId, helperSock)
        activeStreams[streamId] = bridge
        onActivity(summary, activeStreams.size)

        try {
            bridge.sendToHelper(openFrame)
        } catch (e: IOException) {
            activeStreams.remove(streamId)
            bridge.cancel()
            onActivity(summary, activeStreams.size)
            sendCloseErr("helper write failed: ${e.message}")
            return
        }

        workerPool.execute {
            try {
                val hin = DataInputStream(BufferedInputStream(helperSock.getInputStream()))
                while (true) {
                    val reply = DoorFrame.read(hin)
                    val outFrame = DoorFrame(reply.type, streamId, reply.payload)
                    sendTunnelFrame(outFrame)
                    if (reply.type == DoorFrame.TYPE_CLOSE) break
                }
            } catch (e: Exception) {
                if (!bridge.cancelled.get()) {
                    sendCloseErr("helper stream error: ${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                activeStreams.remove(streamId)
                bridge.closeQuietly()
                onActivity("", activeStreams.size)
            }
        }
    }

    private class LocalBridge(
        val streamId: Int,
        private val sock: Socket,
    ) {
        private val writeLock = Any()
        private val out: OutputStream = sock.getOutputStream()
        val cancelled = AtomicBoolean(false)

        fun sendToHelper(frame: DoorFrame) {
            synchronized(writeLock) {
                DoorFrame.write(out, frame)
            }
        }

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                runCatching {
                    synchronized(writeLock) {
                        DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_CANCEL, streamId))
                    }
                }
                closeQuietly()
            }
        }

        fun closeQuietly() {
            runCatching { sock.close() }
        }
    }

    companion object {
        private fun readHttpUpgradeResponse(input: InputStream): String {
            val buf = ByteArrayOutputStream()
            var prev3 = 0
            var prev2 = 0
            var prev1 = 0
            var total = 0
            while (total < 16_384) {
                val b = input.read()
                if (b < 0) throw IOException("EOF reading HTTP upgrade response")
                buf.write(b)
                total++
                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                    break
                }
                prev3 = prev2
                prev2 = prev1
                prev1 = b
            }
            val text = buf.toString(StandardCharsets.US_ASCII.name())
            return text.lineSequence().firstOrNull().orEmpty().trim()
        }

        private fun peerLabel(url: String): String {
            return runCatching {
                val u = URI(url)
                u.host ?: url
            }.getOrDefault(url.ifBlank { "woodear" })
        }

        private fun parseSummary(payload: ByteArray): String {
            return runCatching {
                val o = JSONObject(String(payload, StandardCharsets.UTF_8))
                val op = o.optString("op", "exec")
                val cmd = o.optString("command", "").ifBlank { null }
                val path = o.optString("path", "").ifBlank { null }
                val target = o.optString("target", "").ifBlank { null }
                val size = o.optLong("size", 0L)
                val argvArr: JSONArray? = o.optJSONArray("argv")
                val argv = argvArr?.let { arr -> List(arr.length()) { arr.optString(it) } }
                DoorStateMachine.summarizeRequest(op, cmd, argv, path, size, target)
            }.getOrDefault("Command")
        }
    }
}
