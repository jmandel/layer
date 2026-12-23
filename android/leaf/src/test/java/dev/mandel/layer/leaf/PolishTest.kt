package dev.mandel.layer.leaf

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.leaf.core.Question
import dev.mandel.layer.leaf.ui.MarginTasks
import dev.mandel.layer.leaf.ui.ModelRow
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
        input.performTextInput("Austen")
        ui.onNodeWithContentDescription("Search").performClick()
        ui.runOnIdle { assertEquals(listOf("Alice", "Austen"), queries) }
    }

    @Test fun narrowMarginScrollsBothWaysAndKeepsModelActionsInline() {
        var access = 0
        var settings = 0
        ui.setContent {
            var question by remember { mutableStateOf(Question.Who) }
            LayerTheme {
                Column(Modifier.width(280.dp)) {
                    MarginTasks(question) { question = it }
                    ModelRow(null, null, {}, { access++ }, { settings++ })
                }
            }
        }
        val row = ui.onNode(hasScrollToIndexAction())
        fun select(label: String) {
            ui.onNodeWithText(label).assertIsDisplayed().performClick().assertIsSelected()
            ui.waitForIdle()
            val viewport = row.getUnclippedBoundsInRoot()
            val text = ui.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(text.left >= viewport.left && text.right <= viewport.right)
        }
        row.performTouchInput { swipeLeft() }
        select("Translate")
        row.performTouchInput { swipeRight() }
        select("Who")
        val allow = ui.onNodeWithText("Allow in Layer")
        val models = ui.onNodeWithContentDescription("Layer models")
        assertEquals(allow.fetchSemanticsNode().boundsInRoot.center.y, models.fetchSemanticsNode().boundsInRoot.center.y)
        allow.performClick()
        models.performClick()
        ui.runOnIdle { assertEquals(1, access); assertEquals(1, settings) }
    }
}
