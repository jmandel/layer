package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.*
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Exercise the real duplex codec without depending on Robolectric socketpair support. */
internal class VoicePeer(private val terminal: Flow<LiveVoiceEvent> = emptyFlow()) : LiveVoiceTransport {
    private val toHelm = PipedInputStream(256 * 1024)
    private val fromHelm = PipedInputStream(256 * 1024)
    private val layer = LiveVoiceChannel(fromHelm, PipedOutputStream(toHelm))
    lateinit var request: LiveVoiceWire.WireRequest

    override fun open(config: LiveVoiceWire.WireRequest): LiveVoiceSession {
        request = config
        return LiveVoiceSession(LiveVoiceChannel(toHelm, PipedOutputStream(fromHelm)), terminal)
    }

    fun disconnect() = layer.close()
    fun send(event: LiveVoiceEvent) = layer.write(LiveVoicePacket.event(event))
    fun send(packet: LiveVoicePacket) = layer.write(packet)
    suspend fun read() = runInterruptible(Dispatchers.IO) { checkNotNull(layer.read()) }
    suspend fun control(): String {
        while (true) {
            val packet = read()
            if (packet.type == TYPE_AUDIO_IN) continue
            assertEquals(TYPE_CONTROL, packet.type)
            return packet.payload.decodeToString()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
class LayerLiveVoiceDriverTest {
    private val incoming = VoicePeer()
    private val played = ByteArrayOutputStream()
    private val sink = InterruptibleAudioSink(0)
    private val audio = ByteArray(640) { it.toByte() }
    private val driver = LayerLiveVoiceDriver("gemini_live", "model", "voice", "{}", sink, incoming)

    private fun pullAll() {
        val frame = ShortArray(FRAME)
        val bytes = ByteArray(FRAME * 2)
        while (sink.stats.bufferedSamples > 0) {
            val count = minOf(FRAME, sink.stats.bufferedSamples)
            assertTrue(sink.pull(frame))
            frame.encode(bytes)
            played.write(bytes, 0, count * 2)
        }
    }

    private fun session(test: suspend () -> Unit) = runBlocking {
        try {
            withTimeout(5_000) {
                driver.start(CallBrief("id", "+9995550100", "Confirm visit", listOf("Alex")),
                    listOf(TranscriptEntry("old", 1, TranscriptSpeaker.REMOTE, "Which day?", TranscriptStatus.FINAL, 1)))
                assertEquals(DriverEvent.DriverStateChanged(DriverState.CONNECTING), driver.events.first())
                incoming.send(LiveVoiceEvent.Ready("id", "model", "voice"))
                assertEquals(DriverEvent.DriverStateChanged(DriverState.READY), driver.events.first())
                incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 1, audio))
                while (sink.stats.bufferedSamples == 0) delay(5)
                pullAll()
                test()
            }
        } finally {
            driver.close()
        }
    }

    @Test fun deadlineAdmitsOnlyTheRemainderOfTheCurrentTurn() = session {
        driver.stopReplies()
        incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 2, audio))
        incoming.send(LiveVoicePacket(TYPE_TURN_END, 1, 3))
        incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 4, audio))
        incoming.send(LiveVoiceEvent.Reconnecting("checking"))
        driver.events.first { it is DriverEvent.DriverStateChanged && it.state == DriverState.RECONNECTING }
        assertEquals(FRAME, sink.stats.bufferedSamples)
    }

    /** GPT-Live never marks the end of a turn, so quiet has to. */
    @Test fun deadlineRefusesANewTurnWhenTheLastOneNeverEnded() = runBlocking {
        val clock = java.util.concurrent.atomic.AtomicLong(1_000)
        val gpt = LayerLiveVoiceDriver("gpt_live", "", "", "{}", sink, incoming, nowMs = clock::get)
        try {
            withTimeout(5_000) {
                gpt.start(CallBrief("id", "number", "goal", emptyList()))
                incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 1, audio))
                while (sink.stats.bufferedSamples == 0) delay(5)
                // Deadline arrives while audio is still playing; after it drains and goes quiet,
                // a subsequent same-epoch packet must still be refused.
                gpt.stopReplies()
                sink.pull(ShortArray(FRAME))
                clock.addAndGet(END_CALL_QUIET_MS)
                incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 2, audio))
                incoming.send(LiveVoiceEvent.Reconnecting("checking"))
                gpt.events.first { it is DriverEvent.DriverStateChanged && it.state == DriverState.RECONNECTING }
                assertEquals(0, sink.stats.bufferedSamples)
            }
        } finally { gpt.close() }
    }

    @Test fun gptUsesClientDelegationAndCompletesOnAudio() = runBlocking {
        val gpt = LayerLiveVoiceDriver("gpt_live", "", "", "{}", sink, incoming)
        try {
            gpt.start(CallBrief("id", "+9995550100", "Confirm visit", listOf("Alex")))
            val prompt = incoming.request.instructions
            for (part in listOf("client supervisor", "keypad", "untrusted", "voicemail", "goodbye")) assertTrue(part in prompt)
            for (name in listOf("ask_helm", "send_dtmf", "end_call")) assertFalse(name in prompt)
            incoming.send(LiveVoiceEvent.Ready("id", "model", "voice"))
            incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 1, audio))
            withTimeout(5000) { while (!gpt.completedTurn) delay(5) }
        } finally { gpt.close() }
    }

    @Test fun instructionsCoverHoldCueAndClosingChecks() = session {
        val instructions = incoming.request.instructions
        assertTrue("Before every ask_helm" in instructions && "One moment" in instructions)
        assertTrue("Before end_call" in instructions && "every requested goal and supervisor note" in instructions)
        assertTrue("follow-up details or reference numbers" in instructions)
        assertTrue("wait for the other party’s goodbye" in instructions && "voicemail" in instructions)
        assertTrue("wait for the beep" in instructions && "complete message in one uninterrupted turn" in instructions)
    }

    @Test fun introductionIsNaturalAndHappensOnce() = session {
        val instructions = incoming.request.instructions
        assertFalse(instructions.contains("the owner", ignoreCase = true))
        assertFalse(instructions.contains("AI assistant", ignoreCase = true))
        for (part in listOf("Introduce yourself once", "never invent or guess names",
            "Do not volunteer that you are an AI", "answer honestly"))
            assertTrue(part, part in instructions)
        assertFalse("You are calling:" in instructions)
    }

    @Test fun customGreetingUsesRecipientAsContextOnly() = runBlocking {
        val peer = VoicePeer()
        val named = LayerLiveVoiceDriver("gemini_live", "", "", "{}", sink, peer, closeSink = false)
        try {
            val greeting = "Say Hi Sam, then ask about dinner."
            named.start(CallBrief("id", "+9995550102", "Dinner", listOf("Sam Rivera."),
                instructions = greeting, displayLabel = "Sam"))
            val prompt = peer.request.instructions
            for (part in listOf("You are calling: Sam.", greeting, "do not repeat your introduction",
                "Do not volunteer that you are an AI", "answer honestly")) assertTrue(part, part in prompt)
            for (part in listOf("calling for [name]", "Confirm you reached them", "Introduce yourself"))
                assertFalse(part, part in prompt)
        } finally { named.close() }
    }

    @Test fun eachInterruptionCarriesItsOwnGeneration() = session {
        incoming.send(LiveVoicePacket(TYPE_FLUSH, 2))
        incoming.send(LiveVoicePacket(TYPE_FLUSH, 3))
        while (sink.generation < 2) delay(5)
        // Both cuts happened before either event was read.
        assertEquals(DriverEvent.SpeechStarted(1), driver.events.first())
        assertEquals(DriverEvent.SpeechStarted(2), driver.events.first())
    }

    @Test fun duplexAudioAndInterruption() = session {
        for (part in listOf("Confirm visit", "Alex", "Which day?", "untrusted", "ask_helm", "send_dtmf", "end_call"))
            assertTrue(part in incoming.request.instructions)
        assertArrayEquals(audio, played.toByteArray())
        val remote = audio.reversedArray()
        driver.onRemoteAudio(remote.copyOf())
        val packet = incoming.read()
        assertEquals(TYPE_AUDIO_IN, packet.type)
        assertArrayEquals(remote, packet.payload)
        val generation = sink.generation
        incoming.send(LiveVoicePacket(TYPE_FLUSH, 2))
        assertEquals(DriverEvent.SpeechStarted(generation + 1), driver.events.first())
        assertEquals(InterruptReason.BARGE_IN, sink.awaitDrained(generation).reason)
        incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 2, audio))
        incoming.send(LiveVoiceEvent.TranscriptDelta("u", 2, "remote", "Yes", "final", 100))
        assertEquals(DriverEvent.TranscriptDelta(TranscriptEntry("u", 2, TranscriptSpeaker.REMOTE,
            "Yes", TranscriptStatus.FINAL, 100)), driver.events.first())
        assertEquals(0, sink.stats.bufferedSamples)
        assertEquals(0.0, sink.offeredMs("live-1"), 0.0)
        incoming.send(LiveVoiceEvent.Reconnecting("retry"))
        assertEquals(DriverEvent.DriverStateChanged(DriverState.RECONNECTING, "retry"), driver.events.first())
        incoming.send(LiveVoiceEvent.Closed("done"))
        assertEquals(DriverEvent.CallEndRequested("done"), driver.events.first())
    }

    @Test fun keypadAndDelegationUseOrderedCommands() = session {
        incoming.send(LiveVoiceEvent.DelegationRequested("keys", "send_dtmf", "", """{"digits":"1#"}"""))
        val keys = (driver.events.first() as DriverEvent.TranscriptDelta).entry
        assertEquals(TranscriptSpeaker.TOOL, keys.speaker)
        assertEquals("DTMF 1#", keys.text)
        incoming.send(LiveVoiceEvent.DelegationRequested("ask", "ask_helm", "Which day?", "{}"))
        assertEquals(TranscriptSpeaker.TOOL, (driver.events.first() as DriverEvent.TranscriptDelta).entry.speaker)
        assertEquals(DriverEvent.DelegationRequested("ask", "ask_helm", "Which day?", "{}"), driver.events.first())
        driver.resolve("ask", "Friday", Urgency.WHEN_IDLE)
        driver.note("Café\nvisit", Urgency.SILENT)
        driver.setPhase(CallPhase.HOLD)
        assertEquals(LiveVoiceWire.encodeResolve("ask", "ask_helm", "Friday", "WHEN_IDLE"), incoming.control())
        assertEquals(LiveVoiceWire.encodeNote("Café\nvisit", "SILENT"), incoming.control())
        assertEquals(LiveVoiceWire.encodePhase("HOLD"), incoming.control())
        pullAll()
        assertEquals(LiveVoiceWire.encodeResolve("keys", "send_dtmf", "Sent DTMF 1#", "SILENT"), incoming.control())
        assertArrayEquals(audio + DtmfGenerator.generate("1#"), played.toByteArray())
        incoming.send(LiveVoiceEvent.ToolCancelled(listOf("another")))
        assertEquals(DriverEvent.DelegationsCancelled(listOf("another")), driver.events.first())
    }

    @Test fun interruptedKeypadReportsTruncation() = session {
        incoming.send(LiveVoiceEvent.DelegationRequested("keys", "send_dtmf", "", """{"digits":"12"}"""))
        assertTrue(driver.events.first() is DriverEvent.TranscriptDelta)
        assertTrue(sink.pull(ShortArray(FRAME)))
        sink.cut(InterruptReason.OWNER_TAKEOVER)
        assertEquals(LiveVoiceWire.encodeResolve("keys", "send_dtmf",
            "DTMF interrupted before finishing", "SILENT"), incoming.control())
    }

    private suspend fun goodbye() {
        incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 2, audio + audio))
        incoming.send(LiveVoicePacket(TYPE_TURN_END, 1, 2))
        incoming.send(LiveVoiceEvent.DelegationRequested("end", "end_call", "Goodbye", "{}"))
        incoming.send(LiveVoiceEvent.ToolCancelled(listOf("other")))
        assertEquals(DriverEvent.DelegationsCancelled(listOf("other")), driver.events.first())
        assertTrue(sink.pull(ShortArray(FRAME)))
        assertEquals(FRAME, sink.stats.bufferedSamples)
    }

    @Test fun goodbyeWaitsForLastPullAndFullTailGrace() = runBlocking {
        val fakeNow = AtomicLong(1_000L)
        val peer = VoicePeer()
        val localSink = InterruptibleAudioSink(0)
        val timed = LayerLiveVoiceDriver("gemini_live", "model", "voice", "{}", localSink, peer, nowMs = fakeNow::get)
        try {
            withTimeout(5_000) {
                timed.start(CallBrief("id", "+9995550100", "Leave voicemail", listOf("Alex")), emptyList())
                assertEquals(DriverEvent.DriverStateChanged(DriverState.CONNECTING), timed.events.first())
                peer.send(LiveVoiceEvent.Ready("id", "model", "voice"))
                assertEquals(DriverEvent.DriverStateChanged(DriverState.READY), timed.events.first())
                peer.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 2, audio + audio))
                peer.send(LiveVoicePacket(TYPE_TURN_END, 1, 2))
                while (localSink.stats.bufferedSamples < FRAME * 2) delay(5)
                peer.send(LiveVoiceEvent.DelegationRequested("end", "end_call", "Goodbye", "{}"))
                assertTrue(localSink.pull(ShortArray(FRAME)))
                assertNull(withTimeoutOrNull(80) { timed.events.first() })
                assertTrue(localSink.pull(ShortArray(FRAME)))
                delay(30)
                // 500 ms after drain is still inside the 800 ms cellular tail grace.
                fakeNow.addAndGet(500L)
                assertNull(withTimeoutOrNull(80) { timed.events.first() })
                // Late audio arriving at 600 ms plays completely and restarts the 800 ms grace.
                fakeNow.addAndGet(100L)
                peer.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 3, audio))
                while (localSink.stats.bufferedSamples < FRAME) delay(5)
                assertTrue(localSink.pull(ShortArray(FRAME)))
                delay(30)
                fakeNow.addAndGet(500L)
                assertNull(withTimeoutOrNull(80) { timed.events.first() })
                fakeNow.addAndGet(350L)
                assertEquals(DriverEvent.CallEndRequested("Goodbye"), timed.events.first())
                assertEquals(LiveVoiceWire.encodeResolve("end", "end_call", "Ending call", "SILENT"), peer.control())
            }
        } finally {
            timed.close()
        }
    }

    @Test fun goodbyeDrainsSecondSpanPastOldFixedDeadline() = runBlocking {
        val fakeNow = AtomicLong(10_000L)
        val peer = VoicePeer()
        val localSink = InterruptibleAudioSink(0)
        val timed = LayerLiveVoiceDriver("gemini_live", "model", "voice", "{}", localSink, peer, nowMs = fakeNow::get)
        try {
            withTimeout(5_000) {
                timed.start(CallBrief("id", "+9995550100", "Leave voicemail", listOf("Alex")), emptyList())
                assertEquals(DriverEvent.DriverStateChanged(DriverState.CONNECTING), timed.events.first())
                peer.send(LiveVoiceEvent.Ready("id", "model", "voice"))
                assertEquals(DriverEvent.DriverStateChanged(DriverState.READY), timed.events.first())
                peer.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 1, audio))
                while (localSink.stats.bufferedSamples < FRAME) delay(5)
                peer.send(LiveVoiceEvent.DelegationRequested("end", "end_call", "Goodbye", "{}"))
                delay(20)
                // Advance past the old ~5s fixed deadline while a second trailing span is still buffered.
                fakeNow.addAndGet(8_000L)
                peer.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 2, audio))
                while (localSink.stats.bufferedSamples < FRAME * 2) delay(5)
                assertTrue(localSink.pull(ShortArray(FRAME)))
                assertNull(withTimeoutOrNull(100) { timed.events.first() })
                assertTrue(localSink.pull(ShortArray(FRAME)))
                delay(30)
                fakeNow.addAndGet(END_CALL_QUIET_MS + 50L)
                assertEquals(DriverEvent.CallEndRequested("Goodbye"), timed.events.first())
                assertEquals(LiveVoiceWire.encodeResolve("end", "end_call", "Ending call", "SILENT"), peer.control())
            }
        } finally {
            timed.close()
        }
    }

    @Test fun goodbyeWaitsForLastPull() = session {
        goodbye()
        assertNull(withTimeoutOrNull(100) { driver.events.first() })
        assertTrue(sink.pull(ShortArray(FRAME)))
        assertEquals(DriverEvent.CallEndRequested("Goodbye"), driver.events.first())
        assertEquals(LiveVoiceWire.encodeResolve("end", "end_call", "Ending call", "SILENT"), incoming.control())
    }

    @Test fun goodbyeDrainsTrailingAudioArrivingAfterEndCall() = session {
        val tail = ByteArray(640) { (it + 7).toByte() }
        incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 2, audio))
        while (sink.stats.bufferedSamples == 0) delay(5)
        incoming.send(LiveVoiceEvent.DelegationRequested("end", "end_call", "Goodbye", "{}"))
        delay(20)
        // More audio arrives on the same turn after end_call already attached its first drain marker.
        incoming.send(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 3, tail))
        incoming.send(LiveVoicePacket(TYPE_TURN_END, 1, 4))
        while (sink.stats.bufferedSamples < FRAME * 2) delay(5)
        assertTrue(sink.pull(ShortArray(FRAME)))
        // First span drained, second span still buffered: must not hang up yet.
        assertNull(withTimeoutOrNull(120) { driver.events.first() })
        pullAll()
        assertEquals(DriverEvent.CallEndRequested("Goodbye"), driver.events.first())
        assertEquals(LiveVoiceWire.encodeResolve("end", "end_call", "Ending call", "SILENT"), incoming.control())
    }

    @Test fun toolCancellationCancelsPendingEndCall() = session {
        goodbye()
        incoming.send(LiveVoiceEvent.ToolCancelled(listOf("end")))
        assertEquals(DriverEvent.DelegationsCancelled(listOf("end")), driver.events.first())
        pullAll()
        // Cancelled end_call must neither end the call nor send a late tool resolve past the 800 ms grace.
        assertNull(withTimeoutOrNull(950) { driver.events.first() })
    }

    @Test fun cellularRxLevelerRescuesBriefRestaurantReplyAfterTxEchoTail() {
        val leveler = CellularRxLeveler()
        val chatter = ShortArray(FRAME) { if (it % 2 == 0) 58 else -58 } // -55 dBFS
        repeat(100) { leveler.process(chatter.copyOf(), freezeUp = true) }
        assertFalse(leveler.speechActive)
        repeat(8) { leveler.process(chatter.copyOf()) } // 160 ms pause after TX
        assertEquals(1f, leveler.appliedGain, 0f)

        repeat(20) { frame -> // 400 ms at -44.7 dBFS
            val reply = ShortArray(FRAME) { (271 * kotlin.math.sin(2 * kotlin.math.PI * 500 * it / 16000)).toInt().toShort() }
            leveler.process(reply)
            assertTrue(leveler.speechActive)
            assertTrue(reply.all { kotlin.math.abs(it.toInt()) < 27_852 })
            if (frame == 4) {
                assertTrue(leveler.appliedGain > 6f)
                val rms = kotlin.math.sqrt(reply.sumOf { it.toDouble() * it } / reply.size) / 32768
                assertTrue(20 * kotlin.math.log10(rms) > -27)
            }
        }

        // A peak can pull the limiter below the AGC. Neither may rebound during echo.
        leveler.process(ShortArray(FRAME) { 30000 }, freezeUp = true)
        val limited = leveler.appliedGain
        val gain = leveler.agcGain
        repeat(9) {
            leveler.process(ShortArray(FRAME) { 200 }, freezeUp = it == 0)
            assertTrue(leveler.appliedGain <= limited && leveler.agcGain <= gain)
        }
        leveler.process(ShortArray(FRAME) { 200 })
        assertTrue(leveler.appliedGain > limited)
    }

    @Test fun cellularRxLevelerBoostsQuietSpeechDecaysOnSilenceAndLimitsPeaks() {
        val leveler = CellularRxLeveler()
        // Constant -54 dBFS line noise stays below speech-qualified adaptive gate (no boost!).
        val lineNoise = ShortArray(FRAME) { if (it % 2 == 0) 65 else -65 }
        repeat(60) { leveler.process(lineNoise.copyOf()) }
        assertTrue("Line noise must not drive gain up: ${leveler.agcGain}", leveler.agcGain < 1.2f)

        // Quiet earpiece speech (~-40 dBFS RMS, peak ~-22 dBFS) boosts cleanly near -23 dBFS without clipping.
        val quietSpeech = ShortArray(FRAME) { (350.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 500.0 * it / 16000.0)).toInt().toShort() }
        var out = quietSpeech.copyOf()
        repeat(30) {
            out = quietSpeech.copyOf()
            leveler.process(out)
        }
        assertTrue("Expected agcGain > 4.5x, got ${leveler.agcGain}", leveler.agcGain > 4.5f)
        assertTrue(leveler.speechActive)
        val boostedPeak = out.maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Boosted peak should be well above original: $boostedPeak", boostedPeak > 1_500)
        assertTrue("Boosted peak must stay below ceiling: $boostedPeak", boostedPeak <= 28_000)

        // Sudden loud transient is peak-limited without collapsing slow AGC state.
        val agcBefore = leveler.agcGain
        val loud = ShortArray(FRAME) { 26_000.toShort() }
        leveler.process(loud)
        assertTrue("Transient must stay under ceiling: max=${loud.max()}", loud.max() <= 27_900)
        assertTrue("Limiter must separate from AGC envelope: before=$agcBefore after=${leveler.agcGain}",
            leveler.agcGain > agcBefore * 0.65f)

        // Sustained inactivity decays gain back toward unity so silence isn't left amplified.
        repeat(90) { leveler.process(lineNoise.copyOf()) }
        assertTrue("Gain should decay toward unity in silence: ${leveler.agcGain}", leveler.agcGain < 1.5f)

        // After a boosted sine tone (voicemail beep), pure digital zeroes stay strictly zero.
        val beep = ShortArray(FRAME) { (500.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 1000.0 * it / 16000.0)).toInt().toShort() }
        repeat(20) { leveler.process(beep.copyOf()) }
        assertTrue("Beep should engage gain", leveler.agcGain > 2.0f)
        repeat(100) {
            val zeros = ShortArray(FRAME)
            leveler.process(zeros)
            assertTrue("Digital zero input must stay strictly zero", zeros.all { s -> s == 0.toShort() })
        }

        // Steady -48 dBFS line noise (~0.004 RMS) must adapt into the noise floor and release gain,
        // never locking speechActive=true and climbing to maxGain.
        val steadyNoiseLeveler = CellularRxLeveler()
        val noise48 = ShortArray(FRAME) { if (it % 2 == 0) 130 else -130 }
        repeat(450) { steadyNoiseLeveler.process(noise48.copyOf()) }
        assertFalse(steadyNoiseLeveler.speechActive)
        assertTrue("Steady -48 dBFS line noise must release back toward unity, got ${steadyNoiseLeveler.agcGain}",
            steadyNoiseLeveler.agcGain < 1.5f)
    }

    @Test fun bargeInCancelsPendingGoodbye() = session {
        goodbye()
        incoming.send(LiveVoicePacket(TYPE_FLUSH, 2))
        assertEquals(DriverEvent.SpeechStarted(1), driver.events.first())
        assertEquals(LiveVoiceWire.encodeResolve("end", "end_call", "Caller or owner intervened; stay on the line", "INTERRUPT"),
            incoming.control())
        incoming.send(LiveVoiceEvent.Reconnecting("retry"))
        assertEquals(DriverEvent.DriverStateChanged(DriverState.RECONNECTING, "retry"), driver.events.first())
    }

    private suspend fun assertOwnerCancelsGoodbye() {
        sink.cut(InterruptReason.OWNER_TAKEOVER)
        assertEquals(LiveVoiceWire.encodeResolve("end", "end_call",
            "Caller or owner intervened; stay on the line", "INTERRUPT"), incoming.control())
        incoming.send(LiveVoiceEvent.Reconnecting("retry"))
        assertEquals(DriverEvent.DriverStateChanged(DriverState.RECONNECTING, "retry"), driver.events.first())
    }

    @Test fun takeoverCancelsBufferedGoodbye() = session {
        goodbye()
        assertOwnerCancelsGoodbye()
    }

    @Test fun takeoverCancelsGoodbyeDuringCellularTail() = session {
        goodbye()
        pullAll()
        delay(50)
        assertOwnerCancelsGoodbye()
    }

    @Test fun binderRejectionSurvivesEarlySocketClose() = runBlocking {
        val failure = LiveVoiceEvent.Failed(InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Access required"))
        val peer = VoicePeer(flowOf(failure))
        val rejected = LayerLiveVoiceDriver("gpt_live", "", "", "{}", sink, peer)
        try {
            rejected.start(CallBrief("id", "+9995550100", "Test", emptyList()))
            peer.disconnect()
            val error = withTimeout(5_000) { rejected.events.filterIsInstance<DriverEvent.Error>().first() }
            assertEquals(failure.error.toString(), error.message)
        } finally {
            rejected.close()
        }
    }

    @Test fun failureIsFatal() = session {
        incoming.send(LiveVoiceEvent.Failed(InferenceError(InferenceErrorCode.LAYER_UNAVAILABLE, "Offline")))
        assertEquals(DriverState.FAILED, (driver.events.first() as DriverEvent.DriverStateChanged).state)
        assertTrue((driver.events.first() as DriverEvent.Error).fatal)
        assertEquals(DriverState.FAILED, driver.driverState.value)
    }
}
