package dev.mandel.layer.client.inference

import dev.mandel.layer.client.inference.LiveTtsWire.WireRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTtsWireTest {
    @Test
    fun requestsAndEventsRoundTrip() {
        assertEquals(WireRequest("Hi", speakerId = 3, speed = 1.25f, numSteps = 6), WireRequest("Hi"))
        for (req in listOf(
            WireRequest("Hello."),
            WireRequest("", warmUp = true),
            WireRequest("x".repeat(4_000), "model", 9, 2f, 20, "fr"),
            WireRequest("Hola", speakerId = 0, speed = 0.5f, numSteps = 1, language = "es"),
        )) {
            val json = LiveTtsWire.encodeRequestJson(req)
            assertEquals("live_tts", JSONObject(json).getString("task"))
            assertEquals(7, JSONObject(json).getInt("v"))
            assertEquals(req, LiveTtsWire.decodeRequestJson(json))
        }
        for (event in listOf(
            LiveTtsEvent.Ready("id", "Supertonic TTS"),
            LiveTtsEvent.Completed(5_000_000_000L, 23),
            LiveTtsEvent.Failed(InferenceError(InferenceErrorCode.MODEL_MISSING, "Missing")),
            LiveTtsEvent.Cancelled,
        )) {
            val (type, payload) = LiveTtsWire.encodeEventPayload(event)
            assertEquals(event, LiveTtsWire.decodeEventPayload(type, payload))
        }
    }

    @Test
    fun invalidWireValuesAreRejected() {
        val valid = LiveTtsWire.encodeRequestJson(WireRequest("test"))
        for ((key, value) in listOf(
            "task" to "live_asr", "privacy" to "allow_cloud", "privacy" to "unknown",
            "text" to " ", "text" to "x".repeat(4_001), "fd" to 1, "sampleRateHz" to 44100,
            "speakerId" to -1, "speakerId" to 10, "speed" to 0.49, "speed" to 2.01,
            "numSteps" to 0, "numSteps" to 21,
        )) {
            val json = JSONObject(valid).put(key, value).toString()
            assertThrows(IllegalArgumentException::class.java) { LiveTtsWire.decodeRequestJson(json) }
        }
        assertThrows(IllegalArgumentException::class.java) { WireRequest("test", privacy = Privacy.ALLOW_CLOUD) }
    }

    @Test
    fun synthesisCapabilitiesAreOptionalForOlderServices() {
        val old = InferenceWire.decodeCapabilitiesJson("""{"protocolVersion":6}""")
        assertTrue(old.synthesis.isEmpty())
        val caps = old.copy(
            protocolVersion = 7,
            synthesis = listOf(SynthesisCapability("id", "label", Availability.READY, 10, setOf("en", "fr"))),
        )
        assertEquals(caps, InferenceWire.decodeCapabilitiesJson(InferenceWire.encodeCapabilitiesJson(caps)))
    }
}
