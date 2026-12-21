package dev.mandel.layer.inference

import dev.mandel.layer.inference.providers.SseEvent
import dev.mandel.layer.inference.providers.SseReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class SseReaderTest {

    @Test
    fun accumulatesMultiLineDataAndResetsEventOnBlankLine() = runBlocking {
        val raw = buildString {
            append(": keep-alive comment\n")
            append("event: response.output_text.delta\n")
            append("data: {\"line\":1,\n")
            append("data: \"delta\":\"hi\"}\n")
            append("\n")
            append("data: default-event-after-reset\n")
            append("\n")
        }
        val events = ArrayList<SseEvent>()
        SseReader.read(BufferedReader(StringReader(raw))) { ev ->
            events += ev
            true
        }
        assertEquals(2, events.size)
        assertEquals("response.output_text.delta", events[0].event)
        assertEquals("{\"line\":1,\n\"delta\":\"hi\"}", events[0].data)
        assertEquals("message", events[1].event)
        assertEquals("default-event-after-reset", events[1].data)
    }

    @Test
    fun handlesCrlfAndStripsSingleLeadingSpaceOnly() = runBlocking {
        val raw = "event: custom\r\ndata:  two-spaces\r\ndata:no-space\r\n\r\n"
        val events = ArrayList<SseEvent>()
        SseReader.read(BufferedReader(StringReader(raw))) { ev ->
            events += ev
            true
        }
        assertEquals(1, events.size)
        assertEquals("custom", events[0].event)
        assertEquals(" two-spaces\nno-space", events[0].data)
    }

    @Test
    fun ignoresCommentsAndEmptyDispatches() = runBlocking {
        val raw = ": comment 1\n: comment 2\nevent: orphan\n\ndata: actual\n\n"
        val events = ArrayList<SseEvent>()
        SseReader.read(BufferedReader(StringReader(raw))) { ev ->
            events += ev
            true
        }
        assertEquals(1, events.size)
        assertEquals("message", events[0].event)
        assertEquals("actual", events[0].data)
    }

    @Test
    fun doesNotDispatchUnterminatedTruncatedEventOnEof() = runBlocking {
        val raw = "event: response.output_text.delta\ndata: {\"delta\":\"ok\"}\n\ndata: truncated-without-blank-line"
        val events = ArrayList<SseEvent>()
        SseReader.read(BufferedReader(StringReader(raw))) { ev ->
            events += ev
            true
        }
        assertEquals(1, events.size)
        assertEquals("{\"delta\":\"ok\"}", events[0].data)
    }

    @Test
    fun stopsImmediatelyWhenCallbackReturnsFalse() = runBlocking {
        val raw = "data: first\n\ndata: [DONE]\n\ndata: should-not-be-read\n\n"
        val events = ArrayList<SseEvent>()
        SseReader.read(BufferedReader(StringReader(raw))) { ev ->
            events += ev
            ev.data != "[DONE]"
        }
        assertEquals(2, events.size)
        assertEquals("first", events[0].data)
        assertEquals("[DONE]", events[1].data)
    }

    @Test
    fun propagatesCancellationFromCheckActive() = runBlocking {
        val raw = "data: one\n\ndata: two\n\n"
        var checks = 0
        var cancelled = false
        try {
            SseReader.read(
                reader = BufferedReader(StringReader(raw)),
                checkActive = {
                    checks++
                    if (checks >= 3) throw CancellationException("cancelled")
                },
            ) { true }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
