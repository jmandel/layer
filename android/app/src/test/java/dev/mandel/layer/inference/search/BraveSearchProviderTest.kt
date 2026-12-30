package dev.mandel.layer.inference.search

import dev.mandel.layer.client.inference.*
import dev.mandel.layer.client.inference.InferenceErrorCode.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class BraveSearchProviderTest {
    private val key = UUID.randomUUID().toString()
    private var status = 200
    private var body = ""
    private val requests = mutableListOf<Request>()
    private val provider = BraveSearchProvider(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("")
            .header("Location", "https://redirect.invalid/").body(body.toResponseBody()).build()
    })

    @Test fun allEndpointsAndAuthentication() = runBlocking {
        val query = "雪 & + #"
        val page = "https://example.org/article"
        val row = """{"url":"$page","title":"A &amp; B","description":"A <strong>result</strong>",
            "meta_url":{"hostname":"news.example.org"},"properties":{"url":"https://cdn.test/img"},
            "thumbnail":{"src":"javascript:bad"},"video":{"duration":"1:23"}}"""
        val results = """{"results":[{"url":"file:///private"},$row,$row]}"""
        for (kind in SearchKind.entries) {
            body = when (kind) {
                SearchKind.WEB -> """{"web":$results}"""
                SearchKind.CONTEXT -> """{"grounding":{"generic":[{"url":"$page","snippets":["<b>one</b>",null,"two"]},
                    {"url":"https://empty.test"}]},"sources":{"$page":{"age":[123,"yesterday"],"title":"Title"}}}"""
                else -> results
            }
            val result = provider.search(SearchRequest(query, kind, country = "us",
                freshness = if (kind == SearchKind.IMAGES) null else "week"), key) as SearchResult.Success
            val request = requests.last()
            val url = request.url
            assertEquals("api.search.brave.com", url.host)
            assertTrue(url.isHttps)
            assertEquals(query, url.queryParameter("q"))
            assertEquals("US", url.queryParameter("country"))
            assertEquals(key, request.header("X-Subscription-Token"))
            assertFalse(url.toString().contains(key))
            assertFalse(result.toString().contains(key))
            val item = result.results.first()
            assertEquals(page, item.url)
            if (kind == SearchKind.CONTEXT) {
                assertEquals("/res/v1/llm/context", url.encodedPath)
                assertEquals("4096", url.queryParameter("maximum_number_of_tokens"))
                assertEquals("5", url.queryParameter("maximum_number_of_urls"))
                assertEquals(listOf("one", "two"), item.chunks)
                assertEquals("yesterday", item.age)
                assertEquals("example.org", item.source)
                assertTrue(result.results.last().chunks.isEmpty())
            } else {
                assertEquals("/res/v1/${kind.wire}/search", url.encodedPath)
                assertEquals(1, result.results.size)
                assertEquals("A & B", item.title)
                assertEquals("A result", item.snippet)
                assertEquals("news.example.org", item.source)
                assertNull(item.thumbnailUrl)
                if (kind == SearchKind.WEB) {
                    assertEquals("web", url.queryParameter("result_filter"))
                    assertEquals("false", url.queryParameter("text_decorations"))
                    assertEquals("pw", url.queryParameter("freshness"))
                }
                if (kind == SearchKind.IMAGES) assertEquals("https://cdn.test/img", item.imageUrl)
                if (kind == SearchKind.VIDEOS) assertEquals("1:23", item.duration)
            }
        }
    }

    @Test fun boundedAndSanitizedFailures() = runBlocking {
        assertFalse(provider.http.followRedirects)
        assertFalse(provider.http.followSslRedirects)
        assertFalse(provider.http.retryOnConnectionFailure)
        for ((http, code, expected) in listOf(
            Triple(422, "SUBSCRIPTION_TOKEN_INVALID", SIGN_IN_REQUIRED), Triple(422, "OTHER", UNSUPPORTED_INPUT),
            Triple(400, "OPTION_NOT_IN_PLAN", PROVIDER_ERROR), Triple(403, "API_KEY_NOT_GRANTED", PROVIDER_ERROR),
            Triple(429, "QUOTA_LIMITED", QUOTA_EXCEEDED), Triple(429, "RATE_LIMITED", RATE_LIMITED),
            Triple(401, "", SIGN_IN_REQUIRED), Triple(503, "", PROVIDER_ERROR), Triple(403, "", PROVIDER_ERROR),
        ) + listOf(301, 302, 303, 307, 308).map { Triple(it, "", PROVIDER_ERROR) }) {
            status = http
            body = """{"error":{"code":"$code","detail":"$key"}}"""
            val before = requests.size
            val result = provider.search(SearchRequest("query"), key) as SearchResult.Failed
            assertEquals(before + 1, requests.size)
            assertEquals(expected, result.error.code)
            assertFalse(result.error.message.contains(key))
            if (code.contains("PLAN") || code.contains("GRANTED")) assertTrue("plan" in result.error.message)
        }
        status = 200
        body = """{"web":{"results":[]}}"""
        assertTrue((provider.search(SearchRequest("q"), key) as SearchResult.Success).results.isEmpty())
        for (kind in SearchKind.entries) {
            for (empty in listOf("{}", """{"web":null,"news":null,"images":null,"videos":null,"grounding":null,"results":null}""")) {
                body = empty
                val result = provider.search(SearchRequest("q", kind = kind), key) as SearchResult.Success
                assertTrue(result.results.isEmpty())
            }
        }
        for (bad in listOf("invalid", body + " ".repeat(2097152),
            """{"web":{"results":[{"url":"https://example.org","title":"$key"}]}}""")) {
            body = bad
            assertTrue(provider.search(SearchRequest("q"), key) is SearchResult.Failed)
        }
    }

    @Test fun registryPreservesCredentialsAndChecksGrantsAtEveryBoundary() = runBlocking {
        val keys = mutableMapOf<String, String>()
        var reads = 0
        val registry = SearchProviders({ reads++; keys[it] }, { id, value -> keys[id] = value }, { keys.remove(it) }, listOf(provider))
        val request = SearchRequest("x")
        assertEquals(ACCESS_REQUIRED, (registry.search(request) { false } as SearchResult.Failed).error.code)
        assertEquals(0, reads)
        assertEquals(SIGN_IN_REQUIRED, (registry.search(request) { true } as SearchResult.Failed).error.code)
        assertEquals(UNSUPPORTED_INPUT, (registry.search(request.copy(provider = "unknown")) { true } as SearchResult.Failed).error.code)
        assertTrue(requests.isEmpty())
        body = """{"web":{"results":[]}}"""
        assertNull(registry.connect("brave", key))
        assertEquals("1", requests.single().url.queryParameter("count"))
        assertEquals(setOf("brave"), registry.capabilities())
        assertEquals(1, requests.size)
        assertNull(registry.test("brave"))
        for (limit in 1..2) {
            var checks = 0
            val before = requests.size
            assertEquals(ACCESS_REQUIRED, (registry.search(request) { ++checks <= limit } as SearchResult.Failed).error.code)
            assertEquals(before + limit - 1, requests.size)
        }
        status = 401
        assertEquals(SIGN_IN_REQUIRED, registry.connect("brave", UUID.randomUUID().toString())?.code)
        assertEquals(key, keys["brave"])
        registry.disconnect("brave")
        assertTrue(registry.capabilities().isEmpty())
    }
}
