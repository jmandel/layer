package dev.mandel.layer.client.inference

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SearchWireTest {
    @Test fun versionsAreIndependent() {
        assertEquals(9, InferenceWire.PROTOCOL_VERSION)
        assertEquals(9, InferenceWire.SEARCH_PROTOCOL_VERSION)
        assertEquals(8, InferenceWire.TTS_PROTOCOL_VERSION)
        val old = InferenceWire.decodeCapabilitiesJson("""{"protocolVersion":8,"ttsProtocolVersion":8}""")
        assertTrue(old.searchProviders.isEmpty())
        val caps = old.copy(protocolVersion = 9, searchProviders = setOf("brave"), liveVoiceProviders = setOf("gpt_live"))
        assertEquals(caps, InferenceWire.decodeCapabilitiesJson(InferenceWire.encodeCapabilitiesJson(caps)))
    }

    @Test fun everyKindRoundTrips() {
        for (kind in SearchKind.entries) {
            val req = SearchRequest("测试 🚀", kind, 20, if (kind == SearchKind.IMAGES) null else "week",
                "ALL", if (kind == SearchKind.WEB) 9 else 0, "brave")
            assertEquals(req, SearchWire.decodeRequestJson(SearchWire.requestJson(req)))
            val result = SearchResult.Success("brave", kind, listOf(SearchItem("Title", "https://example.org")))
            val json = SearchWire.resultJson(result)
            assertEquals(kind == SearchKind.CONTEXT, JSONObject(json).getJSONArray("results").getJSONObject(0).has("chunks"))
            assertEquals(result, SearchWire.decodePayload("search_result", json))
        }
    }

    @Test fun strictInputs() {
        val base = SearchWire.requestJson(SearchRequest("ok"))
        for ((key, value) in listOf("query" to " ", "query" to "🚀".repeat(601), "query" to "word ".repeat(76),
            "count" to 21, "count" to 0, "count" to "2", "count" to 1.5, "count" to JSONObject.NULL,
            "kind" to "other", "offset" to 10, "country" to "USA", "language" to "en", "freshness" to "now",
            "provider" to "https://example.org", "task" to "other")) {
            assertThrows(IllegalArgumentException::class.java) {
                SearchWire.decodeRequestJson(JSONObject(base).put(key, value).toString())
            }
        }
        val badOpt = assertThrows(IllegalArgumentException::class.java) {
            SearchWire.decodeRequestJson(JSONObject(base).put("limit", 4).toString())
        }
        assertTrue(badOpt.message!!.contains("limit"))
        assertTrue(badOpt.message!!.contains("count"))
        assertThrows(IllegalArgumentException::class.java) { SearchRequest("x", SearchKind.IMAGES, freshness = "week") }
        assertThrows(IllegalArgumentException::class.java) { SearchRequest("x", SearchKind.CONTEXT, offset = 1) }
        assertThrows(IllegalArgumentException::class.java) { SearchWire.decodeRequestJson(base + " ".repeat(8192)) }
    }

    @Test fun utf8BudgetPreservesWholeRowsAndTerminalErrors() {
        val rows = List(20) { SearchItem("🌍", "https://example.org/$it", chunks = List(6) { "界".repeat(2000) }) }
        val json = SearchWire.resultJson(SearchResult.Success("brave", SearchKind.CONTEXT, rows))
        assertTrue(json.toByteArray().size <= 65536)
        val decoded = SearchWire.decodePayload("search_result", json) as SearchResult.Success
        assertTrue(decoded.truncated)
        assertEquals(rows.take(1), decoded.results)
        val failure = InferenceEvent.Failed(InferenceError(InferenceErrorCode.ACCESS_REQUIRED, "Denied"))
        val (type, payload) = InferenceWire.encodeEventPayload(failure)
        assertEquals(SearchResult.Failed(failure.error), SearchWire.decodePayload(type, payload))
        assertEquals(InferenceErrorCode.INTERRUPTED,
            (SearchWire.decodePayload(InferenceWire.TYPE_CANCELLED, null) as SearchResult.Failed).error.code)
    }
}
