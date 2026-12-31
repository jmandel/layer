package dev.mandel.layer.helm.call

import dev.mandel.layer.helm.call.VirtualPeerSpec.TimelineStep
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test

internal class TestSynth(private val spoken: Channel<String>? = null) : SpeechSynthesizer {
    override suspend fun speakToSink(
        text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink,
    ): Boolean {
        spoken?.send(text)
        sink.offer(AudioChunk(generation, itemId, pcm16k = ByteArray(1280) { 12 }, endOfTurn = true))
        return true
    }
    override fun close() {}
}

class VirtualExchangeTest {
    @Test fun directoryAndAllocation() {
        val exchange = VirtualExchange()
        assertEquals((0..3).map { "+999555010$it" }, exchange.directory().map { it.number })
        assertFalse(exchange.release("+9995550100"))
        val line = exchange.allocate("test", VirtualPeerSpec.Scripted("Hello"))
        assertEquals("+9995550200", line.number)
        assertTrue(line in exchange.directory())
        assertThrows(IllegalArgumentException::class.java) {
            exchange.allocate("duplicate", VirtualPeerSpec.Echo, line.number)
        }
        assertThrows(IllegalArgumentException::class.java) {
            exchange.allocate("invalid", VirtualPeerSpec.Echo, "+14155551234")
        }
        assertTrue(exchange.release(line.number))
        assertFalse(exchange.release(line.number))
        assertEquals(4, exchange.directory().size)
    }

    @Test(timeout = 3000) fun fullMonitorWithoutAConsumerCannotPaceTheLine() {
        val line = VirtualExchange().openLine("+9995550100") as VirtualLine
        val port = FramePort { seq, _, tx -> tx.fill((seq + 1).toShort()) }
        // No open() and no monitor consumer. Every tick after the eighth must evict a frame.
        repeat(2000) { i ->
            line.tick(i.toLong(), port) { bytes ->
                assertEquals(i + 1, bytes.sample(0))
                assertEquals(i + 1, bytes.sample(FRAME - 1))
            }
        }
    }

    @Test fun timelinePlaysPcmAndWaitsForTheRightDigitWithoutSpeechServices() = runBlocking {
        val exchange = VirtualExchange()
        val pcm = ByteArray(FRAME * 4) { 7 }
        val fixture = exchange.allocate("fixture", VirtualPeerSpec.Timeline(listOf(
            TimelineStep.PlayPcm(pcm), TimelineStep.WaitDtmf('1'),
            TimelineStep.PlayTone(440, 20), TimelineStep.Hangup, TimelineStep.PlayPcm(pcm),
        )))
        val line = exchange.openLine(fixture.number)
        val caller = InterruptibleAudioSink()
        val received = Channel<ByteArray>(Channel.UNLIMITED)
        try {
            withTimeout(4_000) {
                line.setControl(AudioControl(monitor = false))
                line.open("fixture", fixture.number) { _, rx, tx ->
                    if (rx.any { it != 0.toShort() }) {
                        received.trySend(ByteArray(FRAME * 2).also { rx.encode(it) })
                    }
                    caller.pull(tx)
                }
                assertArrayEquals(pcm, received.receive() + received.receive())
                caller.offer(AudioChunk(0, "wrong", pcm16k = DtmfGenerator.generate("2"), endOfTurn = true))
                caller.awaitDrained(0)
                assertEquals(CallState.ACTIVE, line.state.value)
                assertTrue(received.tryReceive().isFailure)
                caller.offer(AudioChunk(0, "right", pcm16k = DtmfGenerator.generate("1"), endOfTurn = true))
                assertTrue(received.receive().rms() > .01f)
                line.state.first { it == CallState.ENDED }
                assertTrue(received.tryReceive().isFailure)
            }
        } finally { line.hangup() }
    }

    @Test fun timelineBargeInSpeechAndPauseUseOnlyClockFrames() = runBlocking {
        val fixture = VirtualExchange().allocate("speech", VirtualPeerSpec.Timeline(listOf(
            TimelineStep.PlayPcm(ByteArray(FRAME * 20) { 7 }, allowBargeIn = true),
            TimelineStep.WaitSpeech(minSpeechMs = 40),
            TimelineStep.Pause(40),
            TimelineStep.PlayTone(440, 20),
            TimelineStep.Hangup,
        )))
        val sink = InterruptibleAudioSink()
        val runner = VirtualPeerRunner("fixture", fixture, lazy { error("Unexpected TTS") }, sink,
            PeerSpeechRecognizer { error("Unexpected ASR") }, null, { error("Unexpected live voice") })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { runner.run() }
        val rx = ShortArray(FRAME)
        fun tick(level: Byte): Boolean {
            val played = sink.pull(rx)
            runner.accept(ByteArray(FRAME * 2) { level })
            return played
        }
        assertFalse(tick(0))
        assertTrue(tick(18))
        assertEquals(0x0707, rx.first().toInt())
        assertFalse(tick(18))
        assertFalse(tick(0))
        assertFalse(tick(0))
        assertTrue(tick(0))
        assertTrue(rx.rms() > .01f)
        withTimeout(1_000) { job.join() }
    }

