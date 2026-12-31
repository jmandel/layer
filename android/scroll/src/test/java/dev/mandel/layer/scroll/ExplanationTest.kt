package dev.mandel.layer.scroll

import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.scroll.ModelPolicy.GEMINI_NANO_PROFILE_ID
import dev.mandel.layer.scroll.ai.AiBackend
import dev.mandel.layer.scroll.ai.AiDescribeState
import dev.mandel.layer.scroll.ai.layerExplanation
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.ui.LayerAiUi
import dev.mandel.layer.scroll.ui.explanationView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExplanationTest {
    private val url = "https://example.test/chart"
    private val local = sampleProfile("local").copy(label = "Gemma 4 · On device")
    private val cloud = sampleProfile("cloud", local = false).copy(label = "Vision · OpenRouter")
    private val caps = Capabilities(1, emptyList(), listOf(local, cloud), emptyMap(), true, true)
    private val layer = LayerAiUi.from(caps)
    private val repo = ScrollRepository(InMemoryScrollStore())
    private fun ReaderStore.view() = explanationView(aiDescribeStates.value[url],
        repo.getImageInsight(url)?.aiDescription, layer, selectedAiProfileId.value)

    @Test fun regenerateAndSwitchCoexistForSavedAndFreshResults() {
        val ready = AiDescribeState.Ready("New", AiBackend.LAYER, local.label)
        for (state in listOf(null, ready)) {
            val view = explanationView(state, "Saved", layer, local.id)
            assertTrue(view.canRegenerate)
            assertTrue(view.canSwitch)
            assertNull(view.status)
            assertEquals(local.id, view.currentId)
        }
        val standalone = explanationView(null, "Saved", LayerAiUi.from(null), null)
        assertTrue(standalone.canRegenerate)
        assertFalse(standalone.canSwitch)
        val textOnly = cloud.copy(inputs = setOf(InputModality.TEXT))
        assertEquals(listOf(local), LayerAiUi.from(caps.copy(profiles = listOf(local, textOnly))).profiles)
    }

    @Test fun switchPublishesBeforeHydrationAndStopRestoresCachedText() = runBlocking {
        repo.saveImageInsight(url, aiDescription = "Old")
        val reader = ReaderStore(this, CompletableDeferred(), repo, FakeAiReaderBackend(caps))
        reader.refreshLayerAiCapabilities()
        waitUntil { reader.layerAiCaps.value != null }
        reader.selectAiProfile(GEMINI_NANO_PROFILE_ID)
        reader.requestAiDescription(url, explicitProfileId = cloud.id)
        val view = reader.view()
        assertEquals("Connecting to Vision…", view.status)
        assertEquals(cloud.id, view.currentId)
        assertEquals(cloud.label, view.provenance)
        assertNull(view.displayText)
        assertFalse(view.canRegenerate)
        assertTrue(view.canSwitch)
        assertEquals(GEMINI_NANO_PROFILE_ID, reader.selectedAiProfileId.value)
        reader.cancelAiDescription(url)
        assertEquals("Old", reader.view().displayText)
        assertNull(reader.view().status)
    }

    @Test fun streamingIsProgressiveAndStopRestoresPreviousResultAndModel() = runBlocking {
        val next = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val backend = FakeAiReaderBackend(caps, layerFlowFactory = { _, profile, allowCloud ->
            flow {
                if (profile == local) {
                    emit(AiDescribeState.Ready("Original", AiBackend.LAYER))
                } else {
                    assertTrue(allowCloud)
                    try {
                        emit(AiDescribeState.Streaming("A", AiBackend.LAYER))
                        next.await()
                        emit(AiDescribeState.Streaming("A chart", AiBackend.LAYER))
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            }
        })
        val reader = ReaderStore(this, CompletableDeferred(Unit), repo, backend)
        reader.requestAiDescription(url)
        waitUntil { reader.view().displayText == "Original" }
        reader.requestAiDescription(url, explicitProfileId = cloud.id)
        assertNull(reader.view().displayText)
        waitUntil { reader.view().displayText == "A" }
        assertEquals("Streaming…", reader.view().status)
        assertEquals(cloud.label, reader.view().provenance)
        assertFalse(reader.view().canRegenerate)
        next.complete(Unit)
        waitUntil { reader.view().displayText == "A chart" }
        reader.cancelAiDescription(url)
        assertEquals("Original", reader.view().displayText)
        assertEquals(local.id, reader.view().currentId)
        waitUntil { cancelled.isCompleted }
        assertEquals("Original", repo.getImageInsight(url)?.aiDescription)
    }

    @Test fun layerDeltasPreserveWhitespaceAndProgressDoesNotHideText() = runBlocking {
        val states = layerExplanation(local.label, flowOf(
            InferenceEvent.Progress("Preparing image…"),
            InferenceEvent.Delta("A"),
            InferenceEvent.Delta(" "),
            InferenceEvent.Progress("Decoding"),
            InferenceEvent.Delta("chart\n"),
            InferenceEvent.Delta("  with bars."),
            InferenceEvent.Completed(Usage()),
        )).toList()
        assertEquals(6, states.size)
        assertEquals(listOf("A", "A ", "A chart\n", "A chart\n  with bars."),
            states.filterIsInstance<AiDescribeState.Streaming>().map { it.partialText })
        assertEquals("A chart\n  with bars.", (states.last() as AiDescribeState.Ready).text)
    }

    @Test fun nanoDownloadDoesNotRevealOldTextAndCanBeStopped() = runBlocking {
        repo.saveImageInsight(url, aiDescription = "Saved")
        val backend = FakeAiReaderBackend(caps, nanoFlowFactory = { _, allow ->
            flow {
                if (allow) {
                    emit(AiDescribeState.Downloading(1, 10))
                    awaitCancellation()
                } else emit(AiDescribeState.Downloadable(AiBackend.PROMPT))
            }
        })
        val reader = ReaderStore(this, CompletableDeferred(Unit), repo, backend)
        reader.requestAiDescription(url, explicitProfileId = GEMINI_NANO_PROFILE_ID)
        waitUntil { reader.aiDescribeStates.value[url] is AiDescribeState.Downloadable }
        reader.requestAiDescription(url, allowDownload = true, explicitProfileId = GEMINI_NANO_PROFILE_ID)
        assertEquals("Connecting to Gemini Nano…", reader.view().status)
        waitUntil { reader.aiDescribeStates.value[url] is AiDescribeState.Downloading }
        assertNull(reader.view().displayText)
        reader.cancelAiDescription(url)
        assertEquals("Saved", reader.view().displayText)
    }

    @Test fun coldCacheHitClearsCheckingWithoutInference() = runBlocking {
        val store = InMemoryScrollStore()
        ScrollRepository(store).saveImageInsight(url, aiDescription = "From disk")
        val cold = ScrollRepository(store)
        val reader = ReaderStore(this, CompletableDeferred(Unit), cold, FakeAiReaderBackend(caps))
        reader.requestAiDescription(url)
        assertTrue(reader.aiDescribeStates.value[url] is AiDescribeState.Checking)
        waitUntil { reader.aiDescribeStates.value[url] == null }
        assertEquals("From disk", cold.getImageInsight(url)?.aiDescription)
    }

    @Test fun missingProfileSurfacesErrorAndRetryUsesThatProfile() = runBlocking {
        val backend = FakeAiReaderBackend(caps.copy(profiles = emptyList()),
            layerFlowFactory = { _, profile, _ -> flowOf(AiDescribeState.Ready(profile.id, AiBackend.LAYER)) })
        val reader = ReaderStore(this, CompletableDeferred(Unit), repo, backend)
        reader.requestAiDescription(url, explicitProfileId = local.id)
        waitUntil { reader.aiDescribeStates.value[url] is AiDescribeState.Error }
        backend.caps = caps
        reader.requestAiDescription(url, explicitProfileId = reader.view().currentId)
        waitUntil { reader.view().displayText == local.id }
        assertEquals(local.label, reader.view().provenance)
    }
}
