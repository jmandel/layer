package dev.mandel.layer.pass

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EntryTapTest {
    @get:Rule val ui = createAndroidComposeRule<PassPreviewActivity>()

    @Test @Config(qualifiers = "w360dp-h800dp-port-mdpi")
    fun coverBrowse() = openMail(split = false, searching = false)

    @Test @Config(qualifiers = "w360dp-h800dp-port-mdpi")
    fun coverSearch() = openMail(split = false, searching = true)

    @Test @Config(qualifiers = "w673dp-h840dp-port-mdpi")
    fun unfoldedBrowse() = openMail(split = true, searching = false)

    @Test @Config(qualifiers = "w673dp-h840dp-port-mdpi")
    fun unfoldedSearch() = openMail(split = true, searching = true)

    private fun openMail(split: Boolean, searching: Boolean) {
        if (split) ui.onNodeWithText("Select an entry").assertIsDisplayed()
        else ui.onNodeWithText("Select an entry").assertDoesNotExist()
        if (searching) {
            ui.onNodeWithText("Search entries").performTouchInput { click() }
            ui.onNodeWithText("Search entries").performTextInput("mai")
            ui.onNodeWithText("bank").assertDoesNotExist()
        }
        // The live OTP hairline requests a frame forever. Drive transitions explicitly.
        ui.mainClock.autoAdvance = false
        ui.onNodeWithText("mail").assertIsDisplayed().performTouchInput { click() }
        ui.mainClock.advanceTimeBy(500)
        ui.runOnIdle { assertEquals(MainActivity.Screen.View("mail"), ui.activity.screen) }
        ui.onNodeWithText("Password").assertIsDisplayed()
        ui.onNodeWithText("personal/mail").assertIsDisplayed()
        ui.onNodeWithText("One-time code").assertIsDisplayed()
        if (split && !searching) {
            ui.onNodeWithText("bank").performTouchInput { click() }
            ui.mainClock.advanceTimeBy(500)
            ui.onNodeWithText("personal/bank").assertIsDisplayed()
        }
    }
}
