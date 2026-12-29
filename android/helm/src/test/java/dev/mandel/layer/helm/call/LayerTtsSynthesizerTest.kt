package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LayerTtsSynthesizerTest {
    private val sink = InterruptibleAudioSink()
    private var delegated = 0
    private var warmed = 0
    private var closed = 0
    private val fallback = lazy {
        object : SpeechSynthesizer {
            override suspend fun warmUp() { warmed++ }
            override suspend fun speakToSink(
                text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink,
            ): Boolean { delegated++; return true }
            override fun close() { closed++ }
        }
    }

    // Robolectric's createPipe uses a regular file, whose reader sees EOF before the first write.
    private fun fifo(): Array<ParcelFileDescriptor> {
        val file = File.createTempFile("speech", ".fifo")
        file.delete()
        check(ProcessBuilder("mkfifo", file.path).start().waitFor() == 0)
        try {
            val writer = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
            return arrayOf(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), writer)
        } finally { file.delete() }
    }

    private fun synth(timeout: Long = 1500, run: suspend FlowCollector<LiveTtsEvent>.(LiveTtsRequest) -> Unit) =
        LayerTtsSynthesizer({ req -> flow { run(req) } }, fallback, firstAudioTimeoutMs = timeout, createPipe = ::fifo)

    private suspend fun LayerTtsSynthesizer.say(text: String = "Hi") = speakToSink(text, sink.generation, "a", sink)
    private fun failure(code: InferenceErrorCode) = LiveTtsEvent.Failed(InferenceError(code, "failed"))

    @Test fun streamsAlignedSamplesBeforeCompletionAndMarksOnlyTheLastTail() = runBlocking {
        val requests = mutableListOf<String>()
        val engine = synth { req ->
            requests.add(req.text)
            assertEquals(3, req.speakerId)
            assertEquals(6, req.numSteps)
            assertEquals(1.25f, req.speed)
            ParcelFileDescriptor.AutoCloseOutputStream(req.pcm16kFd).use {
                it.write(byteArrayOf(1, 2, 3))
                withTimeout(1000) { while (sink.stats.bufferedSamples % 2 != 1) delay(1) }
                assertFalse(sink.pull(ShortArray(1)))
                it.write(4)
            }
            emit(LiveTtsEvent.Completed(2, 10))
        }
        val phrase = "Dr. Smith? Yes. ".repeat(55)
        assertTrue(engine.say(phrase))
        val pcm = ShortArray(2)
        assertTrue(sink.pull(pcm))
        assertArrayEquals(shortArrayOf(513, 1027), pcm)
        assertTrue(engine.say("a".repeat(3999) + " extra"))
        assertEquals(listOf(phrase, "a".repeat(3999), "extra"), requests)
        engine.close()
        assertFalse(fallback.isInitialized())
    }

    @Test fun permanentErrorsStickAndWarmUpPrimesFallback() = runBlocking {
        for (code in listOf(InferenceErrorCode.MODEL_MISSING, InferenceErrorCode.ACCESS_REQUIRED,
            InferenceErrorCode.VERSION_UNSUPPORTED, InferenceErrorCode.LAYER_UNAVAILABLE)) {
            var attempts = 0
            val engine = synth { attempts++; emit(failure(code)) }
            repeat(2) { assertTrue(engine.say()) }
            assertEquals(1, attempts)
        }
        val engine = synth {
            assertTrue(it.warmUp && it.text.isEmpty())
            emit(failure(InferenceErrorCode.MODEL_MISSING))
        }
        engine.warmUp()
        assertEquals(1, warmed)
        assertTrue(engine.say())
        assertEquals(9, delegated)
        engine.close()
        assertEquals(1, closed)
    }

    @Test fun transientFailuresIncludingTimeoutStickOnlyAfterTwo() = runBlocking {
        for (mode in 0..3) {
            var attempts = 0
            val engine = synth(100) {
                attempts++
                when (mode) {
                    0 -> emit(failure(InferenceErrorCode.BUSY))
                    1 -> error("broken")
                    2 -> emit(LiveTtsEvent.Cancelled)
                    else -> awaitCancellation()
                }
            }
            repeat(3) { assertTrue(engine.say()) }
            assertEquals(2, attempts)
        }
        assertEquals(12, delegated)
    }

    @Test fun partialFailureOrWrongCountNeverReplays() = runBlocking {
        for (mode in 0..3) {
            val before = sink.stats.bufferedSamples
            val engine = synth {
                ParcelFileDescriptor.AutoCloseOutputStream(it.pcm16kFd).use { out -> out.write(byteArrayOf(7, 8)) }
                withTimeout(1000) { while (sink.stats.bufferedSamples == before) delay(1) }
                when (mode) {
                    0 -> emit(failure(InferenceErrorCode.ENGINE_FAILED))
                    1 -> emit(LiveTtsEvent.Completed(2, 1))
                    2 -> emit(LiveTtsEvent.Cancelled)
                    else -> Unit
                }
            }
            assertFalse(engine.say())
        }
        assertFalse(fallback.isInitialized())
    }

    @Test fun cancellationAndGenerationChangeDoNotDelegate() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val engine = synth { started.complete(Unit); awaitCancellation() }
        val job = launch { engine.say() }
        started.await()
        job.cancelAndJoin()
        assertFalse(synth { sink.cut(InterruptReason.BARGE_IN); emit(failure(InferenceErrorCode.BUSY)) }.say())
        assertFalse(fallback.isInitialized())
    }

    @Test fun warmUpAndSuccessBetweenFailuresKeepLayerEnabled() = runBlocking {
        var attempts = 0
        val engine = synth {
            if (it.warmUp) {
                assertEquals("", it.text)
                emit(LiveTtsEvent.Completed(0, 20))
            } else if (++attempts % 2 != 0) {
                emit(failure(InferenceErrorCode.BUSY))
            } else {
                ParcelFileDescriptor.AutoCloseOutputStream(it.pcm16kFd).use { out -> out.write(byteArrayOf(1, 2)) }
                emit(LiveTtsEvent.Completed(1, 1))
            }
        }
        engine.warmUp()
        assertFalse(fallback.isInitialized())
        repeat(4) { assertTrue(engine.say()) }
        assertEquals(4, attempts)
        assertEquals(2, delegated)
    }
}
