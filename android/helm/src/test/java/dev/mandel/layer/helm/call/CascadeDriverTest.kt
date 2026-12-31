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
                    "complete" -> { emit("First sentence here. Sec"); emit("ond.") }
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
                assertEquals("First sentence here.", spoken.receive())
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
                    emit("No thanks today. ")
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
                assertEquals("No thanks today.", spoken.receive())
                assertEquals("We need Thursday. No. 5 please.", spoken.receive())
                while (sink.stats.bufferedSamples != 2 * 640) yield()
                sink.pull(ShortArray(FRAME))
                asr.send(LiveAsrEvent.SpeechStart(2, 600))
                val interrupted = events.receiveAsFlow().filterIsInstance<DriverEvent.TranscriptDelta>()
                    .map { it.entry }.filter { it.status == TranscriptStatus.INTERRUPTED }.take(2).toList()
                assertEquals("No thank", interrupted.first().text)
                assertEquals(0.5, JSONObject(interrupted.first().metaJson!!).getDouble("spokenFraction"), 0.001)
                for (entry in interrupted.drop(1)) {
                    assertEquals("", entry.text)
                    assertEquals(0L, JSONObject(entry.metaJson!!).getLong("playedMs"))
                }
                asr.send(LiveAsrEvent.Final(2, 1, "", 600, 700, 1))
                assertFalse(attempts.receive())
                assertEquals("No thanks today.", spoken.receive())
                while (sink.stats.bufferedSamples != 2 * 640) yield()
                sink.pull(ShortArray(FRAME)) // cut fade
                sink.pull(ShortArray(2 * 640))
                events.receiveAsFlow().first { it is DriverEvent.CallEndRequested }
                Unit
            }
        } finally { driver.close(); collect.cancelAndJoin() }
    }
    @Test fun speculativePcmIsPrivateUntilCommitAndCancelledWithItsProducer() = runBlocking {
        for (action in listOf("hit", "partial", "mismatch", "barge", "note", "phase", "owner", "close")) {
            val asr = Channel<LiveAsrEvent>(Channel.UNLIMITED)
            val sink = InterruptibleAudioSink(0)
            val spoken = Channel<String>(Channel.UNLIMITED)
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val llmStopped = CompletableDeferred<Unit>()
            val stages = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val events = java.util.concurrent.ConcurrentLinkedQueue<DriverEvent>()
            val synth = object : SpeechSynthesizer by TestSynth(spoken), SpeculativeSpeech {
                override suspend fun synthesizePrivate(text: String, emit: suspend (ByteArray) -> Unit) {
                    try {
                        spoken.send(text)
                        emit(ByteArray(640) { 1 })
                        started.complete(Unit)
                        resume.await()
                        emit(ByteArray(640) { 2 })
                    } finally { stopped.complete(Unit) }
                }
            }
            val driver = CascadeDriver(LiveSpeechSource { asr.receiveAsFlow() }, synth, sink,
                CallLlmClient { request -> flow {
                    if (request.speculative) try {
                        emit("Private answer here. [DTMF:1][ASK_HELM:test][END_CALL]")
                        awaitCancellation()
                    } finally { llmStopped.complete(Unit) }
                } }, fillerDelayMs = 40, timing = { name, fields -> stages.add(name + JSONObject().apply(fields)) })
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { driver.events.collect { events.add(it) } }
            fun assertPrivate() {
                assertEquals(action, 0, sink.stats.bufferedSamples)
                assertFalse(action, events.any { it is DriverEvent.CallEndRequested || it is DriverEvent.DelegationRequested ||
                    (it is DriverEvent.TranscriptDelta && it.entry.speaker != TranscriptSpeaker.REMOTE) })
            }
            try {
                withTimeout(3000) {
                    driver.start(CallBrief("id", "number", "goal", emptyList()))
                    asr.send(LiveAsrEvent.Speculative(1, 1, "secret", 100))
                    started.await()
                    assertEquals("Private answer here.", spoken.receive())
                    delay(60)
                    assertPrivate()
                    when (action) {
                        "hit" -> {
                            asr.send(LiveAsrEvent.Final(1, 2, "secret", 0, 500, 10))
                            while (sink.stats.bufferedSamples < FRAME) yield()
                            val frame = ShortArray(FRAME)
                            assertTrue(sink.pull(frame))
                            assertEquals(257, frame.last().toInt())
                            resume.complete(Unit)
                            while (sink.stats.bufferedSamples < FRAME) yield()
                            assertTrue(sink.pull(frame))
                            assertEquals(514, frame.last().toInt())
                            while (events.none { it is DriverEvent.TranscriptDelta && it.entry.speaker == TranscriptSpeaker.AGENT }) yield()
                            for (stage in listOf("speculative", "llmFirstToken", "firstClause", "ttsFirstPcm", "final", "specOutcome"))
                                assertEquals(stage, 1, stages.count { it.startsWith(stage) })
                            assertFalse(stages.any { "secret" in it || "Private" in it })
                            driver.close()
                        }
                        "partial" -> asr.send(LiveAsrEvent.Partial(1, 2, "secret", 120))
                        "mismatch" -> asr.send(LiveAsrEvent.Final(1, 2, "changed", 0, 500, 10))
                        "barge" -> asr.send(LiveAsrEvent.SpeechStart(2, 150))
                        "note" -> driver.note("Update", Urgency.SILENT)
                        "phase" -> driver.setPhase(CallPhase.IVR)
                        "owner" -> driver.takeOver()
                        "close" -> driver.close()
                    }
                    stopped.await()
                    llmStopped.await()
                    yield()
                    if (action != "hit") assertPrivate()
                    assertTrue(spoken.tryReceive().isFailure)
                }
            } finally { driver.close(); collector.cancelAndJoin() }
        }
    }

    @Test fun batchesBufferedRevealAndKeepsDirectivesSeparate() = runBlocking {
        val spoken = Channel<String>(Channel.UNLIMITED)
        val sink = InterruptibleAudioSink(0)
        val asr = Channel<LiveAsrEvent>(Channel.UNLIMITED)
        val driver = CascadeDriver(LiveSpeechSource { asr.receiveAsFlow() }, TestSynth(spoken), sink,
            CallLlmClient { flowOf("Seafood sounds great, Dad. Surprise! This is actually an AI cloning my voice. " +
                "Pretty convincing, right?[PHA", "SE:IVR]Dr. Smith will call.") }, false)
        try {
            withTimeout(3000) {
                driver.start(CallBrief("id", "number", "goal", emptyList()))
                asr.send(LiveAsrEvent.Final(1, 1, "hello", 0, 500, 1))
                assertEquals("Seafood sounds great, Dad.", spoken.receive())
                assertEquals("Surprise! This is actually an AI cloning my voice. Pretty convincing, right?", spoken.receive())
                while (sink.stats.bufferedSamples < 1280) yield()
                assertTrue(spoken.tryReceive().isFailure)
                sink.pull(ShortArray(1280))
                assertEquals("Dr. Smith will call.", spoken.receive())
            }
        } finally { driver.close() }
    }

    @Test fun tinyOpeningWaitsOnlyOneShortWindow() = runBlocking {
        for (follow in listOf(true, false)) {
            val spoken = Channel<String>(Channel.UNLIMITED)
            val asr = Channel<LiveAsrEvent>(Channel.UNLIMITED)
            val started = CompletableDeferred<Long>()
            val driver = CascadeDriver(LiveSpeechSource { asr.receiveAsFlow() }, TestSynth(spoken), InterruptibleAudioSink(),
                CallLlmClient { flow {
                    started.complete(System.nanoTime())
                    emit("Sure.")
                    if (follow) { delay(15); emit(" I can help.") }
                    awaitCancellation()
                } }, false)
            try {
                driver.start(CallBrief("id", "number", "goal", emptyList()))
                asr.send(LiveAsrEvent.Final(1, 1, "hello", 0, 500, 1))
                val result = withTimeout(1000) { spoken.receive() }
                val elapsed = (System.nanoTime() - started.await()) / 1_000_000
                assertEquals(if (follow) "Sure. I can help." else "Sure.", result)
                if (!follow) assertTrue("lookahead took $elapsed ms", elapsed in 65..400)
            } finally { driver.close() }
        }
    }

    @Test fun tokenArrivingAsTheOpeningWindowClosesIsKept() = runBlocking {
        val spoken = Channel<String>(Channel.UNLIMITED)
        val asr = Channel<LiveAsrEvent>(Channel.UNLIMITED)
        val busy = CompletableDeferred<Unit>()
        val events = java.util.concurrent.atomic.AtomicInteger()
        val driver = CascadeDriver(LiveSpeechSource { asr.receiveAsFlow() }, TestSynth(spoken), InterruptibleAudioSink(),
            CallLlmClient { flow {
                emit("Sure.")
                delay(20)
                asr.send(LiveAsrEvent.SpeechEnd(1, 500))
                busy.await()
                emit(" I can help.")
            } }, false, ownerInControl = {
                // The second event holds the driver's thread until the window is over.
                if (events.incrementAndGet() == 2) { busy.complete(Unit); Thread.sleep(200) }
                false
            })
        try {
            driver.start(CallBrief("id", "number", "goal", emptyList()))
            asr.send(LiveAsrEvent.Final(1, 1, "hello", 0, 500, 1))
            var heard = withTimeout(2000) { spoken.receive() }
            if (heard == "Sure.") heard += " " + withTimeoutOrNull(1000) { spoken.receive() }
            assertEquals("Sure. I can help.", heard)
        } finally { driver.close() }
    }

    @Test fun slowReplyIsCoveredByAHoldCue() = runBlocking {
        val spoken = Channel<String>(Channel.UNLIMITED)
        val asr = Channel<LiveAsrEvent>(Channel.UNLIMITED)
        val driver = CascadeDriver(LiveSpeechSource { asr.receiveAsFlow() }, TestSynth(spoken), InterruptibleAudioSink(),
            CallLlmClient { flow { awaitCancellation() } }, fillerDelayMs = 40)
        try {
            withTimeout(3000) {
                driver.start(CallBrief("id", "number", "goal", emptyList()))
                asr.send(LiveAsrEvent.Final(1, 1, "Are you there?", 0, 500, 10))
                assertEquals("Just a moment while I check on that.", spoken.receive())
            }
        } finally { driver.close() }
    }
}
