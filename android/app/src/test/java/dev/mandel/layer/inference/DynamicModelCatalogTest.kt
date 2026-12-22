package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.inference.providers.OpenAiResponsesEngine
import dev.mandel.layer.inference.providers.OpenRouterEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class DynamicModelCatalogTest {

    // ---- 1. ChatGPT SIWC models[] parsing ----

    @Test
    fun chatGptSiwcParsesListVisibilityPreservesOrderAndMapsSlugDisplayName() {
        val json = """
            {
              "models": [
                {
                  "slug": "gpt-5.4",
                  "display_name": "GPT-5.4",
                  "visibility": "list",
                  "context_window": 400000,
                  "input_modalities": ["text", "image"]
                },
                {
                  "slug": "internal-alpha-hidden",
                  "display_name": "Internal Alpha",
                  "visibility": "hide"
                },
                {
                  "slug": "gpt-5.4-mini",
                  "display_name": "GPT-5.4 mini",
                  "visibility": "list",
                  "context_window": 200000,
                  "input_modalities": ["text", "image"]
                },
                {
                  "slug": "o4-mini-text-only",
                  "display_name": "",
                  "visibility": "list",
                  "input_modalities": ["text"]
                },
                {
                  "slug": "unlisted-experiment",
                  "display_name": "Unlisted",
                  "visibility": "unlisted"
                },
                {
                  "slug": "missing-visibility",
                  "display_name": "No Visibility"
                },
                {
                  "slug": "gpt-5.4",
                  "display_name": "Duplicate Should Be Skipped",
                  "visibility": "list"
                }
              ]
            }
        """.trimIndent()

        val parsed = OpenAiResponsesEngine.parseChatGptModelsJson(json)
        assertEquals(
            listOf("gpt-5.4", "gpt-5.4-mini", "o4-mini-text-only"),
            parsed.map { it.id },
        )
        assertEquals(
            listOf("GPT-5.4", "GPT-5.4 mini", "o4-mini-text-only"),
            parsed.map { it.label },
        )
        assertEquals(listOf(true, true, false), parsed.map { it.vision })
        assertEquals(listOf(400_000, 200_000, null), parsed.map { it.contextTokens })
    }

    @Test
    fun chatGptSiwcFallsBackToDataArrayFormat() {
        val standardDataJson = """
            {
              "object": "list",
              "data": [
                {"id": "gpt-4.1", "created": 1744000000},
                {"id": "gpt-5.4", "display_name": "GPT-5.4", "created": 1750000000},
                {"id": "whisper-1", "created": 1760000000}
              ]
            }
        """.trimIndent()

        val parsed = OpenAiResponsesEngine.parseChatGptModelsJson(standardDataJson)
        assertEquals(listOf("gpt-5.4", "gpt-4.1"), parsed.map { it.id })
        assertEquals("GPT-5.4", parsed[0].label)
        assertEquals("gpt-4.1", parsed[1].label)

        val dataWithVisibilityJson = """
            {
              "data": [
                {"id": "gpt-5.4", "display_name": "GPT-5.4", "visibility": "list"},
                {"id": "gpt-5.4-secret", "display_name": "Secret", "visibility": "hide"},
                {"id": "o4-mini", "visibility": "list"}
              ]
            }
        """.trimIndent()
        val visParsed = OpenAiResponsesEngine.parseChatGptModelsJson(dataWithVisibilityJson)
        assertEquals(listOf("gpt-5.4", "o4-mini"), visParsed.map { it.id })
        assertEquals(listOf("GPT-5.4", "o4-mini"), visParsed.map { it.label })
    }

    // ---- 2. OpenAI API data[] parsing ----

    @Test
    fun openAiApiFiltersUtilityModelsAndSortsNewestFirst() {
        val json = """
            {
              "object": "list",
              "data": [
                {"id": "gpt-4o-mini", "created": 1721172717},
                {"id": "whisper-1", "created": 1790000000},
                {"id": "tts-1", "created": 1790000001},
                {"id": "tts-1-hd", "created": 1790000002},
                {"id": "gpt-4o-mini-tts", "created": 1790000003},
                {"id": "dall-e-3", "created": 1790000004},
                {"id": "gpt-image-1", "created": 1790000005},
                {"id": "text-embedding-3-large", "created": 1790000006},
                {"id": "omni-moderation-latest", "created": 1790000007},
                {"id": "babbage-002", "created": 1790000008},
                {"id": "davinci-002", "created": 1790000009},
                {"id": "sora-2", "created": 1790000010},
                {"id": "gpt-4o-realtime-preview", "created": 1790000011},
                {"id": "gpt-4o-audio-preview", "created": 1790000012},
                {"id": "gpt-4o-transcribe", "created": 1790000013},
                {"id": "gpt-3.5-turbo-instruct", "created": 1790000014},
                {"id": "o3-mini", "created": 1737146383},
                {"id": "gpt-5.4", "created": 1750000000},
                {"id": "o4-mini", "created": 1744225351},
                {"id": "gpt-4.1", "created": 1744000000},
                {"id": "chatgpt-4o-latest", "created": 1723515131},
                {"id": "o1", "created": 1734375816},
                {"id": "gpt-6-preview", "created": 1760000000}
              ]
            }
        """.trimIndent()

        val parsed = OpenAiResponsesEngine.parseOpenAiApiModelsJson(json)
        assertEquals(
            listOf(
                "gpt-6-preview",
                "gpt-5.4",
                "o4-mini",
                "gpt-4.1",
                "o3-mini",
                "o1",
                "chatgpt-4o-latest",
                "gpt-4o-mini",
            ),
            parsed.map { it.id },
        )
        // Modern models have vision=true; o3-mini is text-only.
        assertTrue(parsed.first { it.id == "gpt-5.4" }.vision)
        assertTrue(parsed.first { it.id == "o4-mini" }.vision)
        assertFalse(parsed.first { it.id == "o3-mini" }.vision)
    }

    // ---- 3. OpenRouter data[] parsing ----

    @Test
    fun openRouterParsesVisionModalitiesContextTokensAndPreservesFullCatalogOrder() {
        val data = JSONArray()
        // Model 1: input_modalities contains "image"
        data.put(
            JSONObject()
                .put("id", "anthropic/claude-sonnet-4.6")
                .put("name", "Anthropic: Claude Sonnet 4.6")
                .put("context_length", 200000)
                .put("architecture", JSONObject().put("input_modalities", JSONArray().put("text").put("image"))),
        )
        // Model 2: input_modalities is text-only
        data.put(
            JSONObject()
                .put("id", "deepseek/deepseek-r1")
                .put("name", "DeepSeek: R1")
                .put("context_length", 128000)
                .put("architecture", JSONObject().put("input_modalities", JSONArray().put("text"))),
        )
        // Model 3: no input_modalities, falls back to modality "text+image->text"
        data.put(
            JSONObject()
                .put("id", "google/gemini-2.5-pro")
                .put("name", "")
                .put("top_provider", JSONObject().put("context_length", 1000000))
                .put("architecture", JSONObject().put("modality", "text+image->text")),
        )
        // Model 4: modality "text->image" (image output, NOT vision input)
        data.put(
            JSONObject()
                .put("id", "black-forest-labs/flux-pro")
                .put("name", "FLUX Pro")
                .put("architecture", JSONObject().put("modality", "text->image")),
        )
        // Add 51 more models to verify NO 30-model cap exists and ordering is preserved verbatim.
        for (i in 1..51) {
            data.put(
                JSONObject()
                    .put("id", "vendor/model-$i")
                    .put("name", "Model $i")
                    .put("context_length", 32768 + i)
                    .put("architecture", JSONObject().put("input_modalities", JSONArray().put("text"))),
            )
        }

        val raw = JSONObject().put("data", data).toString()
        val parsed = OpenRouterEngine.parseModelsJson(raw)

        assertEquals(55, parsed.size)
        assertEquals("anthropic/claude-sonnet-4.6", parsed[0].id)
        assertEquals("Anthropic: Claude Sonnet 4.6", parsed[0].label)
        assertTrue(parsed[0].vision)
        assertTrue(parsed[0].supportsVision)
        assertEquals(200_000, parsed[0].contextTokens)

        assertEquals("deepseek/deepseek-r1", parsed[1].id)
        assertFalse(parsed[1].vision)
        assertEquals(128_000, parsed[1].contextTokens)

        assertEquals("google/gemini-2.5-pro", parsed[2].id)
        assertEquals("google/gemini-2.5-pro", parsed[2].label) // blank name falls back to id
        assertTrue(parsed[2].vision)
        assertEquals(1_000_000, parsed[2].contextTokens)

        assertEquals("black-forest-labs/flux-pro", parsed[3].id)
        assertFalse(parsed[3].vision)
        assertNull(parsed[3].contextTokens)

        assertEquals("vendor/model-1", parsed[4].id)
        assertEquals("vendor/model-51", parsed[54].id)
    }

    // ---- 4. Cache JSON encode/decode round-trip ----

    @Test
    fun cloudModelsCacheRoundTripsCleanlyAndHandlesCorruptInput() {
        val original = listOf(
            CloudModelOption(
                id = "anthropic/claude-sonnet-4.6",
                label = "Claude Sonnet 4.6",
                vision = true,
                contextTokens = 200_000,
            ),
            CloudModelOption(
                id = "deepseek/deepseek-r1",
                label = "DeepSeek R1",
                vision = false,
                contextTokens = null,
            ),
            CloudModelOption(
                id = "gpt-5.4",
                label = "GPT-5.4",
                vision = true,
                contextTokens = 400_000,
            ),
        )
        val ts = 1_750_123_456_789L
        val encoded = InferenceStore.encodeCloudModelsCache(original, updatedAtMs = ts)
        val decoded = InferenceStore.decodeCloudModelsCache(encoded)

        assertEquals(ts, decoded.updatedAtMs)
        assertEquals(original, decoded.models)

        // Malformed / missing inputs fail safely to empty catalog.
        assertEquals(CachedCloudCatalog(emptyList(), 0L), InferenceStore.decodeCloudModelsCache(null))
        assertEquals(CachedCloudCatalog(emptyList(), 0L), InferenceStore.decodeCloudModelsCache(""))
        assertEquals(CachedCloudCatalog(emptyList(), 0L), InferenceStore.decodeCloudModelsCache("{not-json"))
    }

    // ---- 5. Active model selection & label resolution ----

    @Test
    fun activeModelSelectionPicksFirstServerModelWhenUnsetOrMissing() {
        val live = listOf(
            CloudModelOption("gpt-5.4", "GPT-5.4"),
            CloudModelOption("gpt-5.4-mini", "GPT-5.4 mini"),
        )
        // Newly connected account with no model selected -> picks server's first model.
        assertEquals("gpt-5.4", CloudModelCatalog.selectActiveModel(null, live))
        assertEquals("gpt-5.4", CloudModelCatalog.selectActiveModel("   ", live))
        // Deprecated/removed slug not in live list -> picks server's first model.
        assertEquals("gpt-5.4", CloudModelCatalog.selectActiveModel("gpt-4-deprecated", live))
        // Valid user selection -> preserved.
        assertEquals("gpt-5.4-mini", CloudModelCatalog.selectActiveModel("gpt-5.4-mini", live))
        // Empty live list -> keeps existing selection.
        assertEquals("gpt-5.4-mini", CloudModelCatalog.selectActiveModel("gpt-5.4-mini", emptyList()))
    }

    @Test
    fun labelAndModelIdResolutionUsesCachedCatalogFirst() {
        val cached = listOf(
            CloudModelOption("openai/gpt-5.4", "OpenAI: GPT-5.4"),
            CloudModelOption("anthropic/claude-opus-4.6", "Anthropic: Claude Opus 4.6"),
        )
        // Label hits cache first.
        assertEquals("Anthropic: Claude Opus 4.6", CloudModelCatalog.resolveLabel("anthropic/claude-opus-4.6", cached))
        // Fallback strips vendor prefix without hard-coded lookup table.
        assertEquals("mystery-model-9", CloudModelCatalog.resolveLabel("acme/mystery-model-9", cached))
        assertEquals("plain-id", CloudModelCatalog.resolveLabel("plain-id", emptyList()))

        // InferenceService model ID resolution prefers explicit -> first cached -> fallback.
        assertEquals(
            "anthropic/claude-opus-4.6",
            InferenceService.resolveCloudModelId(Provider.OPENROUTER, "anthropic/claude-opus-4.6", cached),
        )
        assertEquals(
            "openai/gpt-5.4",
            InferenceService.resolveCloudModelId(Provider.OPENROUTER, "", cached),
        )
        assertEquals(
            OpenAiResponsesEngine.DEFAULT_CHATGPT_MODEL,
            InferenceService.resolveCloudModelId(Provider.CHATGPT, null, emptyList()),
        )
    }

    // ---- 6. Live loopback HTTP fetch tests ----

    @Test
    fun httpFetchersSendBearerAuthAndParseLiveResponses() = runBlocking(Dispatchers.Default) {
        val chatGptJson = """{"models":[{"slug":"gpt-5.4","display_name":"GPT-5.4","visibility":"list"},{"slug":"hidden","visibility":"hide"}]}"""
        val (cgAuth, cgRes) = withMockHttpServer(200, chatGptJson) { url, client ->
            OpenAiResponsesEngine.fetchChatGptModels("siwc-token-123", http = client, modelsUrl = url)
        }
        assertEquals("Bearer siwc-token-123", cgAuth)
        assertTrue(cgRes.isSuccess)
        assertEquals(listOf("gpt-5.4"), cgRes.getOrThrow().map { it.id })
        assertEquals(listOf("GPT-5.4"), cgRes.getOrThrow().map { it.label })

        val openAiJson = """{"data":[{"id":"whisper-1","created":200},{"id":"gpt-5.4","created":100},{"id":"o4-mini","created":150}]}"""
        val (oaAuth, oaRes) = withMockHttpServer(200, openAiJson) { url, client ->
            OpenAiResponsesEngine.fetchOpenAiApiModels("sk-test-key", http = client, modelsUrl = url)
        }
        assertEquals("Bearer sk-test-key", oaAuth)
        assertTrue(oaRes.isSuccess)
        assertEquals(listOf("o4-mini", "gpt-5.4"), oaRes.getOrThrow().map { it.id })

        val openRouterJson = """{"data":[{"id":"openai/gpt-5.4","name":"GPT-5.4","context_length":400000,"architecture":{"input_modalities":["text","image"]}}]}"""
        val (orAuth, orRes) = withMockHttpServer(200, openRouterJson) { url, client ->
            OpenRouterEngine.fetchAllModels(apiKey = null, http = client, modelsUrl = url)
        }
        assertNull(orAuth)
        assertTrue(orRes.isSuccess)
        assertEquals(1, orRes.getOrThrow().size)
        assertEquals(400_000, orRes.getOrThrow()[0].contextTokens)

        // HTTP 401 returns Result.failure rather than fake hard-coded models.
        val (_, failRes) = withMockHttpServer(401, """{"error":{"message":"Invalid API key"}}""") { url, client ->
            OpenAiResponsesEngine.fetchOpenAiApiModels("sk-bad", http = client, modelsUrl = url)
        }
        assertTrue(failRes.isFailure)
    }

    private suspend fun <T> withMockHttpServer(
        statusCode: Int,
        body: String,
        block: suspend (url: String, client: OkHttpClient) -> T,
    ): Pair<String?, T> {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val authHeader = AtomicReference<String?>(null)
        val serverThread = thread(isDaemon = true) {
            try {
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Authorization:", ignoreCase = true)) {
                            authHeader.set(line.substringAfter(':').trim())
                        }
                    }
                    val bodyBytes = body.toByteArray(Charsets.UTF_8)
                    val statusText = if (statusCode == 200) "OK" else "Error"
                    val resp = "HTTP/1.1 $statusCode $statusText\r\n" +
                        "Content-Type: application/json; charset=utf-8\r\n" +
                        "Content-Length: ${bodyBytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    val out = sock.getOutputStream()
                    out.write(resp.toByteArray(Charsets.US_ASCII))
                    out.write(bodyBytes)
                    out.flush()
                }
            } catch (_: Throwable) {
            }
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        return try {
            val res = block("http://127.0.0.1:${server.localPort}/v1/models", client)
            authHeader.get() to res
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
