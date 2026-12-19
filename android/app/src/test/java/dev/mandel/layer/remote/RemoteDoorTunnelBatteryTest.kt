package dev.mandel.layer.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class RemoteDoorTunnelBatteryTest {

    @Test
    fun defaultIdleReadTimeoutIsInfiniteZeroWakeupBlock() {
        assertEquals(0, RemoteDoorTunnel.IDLE_READ_TIMEOUT_MS)
    }

    @Test
    fun singleSidedServerPingRepliesPongAndPiggybacksHelperDeathAutoClose() {
        val helperAlive = AtomicBoolean(true)
        val helperDeadCalled = CountDownLatch(1)
        val doorOpen = AtomicBoolean(true)
        val receivedPongs = AtomicInteger(0)
        val unsolicitedClientPing = AtomicBoolean(false)

        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverDone = CountDownLatch(1)
        val serverThread = thread(name = "fake-relay") {
            try {
                server.soTimeout = 5_000
                server.accept().use { sock ->
                    sock.soTimeout = 3_000
                    val bin = BufferedInputStream(sock.getInputStream())
                    // Consume HTTP upgrade request headers
                    val reqBuf = StringBuilder()
                    while (!reqBuf.endsWith("\r\n\r\n")) {
                        val b = bin.read()
                        if (b < 0) return@thread
                        reqBuf.append(b.toChar())
                    }
                    val out = sock.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: ${DoorFrame.UPGRADE_PROTOCOL}\r\n" +
                                "Connection: Upgrade\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII),
                    )
                    out.flush()

                    val din = DataInputStream(bin)
                    val hello = DoorFrame.read(din)
                    assertEquals(DoorFrame.TYPE_HELLO, hello.type)

                    // Confirm phone sends ZERO unsolicited client-initiated PINGs while idle.
                    sock.soTimeout = 150
                    try {
                        val unexpected = DoorFrame.read(din)
                        if (unexpected.type == DoorFrame.TYPE_PING) {
                            unsolicitedClientPing.set(true)
                        }
                    } catch (_: SocketTimeoutException) {
                        // Expected: phone stays silent until server sends PING!
                    }
                    sock.soTimeout = 3_000

                    // 1. Server sends PING while helper is alive -> phone replies PONG.
                    DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_PING, 0, byteArrayOf(42)))
                    val pong1 = DoorFrame.read(din)
                    assertEquals(DoorFrame.TYPE_PONG, pong1.type)
                    assertEquals(42.toByte(), pong1.payload.single())
                    receivedPongs.incrementAndGet()

                    // 2. Helper dies -> next server PING triggers onHelperDead() & closes tunnel immediately (no PONG).
                    helperAlive.set(false)
                    DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_PING, 0, byteArrayOf(43)))
                    val eofOnDeadHelper = runCatching { DoorFrame.read(din) }.isFailure
                    assertTrue("tunnel should close without PONG when helper is dead", eofOnDeadHelper)
                }
            } finally {
                serverDone.countDown()
                runCatching { server.close() }
            }
        }

        val tunnel = RemoteDoorTunnel(
            peerUrls = listOf("http://127.0.0.1:${server.localPort}"),
            deviceId = "dev-test",
            signRequest = { _, _, _ -> "sig" },
            helperEndpoint = { 12345 to "tok" },
            checkHelperAlive = { helperAlive.get() },
            expiresAtMs = { 0L },
            isDoorStillOpen = { doorOpen.get() },
            onTunnelStatus = {},
            onActivity = { _, _ -> },
            onHelperDead = {
                doorOpen.set(false)
                helperDeadCalled.countDown()
            },
            idleReadTimeoutMs = 5_000,
        )

        val clientThread = thread(name = "test-tunnel") { tunnel.runLoop() }
        assertTrue("onHelperDead should fire on piggybacked PING check", helperDeadCalled.await(5, TimeUnit.SECONDS))
        assertTrue("server thread should finish cleanly", serverDone.await(5, TimeUnit.SECONDS))
        tunnel.stop()
        clientThread.join(3_000)
        serverThread.join(3_000)

        assertFalse("client must not send unsolicited PINGs", unsolicitedClientPing.get())
        assertEquals(1, receivedPongs.get())
    }

    @Test
    fun waitOrWakeWakesImmediatelyOnStopWithoutPollingSpin() {
        // Point at a closed port so runLoop enters reconnect backoff immediately.
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val inBackoff = CountDownLatch(1)
        val tunnel = RemoteDoorTunnel(
            peerUrls = listOf("http://127.0.0.1:$closedPort"),
            deviceId = "dev-test",
            signRequest = { _, _, _ -> "sig" },
            helperEndpoint = { 12345 to "tok" },
            checkHelperAlive = { true },
            expiresAtMs = { 0L },
            isDoorStillOpen = { true },
            onTunnelStatus = { status ->
                if (status is TunnelStatus.Reconnecting) inBackoff.countDown()
            },
            onActivity = { _, _ -> },
        )

        val t = thread(name = "test-backoff") { tunnel.runLoop() }
        assertTrue("should enter Reconnecting backoff", inBackoff.await(5, TimeUnit.SECONDS))
        val startMs = System.currentTimeMillis()
        tunnel.stop()
        t.join(2_000)
        val elapsedMs = System.currentTimeMillis() - startMs
        assertFalse("tunnel thread should have exited", t.isAlive)
        assertTrue("stop() should wake waitOrWake immediately (was ${elapsedMs}ms)", elapsedMs < 500L)
    }
}
