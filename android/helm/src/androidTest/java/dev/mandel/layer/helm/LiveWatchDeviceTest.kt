package dev.mandel.layer.helm

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WatchFixture : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val status = TextView(this).apply { text = "Waiting" }
        val web = WebView(this).apply { loadData("Pending", "text/html", "UTF-8") }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText("private-fixture")
            })
            addView(web)
        })
        status.postDelayed({
            status.text = "Complete"
            web.loadData("Updated", "text/html", "UTF-8")
        }, 5000)
    }
}

class WatchComposerTest {
    @get:Rule val compose = createComposeRule()

    @Test fun openSheetTracksWatchAndDismissesOnReplacement() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val initial = LiveWatchView(newId(), newId(), "Find news", "Reader", 7, Shape.PHONE,
            android.os.SystemClock.elapsedRealtime() + 300000, WatchState.Armed,
            on = LiveTriggers(screen = true), code = "return false")
        val watch = mutableStateOf(initial)
        val detail = mutableStateOf<ActivityDetail?>(null)
        compose.setContent {
            ChatActivityStripe(watch.value, GroupSummary(), emptyList(), false, 16.dp, { detail.value = it }, {})
            ActivitySheets(detail.value, app.agent, watch.value, emptyList(), { detail.value = null }, {})
        }
        compose.onNodeWithContentDescription("Live watch", substring = true).performClick()
        compose.onNodeWithText("Check now").assertIsEnabled()
        compose.runOnIdle { watch.value = initial.copy(checking = true) }
        compose.onNodeWithText("Check now").assertIsNotEnabled()
        compose.runOnIdle { watch.value = initial.copy(state = WatchState.Ready) }
        compose.onNodeWithText("Check now").assertDoesNotExist()
        compose.onNodeWithText("Cancel pending update").assertExists()
        compose.onNodeWithText("View screen").assertExists()
        compose.runOnIdle { watch.value = watch.value.copy(expired = true) }
        compose.onNodeWithText("View screen").assertDoesNotExist()
        compose.onNodeWithText("Screen closed. Update saved for this chat.").assertExists()
        compose.runOnIdle { watch.value = initial.copy(token = newId()) }
        compose.onNodeWithText("Technical details").assertDoesNotExist()
        compose.runOnIdle { assertNull(detail.value) }
    }

    @Test fun idleWatchKeepsComposerEnabledAndStopsAreIndependent() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val host = Host({}, {}, {}, {}, {}, {}, {}, Voice(app)) { _, _ -> }
        val chat = newId()
        val answering = mutableStateOf(false)
        val watching = mutableStateOf(true)
        val detail = mutableStateOf<ActivityDetail?>(null)
        val view = LiveWatchView(chat, newId(), "Waiting for completion", "Example", 7, Shape.PHONE,
            android.os.SystemClock.elapsedRealtime() + 300000, WatchState.Armed, on = LiveTriggers(screen = true), code = "return false")
        compose.setContent {
            Column {
                val watch = view.takeIf { watching.value }
                ChatActivityStripe(watch, GroupSummary(), emptyList(), false, 16.dp, { detail.value = it }, {})
                if (watch != null && detail.value == ActivityDetail.Watch(watch.token)) {
                    WatchSheet(app.agent, watch, { detail.value = null }) { watching.value = false }
                }
                Composer(host, chat, "Message", onStop = if (answering.value) ({ answering.value = false }) else null) { _, _ ->
                    answering.value = true
                }
            }
        }
        compose.onNodeWithContentDescription("Stop this answer").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add photos or files").assertIsEnabled()
        compose.onNodeWithContentDescription("Speak").assertIsEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Any news?")
        compose.onNodeWithContentDescription("Send").performClick()
        compose.onNodeWithContentDescription("Stop this answer").performClick()
        compose.onNodeWithContentDescription("Live watch", substring = true).performClick()
        compose.onNodeWithText("Check now").assertIsEnabled()
        compose.onNodeWithText("Technical details").performScrollTo().performClick()
        compose.onNodeWithText("return false").assertExists()
        compose.onNodeWithText("Technical details").performScrollTo().performClick()
        compose.runOnIdle { answering.value = true }
        compose.onNodeWithText("Stop watching").performScrollTo().performClick()
        compose.onNodeWithText("Stop watching").assertDoesNotExist()
        compose.onNodeWithContentDescription("Stop this answer").assertExists()
    }
}

/** Run on a test installation with Layer phone access enabled and no active watch. */
class LiveWatchDeviceTest {
    @Test fun accessibilityEventsAndHandoff() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pkg = instrumentation.context.packageName
        check(Phone.connect(instrumentation.targetContext))
        val server = requireNotNull(Phone.server.value)
        val screen = server.createScreen(720, 1280, 280)
        val token = UUID.randomUUID().toString()
        try {
            assertEquals("opened", server.open(screen, arrayOf("-n", "$pkg/${WatchFixture::class.java.name}"), pkg))
            server.startScreenWatch(screen, token)
            val change = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(20000) {
                    Phone.screenDirty.first { (id, key) ->
                        id == screen && key == token && server.snapshotScreenText(screen).contains("Complete")
                    }
                }
            }
            change.await()
            val sample = JSONObject(server.snapshotScreenText(screen))
            assertEquals(pkg, sample.getString("app"))
            assertFalse(sample.getString("text").contains("private-fixture"))
            server.resetScreenReading(screen)
            assertTrue(server.snapshotScreenText(screen).contains("Complete"))
            val receipt = JSONObject(server.handoffToOwner(screen))
            assertEquals("onPhone", receipt.getString("status"))
            assertTrue(JSONObject(server.snapshotScreenText(screen)).has("error"))
            assertEquals("returned", JSONObject(server.reclaimFromOwner(screen, receipt.getInt("taskId"))).getString("status"))
        } finally {
            server.stopScreenWatch(screen, token)
            server.releaseScreen(screen)
        }
    }
}
