package dev.mandel.layer.inference.ui

import dev.mandel.layer.inference.CloudModelOption
import dev.mandel.layer.inference.providers.ChatGptAuthException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ModelPickerTextTest {

    private val openRouter = listOf(
        CloudModelOption("anthropic/claude-sonnet-4.6", "Anthropic: Claude Sonnet 4.6", vision = true, contextTokens = 1_000_000),
        CloudModelOption("openai/gpt-5.4-mini", "OpenAI: GPT-5.4 mini", vision = true, contextTokens = 400_000),
        CloudModelOption("deepseek/deepseek-r1", "DeepSeek: R1", vision = false, contextTokens = 163_840),
        CloudModelOption("anthropic/claude-sonnet-4.6", "Duplicate row", vision = true),
    )

    @Test
    fun emptyQueryKeepsServerOrderAndDropsDuplicateIds() {
        val out = filterModels(buildModelSearchIndex(openRouter), "", visionOnly = false)
        assertEquals(
            listOf("anthropic/claude-sonnet-4.6", "openai/gpt-5.4-mini", "deepseek/deepseek-r1"),
            out.map { it.id },
        )
        assertEquals("Anthropic: Claude Sonnet 4.6", out.first().label)
    }

    @Test
    fun queryMatchesLabelOrIdCaseInsensitivelyWithAllTerms() {
        val index = buildModelSearchIndex(openRouter)
        assertEquals(listOf("anthropic/claude-sonnet-4.6"), filterModels(index, "  CLAUDE   sonnet ", false).map { it.id })
        assertEquals(listOf("deepseek/deepseek-r1"), filterModels(index, "deepseek/", false).map { it.id })
        assertEquals(listOf("openai/gpt-5.4-mini"), filterModels(index, "gpt mini", false).map { it.id })
        assertTrue(filterModels(index, "claude mini", false).isEmpty())
    }

    @Test
    fun visionFilterHidesTextOnlyModels() {
        val index = buildModelSearchIndex(openRouter)
        assertEquals(
            listOf("anthropic/claude-sonnet-4.6", "openai/gpt-5.4-mini"),
            filterModels(index, "", visionOnly = true).map { it.id },
        )
        assertTrue(filterModels(index, "deepseek", visionOnly = true).isEmpty())
    }

    @Test
    fun visionPillOnlyOfferedForMixedLists() {
        assertTrue(hasMixedVision(openRouter))
        assertFalse(hasMixedVision(openRouter.filter { it.vision }))
        assertFalse(hasMixedVision(emptyList()))
    }

    @Test
    fun filteringThreeHundredModelsIsCheap() {
        val many = (0 until 400).map { CloudModelOption("vendor$it/model-$it", "Vendor $it: Model $it", vision = it % 3 != 0) }
        val index = buildModelSearchIndex(many)
        val start = System.nanoTime()
        repeat(100) { filterModels(index, "model 1", visionOnly = true) }
        val perCallMs = (System.nanoTime() - start) / 100 / 1_000_000.0
        assertTrue("filter took $perCallMs ms", perCallMs < 16.0)
    }

    @Test
    fun contextWindowLabels() {
        assertEquals("128K", formatContextTokens(128_000))
        assertEquals("128K", formatContextTokens(131_072))
        assertEquals("32K", formatContextTokens(32_768))
        assertEquals("160K", formatContextTokens(163_840))
        assertEquals("200K", formatContextTokens(200_000))
        assertEquals("1M", formatContextTokens(1_000_000))
        assertEquals("1M", formatContextTokens(1_048_576))
        assertEquals("2M", formatContextTokens(2_000_000))
        assertEquals("1.5M", formatContextTokens(1_500_000))
        assertEquals("8.2K", formatContextTokens(8_200))
        assertEquals("512", formatContextTokens(512))
        assertNull(formatContextTokens(null))
        assertNull(formatContextTokens(0))
    }

    @Test
    fun refreshErrorsArePlainEnglishNeverRawStrings() {
        val cases = listOf(
            UnknownHostException("Unable to resolve host \"openrouter.ai\": No address associated with hostname"),
            SocketTimeoutException("timeout"),
            IllegalStateException("OpenRouter rejected the saved key (HTTP 401)."),
            IllegalStateException("OpenRouter models request failed (HTTP 502)."),
            IllegalStateException("OpenAI API quota exceeded — check your OpenAI billing settings."),
            IllegalStateException("java.lang.IllegalStateException: Expected BEGIN_OBJECT but was STRING at line 1"),
        )
        for (t in cases) {
            val msg = friendlyModelsError("OpenRouter", t)
            assertFalse(msg, "HTTP" in msg || "Exception" in msg || "BEGIN_OBJECT" in msg || "hostname" in msg)
        }
        assertEquals(
            "Couldn't reach OpenRouter. Check your connection and try again.",
            friendlyModelsError("OpenRouter", cases[0]),
        )
        assertEquals(
            "OpenRouter didn't accept the saved key. Disconnect and connect again.",
            friendlyModelsError("OpenRouter", cases[2]),
        )
        assertEquals(
            "Sign in to ChatGPT again to load its models.",
            friendlyModelsError("ChatGPT", ChatGptAuthException(requiresReauth = true, message = "invalid_grant")),
        )
        assertEquals(
            "Sign in to ChatGPT again to load its models.",
            friendlyModelsError("ChatGPT", IllegalStateException("ChatGPT session expired — sign in again in Layer.")),
        )
    }
}
