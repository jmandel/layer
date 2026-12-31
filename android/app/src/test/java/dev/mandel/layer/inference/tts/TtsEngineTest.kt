package dev.mandel.layer.inference.tts

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.LiveTtsVoice
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import android.system.ErrnoException
import android.system.OsConstants
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.LiveTtsEvent
import dev.mandel.layer.client.inference.LiveTtsWire.WireRequest
import dev.mandel.layer.inference.LocalInferenceScheduler
import dev.mandel.layer.inference.ModelCatalog
import dev.mandel.layer.inference.LocalModelSlot
import dev.mandel.layer.inference.LocalWorkPriority
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
class TtsEngineTest {
    private val scheduler = LocalInferenceScheduler({}, {})
    private val request = WireRequest("Test.")
    private val events = mutableListOf<LiveTtsEvent>()
    private var loads = 0
    private var closes = 0

    private fun engine(
        rate: Int = 16_000,
        nowMs: () -> Long = { 0L },
        preferred: () -> String? = { null },
        generate: (String, (FloatArray) -> Int) -> Unit,
    ) = TtsEngine(scheduler, { true }, nowMs, preferred) {
        loads++
        object : TtsSynthesizerSession {
            override val sampleRate = rate
            override fun generate(text: String, request: WireRequest, embedding: FloatArray?, callback: (FloatArray) -> Int) =
                generate(text, callback)
            override fun close() { closes++ }
        }
    }

    private open class Output : PcmOutput {
        val bytes = ByteArrayOutputStream()
        var closed = false
        override fun pollWritable(timeoutMs: Int) = true
        override fun write(bytes: ByteArray, offset: Int, count: Int): Int {
            assertFalse(closed)
            assertTrue(count in 1..4096)
            val n = count.coerceAtMost(701) // exercise odd, short writes
            this.bytes.write(bytes, offset, n)
            return n
        }
        override fun close() { closed = true }
    }

    @Test
    fun voiceSelectionFollowsInstalledPreferenceUnlessExplicitlyOverridden() = runBlocking {
        val fast = ModelCatalog.SUPERTONIC_TTS_INT8_ID
        val quality = ModelCatalog.SUPERTONIC_3_TTS_INT8_ID
        assertEquals(fast, ModelCatalog.resolvePreferredTts(null) { true }.id)
        assertEquals(fast, ModelCatalog.resolvePreferredTts(quality) { it == fast }.id)
        assertEquals(quality, ModelCatalog.resolvePreferredTts(null) { it == quality }.id)
        var preferred = quality
        val engine = engine(preferred = { preferred }) { _, callback -> callback(FloatArray(16)) }
        suspend fun voice(id: String? = null): String {
            events.clear()
            engine.synthesize(request.copy(modelId = id), Output()) { events += it }
            return (events.first() as LiveTtsEvent.Ready).modelId
        }
        assertEquals(quality, voice())
        assertEquals(fast, voice(fast))
        assertEquals(quality, voice())
        preferred = fast
        assertEquals(fast, voice())
    }

