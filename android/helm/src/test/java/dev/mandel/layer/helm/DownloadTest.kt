package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.Publish
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DownloadTest {
    private val dir = Files.createTempDirectory("binary").toFile()
    private val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, -1, -128, 22)
    private val args = JSONObject().put("url", "https://example.test/file").put("saveTo", "test.png")
    private val file = File(dir, "test.png")
    private var published = false
    private fun publish(path: String, stage: File, overwrite: Boolean) {
        published = true
        assertEquals(Publish.LOCAL + file.name, path)
        stage.inputStream().use { Publish.stage(file.toPath(), it, stage.length(), overwrite) }
    }

    private open inner class Response(url: URL, val code: Int = 200, val data: ByteArray = png,
        val mime: String = "image/png", val next: String? = null, val length: Int? = null) : HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getContentType() = mime
        override fun getHeaderField(key: String?) = when (key) {
            "Location" -> next
            "Content-Length" -> length?.toString()
            "Content-Type" -> mime
            else -> null
        }
        override fun getInputStream() = ByteArrayInputStream(data)
    }
    @After fun done() { dir.deleteRecursively() }

    @Test fun loopbackChunkedHttpBodyIsNeverDecodedAsText() = runBlocking {
        val body = png + ByteArray(90_000) { it.toByte() }
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { fixture ->
            fixture.soTimeout = 5000
            val response = launch(Dispatchers.IO) {
                fixture.accept().use { client ->
                    client.soTimeout = 5000
                    val reader = client.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    val output = client.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray())
                    for (chunk in listOf(body.copyOfRange(0, 4), body.copyOfRange(4, body.size))) {
                        output.write("${chunk.size.toString(16)}\r\n".toByteArray())
                        output.write(chunk)
                        output.write("\r\n".toByteArray())
                    }
                    output.write("0\r\n\r\n".toByteArray())
                }
            }
            // Only the injected transport uses loopback. URL validation still requires https.
            val download = Download(dir) { URL("http://127.0.0.1:${fixture.localPort}${it.path}").openConnection() as HttpURLConnection }
            val result = JSONObject(download.save(args, ::publish))
            assertEquals(body.size, result.getInt("bytes"))
            assertArrayEquals(body, file.readBytes())
            response.join()
        }
    }

    @Test fun streamingBinaryAndRedirectsDropSecretsPermanently() = runBlocking {
        val seen = mutableListOf<Response>()
        val download = Download(dir) { u ->
            val next = listOf("/other", "https://cdn.test/file", "https://example.test/back").getOrNull(seen.size)
            Response(u, if (next == null) 200 else 302, next = next).also { seen += it }
        }
        args.put("headers", JSONObject().put("Authorization", "token").put("Cookie", "secret")).put("expectedType", "image/*")
        val result = JSONObject(download.save(args, ::publish))
        assertEquals(200, result.getInt("status"))
        assertEquals("image/png", result.getString("contentType"))
        assertEquals(png.size, result.getInt("bytes"))
        assertEquals(Publish.LOCAL + "test.png", result.getString("path"))
        assertArrayEquals(png, file.readBytes())
        assertEquals(listOf("token", "token", null, null), seen.map { it.getRequestProperty("Authorization") })
        assertNull(seen.last().getRequestProperty("Cookie"))
        assertEquals(listOf(file), dir.listFiles()!!.toList())
    }

    @Test fun failuresAreNeverPublished() = runBlocking {
        suspend fun reject(options: JSONObject = args, fixture: (URL) -> Response) {
            assertTrue(runCatching { Download(dir, fixture).save(options, ::publish) }.isFailure)
            assertFalse(published)
            assertTrue(dir.list()!!.isEmpty())
        }
        reject { Response(it, 403) }
        reject { Response(it, 206) }
        reject { Response(it, 302, next = "http://example.test/") }
        reject { Response(it, 302, next = "/again") }
        reject { Response(it, data = "<html>Sign in".toByteArray()) }
        reject { Response(it, mime = "text/html") }
        reject { Response(it, length = png.size + 1) }
        fun options(key: String, value: Any) = JSONObject(args.toString()).put(key, value)
        reject(options("expectedType", "image/jpeg")) { Response(it) }
        reject(options("maxBytes", 10)) { Response(it) }
        reject(options("maxBytes", Publish.MAX + 1)) { Response(it) }
        reject(options("method", "POST")) { Response(it) }
        reject(options("body", "text")) { Response(it) }
    }

    @Test fun cancellationDisconnectsAnInFlightReadAndRemovesStaging() = runBlocking {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val d = Download(dir) { url ->
            object : Response(url) {
                override fun disconnect() { closed.countDown() }
                override fun getInputStream() = object : ByteArrayInputStream(png) {
                    override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                        reading.countDown()
                        closed.await(5, TimeUnit.SECONDS)
                        return super.read(bytes, off, len)
                    }
                }
            }
        }
        val job = launch(Dispatchers.IO) { d.save(args, ::publish) }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertEquals(0L, closed.count)
        assertFalse(published)
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun narrowPathsAndAtomicPublication() {
        for (bad in listOf("", "..", "bin", "bin/helm", ".hidden", "/sdcard/Download/../a", "/sdcard/Download/sub/a",
                "/data/local/tmp/helm/bin/a", "a\n", "a\u0000b", "/sdcard/DCIM/photo.png", "a\\b")) {
            assertTrue(bad, runCatching { Publish.path(bad) }.isFailure)
        }
        assertEquals("/sdcard/Download/May 1.pdf", Publish.path("/sdcard/Download/May 1.pdf"))
        file.writeText("original")
        fun stage(replace: Boolean, bytes: Long = png.size.toLong()) = Publish.stage(file.toPath(), png.inputStream(), bytes, replace)
        assertTrue(runCatching { stage(false) }.isFailure)
        assertTrue(runCatching { stage(true, 6) }.isFailure)
        assertTrue(runCatching { stage(true, 99) }.isFailure)
        assertEquals("original", file.readText())
        stage(true)
        assertArrayEquals(png, file.readBytes())
        file.delete()
        Files.createSymbolicLink(file.toPath(), dir.resolve("other").toPath())
        assertTrue(runCatching { stage(true) }.isFailure)
        assertTrue(runCatching { stage(false) }.isFailure)
        assertEquals(listOf(file), dir.listFiles()!!.toList())
    }
}
