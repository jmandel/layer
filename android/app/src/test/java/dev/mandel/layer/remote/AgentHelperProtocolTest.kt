package dev.mandel.layer.remote

import dev.mandel.layer.helper.AgentHelperMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class AgentHelperProtocolTest {
    private val token = "0123456789abcdef0123456789abcdef0123456789abcdef" // 192-bit hex
    private lateinit var helper: AgentHelperMain
    private lateinit var serverThread: Thread
    private var port: Int = 0

    @Before
    fun setUp() {
        helper = AgentHelperMain(0, token, false)
        port = helper.localPort
        serverThread = Thread({ helper.serve() }, "test-helper")
        serverThread.isDaemon = true
        serverThread.start()
    }

    @After
    fun tearDown() {
        helper.close()
        serverThread.join(1_000)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsShortBearerToken() {
        AgentHelperMain(0, "too-short", false)
    }

    @Test
    fun rejectsWrongBearerToken() {
        val wrong = "ffffffffffffffffffffffffffffffffffffffffffffffff"
        var closed = false
        try {
            HelperBootstrap.openAuthenticatedSocket(port, wrong, connectTimeoutMs = 1_000, readTimeoutMs = 1_000).use { s ->
                DoorFrame.write(s.getOutputStream(), DoorFrame(DoorFrame.TYPE_REQ_OPEN, 1, """{"op":"ping"}""".toByteArray()))
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                DoorFrame.read(inp)
            }
        } catch (_: Exception) {
            closed = true
        }
        assertTrue("helper must immediately close socket on wrong token", closed)
    }

    @Test
    fun pingReturnsVersionAndPort() {
        val pong = HelperBootstrap.pingAt(port, token)
        assertNotNull(pong)
        assertEquals(port, pong!!.first)
        assertEquals(AgentHelperMain.VERSION, pong.second)
        assertEquals(HelperBootstrap.HELPER_VERSION, pong.second)
    }

    @Test
    fun execStreamsStdoutStderrStdinAndExitCode() {
        HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
            val out = s.getOutputStream()
            val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            val req = JSONObject()
                .put("op", "exec")
                .put("command", "cat; echo err-line >&2; exit 7")
                .toString()
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 3, req.toByteArray(StandardCharsets.UTF_8)))
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN, 3, "hello-stdin\n".toByteArray(StandardCharsets.UTF_8)))
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN_EOF, 3))

            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            var exit = -1
            while (true) {
                val f = DoorFrame.read(inp)
                assertEquals(3, f.streamId)
                when (f.type) {
                    DoorFrame.TYPE_STDOUT -> stdout.write(f.payload)
                    DoorFrame.TYPE_STDERR -> stderr.write(f.payload)
                    DoorFrame.TYPE_CLOSE -> {
                        exit = JSONObject(String(f.payload, StandardCharsets.UTF_8)).getInt("exit")
                        break
                    }
                }
            }
            assertEquals("hello-stdin\n", stdout.toString(StandardCharsets.UTF_8.name()))
            assertEquals("err-line\n", stderr.toString(StandardCharsets.UTF_8.name()))
            assertEquals(7, exit)
        }
    }

    @Test
    fun execCancelTerminatesSubprocessPromptly() {
        val start = System.currentTimeMillis()
        HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
            val out = s.getOutputStream()
            val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            val req = JSONObject().put("op", "exec").put("command", "sleep 30").toString()
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 5, req.toByteArray(StandardCharsets.UTF_8)))
            Thread.sleep(100)
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_CANCEL, 5))
            while (true) {
                val f = DoorFrame.read(inp)
                if (f.type == DoorFrame.TYPE_CLOSE) break
            }
        }
        val elapsed = System.currentTimeMillis() - start
        assertTrue("expected cancel to finish promptly, took ${elapsed}ms", elapsed < 4_000)
    }

    @Test
    fun pushAndPullRoundTripLargeBinaryFile() {
        val tmpDir = Files.createTempDirectory("helper-push-pull").toFile()
        try {
            val target = File(tmpDir, "nested/blob.bin")
            val payload = ByteArray(150_000) { (it * 31 + 7).toByte() }

            // Push in chunks.
            HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
                val out = s.getOutputStream()
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                val req = JSONObject()
                    .put("op", "push")
                    .put("path", target.absolutePath)
                    .put("mode", 0x1a4) // 0644
                    .toString()
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 9, req.toByteArray(StandardCharsets.UTF_8)))
                var off = 0
                while (off < payload.size) {
                    val n = minOf(32_768, payload.size - off)
                    DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN, 9, payload.copyOfRange(off, off + n)))
                    off += n
                }
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN_EOF, 9))
                val close = DoorFrame.read(inp)
                assertEquals(DoorFrame.TYPE_CLOSE, close.type)
                assertEquals(0, JSONObject(String(close.payload, StandardCharsets.UTF_8)).getInt("exit"))
            }

            // Pull back and compare byte-for-byte.
            HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
                val out = s.getOutputStream()
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                val req = JSONObject().put("op", "pull").put("path", target.absolutePath).toString()
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 10, req.toByteArray(StandardCharsets.UTF_8)))
                val got = ByteArrayOutputStream()
                var exit = -1
                while (true) {
                    val f = DoorFrame.read(inp)
                    if (f.type == DoorFrame.TYPE_STDOUT) got.write(f.payload)
                    else if (f.type == DoorFrame.TYPE_CLOSE) {
                        exit = JSONObject(String(f.payload, StandardCharsets.UTF_8)).getInt("exit")
                        break
                    }
                }
                assertEquals(0, exit)
                assertArrayEquals(payload, got.toByteArray())
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun installRejectsInvalidFlags() {
        HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
            val out = s.getOutputStream()
            val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            val req = """{"op":"install","size":100,"args":["-r","; id"]}"""
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 11, req.toByteArray(StandardCharsets.UTF_8)))
            val close = DoorFrame.read(inp)
            assertEquals(DoorFrame.TYPE_CLOSE, close.type)
            val obj = JSONObject(String(close.payload, StandardCharsets.UTF_8))
            assertEquals(1, obj.getInt("exit"))
            assertTrue(obj.optString("error").contains("invalid install flag"))
        }
    }

    @Test
    fun readAndDeleteTokenFileReadsAndImmediatelyUnlinks() {
        val tmp = Files.createTempFile("helper-tok-", ".tok").toFile()
        tmp.writeText("$token\n", StandardCharsets.UTF_8)
        assertTrue(tmp.exists())
        val got = AgentHelperMain.readAndDeleteTokenFile(tmp)
        assertEquals(token, got)
        assertTrue("token file must be unlinked immediately after reading", !tmp.exists())
    }

    @Test
    fun forwardTcpStreamsBidirectionallyWithHalfClose() {
        val echoServer = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val echoPort = echoServer.localPort
        val echoThread = Thread({
            try {
                echoServer.accept().use { s ->
                    val data = s.getInputStream().readBytes()
                    s.getOutputStream().write("echo:".toByteArray(StandardCharsets.UTF_8))
                    s.getOutputStream().write(data)
                    s.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }, "test-tcp-echo")
        echoThread.isDaemon = true
        echoThread.start()

        try {
            HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
                val out = s.getOutputStream()
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                val req = JSONObject()
                    .put("op", "forward")
                    .put("target", "tcp:$echoPort")
                    .toString()
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 20, req.toByteArray(StandardCharsets.UTF_8)))

                // First frame is empty STDOUT signaling connect success.
                val ready = DoorFrame.read(inp)
                assertEquals(DoorFrame.TYPE_STDOUT, ready.type)
                assertEquals(0, ready.payload.size)

                val payload = byteArrayOf(0x00, 0x01, 0x7f, 0xff.toByte(), 'A'.code.toByte())
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN, 20, payload))
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN_EOF, 20))

                val got = ByteArrayOutputStream()
                var exit = -1
                while (true) {
                    val f = DoorFrame.read(inp)
                    if (f.type == DoorFrame.TYPE_STDOUT) got.write(f.payload)
                    else if (f.type == DoorFrame.TYPE_CLOSE) {
                        exit = JSONObject(String(f.payload, StandardCharsets.UTF_8)).getInt("exit")
                        break
                    }
                }
                assertEquals(0, exit)
                assertArrayEquals("echo:".toByteArray(StandardCharsets.UTF_8) + payload, got.toByteArray())
            }
        } finally {
            echoServer.close()
            echoThread.join(1_000)
        }
    }

    @Test
    fun forwardRejectsInvalidTargetsAndUnreachablePort() {
        val badTargets = listOf(
            "tcp:0",
            "tcp:70000",
            "tcp:1.2.3.4:80",
            "tcp:+80",
            "localfilesystem:/tmp/foo",
            "localabstract:",
        )
        for ((idx, target) in badTargets.withIndex()) {
            HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
                val out = s.getOutputStream()
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                val req = JSONObject().put("op", "forward").put("target", target).toString()
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 30 + idx, req.toByteArray(StandardCharsets.UTF_8)))
                val close = DoorFrame.read(inp)
                assertEquals("expected CLOSE for bad target $target", DoorFrame.TYPE_CLOSE, close.type)
                assertEquals(1, JSONObject(String(close.payload, StandardCharsets.UTF_8)).getInt("exit"))
            }
        }

        // localabstract on desktop JVM fails gracefully without crashing helper.
        HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
            val out = s.getOutputStream()
            val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            val req = JSONObject().put("op", "forward").put("target", "localabstract:scrcpy").toString()
            DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 50, req.toByteArray(StandardCharsets.UTF_8)))
            val close = DoorFrame.read(inp)
            assertEquals(DoorFrame.TYPE_CLOSE, close.type)
            val obj = JSONObject(String(close.payload, StandardCharsets.UTF_8))
            assertEquals(1, obj.getInt("exit"))
            assertTrue(obj.optString("error").contains("localabstract"))
        }
    }

    @Test
    fun execSurvivesClientDisconnectAfterStdinEof() {
        val marker = Files.createTempFile("helper-self-update-", ".ok").toFile()
        marker.delete()
        try {
            HelperBootstrap.openAuthenticatedSocket(port, token, readTimeoutMs = 5_000).use { s ->
                val out = s.getOutputStream()
                val req = JSONObject()
                    .put("op", "exec")
                    .put("command", "cat >/dev/null; sleep 0.3; echo done > ${marker.absolutePath}")
                    .toString()
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_REQ_OPEN, 60, req.toByteArray(StandardCharsets.UTF_8)))
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN, 60, "payload".toByteArray(StandardCharsets.UTF_8)))
                DoorFrame.write(out, DoorFrame(DoorFrame.TYPE_STDIN_EOF, 60))
                out.flush()
                // Drop client socket immediately (simulating Android restarting dev.mandel.layer mid-commit).
            }
            val deadline = System.currentTimeMillis() + 3_000L
            while (!marker.exists() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertTrue("process must finish after STDIN_EOF even if client disconnects", marker.exists())
            assertEquals("done", marker.readText().trim())
        } finally {
            marker.delete()
        }
    }
}
