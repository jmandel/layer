package dev.mandel.layer.inference.providers

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CloudUsageParsingTest {
    @Test
    fun parsesOpenRouterCachedTokensAcrossProviderShapes() {
        assertEquals(
            41200L,
            parseOpenRouterCachedTokens(
                JSONObject("""{"prompt_tokens":44251,"prompt_tokens_details":{"cached_tokens":41200}}"""),
            ),
        )
        assertEquals(
            0L,
            parseOpenRouterCachedTokens(
                JSONObject("""{"prompt_tokens":5184,"prompt_tokens_details":{"cached_tokens":0}}"""),
            ),
        )
        assertEquals(
            12345L,
            parseOpenRouterCachedTokens(JSONObject("""{"prompt_cache_hit_tokens":12345}""")),
        )
        assertEquals(
            9876L,
            parseOpenRouterCachedTokens(JSONObject("""{"cache_read_input_tokens":9876}""")),
        )
        assertNull(
            parseOpenRouterCachedTokens(
                JSONObject("""{"prompt_tokens":5184,"prompt_tokens_details":{"cached_tokens":null}}"""),
            ),
        )
        assertNull(parseOpenRouterCachedTokens(JSONObject("""{"prompt_tokens":5184}""")))
    }

    @Test
    fun parsesOpenAiResponsesCachedTokens() {
        assertEquals(
            16384L,
            parseOpenAiCachedTokens(
                JSONObject("""{"input_tokens":20000,"input_tokens_details":{"cached_tokens":16384}}"""),
            ),
        )
        assertEquals(
            0L,
            parseOpenAiCachedTokens(
                JSONObject("""{"input_tokens":1000,"input_tokens_details":{"cached_tokens":0}}"""),
            ),
        )
        assertNull(
            parseOpenAiCachedTokens(
                JSONObject("""{"input_tokens":1000,"input_tokens_details":{}}"""),
            ),
        )
    }
}
