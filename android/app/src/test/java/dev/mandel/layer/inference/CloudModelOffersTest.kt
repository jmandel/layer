package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.CloudModelOfferResult
import dev.mandel.layer.client.inference.CloudModelSearchAccountStatus
import dev.mandel.layer.client.inference.CloudModelSearchMatch
import dev.mandel.layer.client.inference.CloudModelSearchQuery
import dev.mandel.layer.client.inference.CloudModelSearchResult
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.Provider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CloudModelOffersTest {
    @Test
    fun curatedDefaultsExcludeLegacyModelsAndNeverFabricateContextWindow() {
        val openRouterDefaults = CloudModelOffers.defaults(Provider.OPENROUTER)
        assertFalse(openRouterDefaults.any { "deepseek" in it })
        assertTrue("anthropic/claude-sonnet-5.6" in openRouterDefaults)

        val chatGptDefaults = CloudModelOffers.defaults(Provider.CHATGPT)
        assertFalse(chatGptDefaults.any { "gpt-4.1" in it })
        assertEquals(listOf("gpt-5.4", "gpt-5.4-mini"), chatGptDefaults)

        // When catalog lacks the active model, contextTokens stays null (never fabricated).
        val visible = CloudModelOffers.visibleOffers(
            provider = Provider.CHATGPT,
            activeModelId = "gpt-6.3-astra",
            explicitOfferIds = null,
            catalog = listOf(
                CloudModelOption("gpt-5.4", "GPT-5.4", vision = true, contextTokens = 272_000),
                CloudModelOption("gpt-5.4-mini", "GPT-5.4 Mini", vision = true, contextTokens = 272_000),
                CloudModelOption("gpt-4.1", "GPT-4.1", vision = true, contextTokens = 128_000),
            ),
        )
        assertEquals(listOf("gpt-6.3-astra", "gpt-5.4", "gpt-5.4-mini"), visible.map { it.id })
        assertNull(visible.first().contextTokens)
        assertEquals(272_000, visible[1].contextTokens)
    }

    @Test
    fun emptyExplicitOffersShowsActiveOnlyWhileMissingUsesDefaults() {
        val catalog = listOf(
            CloudModelOption("gpt-6.3-astra", "GPT-6.3-Astra", vision = true, contextTokens = 272_000),
            CloudModelOption("gpt-5.4", "GPT-5.4", vision = true, contextTokens = 272_000),
        )
        val activeOnly = CloudModelOffers.visibleOffers(Provider.CHATGPT, "gpt-6.3-astra", emptyList(), catalog)
        assertEquals(listOf("gpt-6.3-astra"), activeOnly.map { it.id })

        val defaults = CloudModelOffers.visibleOffers(Provider.CHATGPT, "gpt-6.3-astra", null, catalog)
        assertEquals(listOf("gpt-6.3-astra", "gpt-5.4"), defaults.map { it.id })
    }

    @Test
    fun searchRanksExactPrefixAndSubstringAndRespectsLimit() {
        val sources = listOf(
            CloudModelOffers.SearchSource(
                accountId = "openrouter",
                provider = Provider.OPENROUTER,
                activeModelId = "anthropic/claude-sonnet-5.6",
                offeredIds = setOf("anthropic/claude-sonnet-5.6", "anthropic/claude-opus-5.6"),
                catalog = listOf(
                    CloudModelOption("anthropic/claude-sonnet-5.6", "Claude Sonnet 5.6", true, 1_000_000),
                    CloudModelOption("anthropic/claude-opus-5.6", "Claude Opus 5.6", true, 1_000_000),
                    CloudModelOption("deepseek/deepseek-v4.1-flash-1214", "DeepSeek V4.1 Flash", false, 128_000),
                    CloudModelOption("x-ai/grok-4", "Grok 4", true, 256_000),
                ),
            ),
        )
        val (exact, moreExact) = CloudModelOffers.search("deepseek/deepseek-v4.1-flash-1214", sources, limit = 10)
        assertEquals(1, exact.size)
        assertFalse(moreExact)
        assertEquals("deepseek/deepseek-v4.1-flash-1214", exact[0].modelId)
        assertFalse(exact[0].vision)
        assertFalse(exact[0].offered)

        val (limited, more) = CloudModelOffers.search("", sources, limit = 2)
        assertEquals(2, limited.size)
        assertTrue(more)
        assertTrue(limited[0].active)
    }

    @Test
    fun wireRoundTripsSearchAndOfferDtos() {
        val q = CloudModelSearchQuery(query = "deepseek", accountId = "openrouter", refresh = true, limit = 15)
        assertEquals(q, InferenceWire.decodeModelSearchQuery(InferenceWire.encodeModelSearchQuery(q)))

        val res = CloudModelSearchResult(
            results = listOf(
                CloudModelSearchMatch("openrouter", Provider.OPENROUTER, "deepseek/deepseek-v4.1-flash-1214", "DeepSeek V4.1", false, 128_000, false, false),
            ),
            more = true,
            accounts = listOf(CloudModelSearchAccountStatus("openrouter", Provider.OPENROUTER, "live", 12345L, null)),
        )
        assertEquals(res, InferenceWire.decodeModelSearchResult(InferenceWire.encodeModelSearchResult(res)))

        val offer = CloudModelOfferResult("openrouter", "deepseek/deepseek-v4.1-flash-1214", offered = true, changed = true)
        assertEquals(offer, InferenceWire.decodeModelOfferResult(InferenceWire.encodeModelOfferResult(offer)))
    }

    @Test
    fun storeOffersMaterializeDefaultsSupportEmptyListAndRejectActiveRemoval() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val store = InferenceStore.shared(ctx)
        val acc = "test_offers_${System.nanoTime()}"
        val catalog = listOf(
            CloudModelOption("gpt-6.3-astra", "GPT-6.3-Astra", true, 272_000),
            CloudModelOption("gpt-5.4", "GPT-5.4", true, 272_000),
            CloudModelOption("gpt-5.4-mini", "GPT-5.4 Mini", true, 272_000),
            CloudModelOption("o3", "o3", true, 200_000),
        )
        try {
            assertNull(store.getOfferedModelIds(acc))

            // Removing one curated default materializes the remaining default.
            val rm1 = store.setModelOffered(acc, Provider.CHATGPT, "gpt-6.3-astra", "gpt-5.4-mini", offered = false, catalog = catalog)
            assertTrue(rm1.changed)
            assertFalse(rm1.offered)
            assertEquals(listOf("gpt-5.4"), store.getOfferedModelIds(acc))

            // Removing the last alternative leaves explicit [] (NOT null).
            val rm2 = store.setModelOffered(acc, Provider.CHATGPT, "gpt-6.3-astra", "gpt-5.4", offered = false, catalog = catalog)
            assertTrue(rm2.changed)
            assertEquals(emptyList<String>(), store.getOfferedModelIds(acc))

            // Removing the active model is rejected cleanly.
            val rmActive = store.setModelOffered(acc, Provider.CHATGPT, "gpt-6.3-astra", "gpt-6.3-astra", offered = false, catalog = catalog)
            assertEquals("ACTIVE_MODEL", rmActive.errorCode)

            // Adding a valid catalog model succeeds; duplicate add is idempotent.
            val add1 = store.setModelOffered(acc, Provider.CHATGPT, "gpt-6.3-astra", "o3", offered = true, catalog = catalog)
            assertTrue(add1.offered && add1.changed)
            val add2 = store.setModelOffered(acc, Provider.CHATGPT, "gpt-6.3-astra", "o3", offered = true, catalog = catalog)
            assertTrue(add2.offered && !add2.changed)

            // Adding unknown model is rejected.
            val bad = store.setModelOffered(acc, Provider.CHATGPT, "gpt-6.3-astra", "nope/fake", offered = true, catalog = catalog)
            assertEquals("MODEL_NOT_FOUND", bad.errorCode)

            // Removing a stale ID that disappeared from the catalog still succeeds.
            val rmStale = store.setModelOffered(acc, Provider.CHATGPT, "gpt-6.3-astra", "o3", offered = false, catalog = catalog.take(1))
            assertTrue(rmStale.changed && !rmStale.offered)
            assertEquals(emptyList<String>(), store.getOfferedModelIds(acc))
        } finally {
            store.clearOfferedModelIds(acc)
        }
    }
}
