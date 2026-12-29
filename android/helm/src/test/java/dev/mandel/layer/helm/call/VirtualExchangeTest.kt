package dev.mandel.layer.helm.call

import kotlinx.coroutines.*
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
        for (text in listOf("  ", "...", "One moment.", "JUST a moment!", "Hold   on", "One, second…")) {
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
        })
        val transport = exchange.openLine("+9995550102")
        transport.setControl(AudioControl(monitor = false))
        try {
            withTimeout(8000) {
                val sink = InterruptibleAudioSink()
                transport.open("test", "+9995550102") { _, _, tx -> sink.pull(tx) }
                assertTrue(spoken.receive().contains("scheduling"))
                for (expected in listOf("Maya", "30 minutes")) {
                    // An ignored turn, 500 ms of silence, then the actual request.
                    val speech = ByteArray(9600) { 18 }
                    sink.offer(AudioChunk(0, expected, pcm16k = speech + ByteArray(16000) + speech))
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
