package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.CloudModelOfferMutation
import dev.mandel.layer.client.inference.CloudModelOfferResult
import dev.mandel.layer.client.inference.CloudModelSearchAccountStatus
import dev.mandel.layer.client.inference.CloudModelSearchMatch
import dev.mandel.layer.client.inference.CloudModelSearchQuery
import dev.mandel.layer.client.inference.CloudModelSearchResult
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.ModelInfo
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.ServingInfo
import dev.mandel.layer.client.inference.Usage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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

    @Test
    fun optionsCodecEnforcesStrictSchemaPrivacyFloorAndProviderPayloadTranslation() {
        // Valid OpenRouter Modal Fast + ZDR options parse and translate cleanly.
        val modalFastJson = """
            {
              "serviceTier": "fast",
              "provider": {
                "only": ["modal/fast"],
                "allowFallbacks": false,
                "zdr": true,
                "dataCollection": "deny"
              },
              "reasoning": { "effort": "medium", "exclude": true }
            }
        """.trimIndent()
        val parsed = CloudModelOptionsCodec.parseStrict(modalFastJson, Provider.OPENROUTER)
        assertEquals(ServiceTier.FAST, parsed.serviceTier)
        assertEquals(listOf("modal/fast"), parsed.provider?.only)
        assertEquals(false, parsed.provider?.allowFallbacks)
        assertEquals(true, parsed.provider?.zdr)
        assertEquals(DataCollection.DENY, parsed.provider?.dataCollection)
        assertEquals(ReasoningEffort.MEDIUM, parsed.reasoning?.effort)
        assertEquals(true, parsed.reasoning?.exclude)

        val orPayload = JSONObject().put("model", "deepseek/deepseek-v4.1-flash-1214")
        CloudModelOptionsCodec.applyOpenRouterOptions(orPayload, parsed)
        assertEquals("fast", orPayload.getString("service_tier"))
        val p = orPayload.getJSONObject("provider")
        assertEquals("modal/fast", p.getJSONArray("only").getString(0))
        assertEquals(false, p.getBoolean("allow_fallbacks"))
        assertEquals(true, p.getBoolean("zdr"))
        assertEquals("deny", p.getString("data_collection"))
        val r = orPayload.getJSONObject("reasoning")
        assertEquals("medium", r.getString("effort"))
        assertEquals(true, r.getBoolean("exclude"))

        // Strict validation rejects unknown keys, type coercions, conflicting routing, and unsupported provider fields.
        assertThrows(InvalidModelOptionException::class.java) {
            CloudModelOptionsCodec.parseStrict("""{"extra": 1}""", Provider.OPENROUTER)
        }
        assertThrows(InvalidModelOptionException::class.java) {
            CloudModelOptionsCodec.parseStrict("""{"provider": {"zdr": "true"}}""", Provider.OPENROUTER)
        }
        assertThrows(InvalidModelOptionException::class.java) {
            CloudModelOptionsCodec.parseStrict("""{"provider": {"only": ["modal"], "ignore": ["modal"]}}""", Provider.OPENROUTER)
        }
        assertThrows(InvalidModelOptionException::class.java) {
            CloudModelOptionsCodec.parseStrict("""{"provider": {"order": ["modal"], "sort": "latency"}}""", Provider.OPENROUTER)
        }
        assertThrows(InvalidModelOptionException::class.java) {
            CloudModelOptionsCodec.parseStrict("""{"serviceTier": "priority"}""", Provider.CHATGPT)
        }
        assertThrows(InvalidModelOptionException::class.java) {
            CloudModelOptionsCodec.parseStrict("""{"provider": {"zdr": true}}""", Provider.OPENAI_API)
        }

        // OpenAI API gets service_tier + reasoning.effort; ChatGPT plan never gets service_tier.
        val apiOpts = CloudModelOptionsCodec.parseStrict("""{"serviceTier":"priority","reasoning":{"effort":"high"}}""", Provider.OPENAI_API)
        val apiPayload = JSONObject().put("reasoning", JSONObject().put("summary", "auto"))
        CloudModelOptionsCodec.applyOpenAiOptions(apiPayload, apiOpts, isChatGptPlan = false)
        assertEquals("priority", apiPayload.getString("service_tier"))
        assertEquals("high", apiPayload.getJSONObject("reasoning").getString("effort"))
        assertEquals("auto", apiPayload.getJSONObject("reasoning").getString("summary"))

        val chatGptPayload = JSONObject().put("service_tier", "priority")
        CloudModelOptionsCodec.applyOpenAiOptions(chatGptPayload, apiOpts, isChatGptPlan = true)
        assertFalse(chatGptPayload.has("service_tier"))
        assertEquals("high", chatGptPayload.getJSONObject("reasoning").getString("effort"))

        // Immutable account-level ZDR floor: presets cannot relax account zdr_only.
        val zdrAccount = CloudAccount("openrouter", Provider.OPENROUTER, "OpenRouter", "sk-test", JSONObject().put("zdr_only", true), 0L)
        val permissive = CloudModelOptionsCodec.parseStrict(
            """{"provider":{"only":["modal/fast"],"zdr":false,"dataCollection":"allow","allowFallbacks":true}}""",
            Provider.OPENROUTER,
        )
        val enforced = CloudModelOptionsCodec.enforceAccountPolicy(zdrAccount, permissive)
        assertEquals(listOf("modal/fast"), enforced.provider?.only)
        assertEquals(true, enforced.provider?.zdr)
        assertEquals(DataCollection.DENY, enforced.provider?.dataCollection)
        assertEquals(false, enforced.provider?.allowFallbacks)
    }

    @Test
    fun v2PresetsPersistMigrateLegacyDetectConflictsAndRetainHiddenConfig() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val store = InferenceStore.shared(ctx)
        val acc = "test_presets_${System.nanoTime()}"
        val catalog = listOf(
            CloudModelOption("anthropic/claude-sonnet-5.6", "Claude Sonnet 5.6", true, 1_000_000),
            CloudModelOption("deepseek/deepseek-v4.1-flash-1214", "DeepSeek V4.1 Flash", false, 128_000),
        )
        try {
            // Legacy v1 string array decodes seamlessly.
            store.setSetting("cloud_model_offers:$acc", """["deepseek/deepseek-v4.1-flash-1214"]""")
            val legacy = store.getOfferedModels(acc, Provider.OPENROUTER)
            assertEquals(listOf("deepseek/deepseek-v4.1-flash-1214"), legacy?.map { it.id })

            val modalOpts = CloudModelOptionsCodec.parseStrict(
                """{"serviceTier":"fast","provider":{"only":["modal/fast"],"allowFallbacks":false,"zdr":true,"dataCollection":"deny"}}""",
                Provider.OPENROUTER,
            )

            // Create a named preset alongside the base model.
            val p1 = store.upsertModelOffer(
                accountId = acc,
                provider = Provider.OPENROUTER,
                activeModelId = "anthropic/claude-sonnet-5.6",
                modelId = "deepseek/deepseek-v4.1-flash-1214",
                presetId = "deepseek-modal-fast",
                hasLabel = true,
                label = "DeepSeek Modal Fast",
                hasOptions = true,
                options = modalOpts,
                catalog = catalog,
            )
            assertNull(p1.errorCode)
            assertEquals("preset:deepseek-modal-fast", p1.offerId)
            assertTrue(p1.offered && p1.changed)

            // Reusing the same presetId for a different upstream model is rejected.
            val conflict = store.upsertModelOffer(
                accountId = acc,
                provider = Provider.OPENROUTER,
                activeModelId = "anthropic/claude-sonnet-5.6",
                modelId = "anthropic/claude-sonnet-5.6",
                presetId = "deepseek-modal-fast",
                hasLabel = false,
                label = null,
                hasOptions = false,
                options = null,
                catalog = catalog,
            )
            assertEquals("PRESET_ID_CONFLICT", conflict.errorCode)

            // Configure ordinary offer, then remove it from picker: hidden config is retained for old chats.
            val cfgBase = store.upsertModelOffer(
                accountId = acc,
                provider = Provider.OPENROUTER,
                activeModelId = "anthropic/claude-sonnet-5.6",
                modelId = "deepseek/deepseek-v4.1-flash-1214",
                presetId = null,
                hasLabel = false,
                label = null,
                hasOptions = true,
                options = modalOpts,
                catalog = catalog,
            )
            assertNull(cfgBase.errorCode)
            val rmBase = store.removeModelOffer(acc, Provider.OPENROUTER, "anthropic/claude-sonnet-5.6", "deepseek/deepseek-v4.1-flash-1214", catalog)
            assertNull(rmBase.errorCode)
            assertFalse(rmBase.offered)
            assertTrue(rmBase.changed)
            val storedAfterRm = store.getOfferedModels(acc, Provider.OPENROUTER)!!
            val hiddenBase = storedAfterRm.first { it.id == "deepseek/deepseek-v4.1-flash-1214" }
            assertFalse(hiddenBase.offered)
            assertEquals(ServiceTier.FAST, hiddenBase.options.serviceTier)

            // projectOffers hides the removed base offer while showing the active model and preset.
            val account = CloudAccount(acc, Provider.OPENROUTER, "OpenRouter", "sk-test", JSONObject(), 0L)
            val projected = CloudModelOffers.projectOffers(account, "anthropic/claude-sonnet-5.6", storedAfterRm, catalog)
            assertEquals(listOf("anthropic/claude-sonnet-5.6", "preset:deepseek-modal-fast"), projected.map { it.id })
            assertEquals("deepseek/deepseek-v4.1-flash-1214", projected[1].modelId)

            // Search attaches presetIds while keeping offered=false for the hidden ordinary base model.
            val (hits, _) = CloudModelOffers.search(
                query = "deepseek",
                sources = listOf(
                    CloudModelOffers.SearchSource(
                        accountId = acc,
                        provider = Provider.OPENROUTER,
                        activeModelId = "anthropic/claude-sonnet-5.6",
                        offeredIds = projected.filter { it.id == it.modelId }.mapTo(HashSet()) { it.id },
                        catalog = catalog,
                        presetsByModelId = projected.filter { it.id.startsWith("preset:") }.groupBy({ it.modelId }, { it.id }),
                    ),
                ),
            )
            assertEquals(1, hits.size)
            assertFalse(hits[0].offered)
            assertEquals(listOf("preset:deepseek-modal-fast"), hits[0].presetIds)

            // Removing the preset deletes it completely.
            val rmPreset = store.removeModelOffer(acc, Provider.OPENROUTER, "anthropic/claude-sonnet-5.6", "preset:deepseek-modal-fast", catalog)
            assertNull(rmPreset.errorCode)
            assertTrue(rmPreset.changed)
            assertTrue(store.getOfferedModels(acc, Provider.OPENROUTER)!!.none { it.id == "preset:deepseek-modal-fast" })

            // Corrupt stored offers fail closed instead of wiping user data.
            store.setSetting("cloud_model_offers:$acc", "{not valid json")
            val corrupt = store.upsertModelOffer(
                accountId = acc,
                provider = Provider.OPENROUTER,
                activeModelId = "anthropic/claude-sonnet-5.6",
                modelId = "deepseek/deepseek-v4.1-flash-1214",
                presetId = null,
                hasLabel = false,
                label = null,
                hasOptions = false,
                options = null,
                catalog = catalog,
            )
            assertEquals("CORRUPT_OFFERS", corrupt.errorCode)
        } finally {
            store.clearOfferedModelIds(acc)
        }
    }

    @Test
    fun protocolV6WireRoundTripsPresetsAndServingMetadata() {
        val mut = CloudModelOfferMutation(
            accountId = "openrouter",
            operation = "upsert",
            modelId = "deepseek/deepseek-v4.1-flash-1214",
            presetId = "deepseek-modal-fast",
            hasLabel = true,
            label = "DeepSeek Modal Fast",
            hasOptions = true,
            optionsJson = """{"serviceTier":"fast"}""",
        )
        assertEquals(mut, InferenceWire.decodeModelOfferMutation(InferenceWire.encodeModelOfferMutation(mut)))

        val res = CloudModelOfferResult(
            accountId = "openrouter",
            modelId = "deepseek/deepseek-v4.1-flash-1214",
            offered = true,
            changed = true,
            offerId = "preset:deepseek-modal-fast",
            label = "DeepSeek Modal Fast",
            optionsJson = """{"serviceTier":"fast"}""",
            effectiveOptionsJson = """{"serviceTier":"fast","provider":{"zdr":true}}""",
        )
        assertEquals(res, InferenceWire.decodeModelOfferResult(InferenceWire.encodeModelOfferResult(res)))

        val caps = dev.mandel.layer.client.inference.Capabilities(
            protocolVersion = InferenceWire.PROTOCOL_VERSION,
            models = listOf(
                ModelInfo(
                    id = "preset:deepseek-modal-fast",
                    provider = Provider.OPENROUTER,
                    accountId = "openrouter",
                    label = "DeepSeek Modal Fast · OpenRouter",
                    inputs = setOf(dev.mandel.layer.client.inference.InputModality.TEXT),
                    upstreamModelId = "deepseek/deepseek-v4.1-flash-1214",
                    optionsJson = """{"serviceTier":"fast"}""",
                    effectiveOptionsJson = """{"serviceTier":"fast","provider":{"zdr":true}}""",
                ),
            ),
            profiles = emptyList(),
            defaults = emptyMap(),
            localGranted = true,
            cloudGranted = true,
        )
        assertEquals(caps, InferenceWire.decodeCapabilities(InferenceWire.encodeCapabilities(caps)))

        val completed = InferenceEvent.Completed(
            usage = Usage(inputTokens = 100L, outputTokens = 20L),
            finishReason = FinishReason.STOP,
            serving = ServingInfo(upstream = "Modal", serviceTier = "priority"),
        )
        assertEquals(completed, InferenceWire.decodeEvent(InferenceWire.encodeEvent(completed)))

        val failed = InferenceEvent.Failed(
            error = InferenceError(InferenceErrorCode.PROVIDER_ERROR, "boom"),
            serving = ServingInfo(upstream = "Modal", serviceTier = "priority"),
        )
        assertEquals(failed, InferenceWire.decodeEvent(InferenceWire.encodeEvent(failed)))
    }
}