    @Test fun detectOverSingleClock() = runBlocking {
        val spoken = Channel<String>(Channel.UNLIMITED)
        val exchange = VirtualExchange({ TestSynth(spoken) })
        val test = exchange.openLine("+999 555-0100")
        val sink = InterruptibleAudioSink()
        try {
            withTimeout(5000) {
                test.setControl(AudioControl(monitor = false))
                test.open("test", "+999 555-0100") { _, _, tx -> sink.pull(tx) }
                assertEquals(CallState.ACTIVE, test.state.value)
                assertTrue(spoken.receive().contains("Echo"))
                sink.offer(AudioChunk(0, "test", pcm16k = DtmfGenerator.generate("#"), endOfTurn = true))
                assertEquals("Detected tone #", spoken.receive())
            }
        } finally { test.hangup() }
        assertEquals(CallState.ENDED, test.state.value)
        assertThrows(IllegalArgumentException::class.java) { exchange.openLine("+9995550199") }
        Unit
    }

    @Test fun peerIgnoresOnlyBlankOrStandaloneHoldPhrases() {
        for (text in listOf("  ", "...", "One moment.", "JUST a moment!", "Just a moment while I check on that.", "Hold   on", "One, second…")) {
            assertTrue(text, isEmptyOrHoldFiller(text))
        }
        assertFalse(isEmptyOrHoldFiller("One moment, I need an appointment."))
        assertFalse(isEmptyOrHoldFiller("One second opinion"))
    }

    @Test fun cedarSpeechFlowsThroughPeerRecognizerAndOfflineDesk() = runBlocking {
        val spoken = Channel<String>(Channel.UNLIMITED)
        val utterances = ArrayDeque(listOf("", "schedule an appointment", "One moment.", "quick checkup"))
        val exchange = VirtualExchange({ TestSynth(spoken) }, PeerSpeechRecognizer { pcm ->
            check(pcm.rms() > .01f)
            utterances.removeFirst()
        }, liveVoiceProviders = { emptySet() })
        val transport = exchange.openLine("+9995550102")
        transport.setControl(AudioControl(monitor = false))
        try {
            withTimeout(10_000) {
                val sink = InterruptibleAudioSink()
                transport.open("test", "+9995550102") { _, _, tx -> sink.pull(tx) }
                assertTrue(spoken.receive().contains("scheduling"))
                for (expected in listOf("Maya", "30 minutes")) {
                    // An ignored turn, 900 ms of silence, then the actual request.
                    val speech = ByteArray(9600) { 18 }
                    sink.offer(AudioChunk(0, expected, pcm16k = speech + ByteArray(28800) + speech))
                    assertTrue(spoken.receive().contains(expected))
                }
            }
        } finally { transport.hangup() }
    }

    @Test fun apexRetriesWrongLengthAndAcceptsEightBirthDigits() {
        for (choice in "234") {
            val ivr = ApexIvr()
            assertTrue(ivr.greeting.contains("English"))
            assertTrue(ivr.press('1')!!.contains("prescriptions"))
            assertTrue(ivr.press(choice)!!.contains("6-digit"))
            for (digits in listOf("12", "0000000")) {
                digits.forEach { assertNull(ivr.press(it)) }
                assertTrue(ivr.press('#')!!.contains("invalid"))
            }
            "000000".forEach { assertNull(ivr.press(it)) }
            assertTrue(ivr.press('#')!!.contains("8-digit"))
            "0000000".forEach { assertNull(ivr.press(it)) }
            assertFalse(ivr.complete)
            assertTrue(ivr.press('0')!!.contains("hold"))
            assertTrue(ivr.complete)
        }
    }

    @Test fun offlineDentalTriageAndInsurance() {
        val desk = CedarDesk()
        assertTrue(desk.reply("crown prep and insurance").contains("90 minutes"))
        assertTrue(desk.reply("Friday").contains("carrier"))
        assertTrue(desk.reply("Test plan").contains("member ID"))
        assertTrue(desk.reply("test").contains("group number"))
        assertTrue(desk.reply("unknown").contains("date of birth"))
        val result = desk.reply("test")
        for (part in listOf("C S D, 4 8 2 9", "10 minutes early", "Friday", "90 minutes", "Test plan"))
            assertTrue(result.contains(part))
    }
}
