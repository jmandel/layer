package dev.mandel.layer.helm.call

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test

internal class TestSynth(private val spoken: Channel<String>? = null) : SpeechSynthesizer {
    override suspend fun speakToSink(
        text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink,
    ): Boolean {
        spoken?.send(text)
        sink.offer(AudioChunk(generation, itemId, pcm16k = ByteArray(1280) { 12 }))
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

    @Test fun routeAndDetectOverRealPipes() = runBlocking {
        val spoken = Channel<String>(Channel.UNLIMITED)
        val exchange = VirtualExchange({ TestSynth(spoken) })
        val cellular = AtomicInteger()
        fun route() = RoutingCallTransport({ cellular.incrementAndGet(); LoopbackCallTransport() }, exchange)
        val test = route()
        try {
            withTimeout(5000) {
                val pipes = test.open("test", "+999 555-0100")
                test.setControl(AudioControl(monitor = false))
                assertEquals(CallState.ACTIVE, test.state.value)
                assertTrue(spoken.receive().contains("Echo"))
                InterruptibleAudioSink(pipes.txOut).use { sink ->
                    sink.offer(AudioChunk(0, "test", pcm16k = DtmfGenerator.generate("#")))
                    assertEquals("Detected tone #", spoken.receive())
                }
            }
        } finally { test.hangup() }
        assertEquals(CallState.ENDED, test.state.value)
        assertTrue(runCatching { route().open("unknown", "+9995550199") }.isFailure)
        assertEquals(0, cellular.get())
        val outside = route()
        outside.open("outside", "+14155551234")
        assertEquals(1, cellular.get())
        outside.hangup()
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
        val transport = exchange.openTransport("+9995550102")
        transport.setControl(AudioControl(monitor = false))
        try {
            withTimeout(8000) {
                val pipes = transport.open("test", "+9995550102")
                val drain = launch(Dispatchers.IO) {
                    val frame = ByteArray(640)
                    runCatching { while (isActive && pipes.rxIn.read(frame) >= 0) Unit }
                }
                try {
                    InterruptibleAudioSink(pipes.txOut).use { sink ->
                        assertTrue(spoken.receive().contains("scheduling"))
                        for (expected in listOf("Maya", "30 minutes")) {
                            // An ignored turn, 500 ms of silence, then the actual request.
                            val speech = ByteArray(9600) { 18 }
                            sink.offer(AudioChunk(0, expected, pcm16k = speech + ByteArray(16000) + speech))
                            assertTrue(spoken.receive().contains(expected))
                        }
                    }
                } finally {
                    drain.cancel()
                    transport.hangup()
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
