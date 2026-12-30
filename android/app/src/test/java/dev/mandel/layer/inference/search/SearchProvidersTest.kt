package dev.mandel.layer.inference.search

import dev.mandel.layer.client.inference.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SearchProvidersTest {
    private val calls = mutableListOf<String>()
    private val key = UUID.randomUUID().toString()

    private fun adapter(name: String, supported: Set<SearchKind>) = object : SearchProvider {
        override val id = name
        override val kinds = supported
        override suspend fun search(request: SearchRequest, apiKey: String): SearchResult {
            calls += id
            return failure(InferenceErrorCode.RATE_LIMITED, "Rate limited")
        }
    }

    @Test fun orderedSelectionSkipsMissingKeysAndNeverRetriesBillableFailures() = runBlocking {
        val providers = listOf(adapter("missing", SearchKind.entries.toSet()),
            adapter("first", setOf(SearchKind.WEB)), adapter("second", SearchKind.entries.toSet()))
        val registry = SearchProviders({ id -> if (id == "missing") null else key },
            { _, _ -> fail() }, { fail() }, providers)
        assertEquals(listOf("first", "second"), registry.capabilities().toList())
        assertTrue(calls.isEmpty())
        registry.search(SearchRequest("x")) { true }
        assertEquals(listOf("first"), calls)
        registry.search(SearchRequest("x", SearchKind.NEWS)) { true }
        assertEquals(listOf("first", "second"), calls)
        val unsupported = registry.search(SearchRequest("x", SearchKind.NEWS, provider = "first")) { true }
        assertEquals(InferenceErrorCode.UNSUPPORTED_INPUT, (unsupported as SearchResult.Failed).error.code)
        assertEquals(2, calls.size)
    }

    @Test fun unreadableOrInvalidKeysFailClosed() = runBlocking {
        val registry = SearchProviders({ error("locked") }, { _, _ -> fail() }, { fail() },
            listOf(adapter("brave", SearchKind.entries.toSet())))
        assertTrue(registry.capabilities().isEmpty())
        assertEquals(InferenceErrorCode.ACCOUNT_LOCKED, registry.test("brave")?.code)
        for (invalid in listOf("", " ", key + " " + key, key + "\n" + key, key.repeat(15)))
            assertEquals(InferenceErrorCode.UNSUPPORTED_INPUT, registry.connect("brave", invalid)?.code)
        assertTrue(calls.isEmpty())
    }
}
