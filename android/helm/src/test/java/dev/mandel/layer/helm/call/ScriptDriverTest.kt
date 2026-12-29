package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.LiveAsrEvent
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScriptDriverTest {
    private val asr = Channel<LiveAsrEvent>(Channel.UNLIMITED)
    private val sink = InterruptibleAudioSink(0)
    private val driver = ScriptDriver(LiveSpeechSource { asr.receiveAsFlow() }, TestSynth(), sink)
    private val brief = CallBrief("id", "number", "goal", emptyList())

    @Test fun staleAndInterruptedSpeech() = runBlocking {
        val events = Channel<DriverEvent>(Channel.UNLIMITED)
        val collect = launch(start = CoroutineStart.UNDISPATCHED) { driver.events.collect { events.send(it) } }
        try {
            withTimeout(5000) {
                driver.start(brief)
                val speech = async { driver.say("Goodbye!") }
                while (sink.stats.bufferedSamples == 0) yield()
                sink.pull(ShortArray(FRAME))
                asr.send(LiveAsrEvent.SpeechStart(1, 100))
                assertEquals(SayResult(true, true, "Good"), speech.await())
                val stale = SayResult(false, true, "", "stale_or_remote_speaking")
                assertEquals(stale, driver.say("stale"))
                asr.send(LiveAsrEvent.Final(1, 1, "", 100, 200, 1))
                val delta = events.receiveAsFlow().filterIsInstance<DriverEvent.TranscriptDelta>()
                    .first { it.entry.speaker == TranscriptSpeaker.REMOTE }
                assertEquals("Good", delta.interruptedSpoken)
                asr.send(LiveAsrEvent.Final(2, 1, "Hello", 200, 300, 1))
                while (driver.currentRemoteSeq() != 1L) yield()
                assertEquals(stale, driver.say("stale", 0))
                val fresh = async { driver.say("fresh", 1) }
                while (!fresh.isCompleted) { sink.pull(ShortArray(FRAME)); yield() }
                assertEquals(SayResult(true, false, "fresh"), fresh.await())
            }
        } finally { driver.close(); collect.cancelAndJoin() }
    }

    @Test fun rejectedSpeechStillWakesOnBlankFinal() = runBlocking {
        val events = Channel<DriverEvent>(Channel.UNLIMITED)
        val collect = launch(start = CoroutineStart.UNDISPATCHED) { driver.events.collect { events.send(it) } }
        try {
            withTimeout(5000) {
                driver.start(brief)
                asr.send(LiveAsrEvent.SpeechStart(1, 100))
                events.receiveAsFlow().first { it == DriverEvent.SpeechStarted }
                assertTrue(driver.say("stale").interrupted)
                asr.send(LiveAsrEvent.Final(1, 1, "", 100, 200, 1))
                val delta = events.receiveAsFlow().filterIsInstance<DriverEvent.TranscriptDelta>().first()
                assertEquals("", delta.interruptedSpoken)
            }
        } finally { driver.close(); collect.cancelAndJoin() }
    }

    @Test fun remoteTimestampsStartAtFirstFrameAfterPreconnect() = runBlocking {
        val delta = async(start = CoroutineStart.UNDISPATCHED) {
            driver.events.filterIsInstance<DriverEvent.TranscriptDelta>().first()
        }
        try {
            driver.start(brief)
            delay(50)
            val before = System.currentTimeMillis()
            driver.onRemoteAudio(ByteArray(2 * FRAME))
            val after = System.currentTimeMillis()
            delay(50)
            driver.onRemoteAudio(ByteArray(2 * FRAME))
            asr.send(LiveAsrEvent.Final(1, 1, "hello", 0, 200, 1))
            val timestamp = withTimeout(5000) { delta.await() }.entry.atMs
            assertTrue(timestamp - 200 in before..after)
        } finally { driver.close(); delta.cancelAndJoin() }
    }

    @Test fun promptsCannotCutTones() = runBlocking {
        try {
            withTimeout(5000) {
                driver.start(brief)
                val tones = async { driver.sendDtmf("123") }
                while (sink.stats.bufferedSamples == 0) yield()
                val count = sink.stats.bufferedSamples
                asr.send(LiveAsrEvent.SpeechStart(1, 100))
                asr.send(LiveAsrEvent.Final(1, 1, "Press one", 0, 100, 1))
                while (driver.currentRemoteSeq() == 0L) yield()
                assertEquals(0L, sink.generation)
                assertEquals(count, sink.stats.bufferedSamples)
                sink.pull(ShortArray(count))
                tones.await()
            }
        } finally { driver.close() }
    }

    @Test fun synthesisFailureReturnsAReceipt() = runBlocking {
        val failing = ScriptDriver(LiveSpeechSource { asr.receiveAsFlow() }, object : SpeechSynthesizer {
            override suspend fun speakToSink(
                text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink,
            ) = false
            override fun close() {}
        }, sink)
        try {
            failing.start(brief)
            assertEquals(SayResult(false, false, "", "tts_failed"), failing.say("test"))
        } finally { failing.close() }
    }
}
