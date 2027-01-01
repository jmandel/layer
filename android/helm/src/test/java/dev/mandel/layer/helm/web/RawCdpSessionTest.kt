package dev.mandel.layer.helm.web

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawCdpSessionTest {
    private class FakeSession : CdpSession {
        var open = true
        override val isOpen: Boolean get() = open
        val calls = mutableListOf<Pair<String, JSONObject>>()
        var responder: (String, JSONObject) -> JSONObject = { _, _ -> JSONObject() }

        override suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            calls += method to params
            return responder(method, params)
        }

        override fun close() { open = false }
    }

    @Test fun callPassesThroughAndEnforcesMaxBytes() = runBlocking {
        val fake = FakeSession()
        fake.responder = { method, params ->
            when (method) {
                "Network.getResponseBody" -> json("body" to "x".repeat(2048), "requestId" to params.getString("requestId"))
                else -> json("ok" to true)
            }
        }
        val raw = RawCdpSession(fake)
        assertTrue(raw.call("Network.enable").getBoolean("ok"))

        val tooBig = runCatching {
            raw.call("Network.getResponseBody", json("requestId" to "r1"), maxBytes = 1024)
        }.exceptionOrNull()
        assertTrue(tooBig is IllegalStateException && "maxBytes" in tooBig.message!!)

        val ok = raw.call("Network.getResponseBody", json("requestId" to "r1"), maxBytes = 4096)
        assertEquals("r1", ok.getString("requestId"))
    }

    @Test fun eventsCursorPrefixRegexAndLongPollWait() = runBlocking {
        val fake = FakeSession()
        val raw = RawCdpSession(fake)
        raw.onEvent("Network.requestWillBeSent", json("requestId" to "1", "url" to "https://example.com/a"))

        val cursor = raw.events(limit = 0)
        assertEquals(0, cursor.getJSONArray("events").length())
        val since = cursor.getLong("next")
        assertEquals(2L, since)

        val waiter = async {
            raw.events(methods = listOf("Network."), since = since, match = "/\\/api\\/orders/i", seconds = 3.0)
        }
        delay(40)
        raw.onEvent("Page.loadEventFired", json("timestamp" to 1.0))
        raw.onEvent("Network.responseReceived", json("requestId" to "2", "url" to "https://example.com/API/orders"))

        val got = waiter.await()
        val arr = got.getJSONArray("events")
        assertEquals(1, arr.length())
        assertEquals("Network.responseReceived", arr.getJSONObject(0).getString("method"))
        assertEquals("2", arr.getJSONObject(0).getJSONObject("params").getString("requestId"))
        assertEquals(4L, got.getLong("next"))
    }

    @Test fun closeClearsRingAndRejectsFurtherCalls() = runBlocking {
        val fake = FakeSession()
        val raw = RawCdpSession(fake)
        raw.onEvent("Network.loadingFinished", json("requestId" to "1"))
        raw.close()
        assertFalse(raw.isOpen)
        assertFalse(fake.open)
        assertTrue(runCatching { raw.call("Network.enable") }.isFailure)
        assertTrue(runCatching { raw.events() }.isFailure)
    }
}
