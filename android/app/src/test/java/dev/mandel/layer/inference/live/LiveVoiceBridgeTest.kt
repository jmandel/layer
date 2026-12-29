package dev.mandel.layer.inference.live

import dev.mandel.layer.client.inference.LiveVoiceEvent
import dev.mandel.layer.client.inference.LiveVoiceWire
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class LiveVoiceBridgeTest {
    private class Socket(private val request: Request, val listener: WebSocketListener) : WebSocket {
        val sent = Channel<JSONObject>(Channel.UNLIMITED)
        var closed = false
        var cancelled = false
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = sent.trySend(JSONObject(text)).isSuccess
        override fun send(bytes: ByteString) = error("Unexpected binary request")
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() { cancelled = true }
        fun receive(text: String) = listener.onMessage(this, text)
        suspend fun next(type: String): JSONObject = sent.receive().also { assertEquals(type, it.getString("type")) }
    }

    private class Peer : WebSocket.Factory {
        val sockets = Channel<Socket>(Channel.UNLIMITED)
        val events = Channel<LiveVoiceEvent>(Channel.UNLIMITED)
        val audio = Channel<ByteArray>(Channel.RENDEZVOUS)
        val controls = Channel<ByteArray>(Channel.UNLIMITED)
        val output = Channel<ByteArray>(Channel.UNLIMITED)
        val pipes = VoicePipes(
            readAudio = { bytes -> audio.receive().also { it.copyInto(bytes) }.size },
            readControl = { bytes -> controls.receive().also { it.copyInto(bytes) }.size },
            writeAudio = { output.send(it) },
        )

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            Socket(request, listener).also { sockets.trySend(it) }

        fun emit(event: LiveVoiceEvent) { events.trySend(event) }
        suspend fun command(line: String) = controls.send(line.toByteArray())
    }

    private fun pcm(count: Int, sample: (Int) -> Int): ByteArray {
        val buffer = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) { buffer.putShort(sample(it).toShort()) }
        return buffer.array()
    }

    private val remote = pcm(640) { -1234 }
    private val cloud = pcm(960) { -1234 }
    private val encodedCloud = Base64.getEncoder().encodeToString(cloud)

    @Test
    fun streamingResamplingPreservesTimingAndWaveformAcrossOddBoundaries() {
        val tone = pcm(1600) { (16000 * sin(2 * PI * 440 * it / 16000)).toInt() }
        val up = PcmLiveResampler(16_000, 24_000)
        val converted = up.convert(tone.copyOfRange(0, 107)) + up.convert(tone.copyOfRange(107, tone.size))
        assertEquals(4800, converted.size)
        assertArrayEquals(PcmLiveResampler(16_000, 24_000).convert(tone), converted)
        val down = PcmLiveResampler(24_000, 16_000)
        val result = down.convert(converted.copyOfRange(0, 203)) + down.convert(converted.copyOfRange(203, 4800))
        assertEquals(tone.size, result.size)
        val original = ByteBuffer.wrap(tone).order(ByteOrder.LITTLE_ENDIAN)
        val actual = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
        // The first interpolation clamps the missing previous sample to the first input.
        assertTrue(abs(original.short - actual.short) < 500)
        while (original.hasRemaining()) assertTrue(abs(original.short - actual.short) < 100)
    }

    @Test
    fun gptLiveAudioDelegationHoldAndClose() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val config = LiveVoiceWire.WireRequest("gpt_live", optionsJson = """{"model":"bad","temperature":0.5}""")
            val bridge = GptLiveBridge(config, "test", "ws://localhost/live", peer, peer::emit)
            val job = launch { bridge.run(peer.pipes) }
            val ws = peer.sockets.receive()
            val session = ws.next("session.start").getJSONObject("session")
            assertEquals("client", session.getJSONObject("delegation").getString("type"))
            assertEquals("gpt-live-1.2", session.getString("model"))
            assertEquals(0.5, session.getDouble("temperature"), 0.0)
            assertEquals(24000, session.getJSONObject("audio").getJSONObject("format").getInt("rate"))
            ws.receive("""{"type":"session.started","session":{"id":"s"}}""")
            assertEquals(LiveVoiceEvent.Ready("s", "gpt-live-1.2", "marin"), peer.events.receive())
            peer.audio.send(remote.copyOfRange(0, 511))
            peer.audio.send(remote.copyOfRange(511, remote.size))
            assertArrayEquals(cloud, Base64.getDecoder().decode(ws.next("session.input_audio.append").getString("audio")))
            ws.receive("""{"type":"session.output_audio.delta","delta":"$encodedCloud"}""")
            assertArrayEquals(remote, peer.output.receive())
            ws.receive("""{"type":"session.delegation.created","delegation_id":"d","prompt":"Help"}""")
            val ask = peer.events.receive() as LiveVoiceEvent.DelegationRequested
            assertEquals("Help", ask.summary)
            peer.command(LiveVoiceWire.encodeResolve(ask.requestId, ask.kind, "yes", "WHEN_IDLE"))
            val response = ws.next("session.commentary.append")
            assertEquals("d", response.getString("delegation_id"))
            assertEquals("yes", response.getString("text"))
            peer.command(LiveVoiceWire.encodeNote("private", "SILENT"))
            ws.next("session.thinking.append")
            peer.command(LiveVoiceWire.encodePhase("HOLD"))
            ws.next("session.input_audio.mute")
            ws.next("session.instructions.append")
            // A second read proves the first held frame was queued before unmuting.
            peer.audio.send(ByteArray(1280))
            peer.audio.send(ByteArray(0))
            peer.command(LiveVoiceWire.encodePhase("ACTIVE"))
            ws.next("session.input_audio.unmute")
            ws.next("session.instructions.append")
            ws.receive("""{"type":"session.input_audio_transcription.delta","delta":"Hi"}""")
            ws.receive("""{"type":"session.input_audio_transcription.done"}""")
            val partial = peer.events.receive() as LiveVoiceEvent.TranscriptDelta
            val final = peer.events.receive() as LiveVoiceEvent.TranscriptDelta
            assertEquals(partial.utteranceId, final.utteranceId)
            assertEquals("FINAL", final.status)
            assertEquals("Hi", final.text)
            peer.command(LiveVoiceWire.encodeClose("done"))
            ws.next("session.close")
            job.join()
            assertTrue(ws.closed)
        }
    }

    @Test
    fun providerErrorDoesNotEchoDiagnosticDetails() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val bridge = GptLiveBridge(LiveVoiceWire.WireRequest("gpt_live"), "test", factory = peer, emit = peer::emit)
            val job = launch { bridge.run(peer.pipes) }
            val ws = peer.sockets.receive()
            ws.next("session.start")
            ws.receive("""{"type":"error","error":{"message":"sensitive diagnostic"}}""")
            val failure = peer.events.receive() as LiveVoiceEvent.Failed
            assertTrue("sensitive" !in failure.error.message)
            job.join()
            assertTrue(ws.closed)
        }
    }

    @Test
    fun geminiAudioNonBlockingCallsCancellationAndResumption() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val bridge = GeminiLiveBridge(LiveVoiceWire.WireRequest("gemini_live"), "test", "ws://localhost/ws", peer, peer::emit)
            val job = launch { bridge.run(peer.pipes) }
            val ws = peer.sockets.receive()
            val setup = ws.sent.receive().getJSONObject("setup")
            assertTrue(setup.getJSONObject("contextWindowCompression").has("slidingWindow"))
            assertEquals(0, setup.getJSONObject("sessionResumption").length())
            val tools = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
            assertEquals(3, tools.length())
            for (i in 0..2) assertEquals("NON_BLOCKING", tools.getJSONObject(i).getString("behavior"))
            ws.receive("""{"setupComplete":{}}""")
            assertTrue(peer.events.receive() is LiveVoiceEvent.Ready)
            peer.audio.send(remote)
            val chunk = ws.sent.receive().getJSONObject("realtimeInput").getJSONArray("mediaChunks").getJSONObject(0)
            assertEquals("audio/pcm;rate=16000", chunk.getString("mimeType"))
            assertArrayEquals(remote, Base64.getDecoder().decode(chunk.getString("data")))
            ws.receive("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$encodedCloud"}}]}}}""")
            assertArrayEquals(remote, peer.output.receive())
            ws.receive("""{"serverContent":{"interrupted":true,"inputTranscription":{"text":"Hi"},"turnComplete":true}}""")
            assertEquals(LiveVoiceEvent.SpeechStarted, peer.events.receive())
            assertEquals("REMOTE", (peer.events.receive() as LiveVoiceEvent.TranscriptDelta).speaker)
            assertEquals("FINAL", (peer.events.receive() as LiveVoiceEvent.TranscriptDelta).status)
            ws.receive("""{"toolCall":{"functionCalls":[{"name":"ask_helm","id":"x","args":{"prompt":"When?"}}]}}""")
            val call = peer.events.receive() as LiveVoiceEvent.DelegationRequested
            assertEquals("When?", call.summary)
            peer.command(LiveVoiceWire.encodeResolve(call.requestId, call.kind, "now", "INTERRUPT"))
            val response = ws.sent.receive().getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
            assertEquals("INTERRUPT", response.getString("scheduling"))
            assertEquals("x", response.getString("id"))
            assertEquals("now", response.getJSONObject("response").getString("result"))
            ws.receive("""{"toolCallCancellation":{"ids":["x"]}}""")
            assertEquals(LiveVoiceEvent.ToolCancelled(listOf("x")), peer.events.receive())
            ws.receive("""{"sessionResumptionUpdate":{"newHandle":"resume"}}""")
            assertEquals(LiveVoiceEvent.ResumptionToken("resume"), peer.events.receive())
            ws.receive("""{"goAway":{}}""")
            assertEquals(LiveVoiceEvent.Reconnecting("goAway"), peer.events.receive())
            val resumed = peer.sockets.receive()
            assertTrue(ws.closed)
            val next = resumed.sent.receive().getJSONObject("setup")
            assertEquals("resume", next.getJSONObject("sessionResumption").getString("handle"))
            peer.audio.send(remote)
            peer.audio.send(ByteArray(0))
            ws.listener.onClosed(ws, 1000, "")
            resumed.receive("""{"setupComplete":{}}""")
            assertTrue(peer.events.receive() is LiveVoiceEvent.Ready)
            val replay = resumed.sent.receive().getJSONObject("realtimeInput").getJSONArray("mediaChunks").getJSONObject(0)
            assertArrayEquals(remote, Base64.getDecoder().decode(replay.getString("data")))
            job.cancelAndJoin()
            assertTrue(resumed.cancelled)
        }
    }
}
