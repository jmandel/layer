package dev.mandel.layer.client.inference

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveVoiceWireTest {
    @Test
    fun requestsRoundTripAndRejectUnknownProviders() {
        for (req in listOf(
            LiveVoiceWire.WireRequest("gpt_live"),
            LiveVoiceWire.WireRequest("gemini_live", "model", "voice", "Hello\nthere", """{"language":"en"}"""),
        )) {
            val encoded = LiveVoiceWire.encodeRequestJson(req)
            assertEquals("live_voice", JSONObject(encoded).getString("task"))
            assertEquals(req, LiveVoiceWire.decodeRequestJson(encoded))
        }
        assertThrows(IllegalArgumentException::class.java) {
            LiveVoiceWire.decodeRequestJson("""{"task":"live_voice","providerKind":"unknown"}""")
        }
    }

    @Test
    fun everyEventRoundTrips() {
        val events = listOf(
            LiveVoiceEvent.Ready("session", "model", "voice"),
            LiveVoiceEvent.TranscriptDelta("item", 2, "REMOTE", "Hi", "FINAL", 5_000_000_000L),
            LiveVoiceEvent.DelegationRequested("id", "ask_helm", "question", """{"prompt":"?"}"""),
            LiveVoiceEvent.ToolCancelled(listOf("a", "b")),
            LiveVoiceEvent.ResumptionToken("handle"),
            LiveVoiceEvent.Reconnecting("goAway"),
            LiveVoiceEvent.Failed(InferenceError(InferenceErrorCode.NETWORK, "Offline")),
            LiveVoiceEvent.Closed("done"),
        )
        for (event in events) {
            assertEquals(event, LiveVoicePacket.event(event).event())
            val (type, payload) = LiveVoiceWire.encodeEventPayload(event)
            assertEquals(event, LiveVoiceWire.decodeEventPayload(type, payload))
        }
        assertNull(LiveVoiceWire.decodeEventPayload("unknown", null))
    }

    @Test
    fun binaryFramesAreBigEndianAndBounded() {
        val bytes = ByteArrayOutputStream()
        val writer = LiveVoiceChannel(byteArrayOf().inputStream(), bytes)
        val pcm = ByteArray(256 * 1024) { it.toByte() }
        writer.write(LiveVoicePacket(TYPE_AUDIO_OUT, 7, 5_000_000_000L, pcm))
        writer.write(LiveVoicePacket(TYPE_FLUSH, 8))
        val header = ByteBuffer.allocate(21).put(10.toByte()).putLong(7).putLong(5_000_000_000L).putInt(pcm.size)
        assertArrayEquals(header.array(), bytes.toByteArray().copyOf(21))
        fun reader(data: ByteArray) = LiveVoiceChannel(data.inputStream(), ByteArrayOutputStream())
        val channel = reader(bytes.toByteArray())
        val packet = channel.read()!!
        assertEquals(TYPE_AUDIO_OUT, packet.type)
        assertEquals(7L, packet.epoch)
        assertEquals(5_000_000_000L, packet.seq)
        assertArrayEquals(pcm, packet.payload)
        assertEquals(TYPE_FLUSH, channel.read()!!.type)
        assertNull(channel.read())
        assertThrows(EOFException::class.java) { reader(header.array()).read() }
        for (size in listOf(-1, pcm.size + 1)) {
            assertThrows(IllegalArgumentException::class.java) { reader(header.putInt(17, size).array()).read() }
        }
        assertThrows(IllegalArgumentException::class.java) {
            writer.write(LiveVoicePacket(TYPE_AUDIO_IN, payload = ByteArray(pcm.size + 1)))
        }
    }

    @Test
    fun outboxEvictsOnlyStaleAudioAndPreservesOrdering() = runBlocking {
        val queue = LiveVoiceOutbox()
        queue.enqueue(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 1))
        queue.enqueue(LiveVoicePacket.event(LiveVoiceEvent.Reconnecting("retry")))
        queue.enqueue(LiveVoicePacket(TYPE_AUDIO_OUT, 1, 2))
        queue.enqueue(LiveVoicePacket(TYPE_FLUSH, 2))
        queue.enqueue(LiveVoicePacket(TYPE_AUDIO_OUT, 2, 3))
        queue.close()
        val bytes = ByteArrayOutputStream()
        queue.writeTo(LiveVoiceChannel(byteArrayOf().inputStream(), bytes))
        val reader = LiveVoiceChannel(bytes.toByteArray().inputStream(), ByteArrayOutputStream())
        assertEquals(LiveVoiceEvent.Reconnecting("retry"), reader.read()!!.event())
        assertEquals(TYPE_FLUSH, reader.read()!!.type)
        assertEquals(3L, reader.read()!!.seq)
        assertNull(reader.read())
    }

    @Test
    fun commandsAreUtf8Json() {
        val commands = listOf(
            LiveVoiceWire.encodeNote("hi\n☎", "SILENT"),
            LiveVoiceWire.encodeResolve("id", "ask_helm", "yes", "WHEN_IDLE"),
            LiveVoiceWire.encodePhase("HOLD"), LiveVoiceWire.encodeClose("done"),
        ).map { JSONObject(it) }
        assertEquals(listOf("note", "resolve", "phase", "close"), commands.map { it.getString("type") })
        assertEquals("hi\n☎", commands[0].getString("text"))
        assertEquals("WHEN_IDLE", commands[1].getString("urgency"))
        assertEquals("id", commands[1].getString("requestId"))
        assertEquals("yes", commands[1].getString("result"))
        assertEquals("HOLD", commands[2].getString("phase"))
        assertEquals("done", commands[3].getString("reason"))
    }

    @Test
    fun capabilitiesRemainBackwardCompatible() {
        val old = InferenceWire.decodeCapabilitiesJson("{}")
        assertTrue(old.liveVoiceProviders.isEmpty())
        val caps = old.copy(liveVoiceProviders = setOf("gpt_live", "gemini_live"))
        val encoded = InferenceWire.encodeCapabilitiesJson(caps)
        assertEquals(2, JSONObject(encoded).getJSONArray("liveVoiceProviders").length())
        assertEquals(caps, InferenceWire.decodeCapabilitiesJson(encoded))
        assertEquals(Provider.GEMINI_API, Provider.fromWire("gemini_api"))
    }
}
