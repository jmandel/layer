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
            WireRequest("Hello.", voice = LiveTtsVoice.REFERENCE),
            WireRequest("Hi", voice = LiveTtsVoice.SAVED_CLONE, savedVoiceId = "id"),
            WireRequest("", warmUp = true),
            WireRequest("x".repeat(4_000), "model", 9, 2f, 20, "fr"),
            WireRequest("Hola", speakerId = 0, speed = 0.5f, numSteps = 1, language = "es"),
        )) {
            val json = LiveTtsWire.encodeRequestJson(req)
            assertEquals("live_tts", JSONObject(json).getString("task"))
            assertEquals(8, JSONObject(json).getInt("v"))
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
        assertThrows(IllegalArgumentException::class.java) {
            LiveTtsWire.decodeRequestJson(JSONObject(valid).put("language", "é".repeat(32768)).toString())
        }
        val legacy = JSONObject(valid).put("v", 7).apply { remove("voice") }
        assertEquals(LiveTtsVoice.BUILT_IN, LiveTtsWire.decodeRequestJson(legacy.toString()).voice)
        for ((key, value) in listOf(
            "voice" to "other", "voice" to JSONObject.NULL, "task" to "live_asr", "privacy" to "allow_cloud", "privacy" to "unknown",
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
        assertEquals(7, old.ttsProtocolVersion)
        assertTrue(old.synthesis.isEmpty())
        val caps = old.copy(
            protocolVersion = 8, ttsProtocolVersion = 8,
            synthesis = listOf(SynthesisCapability("id", "label", Availability.READY, 10, setOf("en", "fr"),
                "zonos", true, true, "My voice", "id")),
        )
        assertEquals(caps, InferenceWire.decodeCapabilitiesJson(InferenceWire.encodeCapabilitiesJson(caps)))
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
class LiveTtsDescriptorsTest {
    @Test fun descriptorCountAndOrderFollowTheVoice() {
        val pipe = android.os.ParcelFileDescriptor.createPipe()
        try {
            for (voice in LiveTtsVoice.entries) {
                val ref = pipe[0].takeIf { voice == LiveTtsVoice.REFERENCE }
                val request = LiveTtsRequest(pipe[1], "Test", voice = voice, referencePcm16kFd = ref)
                val (bundle, descriptors) = LiveTtsWire.encodeRequest(request)
                val (decoded, output) = LiveTtsWire.decodeRequest(bundle, descriptors)
                assertEquals(pipe[1], output)
                assertEquals(ref, decoded.referencePcm16kFd)
                for (size in 0..3) {
                    if (size == descriptors.size) continue
                    assertThrows(IllegalArgumentException::class.java) {
                        LiveTtsWire.decodeRequest(bundle, Array(size) { pipe[it % 2] })
                    }
                }
                assertThrows(IllegalArgumentException::class.java) {
                    LiveTtsWire.encodeRequest(request.copy(referencePcm16kFd = if (ref == null) pipe[0] else null))
                }
            }
        } finally {
            pipe.forEach { it.close() }
        }
    }
}
