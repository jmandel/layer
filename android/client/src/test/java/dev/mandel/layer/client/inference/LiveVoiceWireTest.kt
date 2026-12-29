package dev.mandel.layer.client.inference

import org.json.JSONObject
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
            LiveVoiceEvent.SpeechStarted,
            LiveVoiceEvent.TranscriptDelta("item", 2, "REMOTE", "Hi", "FINAL", 5_000_000_000L),
            LiveVoiceEvent.DelegationRequested("id", "ask_helm", "question", """{"prompt":"?"}"""),
            LiveVoiceEvent.ToolCancelled(listOf("a", "b")),
            LiveVoiceEvent.ResumptionToken("handle"),
            LiveVoiceEvent.Reconnecting("goAway"),
            LiveVoiceEvent.Failed(InferenceError(InferenceErrorCode.NETWORK, "Offline")),
            LiveVoiceEvent.Closed("done"),
        )
        for (event in events) {
            val (type, payload) = LiveVoiceWire.encodeEventPayload(event)
            assertEquals(event, LiveVoiceWire.decodeEventPayload(type, payload))
        }
        assertNull(LiveVoiceWire.decodeEventPayload("unknown", null))
    }

    @Test
    fun commandsAreSingleUtf8Lines() {
        val lines = LiveVoiceWire.encodeNote("hi\n☎", "SILENT") +
            LiveVoiceWire.encodeResolve("id", "ask_helm", "yes", "WHEN_IDLE") +
            LiveVoiceWire.encodePhase("HOLD") + LiveVoiceWire.encodeClose("done")
        assertTrue(lines.endsWith('\n'))
        val commands = lines.trimEnd().lines().map { JSONObject(it) }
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
