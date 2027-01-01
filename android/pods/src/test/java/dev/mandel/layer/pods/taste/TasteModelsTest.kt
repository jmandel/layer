package dev.mandel.layer.pods.taste

import android.app.Application
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.ModelInfo
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.pods.db.PodsLocalPrefs
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.TasteProfile
import dev.mandel.layer.pods.model.TasteProfileUi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TasteModelsTest {
    private fun model(id: String, provider: Provider, account: String, label: String) =
        ModelInfo(id = id, provider = provider, accountId = account, label = label, inputs = setOf(InputModality.TEXT))

    private val gemmaSmall = model("gemma-4-e2b", Provider.GEMMA, "local", "Gemma 4 E2B")
    private val gemmaLarge = model("gemma-4-e4b", Provider.GEMMA, "local", "Gemma 4 E4B")
    private val router = model("vendor/first", Provider.OPENROUTER, "openrouter", "First · OpenRouter")
    private val routerDefault = model("vendor/default", Provider.OPENROUTER, "openrouter", "Default · OpenRouter")
    private val routerAstra = model("openai/gpt-6.3-astra", Provider.OPENROUTER, "openrouter", "GPT-6.3-Astra · OpenRouter")
    private val planMini = model("gpt-5.4-mini", Provider.CHATGPT, "chatgpt", "GPT-5.4 mini · ChatGPT plan")
    private val planAstra = model("gpt-6.3-astra", Provider.CHATGPT, "chatgpt", "GPT-6.3-Astra · ChatGPT plan")

    private fun caps(vararg models: ModelInfo, cloud: Boolean = true, local: Boolean = true) = Capabilities(
        protocolVersion = 7,
        models = models.toList(),
        profiles = listOf(
            Profile(id = "openrouter", label = "Default", accountId = "openrouter", modelId = "vendor/default", provider = Provider.OPENROUTER),
        ),
        defaults = mapOf(Tier.SMART_CLOUD to "openrouter", Tier.FAST_LOCAL to "gemma-4-e4b"),
        localGranted = local,
        cloudGranted = cloud,
    )

    private fun pick(caps: Capabilities, saved: String? = null, cloudEnabled: Boolean = true) =
        TasteModels.resolve(TasteModels.routeInfo(caps), saved, cloudEnabled)

    @Test
    fun defaultPrefersChatGptPlanAstraThenPlanThenLayerDefaultThenLocal() {
        val astra = pick(caps(gemmaSmall, routerAstra, routerDefault, planMini, planAstra))!!
        assertEquals("chatgpt" to "gpt-6.3-astra", astra.accountId to astra.modelId)
        assertEquals("GPT-6.3-Astra", astra.label)
        assertEquals("ChatGPT plan", astra.tag)

        assertEquals("gpt-5.4-mini", pick(caps(gemmaSmall, routerAstra, routerDefault, planMini))?.modelId)
        assertEquals("vendor/default", pick(caps(gemmaSmall, router, routerDefault))?.modelId)
        assertEquals("vendor/first", pick(caps(gemmaSmall, router))?.modelId)
        assertEquals("gemma-4-e4b", pick(caps(gemmaSmall, gemmaLarge))?.modelId)
        assertNull(pick(caps()))
    }

    @Test
    fun astraPresetIsFoundByItsUpstreamModel() {
        val preset = model("preset:abc", Provider.CHATGPT, "chatgpt", "Careful").copy(upstreamModelId = "gpt-6.3-astra")
        assertEquals("preset:abc", pick(caps(planMini, preset))?.modelId)
    }

    @Test
    fun savedChoiceWinsAndOnDeviceNeverMovesToCloud() {
        val all = caps(gemmaSmall, gemmaLarge, routerDefault, planAstra)
        fun keyOf(id: String) = TasteModels.routeInfo(all).models.first { it.modelId == id }.key

        assertEquals("vendor/default", pick(all, keyOf("vendor/default"))?.modelId)
        assertEquals("gemma-4-e2b", pick(all, keyOf("gemma-4-e2b"))?.modelId)
        // A cloud model Layer no longer offers falls back to the default.
        assertEquals("gpt-6.3-astra", pick(all, "openrouter|gone")?.modelId)
        // An on-device one falls back to another on-device model, or to none.
        assertEquals("gemma-4-e4b", pick(caps(gemmaLarge, planAstra), keyOf("gemma-4-e2b"))?.modelId)
        assertNull(pick(caps(planAstra), keyOf("gemma-4-e2b")))
    }

    @Test
    fun cloudTurnedOffStaysOnDevice() {
        assertEquals("gemma-4-e2b", pick(caps(gemmaSmall, planAstra), cloudEnabled = false)?.modelId)
        assertNull(pick(caps(planAstra), cloudEnabled = false))
    }

    @Test
    fun onlyReadyAndAllowedModelsAreOffered() {
        val downloadable = gemmaLarge.copy(availability = Availability.DOWNLOADABLE)
        assertEquals(
            listOf("gemma-4-e2b"),
            TasteModels.routeInfo(caps(gemmaSmall, downloadable, planAstra, cloud = false)).models.map { it.modelId },
        )
        assertEquals(
            listOf("gpt-6.3-astra"),
            TasteModels.routeInfo(caps(gemmaSmall, planAstra, local = false)).models.map { it.modelId },
        )
    }

    @Test
    fun cloudIsOnUntilTurnedOff() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(TasteProfileUi().cloudEnabled)
        assertTrue(PodsLocalPrefs(context).tasteCloudEnabled)
        assertNull(PodsLocalPrefs(context).tasteModelKey)

        PodsLocalPrefs(context).tasteCloudEnabled = false
        PodsLocalPrefs(context).tasteModelKey = "chatgpt|gpt-6.3-astra"
        assertFalse(PodsLocalPrefs(context).tasteCloudEnabled)
        assertEquals("chatgpt|gpt-6.3-astra", PodsLocalPrefs(context).tasteModelKey)
    }

    @Test
    fun requestsNameTheSelectedModel() {
        val sent = mutableListOf<InferenceRequest>()
        val submit: (InferenceRequest) -> Flow<InferenceEvent> = { req -> sent.add(req); emptyFlow() }
        val inference = TasteInference(submitInference = submit, fetchCapabilities = { null })
        val episode = Episode(id = "e", feedId = "f", mediaUrl = "https://m/e.mp3", title = "Kernels")
        val feed = Feed(id = "f", url = "https://a/f", title = "Systems")
        val digest = EpisodeDigestBuilder.build(ephemeralId = "e01", showTitle = feed.title, episode = episode, rawShowNotesHtml = null)
        val candidates = listOf(ScoreCandidateInput(episode, feed, digest, "hash"))
        val profile = TasteProfile(manualText = "Prefer systems shows", revision = "r1")

        runBlocking {
            for (m in listOf(pick(caps(planAstra)), pick(caps(gemmaSmall)), null)) {
                inference.scoreEpisodes(profile, candidates, model = m)
            }
        }

        assertEquals(
            listOf(Target.Model("chatgpt", "gpt-6.3-astra"), Target.Model("local", "gemma-4-e2b"), Target.TierTarget(Tier.FAST_LOCAL)),
            sent.map { it.target },
        )
        assertEquals(listOf(Privacy.ALLOW_CLOUD, Privacy.LOCAL_ONLY, Privacy.LOCAL_ONLY), sent.map { it.privacy })
    }
}
