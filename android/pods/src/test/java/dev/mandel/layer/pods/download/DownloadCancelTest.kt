package dev.mandel.layer.pods.download

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DownloadCancelTest {

    private class FakeCancellableCall(
        private val req: Request,
        private val responseCode: Int = 200,
        private val bodyFactory: (FakeCancellableCall) -> BufferedSource,
        private val contentLength: Long = 1024L * 1024L,
    ) : Call {
        private val cancelled = AtomicBoolean(false)
        private val executed = AtomicBoolean(false)
        val cancelInvoked = AtomicBoolean(false)

        override fun request(): Request = req
        override fun isExecuted(): Boolean = executed.get()
        override fun isCanceled(): Boolean = cancelled.get()
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = FakeCancellableCall(req, responseCode, bodyFactory, contentLength)
        override fun enqueue(responseCallback: Callback) = error("unused")

        override fun cancel() {
            cancelled.set(true)
            cancelInvoked.set(true)
        }

        override fun execute(): Response {
            executed.set(true)
            if (cancelled.get()) throw IOException("Canceled")
            val source = bodyFactory(this)
            val body = source.asResponseBody("audio/mpeg".toMediaType(), contentLength)
            return Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(responseCode)
                .message(if (responseCode == 200) "OK" else "Error")
                .body(body)
                .build()
        }
    }

    @Test
    fun cancelMidStreamAbortsOkHttpCallUnlinksPartAndReturnsCancelledNeverFailed() {
        val dir = Files.createTempDirectory("pods-dl-cancel-test").toFile()
        try {
            val part = File(dir, "f1_ep1.part")
            val target = File(dir, "f1_ep1.audio")
            val registry = DownloadCancelRegistry()
            val mediaId = "f1.ep1"

            val firstChunkRead = CountDownLatch(1)
            val chunkCount = AtomicInteger(0)
            var createdCall: FakeCancellableCall? = null

            val callFactory = Call.Factory { req ->
                val call = FakeCancellableCall(
                    req = req,
                    bodyFactory = { self ->
                        val chunk = ByteArray(16 * 1024) { 0x5A }
                        object : ForwardingSource(Buffer()) {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                if (self.isCanceled()) throw IOException("Canceled")
                                val idx = chunkCount.incrementAndGet()
                                if (idx == 1) {
                                    sink.write(chunk)
                                    firstChunkRead.countDown()
                                    return chunk.size.toLong()
                                }
                                // Simulate slow network until cancelled
                                val deadline = System.currentTimeMillis() + 3_000L
                                while (!self.isCanceled() && System.currentTimeMillis() < deadline) {
                                    Thread.sleep(5)
                                }
                                if (self.isCanceled()) throw IOException("Canceled")
                                return -1L
                            }
                        }.buffer()
                    },
                )
                createdCall = call
                call
            }

            var result: CancellableDownloadResult? = null
            val worker = Thread {
                result = executeCancellableDownload(
                    mediaId = mediaId,
                    request = Request.Builder().url("https://cdn.example.com/ep1.mp3").build(),
                    callFactory = callFactory,
                    part = part,
                    target = target,
                    expectedSizeBytes = 1024L * 1024L,
                    cancelRegistry = registry,
                )
            }
            worker.start()

            assertTrue("Should start streaming first chunk", firstChunkRead.await(2, TimeUnit.SECONDS))
            // User taps Cancel mid-download!
            registry.cancel(mediaId)

            worker.join(2_000L)
            assertFalse("Download thread must terminate immediately on cancel", worker.isAlive)
            assertTrue("OkHttp Call.cancel() must be invoked", createdCall!!.cancelInvoked.get())
            assertEquals(CancellableDownloadResult.Cancelled, result)
            assertFalse(".part temp file must be unlinked on cancel", part.exists())
            assertFalse("Target audio file must not exist on cancel", target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun preCancelledQueuedItemNeverIssuesHttpAndReEnqueueWorksAfterClear() {
        val dir = Files.createTempDirectory("pods-dl-precancel-test").toFile()
        try {
            val part = File(dir, "f1_ep2.part")
            val target = File(dir, "f1_ep2.audio")
            val registry = DownloadCancelRegistry()
            val mediaId = "f1.ep2"
            val httpCalls = AtomicInteger(0)

            val callFactory = Call.Factory { req ->
                httpCalls.incrementAndGet()
                val payload = "hello-podcast-audio".toByteArray()
                FakeCancellableCall(
                    req = req,
                    contentLength = payload.size.toLong(),
                    bodyFactory = { Buffer().write(payload) },
                )
            }

            // Cancelled while QUEUED -> never opens HTTP!
            registry.cancel(mediaId)
            val cancelledResult = executeCancellableDownload(
                mediaId = mediaId,
                request = Request.Builder().url("https://cdn.example.com/ep2.mp3").build(),
                callFactory = callFactory,
                part = part,
                target = target,
                expectedSizeBytes = 0L,
                cancelRegistry = registry,
            )
            assertEquals(CancellableDownloadResult.Cancelled, cancelledResult)
            assertEquals(0, httpCalls.get())
            assertFalse(target.exists())

            // Re-enqueuing clears cancellation and downloads cleanly!
            registry.clearCancelled(mediaId)
            val okResult = executeCancellableDownload(
                mediaId = mediaId,
                request = Request.Builder().url("https://cdn.example.com/ep2.mp3").build(),
                callFactory = callFactory,
                part = part,
                target = target,
                expectedSizeBytes = 0L,
                cancelRegistry = registry,
            )
            assertTrue(okResult is CancellableDownloadResult.Completed)
            assertEquals(1, httpCalls.get())
            assertTrue(target.exists())
            assertFalse(part.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun http503DefersAndUnlinksPart() {
        val dir = Files.createTempDirectory("pods-dl-fail-test").toFile()
        try {
            val part = File(dir, "f1_ep3.part")
            val target = File(dir, "f1_ep3.audio")
            val registry = DownloadCancelRegistry()

            val callFactory = Call.Factory { req ->
                FakeCancellableCall(
                    req = req,
                    responseCode = 503,
                    contentLength = 0L,
                    bodyFactory = { Buffer() },
                )
            }

            val result = executeCancellableDownload(
                mediaId = "f1.ep3",
                request = Request.Builder().url("https://cdn.example.com/ep3.mp3").build(),
                callFactory = callFactory,
                part = part,
                target = target,
                expectedSizeBytes = 0L,
                cancelRegistry = registry,
            )
            assertTrue(result is CancellableDownloadResult.Deferred)
            assertFalse(part.exists())
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamingDownloadEmitsByteProgressWithContentLength() {
        val dir = Files.createTempDirectory("pods-dl-bytes-test").toFile()
        try {
            val part = File(dir, "f1_ep4.part")
            val target = File(dir, "f1_ep4.audio")
            val registry = DownloadCancelRegistry()
            val payload = ByteArray(64 * 1024) { 0x2A }
            var fakeClock = 0L
            val byteTicks = mutableListOf<Triple<Long, Long, Float>>()

            val callFactory = Call.Factory { req ->
                FakeCancellableCall(
                    req = req,
                    contentLength = payload.size.toLong(),
                    bodyFactory = { Buffer().write(payload) },
                )
            }

            val result = executeCancellableDownload(
                mediaId = "f1.ep4",
                request = Request.Builder().url("https://cdn.example.com/ep4.mp3").build(),
                callFactory = callFactory,
                part = part,
                target = target,
                expectedSizeBytes = 0L,
                cancelRegistry = registry,
                progressIntervalMs = 100L,
                clockMs = {
                    fakeClock += 150L
                    fakeClock
                },
                onProgressBytes = { downloaded, total, frac ->
                    byteTicks += Triple(downloaded, total, frac)
                },
            )

            assertTrue(result is CancellableDownloadResult.Completed)
            assertTrue("Should emit initial + streaming byte ticks", byteTicks.size >= 2)
            assertEquals(payload.size.toLong(), byteTicks.first().second)
            assertEquals(payload.size.toLong(), byteTicks.last().first)
            assertEquals(payload.size.toLong(), byteTicks.last().second)
            assertEquals(1f, byteTicks.last().third, 0.001f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun classifyTransientVersusPermanentFailures() {
        for (e in listOf(java.net.UnknownHostException(), java.net.ConnectException(), java.net.SocketException(),
            java.net.SocketTimeoutException(), java.net.NoRouteToHostException(), java.io.EOFException(),
            HttpDownloadError(408), HttpDownloadError(429), HttpDownloadError(500), HttpDownloadError(599))) {
            assertTrue(classifyDownloadError(e, true) is CancellableDownloadResult.Deferred)
        }
        for (e in listOf(HttpDownloadError(404), HttpDownloadError(410), HttpDownloadError(400), IllegalArgumentException())) {
            assertTrue(classifyDownloadError(e, false) is CancellableDownloadResult.PermanentFailure)
        }
        val ssl = javax.net.ssl.SSLException("TLS")
        assertTrue(classifyDownloadError(ssl, false) is CancellableDownloadResult.Deferred)
        assertTrue(classifyDownloadError(ssl, true) is CancellableDownloadResult.PermanentFailure)
    }

    @Test fun truncatedResponseDefersButLocalWriteErrorIsPermanentEvenOffline() {
        val dir = Files.createTempDirectory("pods-short").toFile()
        try {
            val target = File(dir, "target")
            fun run(part: File) = executeCancellableDownload("f.e", Request.Builder().url("https://example.com").build(),
                Call.Factory { req -> FakeCancellableCall(req, contentLength = 50, bodyFactory = { Buffer().writeUtf8("short") }) },
                part, target, 0, DownloadCancelRegistry(), online = { false })
            assertTrue(run(File(dir, "part")) is CancellableDownloadResult.Deferred)
            val bad = File(dir, "not-a-folder").apply { writeText("x") }
            assertTrue(run(File(bad, "part")) is CancellableDownloadResult.PermanentFailure)
            assertFalse(target.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun malformedUrlsAreRejectedBeforeOpeningACall() {
        val agent = dev.mandel.layer.pods.model.UserAgentMode.AUTO
        assertEquals(null, episodeRequest("file:///bad", agent))
        assertEquals(null, episodeRequest("https://", agent))
        assertTrue(episodeRequest("https://example.com/audio", agent) != null)
    }

    @Test fun underestimatedCacheEntryCannotWritePastItsBudget() {
        val dir = Files.createTempDirectory("pods-budget").toFile()
        try {
            val part = File(dir, "part")
            val target = File(dir, "target")
            val outcome = executeCancellableDownload("f.e", Request.Builder().url("https://example.com").build(),
                Call.Factory { req -> FakeCancellableCall(req, contentLength = -1, bodyFactory = { Buffer().writeUtf8("audio") }) },
                part, target, 0, DownloadCancelRegistry(), allowBytes = { it <= 4L })
            assertEquals(CancellableDownloadResult.Cancelled, outcome)
            assertFalse(part.exists())
            assertFalse(target.exists())
        } finally { dir.deleteRecursively() }
    }
}
