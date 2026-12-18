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
}
