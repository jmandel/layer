package dev.mandel.layer.helm.web

import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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
        assertTrue(runCatching { raw.subscribe(0, emptyList(), null) {} }.isFailure)
    }

    @Test fun waitersSeeEventsThatLandWhileTheyStartToWait() = runBlocking {
        val raw = RawCdpSession(FakeSession())
        repeat(300) {
            val since = raw.currentSeq
            val waiter = async(Dispatchers.Default) { raw.events(since = since, seconds = 10.0) }
            if (it % 2 == 0) yield()
            raw.onEvent("Page.loadEventFired", json("n" to it))
            // A missed signal would take the whole ten seconds.
            val got = withTimeout(5_000) { waiter.await() }.getJSONArray("events")
            assertEquals(1, got.length())
            assertEquals(since, got.getJSONObject(0).getLong("seq"))
        }
    }

    @Test fun closeEndsAWaitAtOnce() = runBlocking {
        val raw = RawCdpSession(FakeSession())
        val waiter = async { runCatching { raw.events(seconds = 30.0) } }
        delay(40)
        raw.close()
        assertTrue(withTimeout(5_000) { waiter.await() }.isFailure)
    }

    @Test fun numbersGoOnAfterAReconnect() = runBlocking {
        val first = RawCdpSession(FakeSession())
        repeat(3) { first.onEvent("Network.dataReceived", json("n" to it)) }
        val cursor = first.events(limit = 0).getLong("next")
        first.close()
        assertEquals(4L, first.currentSeq)

        val second = RawCdpSession(FakeSession(), first.currentSeq)
        second.onEvent("Network.loadingFinished", json("requestId" to "1"))
        val got = second.events(since = cursor)
        assertEquals(4L, got.getJSONArray("events").getJSONObject(0).getLong("seq"))
        assertEquals(5L, got.getLong("next"))
        fun missed(since: Long) = second.subscribe(since, emptyList(), null) {}.use { it.missed }
        assertFalse("No cursor", missed(0))
        assertTrue("Went with the first session", missed(2))
        assertFalse(missed(cursor))
        assertFalse(missed(second.currentSeq))
        assertTrue("From a count that started over", missed(99))
    }

    @Test fun subscriptionReplaysThenFollowsAndFilters() {
        val raw = RawCdpSession(FakeSession())
        fun response(url: String) = raw.onEvent("Network.responseReceived", json("response" to json("url" to url)))
        response("https://example.org/export/ready?old")
        val since = raw.currentSeq
        response("https://example.org/export/ready")
        response("https://example.org/export/pending")
        val live = mutableListOf<Long>()
        val subscription = raw.subscribe(since, listOf("Network."), "/export\\/READY/i") { live += it.seq }
        assertEquals(listOf(2L), subscription.initial.map { it.seq })
        assertFalse(subscription.missed)
        response("https://example.org/export/ready?new")
        raw.onEvent("Page.frameNavigated", json("url" to "https://example.org/export/ready"))
        assertEquals(listOf(4L), live)
        subscription.close()
        response("https://example.org/export/ready")
        assertEquals(listOf(4L), live)
    }

    @Test fun subscribingWhileEventsPourInTakesEachOnce() {
        repeat(20) {
            val raw = RawCdpSession(FakeSession())
            val live = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val producer = thread { repeat(900) { n -> raw.onEvent("Network.dataReceived", json("n" to n)) } }
            while (raw.currentSeq < 100) Thread.yield()
            val subscription = raw.subscribe(1, emptyList(), null) { live += it.seq }
            producer.join()
            assertEquals((1L..900L).toList(), (subscription.initial.map { it.seq } + live).sorted())
        }
    }

    @Test fun whatCannotBeBufferedStillReachesSubscribersTrimmed() = runBlocking {
        val raw = RawCdpSession(FakeSession())
        val live = mutableListOf<CdpMatchEvent>()
        raw.subscribe(0, emptyList(), null) { live += it }
        raw.onEvent("Network.webSocketFrameReceived", json("requestId" to "9",
            "data" to "x".repeat(RawCdpSession.MAX_EVENT_BYTES)))
        assertEquals("9", live.single().params.getString("requestId"))
        assertTrue(live.single().params.getBoolean("truncated"))
        assertTrue(live.single().params.toString().length < 3_500)
        assertEquals(0, raw.events().getJSONArray("events").length())
        assertTrue(raw.subscribe(1, emptyList(), null) {}.missed)
        assertFalse(raw.subscribe(2, emptyList(), null) {}.missed)
    }

    @Test fun evictionIsReportedToOldCursorsOnly() {
        val raw = RawCdpSession(FakeSession())
        repeat(RawCdpSession.MAX_EVENTS + 5) { raw.onEvent("Network.dataReceived", json("n" to it)) }
        assertTrue(raw.subscribe(5, emptyList(), null) {}.missed)
        val kept = raw.subscribe(6, emptyList(), null) {}
        assertFalse(kept.missed)
        assertEquals(RawCdpSession.MAX_EVENTS, kept.initial.size)
    }

    @Test fun summariesKeepWhatMattersWithinAnObservation() {
        val response = summarizeCdpEvent(12, "Network.responseReceived", json("requestId" to "7.1", "type" to "Fetch",
            "response" to json("url" to "https://example.org/export", "status" to 200, "headers" to json("x" to "y"))))
        assertEquals(setOf("seq", "method", "requestId", "url", "status"), response.keys().asSequence().toSet())
        assertEquals(12L, response.getLong("seq"))
        assertEquals(200, response.getInt("status"))
        val request = summarizeCdpEvent(1, "Network.requestWillBeSent", json("request" to json("url" to "https://example.org/a")))
        assertEquals("https://example.org/a", request.getString("url"))
        val failed = summarizeCdpEvent(1, "Network.loadingFailed", json("requestId" to "2", "errorText" to "net::ERR_FAILED"))
        assertEquals("net::ERR_FAILED", failed.getString("errorText"))
        val plain = summarizeCdpEvent(1, "Page.loadEventFired", json("timestamp" to 5))
        assertEquals(5, plain.getJSONObject("params").getInt("timestamp"))

        val long = "é\"\n".repeat(20_000)
        val worst = listOf(
            json("requestId" to long, "errorText" to long, "response" to json("url" to long, "status" to 500)),
            json("data" to long, "nested" to json("x" to long)),
            JSONObject().also { o -> repeat(500) { o.put("key$it", "é".repeat(300)) } },
        )
        for (params in worst) {
            val size = summarizeCdpEvent(Long.MAX_VALUE, "Network." + "x".repeat(500), params).toString().toByteArray().size
            assertTrue("$size bytes", size <= 3_584)
        }
    }
}
