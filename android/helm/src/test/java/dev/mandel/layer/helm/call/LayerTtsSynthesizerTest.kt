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

    @Test fun explicitVoiceAndReferencePerRequestAndNoPreviewFallback() = runBlocking {
        val requests = mutableListOf<LiveTtsRequest>()
        val directory = java.nio.file.Files.createTempDirectory("voice-test").toFile()
        val bytes = ByteArray(96000) { it.toByte() }
        val clip = VoiceClip.create(directory, bytes)
        assertTrue(directory.delete()) // Already unlinked, even while the clip is usable.
        fun engine(speech: ApprovedSpeech, version: Int = 8) = LayerTtsSynthesizer({ req ->
            flow {
                req.referencePcm16kFd?.let {
                    assertArrayEquals(bytes, java.io.FileInputStream(it.fileDescriptor).readBytes())
                }
                requests += req
                emit(failure(InferenceErrorCode.ENGINE_FAILED))
            }
        }, fallback, speech = speech, ttsProtocolVersion = version, allowFallback = false, createPipe = ::fifo,
            duplicateReference = clip::dup)
        val saved = ApprovedSpeech("z", LiveTtsVoice.SAVED_CLONE, "fingerprint")
        assertFalse(engine(saved, 7).say())
        assertTrue(requests.isEmpty())
        assertFalse(engine(saved).say())
        assertEquals("z", requests.single().modelId)
        assertEquals("fingerprint", requests.single().savedVoiceId)
        assertEquals(LiveTtsVoice.SAVED_CLONE, requests.single().voice)
        val recorded = engine(ApprovedSpeech("z", LiveTtsVoice.REFERENCE, clipId = "test"))
        clip.use {
            repeat(2) { assertTrue(runCatching { recorded.preview("Hello") {} }.isFailure) }
        }
        assertTrue(runCatching { clip.dup().close() }.isFailure)
        assertEquals(LiveTtsVoice.REFERENCE, requests.last().voice)
        assertNotSame(requests[1].referencePcm16kFd, requests[2].referencePcm16kFd)
        assertFalse(requests[1].referencePcm16kFd!!.fileDescriptor.valid())
        assertFalse(fallback.isInitialized())
        assertFalse(recorded.usedFallback)
    }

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

    @Test fun privateFailureNeverDelegatesOrLatchesFallback() = runBlocking {
        var attempts = 0
        val engine = synth { attempts++; emit(failure(InferenceErrorCode.MODEL_MISSING)) }
        assertTrue(runCatching { engine.synthesizePrivate("Hello") { fail() } }.isFailure)
        assertFalse(fallback.isInitialized())
        assertTrue(engine.say())
        assertEquals(2, attempts)
        assertEquals(1, delegated)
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
        assertTrue(engine.usedFallback)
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

    @Test fun slowModelLoadWithinReadyTimeoutDoesNotFallBack() = runBlocking {
        val engine = LayerTtsSynthesizer(
            synthesize = { req ->
                flow {
                    delay(180)
                    emit(LiveTtsEvent.Ready("zonos3-mini", "ZONOS3-Mini"))
                    delay(40)
                    ParcelFileDescriptor.AutoCloseOutputStream(req.pcm16kFd).use { out ->
                        out.write(byteArrayOf(1, 2, 3, 4))
                    }
                    emit(LiveTtsEvent.Completed(2, 220))
                }
            },
            fallback = fallback,
            firstAudioTimeoutMs = 120L,
            readyTimeoutMs = 500L,
            createPipe = ::fifo,
        )
        assertTrue(engine.say("Hi there"))
        assertFalse(fallback.isInitialized())
    }

    @Test fun postReadyAudioTimeoutStillTriggersFallback() = runBlocking {
        val engine = LayerTtsSynthesizer(
            synthesize = {
                flow {
                    emit(LiveTtsEvent.Ready("zonos3-mini", "ZONOS3-Mini"))
                    awaitCancellation()
                }
            },
            fallback = fallback,
            firstAudioTimeoutMs = 80L,
            readyTimeoutMs = 500L,
            createPipe = ::fifo,
        )
        assertTrue(engine.say("Hi there"))
        assertEquals(1, delegated)
    }

    @Test fun backpressuresLongStreamWithoutOverflowingSink() = runBlocking {
        // Stream 125 seconds (> 120 s sink cap) while a consumer drains in parallel; zero samples should overflow.
        val totalSamples = 2_000_000
        val chunkBytes = ByteArray(16_000) { 1 } // 8,000 samples (0.5 s) per write
        val engine = synth { req ->
            ParcelFileDescriptor.AutoCloseOutputStream(req.pcm16kFd).use { out ->
                var remaining = totalSamples
                while (remaining > 0) {
                    val toWrite = minOf(remaining * 2, chunkBytes.size)
                    out.write(chunkBytes, 0, toWrite)
                    remaining -= toWrite / 2
                }
            }
            emit(LiveTtsEvent.Completed(totalSamples.toLong(), 50))
        }
        val consumer = launch(Dispatchers.Default) {
            val frame = ShortArray(FRAME)
            var pulled = 0
            while (pulled < totalSamples) {
                if (sink.pull(frame)) pulled += FRAME else delay(1)
            }
        }
        assertTrue(engine.say("Very long synthesis"))
        withTimeout(10_000) { consumer.join() }
        assertEquals(0L, sink.stats.overflowSamples)
        assertEquals(totalSamples.toDouble() / 16.0, sink.offeredMs("a"), 0.5)
    }
}
