package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.CostSource
import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.ModelInfo
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Route
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.inference.providers.ChatGptAuth
import dev.mandel.layer.inference.providers.GemmaEngine
import dev.mandel.layer.inference.providers.OpenAiResponsesEngine
import dev.mandel.layer.inference.providers.OpenRouterEngine
import dev.mandel.layer.inference.providers.PkceValidationResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class InferencePolicyAndCatalogTest {

    @Test
    fun vaultAppsArePermanentlyCloudProhibited() {
        assertTrue(InferenceStore.isCloudProhibited("dev.mandel.layer.pass"))
        assertTrue(InferenceStore.isCloudProhibited("dev.mandel.layer.totp"))
        assertFalse(InferenceStore.isCloudProhibited("dev.mandel.layer.scroll"))
        assertFalse(InferenceStore.isCloudProhibited("dev.mandel.layer.pods"))
    }

    @Test
    fun localModelCatalogAlignsWithGemmaEngineConfig() {
        val e2b = ModelCatalog.byId(ModelCatalog.GEMMA_4_E2B_ID)
        val e4b = ModelCatalog.byId(ModelCatalog.GEMMA_4_E4B_ID)
        assertNotNull(e2b)
        assertNotNull(e4b)
        assertTrue(e2b!!.expectedBytes > 2_000_000_000L)
        assertTrue(e4b!!.expectedBytes > 3_000_000_000L)
        assertEquals(64, e2b.sha256.length)
        assertEquals(64, e4b.sha256.length)
        assertEquals(setOf(InputModality.TEXT, InputModality.IMAGE), e2b.inputs)
        assertEquals(setOf(InputModality.TEXT, InputModality.IMAGE), e4b.inputs)
        assertFalse(InputModality.AUDIO in e2b.inputs)
        assertFalse(InputModality.AUDIO in e4b.inputs)
        assertEquals(GemmaEngine.CHAT_TOKENS, e2b.contextTokens)
        assertEquals(GemmaEngine.CHAT_TOKENS, e4b.contextTokens)
    }

    @Test
    fun openRouterCuratedCatalogSupportsVision() {
        assertTrue(OpenRouterEngine.CURATED_MODELS.isNotEmpty())
        assertTrue(OpenRouterEngine.CURATED_MODELS.all { it.supportsVision })
        assertTrue(OpenRouterEngine.CURATED_MODELS.any { it.id == OpenRouterEngine.DEFAULT_MODEL })
    }

    @Test
    fun openRouterPkceStateAndTtlValidation() {
        val now = 1_700_000_000_000L
        val spec = OpenRouterEngine.createPkceSessionSpec(nowMs = now)
        assertTrue(spec.state.length >= 21) // >= 128 bits base64url
        assertTrue(spec.codeVerifier.length >= 43)
        assertEquals(now + OpenRouterEngine.PKCE_TTL_MS, spec.expiresAtMs)
        assertTrue(spec.authUrlString.contains("state%3D${spec.state}"))

        val stored = OpenRouterEngine.encodePendingPkce(spec.codeVerifier, spec.state, spec.expiresAtMs)

        // Valid within TTL
        val valid = OpenRouterEngine.validatePkceCallback(stored, spec.state, nowMs = now + 60_000L)
        assertEquals(PkceValidationResult.Valid(spec.codeVerifier), valid)

        // State mismatch must NOT be valid (and caller keeps stored state intact)
        assertEquals(
            PkceValidationResult.StateMismatch,
            OpenRouterEngine.validatePkceCallback(stored, "wrong-state", nowMs = now + 60_000L),
        )
        assertEquals(
            PkceValidationResult.StateMismatch,
            OpenRouterEngine.validatePkceCallback(stored, null, nowMs = now + 60_000L),
        )

        // Expired after 5-min TTL
        assertEquals(
            PkceValidationResult.Expired,
            OpenRouterEngine.validatePkceCallback(stored, spec.state, nowMs = now + OpenRouterEngine.PKCE_TTL_MS + 1L),
        )

        // Missing stored session
        assertEquals(
            PkceValidationResult.Missing,
            OpenRouterEngine.validatePkceCallback(null, spec.state, nowMs = now),
        )
    }

    @Test
    fun openRouterSanitizeApiKeyRejectsControlChars() {
        assertEquals("sk-or-v1-abc123", OpenRouterEngine.sanitizeApiKey("  sk-or-v1-abc123  "))
        assertNull(OpenRouterEngine.sanitizeApiKey(""))
        assertNull(OpenRouterEngine.sanitizeApiKey("sk-or-v1-abc\r\nX-Injected: 1"))
        assertNull(OpenRouterEngine.sanitizeApiKey("sk-or-v1-abc\n123"))
    }

    @Test
    fun openAiReasoningModelsOmitTemperatureAndClassifyQuota429() {
        assertFalse(OpenAiResponsesEngine.supportsTemperature("o1"))
        assertFalse(OpenAiResponsesEngine.supportsTemperature("o1-mini"))
        assertFalse(OpenAiResponsesEngine.supportsTemperature("o3-mini"))
        assertFalse(OpenAiResponsesEngine.supportsTemperature("o4-mini"))
        assertFalse(OpenAiResponsesEngine.supportsTemperature("gpt-5"))
        assertFalse(OpenAiResponsesEngine.supportsTemperature("gpt-5.4-mini"))
        for (model in listOf("gpt-6", "gpt-6-mini", "gpt-6.2", "openai/GPT-6.1-sol")) {
            assertFalse(model, OpenAiResponsesEngine.supportsTemperature(model))
        }
        assertTrue(OpenAiResponsesEngine.supportsTemperature("gpt-60"))
        assertTrue(OpenAiResponsesEngine.supportsTemperature("gpt-4.1-mini"))
        assertTrue(OpenAiResponsesEngine.supportsTemperature("gpt-4.1"))

        val quotaBody = """{"error":{"type":"insufficient_quota","code":"insufficient_quota","message":"Quota exceeded"}}"""
        assertEquals(
            InferenceErrorCode.QUOTA_EXCEEDED,
            OpenAiResponsesEngine.classifyHttpError(429, quotaBody, isChatGptPlan = false).code,
        )
        val rateBody = """{"error":{"type":"requests","code":"rate_limit_exceeded","message":"Slow down"}}"""
        assertEquals(
            InferenceErrorCode.RATE_LIMITED,
            OpenAiResponsesEngine.classifyHttpError(429, rateBody, isChatGptPlan = false).code,
        )
    }

    @Test
    fun chatGptAuthQueryScopeAndNonceValidation() {
        val params = ChatGptAuth.parseQueryParams("code=abc%20123&state=xyz&bad=%ZZ&empty=")
        assertEquals("abc 123", params["code"])
        assertEquals("xyz", params["state"])
        assertEquals("", params["empty"])
        assertFalse(params.containsKey("bad"))

        val goodIdToken = fakeJwt(JSONObject().put("email", "u@example.com").put("nonce", "n-123"))
        val goodResp = JSONObject()
            .put("access_token", "opaque-access-token")
            .put("refresh_token", "rt-1")
            .put("expires_in", 3600)
            .put("scope", "openid email ${ChatGptAuth.SCOPE_DIRECT_PLAN}")
            .put("id_token", goodIdToken)

        val session = ChatGptAuth.parseTokenResponse(
            o = goodResp,
            fallbackClientId = "cid",
            fallbackRefresh = "",
            fallbackEmail = null,
            expectedNonce = "n-123",
            nowMs = 1000L,
        )
        assertEquals("u@example.com", session.email)
        assertTrue(session.scopes.contains(ChatGptAuth.SCOPE_DIRECT_PLAN))

        // Nonce mismatch must fail
        var nonceFailed = false
        try {
            ChatGptAuth.parseTokenResponse(
                o = goodResp,
                fallbackClientId = "cid",
                fallbackRefresh = "",
                fallbackEmail = null,
                expectedNonce = "different-nonce",
            )
        } catch (_: IllegalStateException) {
            nonceFailed = true
        }
        assertTrue(nonceFailed)

        // Omitted scope without JWT scope claim must NOT fabricate SCOPES
        val noScopeResp = JSONObject()
            .put("access_token", "opaque-without-jwt-scope")
            .put("refresh_token", "rt-2")
            .put("expires_in", 3600)
        var missingScopeFailed = false
        try {
            ChatGptAuth.parseTokenResponse(
                o = noScopeResp,
                fallbackClientId = "cid",
                fallbackRefresh = "",
                fallbackEmail = null,
                fallbackScopes = "",
                expectedNonce = null,
            )
        } catch (_: IllegalStateException) {
            missingScopeFailed = true
        }
        assertTrue(missingScopeFailed)

        // Omitted top-level scope succeeds when JWT access_token explicitly contains direct-plan scope
        val jwtAccess = fakeJwt(JSONObject().put("scp", listOf("openid", ChatGptAuth.SCOPE_DIRECT_PLAN)))
        val jwtScopeResp = JSONObject()
            .put("access_token", jwtAccess)
            .put("refresh_token", "rt-3")
            .put("expires_in", 3600)
        val jwtSession = ChatGptAuth.parseTokenResponse(
            o = jwtScopeResp,
            fallbackClientId = "cid",
            fallbackRefresh = "",
            fallbackEmail = null,
            expectedNonce = null,
        )
        assertTrue(jwtSession.scopes.contains(ChatGptAuth.SCOPE_DIRECT_PLAN))
    }

    @Test
    fun inferenceWireRoundTripsRequestCapabilitiesAndEvents() {
        val req = InferenceRequest(
            target = Target.Model("openrouter", "anthropic/claude-sonnet-5.6"),
            parts = listOf(Part.Text("Explain this chart")),
            privacy = Privacy.ALLOW_CLOUD,
            maxOutputTokens = 640,
            temperature = 0.35f,
        )
        val (reqJson, reqFds) = InferenceWire.encodeRequestJson(req)
        assertEquals(0, reqFds.size)
        val decodedReq = InferenceWire.decodeRequestJson(reqJson, reqFds)
        assertEquals(req.target, decodedReq.target)
        assertEquals(req.privacy, decodedReq.privacy)
        assertEquals(req.maxOutputTokens, decodedReq.maxOutputTokens)
        assertEquals(req.temperature, decodedReq.temperature, 0.001f)
        assertEquals(req.parts, decodedReq.parts)

        val caps = Capabilities(
            protocolVersion = InferenceWire.PROTOCOL_VERSION,
            models = listOf(
                ModelInfo(
                    id = ModelCatalog.GEMMA_4_E2B_ID,
                    provider = Provider.GEMMA,
                    accountId = "local",
                    label = "Gemma 4 E2B",
                    inputs = setOf(InputModality.TEXT, InputModality.IMAGE),
                    maxImages = 4,
                    contextTokens = 4096,
                    maxOutputTokens = 2048,
                    streaming = true,
                    availability = Availability.READY,
                ),
            ),
            profiles = listOf(
                Profile(
                    id = ModelCatalog.GEMMA_4_E2B_ID,
                    label = "Gemma 4 E2B · On device",
                    accountId = "local",
                    modelId = ModelCatalog.GEMMA_4_E2B_ID,
                    provider = Provider.GEMMA,
                    local = true,
                    inputs = setOf(InputModality.TEXT, InputModality.IMAGE),
                    availability = Availability.READY,
                ),
            ),
            defaults = mapOf(Tier.VISION_LOCAL to ModelCatalog.GEMMA_4_E2B_ID),
            localGranted = true,
            cloudGranted = false,
        )
        val decodedCaps = InferenceWire.decodeCapabilitiesJson(InferenceWire.encodeCapabilitiesJson(caps))
        assertEquals(caps, decodedCaps)

        val events = listOf(
            InferenceEvent.Queued(ahead = 2),
            InferenceEvent.Started(Route(Provider.OPENROUTER, "anthropic/claude-sonnet-5.6", "Claude", local = false, upstream = "Anthropic")),
            InferenceEvent.Progress("Loading", completed = 10, total = 100, unit = "MB"),
            InferenceEvent.Delta("hello "),
            InferenceEvent.Completed(Usage(100, 42, 10, 520, CostSource.PROVIDER_REPORTED), FinishReason.LENGTH),
            InferenceEvent.Failed(InferenceError(InferenceErrorCode.QUOTA_EXCEEDED, "Limit reached")),
            InferenceEvent.Cancelled,
        )
        for (ev in events) {
            val (type, payload) = InferenceWire.encodeEventPayload(ev)
            assertEquals(ev, InferenceWire.decodeEventPayload(type, payload))
        }
    }

    @Test
    fun inferenceServiceCallerVerificationAndPartLimitsFailClosed() {
        assertEquals("dev.mandel.layer.scroll", InferenceService.resolveSingleCallerPackage(arrayOf("dev.mandel.layer.scroll")))
        assertNull(InferenceService.resolveSingleCallerPackage(null))
        assertNull(InferenceService.resolveSingleCallerPackage(emptyArray()))
        assertNull(InferenceService.resolveSingleCallerPackage(arrayOf("dev.mandel.layer.pass", "dev.mandel.layer")))

        val tooManyParts = InferenceRequest(
            target = Target.TierTarget(Tier.VISION_LOCAL),
            parts = List(InferenceService.MAX_PARTS + 1) { Part.Text("x") },
        )
        assertEquals(
            InferenceErrorCode.CONTEXT_TOO_LARGE,
            InferenceService.validateRequestMetadata(tooManyParts)?.code,
        )

        val emptyReq = InferenceRequest(
            target = Target.TierTarget(Tier.VISION_LOCAL),
            parts = emptyList(),
        )
        assertEquals(
            InferenceErrorCode.UNSUPPORTED_INPUT,
            InferenceService.validateRequestMetadata(emptyReq)?.code,
        )
    }

    private fun fakeJwt(payload: JSONObject): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString("""{"alg":"RS256"}""".toByteArray(Charsets.UTF_8))
        val body = enc.encodeToString(payload.toString().toByteArray(Charsets.UTF_8))
        return "$header.$body.sig"
    }
}
