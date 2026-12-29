package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.*
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LayerLiveVoiceDriverTest {
    private val incoming = Channel<LiveVoiceEvent>(Channel.UNLIMITED)
    private val played = ByteArrayOutputStream()
    private val sink = InterruptibleAudioSink(0)
    private lateinit var request: LiveVoiceRequest
    private val audio = ByteArray(640) { it.toByte() }
    private val driver = LayerLiveVoiceDriver("gpt_live", "model", "voice", "{}", sink,
        LiveVoiceTransport {
            request = it
            // Robolectric backs createPipe with a regular file. Write before the first read sees EOF.
            ParcelFileDescriptor.AutoCloseOutputStream(it.agentPcmOutFd).use { out -> out.write(audio) }
            incoming.receiveAsFlow()
        })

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
                while (sink.stats.bufferedSamples == 0) delay(5)
                pullAll()
                test()
            }
        } finally {
            driver.close()
        }
    }

    @Test fun duplexAudioAndInterruption() = session {
        for (part in listOf("Confirm visit", "Alex", "Which day?", "untrusted", "ask_helm", "send_dtmf", "end_call"))
            assertTrue(part in request.instructions)
        assertArrayEquals(audio, played.toByteArray())
        val remote = audio.reversedArray()
        driver.onRemoteAudio(remote.copyOf())
        ParcelFileDescriptor.AutoCloseInputStream(request.remotePcmInFd).use { input ->
            while (input.available() < remote.size) delay(5)
            assertArrayEquals(remote, input.readBytes())
        }
        val generation = sink.generation
        incoming.send(LiveVoiceEvent.SpeechStarted)
        assertEquals(DriverEvent.SpeechStarted, driver.events.first())
        assertEquals(InterruptReason.BARGE_IN, sink.awaitDrained(generation).reason)
        incoming.send(LiveVoiceEvent.TranscriptDelta("u", 2, "remote", "Yes", "final", 100))
        assertEquals(DriverEvent.TranscriptDelta(TranscriptEntry("u", 2, TranscriptSpeaker.REMOTE,
            "Yes", TranscriptStatus.FINAL, 100)), driver.events.first())
        incoming.send(LiveVoiceEvent.Reconnecting("retry"))
        assertEquals(DriverEvent.DriverStateChanged(DriverState.RECONNECTING, "retry"), driver.events.first())
        incoming.send(LiveVoiceEvent.Closed("done"))
        assertEquals(DriverEvent.CallEndRequested("done"), driver.events.first())
    }

    @Test fun keypadAndDelegationUseOrderedJsonLines() = session {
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
        val expected = (LiveVoiceWire.encodeResolve("keys", "send_dtmf", "Sent DTMF 1#", "SILENT") +
            LiveVoiceWire.encodeResolve("ask", "ask_helm", "Friday", "WHEN_IDLE") +
            LiveVoiceWire.encodeNote("Café\nvisit", "SILENT") + LiveVoiceWire.encodePhase("HOLD")).toByteArray()
        ParcelFileDescriptor.AutoCloseInputStream(request.controlInFd).use { input ->
            while (input.available() < expected.size) delay(5)
            assertArrayEquals(expected, input.readBytes())
        }
        pullAll()
        sink.awaitDrained(sink.generation)
        assertArrayEquals(audio + DtmfGenerator.generate("1#"), played.toByteArray())
        incoming.send(LiveVoiceEvent.ToolCancelled(listOf("another")))
        assertEquals(DriverEvent.DelegationsCancelled(listOf("another")), driver.events.first())
        incoming.send(LiveVoiceEvent.DelegationRequested("end", "end_call", "Goodbye", "{}"))
        assertEquals(DriverEvent.CallEndRequested("Goodbye"), driver.events.first())
    }

    @Test fun bargeInCancelsPendingGoodbye() = session {
        sink.offer(AudioChunk(sink.generation, "bye", pcm16k = ByteArray(6400), endOfTurn = true))
        incoming.send(LiveVoiceEvent.DelegationRequested("end", "end_call", "Goodbye", "{}"))
        incoming.send(LiveVoiceEvent.SpeechStarted)
        assertEquals(DriverEvent.SpeechStarted, driver.events.first())
        ParcelFileDescriptor.AutoCloseInputStream(request.controlInFd).use { input ->
            while (input.available() == 0) delay(5)
            assertTrue(input.readBytes().decodeToString().contains("Interrupted"))
        }
        incoming.send(LiveVoiceEvent.Reconnecting("retry"))
        assertEquals(DriverEvent.DriverStateChanged(DriverState.RECONNECTING, "retry"), driver.events.first())
    }

    @Test fun failureIsFatal() = session {
        incoming.send(LiveVoiceEvent.Failed(InferenceError(InferenceErrorCode.LAYER_UNAVAILABLE, "Offline")))
        assertEquals(DriverState.FAILED, (driver.events.first() as DriverEvent.DriverStateChanged).state)
        assertTrue((driver.events.first() as DriverEvent.Error).fatal)
        assertEquals(DriverState.FAILED, driver.driverState.value)
    }
}
