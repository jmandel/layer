package dev.mandel.layer.inference.asr

import dev.mandel.layer.client.inference.LiveAsrEvent
import dev.mandel.layer.client.inference.LiveAsrWire
import dev.mandel.layer.inference.ModelCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LiveAsrEngineTest {
    private val model = ModelCatalog.PARAKEET_CTC_110M_ID

    private class FakeDecoder(private val replies: List<String>) : LiveAsrDecoder {
        val inputs = mutableListOf<FloatArray>()
        val configurations = mutableListOf<Triple<String, Int, String>>()

        override suspend fun warmUp(modelId: String, numThreads: Int, language: String) {
            configurations += Triple(modelId, numThreads, language)
        }

        override suspend fun decode(
            modelId: String,
            samples16k: FloatArray,
            numThreads: Int,
            language: String,
        ): RecognitionOutput {
            configurations += Triple(modelId, numThreads, language)
            inputs += samples16k
            return RecognitionOutput(replies[(inputs.size - 1).coerceAtMost(replies.lastIndex)], emptyList())
        }
    }

    private class FakeVad : LiveVadDetector {
        override fun isSpeech(frame512: FloatArray): Boolean {
            assertEquals(512, frame512.size)
            return frame512.first() < 0f
        }

        override fun reset() = Unit
        override fun close() = Unit
    }

    // Each 's' is one frame of quiet negative PCM. Odd reads split individual samples.
    private fun stream(
        frames: String,
        req: LiveAsrWire.WireRequest = LiveAsrWire.WireRequest(),
        replies: List<String> = listOf("hello"),
        tailSamples: Int = 0,
    ): Pair<List<LiveAsrEvent>, List<FloatArray>> = runBlocking {
        val pcm = ByteBuffer.allocate(frames.length * 1024 + tailSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in frames) {
            repeat(512) { pcm.putShort(if (frame == 's') -512 else 0) }
        }
        repeat(tailSamples) { pcm.putShort(-512) }
        pcm.flip()
        val decoder = FakeDecoder(replies)
        val events = mutableListOf<LiveAsrEvent>()
        LiveAsrSession(req, FakeVad(), decoder) { events += it }.run(model, "Parakeet") { bytes, offset, count ->
            val n = minOf(count, pcm.remaining(), 137)
            pcm.get(bytes, offset, n)
            n
        }
        assertEquals(LiveAsrEvent.Ready(model, "Parakeet"), events.first())
        assertEquals(List(decoder.inputs.size + 1) { Triple(model, 4, req.language) }, decoder.configurations)
        events to decoder.inputs
    }

    @Test
    fun leasesBlockIdleUnloadUntilLastClose() = runBlocking {
        var releases = 0
        val recognizer = ParakeetRecognizer(workerFactory = { _, threads, _ ->
            assertEquals(4, threads)
            object : AsrWorkerSession {
                override fun decode(samples16k: FloatArray) = error("Unexpected decode")
                override fun release() { releases++ }
            }
        })
        recognizer.ensureLoaded(model, 4)
        val first = recognizer.acquireLease()
        val second = recognizer.acquireLease()
        assertFalse(recognizer.unloadIfIdle(0))
        first.close()
        first.close()
        assertFalse(recognizer.unloadIfIdle(0))
        assertEquals(0, releases)
        second.close()
        assertTrue(recognizer.unloadIfIdle(0))
        assertEquals(1, releases)
    }

    @Test
    fun onsetRequiresTwoFramesAndPrependsEightBeforeBoostingQuietPcm() {
        assertEquals(1, stream("..s..s.").first.size)
        val (events, inputs) = stream("..........ss")
        assertEquals(LiveAsrEvent.SpeechStart(1, 320), events[1])
        val audio = inputs.single()
        assertEquals(10 * 512, audio.size)
        assertEquals(0f, audio[8 * 512 - 1], 0f)
        assertEquals(-0.25f, audio[8 * 512], 0f)
        val final = events.filterIsInstance<LiveAsrEvent.Final>().single()
        assertEquals(64L, final.startMs)
        assertEquals(384L, final.endMs)
    }

    @Test
    fun fastSpeculationIsTwoFramesAfterLastVadSpeechFrame() {
        val (events, inputs) = stream("ssss......", LiveAsrWire.WireRequest(speculativeSilenceMs = 64))
        val final = events.filterIsInstance<LiveAsrEvent.Final>().single()
        assertEquals(128L, final.endMs)
        assertEquals(192L, events.filterIsInstance<LiveAsrEvent.Speculative>().single().atMs)
        assertEquals(4 * 512, inputs.single().size)
    }

    @Test
    fun partialsRespectIntervalAndStopAtFirstSilentFrame() {
        val (events, inputs) = stream("sssss......", LiveAsrWire.WireRequest(partialIntervalMs = 64))
        assertEquals(listOf(64L, 128L), events.filterIsInstance<LiveAsrEvent.Partial>().map { it.atMs })
        assertEquals(listOf(2, 4, 5), inputs.map { it.size / 512 })
    }

    @Test
    fun resumedSpeechInvalidatesSpeculationAndPreservesUtterance() {
        val (events, inputs) = stream("ss.......ss................", replies = listOf("yes", "yes please"))
        val guesses = events.filterIsInstance<LiveAsrEvent.Speculative>()
        assertEquals(listOf(64L + 224, 352L + 224), guesses.map { it.atMs })
        assertEquals(listOf(2, 11), inputs.map { it.size / 512 })
        assertEquals(1, events.filterIsInstance<LiveAsrEvent.SpeechStart>().size)
        val final = events.filterIsInstance<LiveAsrEvent.Final>().single()
        assertEquals(1L, final.utteranceId)
        assertEquals(LiveAsrEvent.Partial(1, 2, "yes", 320), events.filterIsInstance<LiveAsrEvent.Partial>().single())
        assertEquals(4, final.rev)
        assertEquals("yes please", final.text)
    }

    @Test
    fun textSelectsCommitDelayAndFinalReusesSpeculativeDecode() {
        for ((text, delay) in listOf(
            "555." to 800L, "5 5 5." to 800L, "five." to 800L, "my." to 800L,
            "yes." to 320L, "okay" to 320L, "Thursday works." to 320L, "five?" to 320L, "my!" to 320L,
            "Yes" to 320L, "all done!" to 320L, "hello there" to 512L,
            "send it to" to 800L, "number 42" to 800L, "wait-" to 800L,
        )) {
            val (events, inputs) = stream("ss" + ".".repeat(32), replies = listOf(text))
            assertEquals(1, inputs.size)
            assertEquals(288L, events.filterIsInstance<LiveAsrEvent.Speculative>().single().atMs)
            assertEquals(text, events.filterIsInstance<LiveAsrEvent.Final>().single().text)
            assertEquals(LiveAsrEvent.SpeechEnd(1, 64 + delay), events.last())
        }
    }

    @Test
    fun maxDurationSplitsAndEofFlushesShortFrameWithoutPadding() {
        val (events, inputs) = stream("sssss", LiveAsrWire.WireRequest(maxUtteranceMs = 96), tailSamples = 160)
        assertEquals(listOf(1536, 1184), inputs.map { it.size })
        assertEquals(listOf(1L, 2L), events.filterIsInstance<LiveAsrEvent.Final>().map { it.utteranceId })
        assertEquals(LiveAsrEvent.SpeechEnd(2, 170), events.last())
    }
}