    @Test
    fun realSpeechStopsWarmUpOnNextCallbackAndReusesSession() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val nextFrame = CountDownLatch(1)
        val engine = engine { text, callback ->
            if (text == "Hello.") {
                assertEquals(1, callback(FloatArray(16)))
                started.complete(Unit)
                assertTrue(nextFrame.await(3, TimeUnit.SECONDS))
                assertEquals(0, callback(FloatArray(16)))
            } else assertEquals(1, callback(FloatArray(16)))
        }
        val warm = Output()
        val warming = launch(Dispatchers.IO) {
            engine.synthesize(WireRequest("", warmUp = true), warm) { events += it }
        }
        withTimeout(3000) {
            started.await()
            val real = mutableListOf<LiveTtsEvent>()
            val speaking = launch(start = CoroutineStart.UNDISPATCHED) {
                engine.synthesize(request, Output()) { real += it }
            }
            nextFrame.countDown()
            warming.join()
            speaking.join()
            assertEquals(16L, (real.last() as LiveTtsEvent.Completed).samples)
        }
        assertTrue(warm.closed)
        assertEquals(0L, (events.last() as LiveTtsEvent.Completed).samples)
        assertEquals(1, loads)
        assertEquals(0, closes)
    }

    @Test
    fun streamsBeforeGenerateReturnsClosesBeforeCompletionAndReusesWarmModel() = runBlocking {
        val output = Output()
        val texts = mutableListOf<String>()
        val engine = engine { text, callback ->
            texts += text
            assertEquals(1, callback(floatArrayOf(-1f, 0f, 0.5f, 1f)))
            if (text == request.text) assertEquals(8, output.bytes.size())
            assertEquals(1, callback(FloatArray(4000)))
        }
        val warm = Output()
        engine.synthesize(WireRequest("", warmUp = true), warm) { events += it }
        assertTrue(warm.closed)
        assertEquals(0, warm.bytes.size())
        assertTrue(events.first() is LiveTtsEvent.Ready)
        assertEquals(0L, (events.last() as LiveTtsEvent.Completed).samples)
        assertFalse(engine.unloadIfIdle(90_000))
        events.clear()
        engine.synthesize(request, output) {
            if (it is LiveTtsEvent.Completed) assertTrue(output.closed)
            events += it
        }
        assertEquals(listOf("Hello.", "Test."), texts)
        assertEquals(1, loads)
        assertEquals(4004L, (events.last() as LiveTtsEvent.Completed).samples)
        assertEquals(8008, output.bytes.size())
        assertEquals(listOf(0, 128, 0, 0, 0, 64, 255, 127), output.bytes.toByteArray().take(8).map { it.toInt() and 255 })
        assertTrue(engine.unloadIfIdle(0))
        engine.unloadNow()
        assertEquals(1, closes)
    }

    @Test
    fun resamplesAcrossChunksFlushesTailAndRejectsAboveNyquist() = runBlocking {
        suspend fun rms(hz: Int): Double {
            val engine = engine(44_100) { _, callback ->
                val signal = FloatArray(44_100) { sin(2 * PI * hz * it / 44_100).toFloat() }
                for (i in signal.indices step 997) {
                    assertEquals(1, callback(signal.copyOfRange(i, minOf(i + 997, signal.size))))
                }
            }
            val output = Output()
            engine.synthesize(request, output) { events += it }
            assertEquals(16_000L, (events.last() as LiveTtsEvent.Completed).samples)
            assertEquals(32_000, output.bytes.size())
            val pcm = ByteBuffer.wrap(output.bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            return sqrt((0 until 16_000).sumOf {
                val sample = pcm.short / 32768.0
                sample * sample
            } / 16_000)
        }
        assertTrue(rms(1_000) > 0.69)
        assertTrue(rms(10_000) < 0.02)
    }

    @Test
    fun missingModelDoesNotLoad() = runBlocking {
        TtsEngine(scheduler, { false }) { error("Unexpected load") }
            .synthesize(request, Output()) { events += it }
        assertEquals(InferenceErrorCode.MODEL_MISSING, (events.single() as LiveTtsEvent.Failed).error.code)
    }

    @Test
    fun cancelledWhileQueuedNeverLoads() = runBlocking {
        val gemma = scheduler.acquire(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE)
        val engine = engine { _, _ -> error("Unexpected generation") }
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            engine.synthesize(request, Output()) { events += it }
        }
        assertTrue(scheduler.hasWaiting())
        job.cancelAndJoin()
        gemma.release()
        assertEquals(0, loads)
        assertFalse(scheduler.hasWaiting())
    }

    @Test
    fun cancellationStopsNativeCallback() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        var result = -1
        val engine = engine { _, callback ->
            entered.complete(Unit)
            check(resume.await(5, TimeUnit.SECONDS))
            result = callback(floatArrayOf(1f))
        }
        val job = launch(Dispatchers.IO) { engine.synthesize(request, Output()) { events += it } }
        withTimeout(5_000) { entered.await() }
        job.cancel()
        resume.countDown()
        job.join()
        assertEquals(0, result)
        assertTrue(events.single() is LiveTtsEvent.Ready)
        assertEquals(0, scheduler.queuedAhead(LocalWorkPriority.INTERACTIVE))
    }

    @Test
    fun stalledPollDoesNotPinLeaseAfterCancel() = runBlocking {
        val polling = CompletableDeferred<Unit>()
        val output = object : Output() {
            override fun pollWritable(timeoutMs: Int): Boolean {
                assertEquals(100, timeoutMs)
                polling.complete(Unit)
                Thread.sleep(timeoutMs.toLong())
                return false
            }
        }
        val engine = engine { _, callback -> assertEquals(0, callback(floatArrayOf(1f))) }
        val job = launch(Dispatchers.IO) { engine.synthesize(request, output) { events += it } }
        withTimeout(5_000) { polling.await() }
        withTimeout(1_000) { job.cancelAndJoin() }
        assertEquals(0, scheduler.queuedAhead(LocalWorkPriority.INTERACTIVE))
        assertTrue(events.single() is LiveTtsEvent.Ready)
    }

    @Test
    fun abandonedReaderTimesOutEvenWithoutClientCancellation() = runBlocking {
        var elapsed = 0L
        val output = object : Output() {
            override fun pollWritable(timeoutMs: Int): Boolean {
                elapsed += timeoutMs
                check(elapsed <= 30_000L)
                return false
            }
        }
        val engine = engine(nowMs = { elapsed }) { _, callback -> assertEquals(0, callback(floatArrayOf(1f))) }
        val job = launch { engine.synthesize(request, output) { events += it } }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(30_000L, elapsed)
        assertEquals(0, scheduler.queuedAhead(LocalWorkPriority.INTERACTIVE))
    }

    @Test
    fun brokenPipeCancelsJobForServiceCancellationHandler() = runBlocking {
        val output = object : Output() {
            override fun write(bytes: ByteArray, offset: Int, count: Int): Int =
                throw ErrnoException("write", OsConstants.EPIPE)
        }
        val engine = engine { _, callback -> assertEquals(0, callback(floatArrayOf(1f))) }
        val job = launch { engine.synthesize(request, output) { events += it } }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(events.single() is LiveTtsEvent.Ready)
        assertEquals(0, scheduler.queuedAhead(LocalWorkPriority.INTERACTIVE))
    }

    @Test
    fun switchingTtsModelUnloadsPreviousAndChecksRequestedModelHeadroom() = runBlocking {
        val admitted = mutableListOf<String>()
        var closedSupertonic = false
        val engine = TtsEngine(
            scheduler = scheduler,
            installed = { true },
            preferredTtsModelIdProvider = { ModelCatalog.SUPERTONIC_TTS_INT8_ID },
            canAdmitModel = { id ->
                admitted += id
                id != ModelCatalog.ZONOS3_MINI_TTS_ID
            },
            load = { id ->
                object : TtsSynthesizerSession {
                    override val sampleRate = 16_000
                    override fun generate(text: String, request: WireRequest, embedding: FloatArray?, callback: (FloatArray) -> Int) {
                        callback(floatArrayOf(0.5f))
                    }
                    override fun close() {
                        if (id == ModelCatalog.SUPERTONIC_TTS_INT8_ID) closedSupertonic = true
                    }
                }
            },
        )
        engine.synthesize(request.copy(modelId = ModelCatalog.SUPERTONIC_TTS_INT8_ID), Output()) { events += it }
        assertTrue(events.last() is LiveTtsEvent.Completed)
        events.clear()

        // Switching to explicit ZONOS3-Mini must unload Supertonic first, then reject via ZONOS3 admission check.
        engine.synthesize(request.copy(modelId = ModelCatalog.ZONOS3_MINI_TTS_ID), Output()) { events += it }
        assertTrue(closedSupertonic)
        assertEquals(listOf(ModelCatalog.SUPERTONIC_TTS_INT8_ID, ModelCatalog.ZONOS3_MINI_TTS_ID), admitted)
        assertEquals(InferenceErrorCode.BUSY, (events.single() as LiveTtsEvent.Failed).error.code)
        assertFalse(LocalModelSlot.TTS in scheduler.currentResidentSlots())
    }

    @Test
    fun incompatibleZonosFallsBackOnImplicitRequestAndFailsExplicitRequest() = runBlocking {
        val loadedIds = mutableListOf<String>()
        val engine = TtsEngine(
            scheduler = scheduler,
            installed = { true },
            preferredTtsModelIdProvider = { ModelCatalog.ZONOS3_MINI_TTS_ID },
            available = { id -> id != ModelCatalog.ZONOS3_MINI_TTS_ID },
            load = { id ->
                loadedIds += id
                object : TtsSynthesizerSession {
                    override val sampleRate = 16_000
                    override fun generate(text: String, request: WireRequest, embedding: FloatArray?, callback: (FloatArray) -> Int) {
                        callback(floatArrayOf(0.5f))
                    }
                    override fun close() {}
                }
            },
        )
        // Implicit request (modelId == null) falls back to compatible installed Supertonic model.
        engine.synthesize(request.copy(modelId = null), Output()) { events += it }
        assertTrue(events.last() is LiveTtsEvent.Completed)
        assertEquals(listOf(ModelCatalog.SUPERTONIC_TTS_INT8_ID), loadedIds)
        events.clear()

        // Explicit ZONOS3 request returns VERSION_UNSUPPORTED without loading.
        engine.synthesize(request.copy(modelId = ModelCatalog.ZONOS3_MINI_TTS_ID), Output()) { events += it }
        assertEquals(InferenceErrorCode.VERSION_UNSUPPORTED, (events.single() as LiveTtsEvent.Failed).error.code)
    }

    @Test
    fun explicitVoiceAndQueuedRevocation() = runBlocking {
        val observed = mutableListOf<Boolean>()
        var profile: Pair<String, FloatArray>? = "one" to floatArrayOf(1f)
        var reads = 0
        val engine = TtsEngine(
            scheduler = scheduler,
            saved = { reads++; profile },
            installed = { true },
            load = {
                object : TtsSynthesizerSession {
                    override val sampleRate = 16_000
                    override fun generate(text: String, request: WireRequest, embedding: FloatArray?, callback: (FloatArray) -> Int) {
                        observed += embedding != null
                        callback(floatArrayOf(0.5f))
                    }
                    override fun close() {}
                }
            },
        )
        val stock = request.copy(modelId = ModelCatalog.ZONOS3_MINI_TTS_ID)
        engine.synthesize(stock, Output()) { events += it }
        assertEquals(0, reads)
        val clone = stock.copy(voice = LiveTtsVoice.SAVED_CLONE, savedVoiceId = "one")
        engine.synthesize(clone, Output()) { events += it }
        for (replacement in listOf("changed" to floatArrayOf(2f), null)) {
            profile = replacement
            events.clear()
            engine.synthesize(clone, Output()) { events += it }
            assertTrue(events.single() is LiveTtsEvent.Failed)
        }
        assertEquals(listOf(false, true), observed)

        // Revoking local access while queued behind Gemma must fail with ACCESS_REQUIRED without generating.
        events.clear()
        var granted = true
        val gemma2 = scheduler.acquire(LocalModelSlot.GEMMA, LocalWorkPriority.INTERACTIVE)
        val revokedJob = launch(start = CoroutineStart.UNDISPATCHED) {
            engine.synthesize(request, Output(), checkAccess = { granted }) { events += it }
        }
        assertTrue(scheduler.hasWaiting())
        granted = false
        gemma2.release()
        revokedJob.join()
        assertEquals(InferenceErrorCode.ACCESS_REQUIRED, (events.single() as LiveTtsEvent.Failed).error.code)
        assertEquals(2, observed.size)
    }

    @Test fun savedFingerprintTracksEmbeddingEvenUnderSameName() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        try {
            val values = FloatArray(192) { it / 192f }
            VoiceCloneStore.saveEmbedding(ctx, "Test", values)
            val first = VoiceCloneStore.getMetadata(ctx)!!.savedVoiceId
            assertEquals(64, first.length)
            assertEquals(first, VoiceCloneStore.snapshot(ctx)!!.first)
            VoiceCloneStore.saveEmbedding(ctx, "Renamed", values)
            assertEquals(first, VoiceCloneStore.getMetadata(ctx)!!.savedVoiceId)
            values[0] = 1f
            VoiceCloneStore.saveEmbedding(ctx, "Renamed", values)
            assertFalse(first == VoiceCloneStore.getMetadata(ctx)!!.savedVoiceId)
        } finally {
            VoiceCloneStore.clear(ctx)
        }
    }

    // Robolectric fstat(FileDescriptor) always returns stat(null). Supply the real file size
    // while retaining Android Os.pread and the production validation/read loop.
    @org.robolectric.annotation.Implements(android.system.Os::class)
    class DescriptorStat {
        companion object {
            @JvmStatic @org.robolectric.annotation.Implementation
            fun fstat(fd: java.io.FileDescriptor): android.system.StructStat =
                android.system.StructStat(0L, 0L, OsConstants.S_IFREG, 1L, 0, 0, 0L,
                    java.io.FileInputStream(fd).channel.size(), 0L, 0L, 0L, 0L, 0L)
        }
    }

    @org.robolectric.annotation.Config(sdk = [34], shadows = [DescriptorStat::class])
    @Test fun concurrentReadsAndReferenceCache() = runBlocking {
        val bytes = ByteArray(96000) { it.toByte() }
        val file = File.createTempFile("voice", ".pcm")
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
        try {
            for (size in listOf(95998, 96001, 320002)) {
                file.writeBytes(ByteArray(size))
                assertTrue(runCatching { readReference(fd) }.exceptionOrNull() is IllegalArgumentException)
            }
            file.writeBytes(ByteArray(0))
            // Robolectric dup reopens the path. Put every copy at EOF too.
            java.io.FileOutputStream(fd.fileDescriptor).write(bytes)
            fun duplicate() = fd.dup().also {
                java.io.FileInputStream(it.fileDescriptor).channel.position(bytes.size.toLong())
            }
            List(4) { async(Dispatchers.IO) {
                duplicate().use { assertTrue(readReference(it).contentEquals(bytes)) }
            } }.awaitAll()
            assertEquals(bytes.size.toLong(), java.io.FileInputStream(fd.fileDescriptor).channel.position())
            var count = 0
            val engine = TtsEngine(scheduler, { true }, extract = {
                assertTrue(events.isEmpty())
                assertTrue(it.contentEquals(bytes))
                count++
                FloatArray(192)
            }) {
                object : TtsSynthesizerSession {
                    override val sampleRate = 16000
                    override fun generate(text: String, request: WireRequest, embedding: FloatArray?, callback: (FloatArray) -> Int) {
                        assertTrue(events.single() is LiveTtsEvent.Ready)
                        assertEquals(192, embedding!!.size)
                        callback(floatArrayOf(.5f))
                    }
                    override fun close() {}
                }
            }
            repeat(4) { i ->
                if (i == 2) {
                    bytes[0] = 42
                    file.writeBytes(bytes)
                }
                if (i == 3) engine.unloadNow()
                events.clear()
                duplicate().use {
                    engine.synthesize(request.copy(modelId = ModelCatalog.ZONOS3_MINI_TTS_ID,
                        voice = LiveTtsVoice.REFERENCE, referencePcm16kFd = it), Output()) { events += it }
                }
                assertTrue(events.last() is LiveTtsEvent.Completed)
                assertEquals(listOf(1, 1, 2, 3)[i], count)
            }
        } finally {
            fd.close()
            file.delete()
        }
        Unit
    }
}
