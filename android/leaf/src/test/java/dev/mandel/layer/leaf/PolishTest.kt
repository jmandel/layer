package dev.mandel.layer.leaf

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.mandel.layer.client.inference.*
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.margin.MarginSession
import dev.mandel.layer.leaf.margin.initialModel
import dev.mandel.layer.leaf.ui.MarginForm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import dev.mandel.layer.leaf.ui.CloudPreference
import dev.mandel.layer.leaf.ui.MarginTasks
import dev.mandel.layer.leaf.ui.ModelRow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PolishTest {
    @get:Rule val ui = createComposeRule()
    private val scope = MainScope()
    @After fun cancelRequests() = scope.cancel()

    @Test fun onlyAnExplicitCloudChoiceShowsTheProviderSwitch() {
        val cloud = ModelInfo("cloud", Provider.OPENROUTER, "account", "Atlas", setOf(InputModality.TEXT))
        val local = ModelInfo("local", Provider.GEMMA, "local", "Gemma", setOf(InputModality.TEXT))
        val caps = Capabilities(1, listOf(cloud), emptyList(), emptyMap(), false, true)
        var route by mutableStateOf(caps.initialModel(null, null))
        ui.setContent {
            var confirm by remember { mutableStateOf(true) }
            LayerTheme {
                Column {
                    ModelRow(caps, route, { route = it }, {}, {})
                    CloudPreference(route, confirm) { confirm = it }
                }
            }
        }
        val ask = ui.onNodeWithText("Ask before sending my question and excerpts to OpenRouter")
        ask.assertDoesNotExist()
        ui.onNodeWithText("Choose a model").performClick()
        ui.onNodeWithText("Cloud · Atlas").performClick()
        ask.assertIsOn().performClick().assertIsOff()
        ui.runOnIdle { route = local }
        ask.assertDoesNotExist()
        assertEquals(cloud, caps.initialModel(cloud.id, cloud.accountId))
        assertEquals(null, caps.initialModel(cloud.id, "different account"))
        assertEquals(local, caps.copy(models = listOf(local, cloud), localGranted = true)
            .initialModel(cloud.id, cloud.accountId))
    }

    @Test fun marginReviewsStreamsSavesAndAcceptsAnotherQuestion() {
        val cloud = ModelInfo("cloud", Provider.OPENROUTER, "account", "Atlas", setOf(InputModality.TEXT))
        val caps = Capabilities(1, listOf(cloud), emptyList(), emptyMap(), false, true)
        val book = Book("one", "Rhymes", "Mother Goose", "EPUB", 0, true, false, emptySet(), emptyList())
        val cut = Boundary(8, selection = "diddle diddle", chapter = "The Cat")
        val finish = CompletableDeferred<Unit>()
        val sent = mutableListOf<InferenceRequest>()
        var saved = ""
        val session = MarginSession(scope, Mutex(), book, cut, { true }, { error("Unexpected history") }, { caps }) {
            sent += it
            flow {
                emit(InferenceEvent.Delta("A refrain"))
                finish.await()
                emit(InferenceEvent.Delta(" [repeated]."))
                emit(InferenceEvent.Completed(Usage(), FinishReason.STOP))
            }
        }
        ui.setContent {
            LayerTheme {
                Column(Modifier.height(260.dp)) {
                    MarginForm(session, cloud, true, { error("Unexpected approval") }, { saved = session.answer }) {}
                }
            }
        }
        ui.onNodeWithText(cut.selection).assertIsDisplayed()
        ui.onNodeWithText("Ask").assertIsNotEnabled()
        ui.onNodeWithText("Explain").performScrollTo().performClick()
        val field = ui.onNode(hasSetTextAction())
        field.assert(hasText(Starter.Explain.question))
        ui.onNodeWithText("Include book & chapter").performScrollTo().assertIsOn().performClick()
        field.performScrollTo().performClick().performTextReplacement("Why twice?")
        field.performImeAction()
        val body = MarginDraft("Why twice?", false).prompt(book, cut, null, null)!!.body
        ui.onNodeWithText(body).assertExists()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        ui.onNodeWithText("Send to OpenRouter").performScrollTo().performClick()
        ui.onNodeWithText("Writing answer…").assertIsDisplayed()
        ui.onNodeWithText("A refrain").assertExists()
        ui.onNodeWithText("Ask").assertIsNotEnabled()
        ui.onNodeWithText("Save as note").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(Part.Text(body)), sent.single().parts)
            finish.complete(Unit)
        }
        ui.onNodeWithText("View sent prompt").performScrollTo().performClick()
        val prompt = ui.onNodeWithText(body).assertIsDisplayed().getUnclippedBoundsInRoot()
        val hide = ui.onNodeWithText("Hide sent prompt").assertIsDisplayed()
        assertTrue(prompt.top >= hide.getUnclippedBoundsInRoot().bottom)
        hide.performClick()
        ui.onNodeWithText(body).assertDoesNotExist()
        ui.onNodeWithText("Save as note").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("A refrain [repeated].", saved) }
        field.performScrollTo().performTextReplacement("Why rhyme?")
        ui.onNodeWithText("View sent prompt").assertDoesNotExist()
        ui.onNodeWithText("Ask").performScrollTo().performClick()
        ui.onNodeWithText("Review prompt for OpenRouter").assertExists()
        ui.onNodeWithText("Cancel").performScrollTo().performClick()
        field.assert(hasText("Why rhyme?"))
        ui.runOnIdle { assertEquals(1, sent.size) }
    }

    @Test fun pageQuestionsNeedNoSelectionOrHistory() {
        val local = ModelInfo("gemma", Provider.GEMMA, "local", "Gemma", setOf(InputModality.TEXT))
        val caps = Capabilities(1, listOf(local), emptyList(), emptyMap(), true, false)
        val book = Book("one", "Rhymes", "", "EPUB", 0, true, false, emptySet(), emptyList())
        var reads = 0
        val sent = mutableListOf<InferenceRequest>()
        val session = MarginSession(scope, Mutex(), book, Boundary(8), { true },
            { reads++; listOf(Block("one", 7, 0, "Earlier text")) }, { caps }) {
            sent += it
            flowOf(InferenceEvent.Delta("A rhyme."),
                InferenceEvent.Completed(Usage(), FinishReason.STOP))
        }
        ui.setContent {
            LayerTheme { Column { MarginForm(session, local, true, {}, {}) {} } }
        }
        ui.onNodeWithText("Selected text").assertDoesNotExist()
        ui.onNodeWithText("Key themes").assertExists()
        ui.onNodeWithText("Recap so far").performScrollTo().performClick()
        ui.onNodeWithText("Include book & chapter").performScrollTo().performClick()
        ui.onNodeWithText("Ask").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("What is a nursery rhyme?")
        ui.onNodeWithText("Ask").performScrollTo().performClick()
        ui.onNodeWithText("A rhyme.").assertExists()
        ui.runOnIdle {
            assertEquals(0, reads)
            val text = (sent.single().parts.single() as Part.Text).text
            assertTrue(text.endsWith("<question>\nWhat is a nursery rhyme?\n</question>"))
            assertTrue("Rhymes" !in text && "Earlier text" !in text)
        }
        ui.onNodeWithText("Recap so far").performScrollTo().performClick()
        ui.onNodeWithText("Include book & chapter").performScrollTo().performClick()
        ui.onNodeWithText("Ask").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(1, reads)
            assertTrue("<earlier_passages>\n<passage>Earlier text</passage>\n</earlier_passages>" in
                (sent.last().parts.single() as Part.Text).text)
        }
    }

    @Test fun catalogOnlySubmitsExplicitSearches() {
        val queries = mutableListOf<String>()
        ui.setContent {
            var query by remember { mutableStateOf("") }
            LayerTheme { PillSearch(query, { query = it }, "Search catalog", onSearch = { queries.add(it) }) }
        }
        val input = ui.onNode(hasSetTextAction())
        input.performImeAction()
        input.performTextInput("  Alice ")
        ui.runOnIdle { assertEquals(emptyList<String>(), queries) }
        input.performImeAction()
        ui.onNodeWithContentDescription("Clear search").performClick()
        // Type incrementally so the Search button mounts on the first character and recomposes as the query grows.
        input.performTextInput("A")
        ui.waitForIdle()
        input.performTextInput("usten")
        ui.onNodeWithContentDescription("Search").performClick()
        ui.runOnIdle { assertEquals(listOf("Alice", "Austen"), queries) }
    }

    @Test fun marginAskUsesLatestConfirmationAndModel() {
        val cloud = ModelInfo("openrouter/gpt", Provider.OPENROUTER, "acct", "GPT", setOf(InputModality.TEXT))
        val caps = Capabilities(1, listOf(cloud), emptyList(), emptyMap(), true, false)
        val book = Book("one", "Rhymes", "", "EPUB", 0, true, false, emptySet(), emptyList())
        val sent = mutableListOf<InferenceRequest>()
        val session = MarginSession(scope, Mutex(), book, Boundary(8), { true }, { emptyList() }, { caps }) {
            sent += it
            flowOf(InferenceEvent.Delta("Answer."), InferenceEvent.Completed(Usage(), FinishReason.STOP))
        }
        var confirm by mutableStateOf(false)
        ui.setContent {
            LayerTheme { Column { MarginForm(session, cloud, confirm, {}, {}) {} } }
        }
        ui.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("Explain this line")
        ui.waitForIdle()
        // Turning review back on while Ask is already enabled must not send with stale confirm = false.
        ui.runOnIdle { confirm = true }
        ui.waitForIdle()
        ui.onNodeWithText("Ask").performScrollTo().performClick()
        ui.onNodeWithText("Review prompt for OpenRouter").assertExists()
        ui.runOnIdle { assertEquals(0, sent.size) }
    }

    @Test fun narrowMarginScrollsBothWaysAndKeepsModelActionsInline() {
        var access = 0
        var settings = 0
        var chosen = ""
        ui.setContent {
            LayerTheme {
                Column(Modifier.width(280.dp)) {
                    MarginTasks(true) { chosen = it.label }
                    ModelRow(null, null, {}, { access++ }, { settings++ })
                }
            }
        }
        val row = ui.onNode(hasScrollToIndexAction())
        fun select(label: String) {
            ui.onNodeWithText(label).assertIsDisplayed().performClick()
            ui.runOnIdle { assertEquals(label, chosen) }
            ui.waitForIdle()
            val viewport = row.getUnclippedBoundsInRoot()
            val text = ui.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(text.left >= viewport.left && text.right <= viewport.right)
        }
        row.performTouchInput { swipeLeft() }
        select("Translate")
        row.performTouchInput { swipeRight() }
        select("Explain")
        val allow = ui.onNodeWithText("Allow in Layer")
        val models = ui.onNodeWithContentDescription("Layer models")
        assertEquals(allow.fetchSemanticsNode().boundsInRoot.center.y, models.fetchSemanticsNode().boundsInRoot.center.y)
        allow.performClick()
        models.performClick()
        ui.runOnIdle { assertEquals(1, access); assertEquals(1, settings) }
    }
}
