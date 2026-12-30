package dev.mandel.layer.inference.live

import dev.mandel.layer.client.inference.*
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveVoiceBridgeTest {
    private class Socket(private val request: Request, val listener: WebSocketListener) : WebSocket {
        val sent = Channel<JSONObject>(Channel.UNLIMITED)
        var closed = false
        var cancelled = false
        override fun request() = request
        @Volatile var queued = 0L
        override fun queueSize() = queued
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
        private val fromLayer = PipedInputStream(65536)
        private val toLayer = PipedInputStream(65536)
        val channel = LiveVoiceChannel(toLayer, PipedOutputStream(fromLayer))
        private val helm = LiveVoiceChannel(fromLayer, PipedOutputStream(toLayer))

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            Socket(request, listener).also { sockets.trySend(it) }

        suspend fun read(type: Int) = runInterruptible(Dispatchers.IO) {
            checkNotNull(helm.read()).also { assertEquals(type, it.type) }
        }
        suspend fun event() = read(TYPE_EVENT).event()
        fun audio(bytes: ByteArray) = helm.write(LiveVoicePacket(TYPE_AUDIO_IN, payload = bytes))
        fun eof() = helm.write(LiveVoicePacket(TYPE_AUDIO_IN_EOF))
        fun command(json: String) = helm.write(LiveVoicePacket(TYPE_CONTROL, payload = json.encodeToByteArray()))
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
        assertArrayEquals(PcmLiveResampler(24_000, 16_000).convert(converted), result)
    }

    @Test
    fun lineRatesPreserveDcAndExactSampleCounts() {
        for (rate in listOf(8_000, 24_000, 48_000)) {
            for ((src, dst) in listOf(rate to 16_000, 16_000 to rate)) {
                val filter = PcmLiveResampler(src, dst)
                val input = pcm(src / 10) { -1234 }
                val result = filter.convert(input.copyOf(1)) + filter.convert(input.copyOfRange(1, input.size))
                assertArrayEquals(pcm(dst / 10) { -1234 }, result)
            }
        }
    }

    @Test
    fun downsamplingPassesVoiceAndRejectsAliasedTone() {
        for (hz in listOf(440, 10_000)) {
            val tone = pcm(2400) { (16000 * sin(2 * PI * hz * it / 24000)).toInt() }
            val filter = PcmLiveResampler(24_000, 16_000)
            val result = tone.asList().chunked(37).fold(byteArrayOf()) { out, part ->
                out + filter.convert(part.toByteArray())
            }
            assertArrayEquals(PcmLiveResampler(24_000, 16_000).convert(tone), result)
            val samples = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            assertEquals(1600, samples.limit())
            // Output sample i corresponds to input (i+1)*1.5 - 18.
            for (i in 32 until samples.limit()) {
                val expected = if (hz == 440) sin(2 * PI * hz * (i - 11) / 16000) else 0.0
                assertTrue(abs(samples[i] / 16000.0 - expected) < 0.02)
            }
        }
    }

    @Test
    fun gptRejectsUnsupportedSpeechEagerness() = runBlocking {
        withTimeout(5000) {
            for (value in listOf(0.7, "urgent", "HIGH")) {
                val peer = Peer()
                val options = JSONObject().put("speech_eagerness", value)
                val config = LiveVoiceWire.WireRequest("gpt_live", optionsJson = options.toString())
                val bridge = GptLiveBridge(config, "test", factory = peer)
                val job = launch { bridge.run(peer.channel) }
                val session = peer.sockets.receive().next("session.start").getJSONObject("session")
                assertFalse(session.has("speech_eagerness"))
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun gptLiveAudioDelegationHoldAndClose() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val config = LiveVoiceWire.WireRequest("gpt_live", optionsJson = """{"model":"bad","temperature":0.5,"speech_eagerness":"high"}""")
            val bridge = GptLiveBridge(config, "test", "ws://localhost/live", peer)
            val job = launch { bridge.run(peer.channel) }
            val ws = peer.sockets.receive()
            val session = ws.next("session.start").getJSONObject("session")
            assertEquals("client", session.getJSONObject("delegation").getString("type"))
            assertEquals("gpt-live-1.2", session.getString("model"))
            assertFalse(session.has("temperature"))
            assertEquals("high", session.getString("speech_eagerness"))
            assertEquals(24000, session.getJSONObject("audio").getJSONObject("format").getInt("rate"))
            ws.receive("""{"type":"session.started","session":{"id":"s"}}""")
            assertEquals(LiveVoiceEvent.Ready("s", "gpt-live-1.2", "marin"), peer.event())
            peer.audio(remote.copyOfRange(0, 511))
            peer.audio(remote.copyOfRange(511, remote.size))
            assertArrayEquals(cloud, Base64.getDecoder().decode(ws.next("session.input_audio.append").getString("audio")))
            ws.receive("""{"type":"session.output_audio.delta","delta":"$encodedCloud"}""")
            val audio = peer.read(TYPE_AUDIO_OUT)
            assertEquals(1L, audio.epoch)
            assertEquals(1L, audio.seq)
            assertArrayEquals(remote, audio.payload)
            ws.receive("""{"type":"error","error":{"message":"bad command"}}""")
            ws.receive("""{"type":"session.delegation.created","delegation":{"id":" ","target":"client"}}""")
            ws.receive("""{"type":"session.delegation.created","delegation":{"id":"x","target":"server"}}""")
            ws.receive("""{"type":"session.delegation.created","delegation":{"id":"d123","type":"delegation","target":"client"}}""")
            assertEquals(LiveVoiceEvent.DelegationRequested("d123", "ask_helm", "", "{}"), peer.event())
            ws.receive("""{"type":"session.delegation.created","delegation_id":"d","prompt":"Help"}""")
            val ask = peer.event() as LiveVoiceEvent.DelegationRequested
            assertEquals("Help", ask.summary)
            assertEquals("ask_helm", ask.kind)
            for ((urgency, channel) in listOf("WHEN_IDLE" to "commentary", "INTERRUPT" to "commentary", "SILENT" to "thinking")) {
                peer.command(LiveVoiceWire.encodeNote("private", urgency))
                val note = ws.next(if (urgency == "SILENT") "session.thinking.append" else "session.instructions.append")
                assertEquals("private", note.getString("content"))
                assertFalse(note.has("text"))
                assertTrue(note.has("delegation_id") && note.isNull("delegation_id"))

                peer.command(LiveVoiceWire.encodeResolve(ask.requestId, ask.kind, "yes", urgency))
                val response = ws.next("session.$channel.append")
                assertEquals("d", response.getString("delegation_id"))
                assertEquals("yes", response.getString("content"))
                assertFalse(response.has("text"))
            }
            for ((field, kind) in listOf("name" to "send_dtmf", "kind" to "end_call", "action" to "send_dtmf")) {
                ws.receive("""{"type":"delegation.created","delegation":{"id":"$field","$field":"$kind","arguments":{"digits":"1"}}}""")
                val request = peer.event() as LiveVoiceEvent.DelegationRequested
                assertEquals("ask_helm", request.kind)
                assertEquals("", request.summary)
            }
            peer.command(LiveVoiceWire.encodePhase("HOLD"))
            ws.next("session.input_audio.mute")
            val holdInst = ws.next("session.instructions.append")
            assertEquals("Call phase: HOLD", holdInst.getString("content"))
            assertFalse(holdInst.has("text"))
            assertTrue(holdInst.has("delegation_id") && holdInst.isNull("delegation_id"))
            peer.audio(ByteArray(1280))
            peer.command(LiveVoiceWire.encodePhase("ACTIVE"))
            ws.next("session.input_audio.unmute")
            val activeInst = ws.next("session.instructions.append")
            assertEquals("Call phase: ACTIVE", activeInst.getString("content"))
            assertFalse(activeInst.has("text"))
            val number = "12345678901234"
            val longAnswer = "word ".repeat(239) + number + "  \n" + "😀".repeat(2000)
            peer.command(LiveVoiceWire.encodeResolve("d123", "ask_helm", longAnswer, "SILENT"))
            val chunks = mutableListOf<String>()
            while (chunks.sumOf { it.length } < longAnswer.length) {
                val part = ws.next("session.thinking.append")
                assertEquals("d123", part.getString("delegation_id"))
                val content = part.getString("content")
                assertTrue(content.toByteArray().size in 1..1200)
                chunks.add(content)
            }
            assertTrue(chunks.size > 1)
            assertTrue(chunks.any { number in it })
            assertEquals(longAnswer, chunks.joinToString(""))

            suspend fun delta() = peer.event() as LiveVoiceEvent.TranscriptDelta
            ws.receive("""{"type":"session.input_transcript.delta","delta":"Hi","start_ms":0,"end_ms":300}""")
            val remoteId = delta().utteranceId
            ws.receive("""{"type":"session.output_audio.delta","delta":"$encodedCloud"}""")
            peer.read(TYPE_AUDIO_OUT)
            ws.receive("""{"type":"session.output_transcript.delta","delta":"Hello","start_ms":200,"end_ms":500}""")
            assertEquals("AGENT", delta().speaker)
            ws.receive("""{"type":"session.input_audio_transcription.delta","delta":" there","start_ms":310,"end_ms":600}""")
            val overlap = delta()
            assertEquals(remoteId, overlap.utteranceId)
            assertEquals("Hi there", overlap.text)
            ws.receive("""{"type":"session.output_transcript.delta","delta":"!","start_ms":750,"end_ms":800}""")
            assertEquals("Hello!", delta().text)
            ws.receive("""{"type":"session.input_transcript.delta","delta":" again","start_ms":850,"end_ms":900}""")
            val continued = delta()
            assertEquals(remoteId, continued.utteranceId)
            assertEquals("Hi there again", continued.text)
            ws.receive("""{"type":"session.output_transcript.delta","delta":" Yes","start_ms":1250,"end_ms":1300}""")
            val final = delta()
            assertEquals(remoteId, final.utteranceId)
            assertEquals("FINAL", final.status)
            assertEquals("Hello! Yes", delta().text)
            ws.receive("""{"type":"session.output_audio_transcription.delta","delta":"Next","start_ms":2400}""")
            assertEquals("FINAL", delta().status)
            assertEquals("Next", delta().text)
            peer.command(LiveVoiceWire.encodeClose("done"))
            ws.next("session.close")
            job.join()
            assertTrue(ws.closed)
        }
    }

    @Test
    fun gptEofKeepsLateRemoteCaptionWithoutStartingMoreSpeech() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val bridge = GptLiveBridge(LiveVoiceWire.WireRequest("gpt_live"), "test", factory = peer)
            val job = launch { bridge.run(peer.channel) }
            val ws = peer.sockets.receive()
            ws.next("session.start")
            ws.receive("""{"type":"session.started","id":"s"}""")
            assertTrue(peer.event() is LiveVoiceEvent.Ready)
            peer.audio(remote.copyOf(318))
            peer.eof()
            assertTrue(ws.next("session.input_audio.append").getString("audio").isNotEmpty())
            ws.receive("""{"type":"session.output_audio.delta","delta":"$encodedCloud"}""")
            ws.receive("""{"type":"session.input_transcript.delta","delta":"Bye"}""")
            assertEquals("Bye", (peer.event() as LiveVoiceEvent.TranscriptDelta).text)
            assertEquals(LiveVoiceEvent.Closed("eof"), peer.event())
            job.join()
        }
    }

    @Test
    fun geminiMimeTypeNamesTheSampleRate() {
        for ((mime, rate) in listOf(
            "audio/pcm;rate=24000" to 24_000, "audio/pcm; rate=16000" to 16_000, "audio/pcm;RATE=48000;channels=1" to 48_000,
            "audio/pcm" to 24_000, "audio/pcm;rate=" to 24_000, "audio/pcm;bitrate=16000" to 24_000,
        )) assertEquals(mime, rate, pcmRate(mime))
    }

    @Test
    fun geminiResamplesFromTheRateItIsSent() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val bridge = GeminiLiveBridge(LiveVoiceWire.WireRequest("gemini_live"), "test", factory = peer)
            val job = launch { bridge.run(peer.channel) }
            val ws = peer.sockets.receive()
            ws.receive("""{"setupComplete":{}}""")
            assertTrue(peer.event() is LiveVoiceEvent.Ready)
            fun send(rate: Int) = ws.receive("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":
                {"mimeType":"audio/pcm;rate=$rate","data":"$encodedCloud"}}]}}}""")
            // 960 samples in: the 16 kHz output length shows which rate was used.
            for ((rate, samples) in listOf(24_000 to 640, 16_000 to 960, 48_000 to 320, 24_000 to 640)) {
                send(rate)
                assertEquals(samples * 2, peer.read(TYPE_AUDIO_OUT).payload.size)
            }
            ws.receive("""{"serverContent":{"interrupted":true}}""")
            peer.read(TYPE_FLUSH)
            send(44_100)
            assertTrue("44100" in (peer.event() as LiveVoiceEvent.Failed).error.message)
            job.join()
        }
    }

    @Test
    fun providerErrorDoesNotEchoDiagnosticDetails() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val bridge = GptLiveBridge(LiveVoiceWire.WireRequest("gpt_live"), "test", factory = peer)
            val job = launch { bridge.run(peer.channel) }
            val ws = peer.sockets.receive()
            ws.next("session.start")
            ws.receive("""{"type":"error","error":{"message":"sensitive diagnostic"}}""")
            val failure = peer.event() as LiveVoiceEvent.Failed
            assertTrue("sensitive" !in failure.error.message)
            job.join()
            assertTrue(ws.closed)
        }
    }

    @Test
    fun geminiAudioNonBlockingCallsCancellationAndResumption() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val options = """{"generationConfig":{"thinkingConfig":{"thinkingLevel":"LOW","thinkingBudget":3},"temperature":1},
                "realtimeInputConfig":{"automaticActivityDetection":{"disabled":true,"silenceDurationMs":450},"activityHandling":"NO_INTERRUPTION"}}"""
            val config = LiveVoiceWire.WireRequest("gemini_live", optionsJson = options)
            val bridge = GeminiLiveBridge(config, "test", "ws://localhost/ws", peer)
            val job = launch { bridge.run(peer.channel) }
            val ws = peer.sockets.receive()
            val setup = ws.sent.receive().getJSONObject("setup")
            val generation = setup.getJSONObject("generationConfig")
            assertFalse(generation.has("temperature"))
            assertEquals("""{"thinkingLevel":"LOW"}""", generation.getJSONObject("thinkingConfig").toString())
            assertEquals("""{"automaticActivityDetection":{"silenceDurationMs":450}}""",
                setup.getJSONObject("realtimeInputConfig").toString())
            assertTrue(setup.getJSONObject("contextWindowCompression").has("slidingWindow"))
            assertEquals(0, setup.getJSONObject("sessionResumption").length())
            val tools = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
            assertEquals(3, tools.length())
            for (i in 0..2) assertEquals("NON_BLOCKING", tools.getJSONObject(i).getString("behavior"))
            ws.receive("""{"setupComplete":{}}""")
            assertTrue(peer.event() is LiveVoiceEvent.Ready)
            peer.audio(remote)
            val chunk = ws.sent.receive().getJSONObject("realtimeInput").getJSONObject("audio")
            assertEquals("audio/pcm;rate=16000", chunk.getString("mimeType"))
            assertArrayEquals(remote, Base64.getDecoder().decode(chunk.getString("data")))
            ws.receive("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$encodedCloud"}}]}}}""")
            assertArrayEquals(remote, peer.read(TYPE_AUDIO_OUT).payload)
            ws.receive("""{"serverContent":{"outputTranscription":{"text":"Bye"},"generationComplete":true}}""")
            assertEquals("PARTIAL", (peer.event() as LiveVoiceEvent.TranscriptDelta).status)
            assertEquals(1L, peer.read(TYPE_TURN_END).epoch)
            ws.receive("""{"serverContent":{"interrupted":true,"inputTranscription":{"text":"Hi"},"turnComplete":true}}""")
            assertEquals("INTERRUPTED", (peer.event() as LiveVoiceEvent.TranscriptDelta).status)
            assertEquals(2L, peer.read(TYPE_FLUSH).epoch)
            assertEquals("REMOTE", (peer.event() as LiveVoiceEvent.TranscriptDelta).speaker)
            assertEquals("FINAL", (peer.event() as LiveVoiceEvent.TranscriptDelta).status)
            ws.receive("""{"toolCall":{"functionCalls":[{"name":"ask_helm","id":"x","args":{"prompt":"When?"}}]}}""")
            val call = peer.event() as LiveVoiceEvent.DelegationRequested
            assertEquals("When?", call.summary)
            peer.command(LiveVoiceWire.encodeResolve(call.requestId, call.kind, "now", "INTERRUPT"))
            val response = ws.sent.receive().getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
            assertEquals("INTERRUPT", response.getString("scheduling"))
            assertEquals("x", response.getString("id"))
            assertEquals("now", response.getJSONObject("response").getString("result"))
            ws.receive("""{"toolCallCancellation":{"ids":["x"]}}""")
            assertEquals(LiveVoiceEvent.ToolCancelled(listOf("x")), peer.event())
            ws.receive("""{"sessionResumptionUpdate":{"newHandle":"resume"}}""")
            assertEquals(LiveVoiceEvent.ResumptionToken("resume"), peer.event())
            ws.receive("""{"toolCall":{"functionCalls":[{"name":"ask_helm","id":"pending"}]}}""")
            assertTrue(peer.event() is LiveVoiceEvent.DelegationRequested)
            peer.command(LiveVoiceWire.encodeNote("before reconnect", "SILENT"))
            peer.audio(remote)
            assertTrue(ws.sent.receive().getJSONObject("realtimeInput").has("audio"))
            ws.receive("""{"toolCall":{"functionCalls":[{"name":"end_call","id":"bye"},{"name":"send_dtmf","id":"keys"}]}}""")
            repeat(2) { assertTrue(peer.event() is LiveVoiceEvent.DelegationRequested) }
            ws.receive("""{"serverContent":{"outputTranscription":{"text":"Bye"},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm","data":"$encodedCloud"}}]}}}""")
            peer.read(TYPE_AUDIO_OUT)
            assertEquals("PARTIAL", (peer.event() as LiveVoiceEvent.TranscriptDelta).status)
            ws.receive("""{"goAway":{}}""")
            assertEquals("FINAL", (peer.event() as LiveVoiceEvent.TranscriptDelta).status)
            assertEquals(2L, peer.read(TYPE_TURN_END).epoch)
            assertEquals(LiveVoiceEvent.ToolCancelled(listOf("bye")), peer.event())
            assertEquals(LiveVoiceEvent.Reconnecting("goAway"), peer.event())
            val resumed = peer.sockets.receive()
            assertTrue(ws.closed)
            val next = resumed.sent.receive().getJSONObject("setup")
            assertEquals("resume", next.getJSONObject("sessionResumption").getString("handle"))
            peer.audio(remote)
            ws.listener.onClosed(ws, 1000, "")
            resumed.receive("""{"setupComplete":{}}""")
            assertTrue(peer.event() is LiveVoiceEvent.Ready)
            assertEquals("[Supervisor note] before reconnect",
                resumed.sent.receive().getJSONObject("realtimeInput").getString("text"))
            assertEquals(generation.toString(), next.getJSONObject("generationConfig").toString())
            assertTrue("end_call" in resumed.sent.receive().getJSONObject("clientContent").toString())
            val replay = resumed.sent.receive().getJSONObject("realtimeInput").getJSONObject("audio")
            assertArrayEquals(remote, Base64.getDecoder().decode(replay.getString("data")))
            peer.command(LiveVoiceWire.encodeResolve("bye", "end_call", "Ending", "SILENT"))
            peer.command(LiveVoiceWire.encodeResolve("pending", "ask_helm", "Friday", "INTERRUPT"))
            peer.command(LiveVoiceWire.encodeResolve("keys", "send_dtmf", "Sent DTMF 1", "SILENT"))
            for (text in listOf("Friday", "Sent DTMF 1")) assertEquals("[Supervisor note] $text",
                resumed.sent.receive().getJSONObject("realtimeInput").getString("text"))
            job.cancelAndJoin()
            assertTrue(resumed.cancelled)
        }
    }

    @Test
    fun geminiDefersIdleControlsDuringAudioButInterruptIsImmediate() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val bridge = GeminiLiveBridge(LiveVoiceWire.WireRequest("gemini_live"), "test", factory = peer)
            val job = launch { bridge.run(peer.channel) }
            val ws = peer.sockets.receive()
            ws.sent.receive()
            ws.receive("""{"setupComplete":{}}""")
            assertTrue(peer.event() is LiveVoiceEvent.Ready)
            for (end in listOf("turnComplete", "generationComplete", "interrupted")) {
                ws.receive("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$encodedCloud"}}]}}}""")
                peer.read(TYPE_AUDIO_OUT)
                peer.command(LiveVoiceWire.encodeNote("wait", "WHEN_IDLE"))
                peer.command(LiveVoiceWire.encodeNote("quiet", "SILENT"))
                peer.command(LiveVoiceWire.encodePhase("HUMAN"))
                peer.command(LiveVoiceWire.encodeNote("now", "INTERRUPT"))
                assertTrue(ws.sent.receive().has("clientContent"))
                ws.receive("""{"serverContent":{"$end":true}}""")
                peer.read(if (end == "interrupted") TYPE_FLUSH else TYPE_TURN_END)
                for (text in listOf("[Supervisor note] wait", "[Supervisor note] quiet", "Call phase: HUMAN")) {
                    assertEquals(text, ws.sent.receive().getJSONObject("realtimeInput").getString("text"))
                }
            }
            job.cancelAndJoin()
        }
    }

    @Test
    fun geminiDefersTextUntilAllToolsResolveOrCancel() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val bridge = GeminiLiveBridge(LiveVoiceWire.WireRequest("gemini_live"), "test", factory = peer)
            val job = launch { bridge.run(peer.channel) }
            val ws = peer.sockets.receive()
            ws.sent.receive()
            ws.receive("""{"setupComplete":{}}""")
            assertTrue(peer.event() is LiveVoiceEvent.Ready)
            for (cancel in listOf(false, true)) {
                ws.receive("""{"toolCall":{"functionCalls":[{"name":"ask_helm","id":"a"},{"name":"send_dtmf","id":"b"}]}}""")
                repeat(2) { assertTrue(peer.event() is LiveVoiceEvent.DelegationRequested) }
                peer.command(LiveVoiceWire.encodeNote("wait", "INTERRUPT"))
                peer.command(LiveVoiceWire.encodePhase("HUMAN"))
                peer.command(LiveVoiceWire.encodeResolve("b", "send_dtmf", "ok", "SILENT"))
                assertTrue(ws.sent.receive().has("toolResponse"))
                // Audio passes through and establishes that earlier controls were processed.
                peer.audio(remote)
                assertTrue(ws.sent.receive().getJSONObject("realtimeInput").has("audio"))
                if (cancel) {
                    ws.receive("""{"toolCallCancellation":{"ids":["a"]}}""")
                    assertEquals(LiveVoiceEvent.ToolCancelled(listOf("a")), peer.event())
                } else {
                    peer.command(LiveVoiceWire.encodeResolve("a", "ask_helm", "ok", "SILENT"))
                    assertTrue(ws.sent.receive().has("toolResponse"))
                }
                assertTrue(ws.sent.receive().has("clientContent"))
                assertEquals("Call phase: HUMAN", ws.sent.receive().getJSONObject("realtimeInput").getString("text"))
            }
            job.cancelAndJoin()
        }
    }

    @Test
    fun geminiFlushesPartialFrameAndCollectsLateTranscript() = runBlocking {
        withTimeout(5000) {
            val peer = Peer()
            val bridge = GeminiLiveBridge(LiveVoiceWire.WireRequest("gemini_live"), "test", factory = peer)
            val job = launch { assertEquals(LiveVoiceEvent.Closed("eof"), bridge.run(peer.channel)) }
            val ws = peer.sockets.receive()
            ws.sent.receive()
            ws.receive("""{"setupComplete":{}}""")
            assertTrue(peer.event() is LiveVoiceEvent.Ready)
            ws.queued = 256 * 1024L + 1
            peer.audio(remote)
            for (urgency in listOf("SILENT", "WHEN_IDLE")) {
                peer.command(LiveVoiceWire.encodeNote("sync", urgency))
                val message = ws.sent.receive()
                assertFalse(message.has("clientContent"))
                assertEquals("[Supervisor note] sync", message.getJSONObject("realtimeInput").getString("text"))
            }
            peer.command(LiveVoiceWire.encodePhase("HUMAN"))
            assertEquals("Call phase: HUMAN", ws.sent.receive().getJSONObject("realtimeInput").getString("text"))
            peer.command(LiveVoiceWire.encodeNote("reply", "INTERRUPT"))
            val turn = ws.sent.receive().getJSONObject("clientContent")
            assertTrue(turn.getBoolean("turnComplete"))
            assertEquals("[Supervisor note] reply", turn.getJSONArray("turns").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0).getString("text"))
            ws.queued = 0
            peer.audio(remote.copyOf(318))
            peer.eof()
            val audio = ws.sent.receive().getJSONObject("realtimeInput").getJSONObject("audio")
            assertArrayEquals(remote.copyOf(318), Base64.getDecoder().decode(audio.getString("data")))
            assertTrue(ws.sent.receive().getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
            ws.receive("""{"serverContent":{"inputTranscription":{"text":"Bye"},"turnComplete":true}}""")
            assertEquals("PARTIAL", (peer.event() as LiveVoiceEvent.TranscriptDelta).status)
            assertEquals("FINAL", (peer.event() as LiveVoiceEvent.TranscriptDelta).status)
            assertEquals(LiveVoiceEvent.Closed("eof"), peer.event())
            job.join()
        }
    }
}
