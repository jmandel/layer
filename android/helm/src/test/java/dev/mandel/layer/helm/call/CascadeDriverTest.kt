package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.LiveAsrEvent
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CascadeDriverTest {
    @Test fun speculativeCommitBargeInHoldAndDelegation() = runBlocking {
        val asr = Channel<LiveAsrEvent>(Channel.UNLIMITED)
        val started = Channel<CallLlmRequest>(Channel.UNLIMITED)
        val cancelled = CompletableDeferred<Unit>()
        val spoken = Channel<String>(Channel.UNLIMITED)
        val events = Channel<DriverEvent>(Channel.UNLIMITED)
        val sink = InterruptibleAudioSink(0)
        val synth = object : SpeechSynthesizer {
            override suspend fun speakToSink(
                text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink,
            ): Boolean {
                val duration = if (text == "Second.") 5000 else 20
                sink.offer(AudioChunk(generation, itemId, pcm16k = ByteArray(duration * 32) { 24 }))
                spoken.send(text)
                return true
            }
            override fun close() {}
        }
        val client = CallLlmClient { request ->
            flow {
                started.send(request)
                when (request.text) {
                    "unfinished" -> try {
                        emit("Do not speak.[END_CALL]")
                        awaitCancellation()
                    } finally { cancelled.complete(Unit) }
                    "complete" -> { emit("First. Sec"); emit("ond.") }
                    "question" -> { emit("[ASK_HE"); emit("LM:When?]") }
                    "tomorrow" -> emit("Tomorrow.")
                    else -> error("Unexpected request")
                }
            }
        }
        val driver = CascadeDriver(LiveSpeechSource { asr.receiveAsFlow() }, synth, sink, client, false)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            driver.events.collect { events.send(it) }
        }
        fun final(id: Long, text: String) = LiveAsrEvent.Final(id, 2, text, 0, 500, 10)
        try {
            withTimeout(10000) {
                driver.start(CallBrief("test", "4155550100", "goal", emptyList()))
                asr.send(LiveAsrEvent.Ready("test", "test"))
                driver.driverState.first { it == DriverState.READY }
                asr.send(LiveAsrEvent.Speculative(1, 1, "unfinished", 100))
                assertTrue(started.receive().speculative)
                asr.send(LiveAsrEvent.SpeechStart(1, 150))
                cancelled.await()
                assertTrue(spoken.tryReceive().isFailure)
                asr.send(LiveAsrEvent.Speculative(1, 2, "complete", 300))
                assertTrue(started.receive().speculative)
                assertTrue(spoken.tryReceive().isFailure)
                asr.send(final(1, "complete"))
                assertEquals("First.", spoken.receive())
                assertTrue(sink.pull(ShortArray(FRAME)))
                assertEquals("Second.", spoken.receive())
                assertTrue(sink.pull(ShortArray(FRAME)))
                assertTrue(sink.rmsLevel > 0)
                val generation = sink.generation
                asr.send(LiveAsrEvent.SpeechStart(2, 600))
                val interrupted = events.receiveAsFlow().onEach {
                    assertFalse(it is DriverEvent.CallEndRequested)
                }.filterIsInstance<DriverEvent.TranscriptDelta>()
                    .first { it.entry.status == TranscriptStatus.INTERRUPTED }
                assertTrue(sink.generation > generation)
                assertTrue(interrupted.entry.metaJson!!.contains("spokenFraction"))
                driver.setPhase(CallPhase.HOLD)
                asr.send(LiveAsrEvent.Speculative(2, 1, "music", 400))
                asr.send(final(2, "music"))
                events.receiveAsFlow().filterIsInstance<DriverEvent.TranscriptDelta>()
                    .first { it.entry.text == "music" }
                driver.setPhase(CallPhase.HUMAN)
                asr.send(final(3, "question"))
                assertEquals("question", started.receive().text)
                val ask = events.receiveAsFlow().filterIsInstance<DriverEvent.TranscriptDelta>()
                    .first { it.entry.speaker == TranscriptSpeaker.TOOL }.entry
                val request = events.receiveAsFlow().filterIsInstance<DriverEvent.DelegationRequested>().first()
                assertEquals("When?", request.summary)
                assertEquals(request.requestId, JSONObject(ask.metaJson!!).getString("requestId"))
                driver.resolve(request.requestId, "tomorrow", Urgency.WHEN_IDLE)
                assertEquals("Tomorrow.", spoken.receive())
            }
        } finally {
            driver.close()
            collector.cancelAndJoin()
        }
    }

    @Test fun pipelinesAndAccountsForUnheardClausesAndRestartsAfterBlankFinal() = runBlocking {
        val asr = Channel<LiveAsrEvent>(Channel.UNLIMITED)
        val spoken = Channel<String>(Channel.UNLIMITED)
        val sink = InterruptibleAudioSink(0)
        val attempts = Channel<Boolean>(Channel.UNLIMITED)
        val driver = CascadeDriver(LiveSpeechSource { asr.receiveAsFlow() }, TestSynth(spoken), sink,
            CallLlmClient { request ->
                flow {
                    attempts.send(request.speculative)
                    if (request.speculative) error("speculation failed")
                    emit("No. ")
                    emit("We need Thursday. No. ")
                    emit("5 please.[END_CALL]")
                }
            }, false)
        val events = Channel<DriverEvent>(Channel.UNLIMITED)
        val collect = launch(start = CoroutineStart.UNDISPATCHED) { driver.events.collect { events.send(it) } }
        try {
            withTimeout(5000) {
                driver.start(CallBrief("id", "number", "goal", emptyList()))
                asr.send(LiveAsrEvent.Speculative(1, 1, "when", 100))
                assertTrue(attempts.receive())
                delay(50)
                asr.send(LiveAsrEvent.Final(1, 2, "when", 0, 500, 10))
                assertFalse(attempts.receive())
                assertEquals("No.", spoken.receive())
                assertEquals("We need Thursday.", spoken.receive())
                assertEquals("No. 5 please.", spoken.receive())
                while (sink.stats.bufferedSamples != 3 * 640) yield()
                sink.pull(ShortArray(FRAME))
                asr.send(LiveAsrEvent.SpeechStart(2, 600))
                val interrupted = events.receiveAsFlow().filterIsInstance<DriverEvent.TranscriptDelta>()
                    .map { it.entry }.filter { it.status == TranscriptStatus.INTERRUPTED }.take(3).toList()
                assertEquals("N", interrupted.first().text)
                assertEquals(0.5, JSONObject(interrupted.first().metaJson!!).getDouble("spokenFraction"), 0.001)
                for (entry in interrupted.drop(1)) {
                    assertEquals("", entry.text)
                    assertEquals(0L, JSONObject(entry.metaJson!!).getLong("playedMs"))
                }
                asr.send(LiveAsrEvent.Final(2, 1, "", 600, 700, 1))
                assertFalse(attempts.receive())
                assertEquals("No.", spoken.receive())
                while (sink.stats.bufferedSamples != 3 * 640) yield()
                sink.pull(ShortArray(FRAME)) // cut fade
                sink.pull(ShortArray(3 * 640))
                events.receiveAsFlow().first { it is DriverEvent.CallEndRequested }
                Unit
            }
        } finally { driver.close(); collect.cancelAndJoin() }
    }
}
