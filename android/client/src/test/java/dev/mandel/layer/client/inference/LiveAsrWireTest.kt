package dev.mandel.layer.client.inference

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class LiveAsrWireTest {
    @Test
    fun defaultsAndCustomRequestRoundTrip() {
        val defaults = LiveAsrWire.WireRequest()
        assertEquals(defaults, LiveAsrWire.decodeRequestJson("""{"task":"live_asr"}"""))
        val custom = defaults.copy(
            modelId = "test",
            language = "en-US",
            vadThreshold = 0.43f,
            partialIntervalMs = 850,
            speculativeSilenceMs = 150,
            fastCommitSilenceMs = 250,
            commitSilenceMs = 450,
            extendedSilenceMs = 750,
            maxUtteranceMs = 12_000,
        )
        for (req in listOf(defaults, custom)) {
            val json = LiveAsrWire.encodeRequestJson(req)
            assertEquals("live_asr", JSONObject(json).getString("task"))
            assertEquals(req, LiveAsrWire.decodeRequestJson(json))
        }
    }

    @Test
    fun rejectsWrongTaskCloudAndInvalidAudioOrTiming() {
        for ((key, value) in listOf(
            "task" to "transcribe",
            "privacy" to "cloud",
            "fd" to 1,
            "sampleRateHz" to 8_000,
            "vadThreshold" to 1.1,
            "partialIntervalMs" to 0,
            "commitSilenceMs" to -1,
            "maxUtteranceMs" to 0,
        )) {
            val json = JSONObject().put("task", "live_asr").put(key, value).toString()
            assertThrows(IllegalArgumentException::class.java) { LiveAsrWire.decodeRequestJson(json) }
        }
    }

    @Test
    fun everyEventRoundTripsAndGenericErrorsAreRecognized() {
        val failed = LiveAsrEvent.Failed(InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Denied"))
        val id = 5_000_000_000L
        val events = listOf(
            LiveAsrEvent.Ready("id", "Parakeet"),
            LiveAsrEvent.SpeechStart(id, 32),
            LiveAsrEvent.Partial(id, 1, "I", 128),
            LiveAsrEvent.Speculative(id, 2, "I'm here", 512),
            LiveAsrEvent.Final(id, 3, "I'm here", 32, 288, 70),
            LiveAsrEvent.SpeechEnd(id, 800),
            failed,
            LiveAsrEvent.Cancelled,
        )
        for (event in events) {
            val (type, payload) = LiveAsrWire.encodeEventPayload(event)
            assertEquals(event, LiveAsrWire.decodeEventPayload(type, payload))
        }
        val payload = LiveAsrWire.encodeEventPayload(failed).second
        assertEquals(failed, LiveAsrWire.decodeEventPayload(InferenceWire.TYPE_FAILED, payload))
        assertEquals(LiveAsrEvent.Cancelled, LiveAsrWire.decodeEventPayload(InferenceWire.TYPE_CANCELLED, null))
        assertNull(LiveAsrWire.decodeEventPayload(LiveAsrWire.TYPE_EOF, null))
        assertNull(LiveAsrWire.decodeEventPayload("unknown", null))
    }
}
