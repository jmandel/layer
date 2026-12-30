package dev.mandel.layer.helm

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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

    /** The pill as the chat has it, with its sheets left to the test. */
    @Composable
    private fun Pill(segments: List<ActivitySegment>, onMore: () -> Unit = {}, onOpen: (ActivitySegment) -> Unit) =
        LiveDock(segments, onOpen, onMore, newest = { null }, Modifier.padding(horizontal = 16.dp))

    private fun ActivitySegment.sheet() = if (kind == ActivityKind.Plan) ActivityDetail.Plan else ActivityDetail.Watches

    @Test fun pillShowsTheFirstAndOpensTheRestAtBothWidths() {
        val watch = WatchView("root", "watch", "News", WatchTrigger.Poll(30), "return false", Long.MAX_VALUE)
        val member = AgentMember("root", "child", "root", "agent", AgentKind.SWARM, "read", MemberState.Working, 1, null, true)
        val all = activitySegments(listOf(watch), GroupSummary(members = listOf(member)),
            checklist = Checklist(listOf(Checklist.Step("x".repeat(120)))), screenLive = true, previewPorts = listOf(8080))
        val width = mutableStateOf(360.dp)
        val shown = mutableStateOf(all)
        val opened = mutableListOf<ActivityKind>()
        val more = mutableStateOf(0)
        compose.setContent {
            Column(Modifier.width(width.value)) { Pill(shown.value, { more.value++ }) { opened += it.kind } }
        }
        for (size in listOf(220, 360)) for (from in all.indices) {
            val visible = all.drop(from)
            compose.runOnIdle { width.value = size.dp; shown.value = visible; opened.clear(); more.value = 0 }
            val main = compose.onNodeWithContentDescription(visible.first().description)
            main.assertIsDisplayed().assertHeightIsEqualTo(48.dp).performClick()
            compose.runOnIdle { assertEquals(listOf(visible.first().kind), opened) }
            val rest = compose.onNodeWithContentDescription("${visible.size - 1} more")
            if (visible.size == 1) rest.assertDoesNotExist() else {
                rest.assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
                compose.runOnIdle { assertEquals(1, more.value); assertEquals(1, opened.size) }
                assertTrue(main.fetchSemanticsNode().boundsInRoot.right <= rest.fetchSemanticsNode().boundsInRoot.left)
            }
        }
    }

    @Test fun finishedDirectFooterOpensAndTogglesAtBothWidths() {
        val member = AgentMember("root", "child", "root", "agent", AgentKind.DIRECT, "read", MemberState.Stopped, 1, null, false)
        val width = mutableStateOf(360.dp)
        val selected = mutableStateOf(false)
        compose.setContent {
            Column(Modifier.width(width.value)) {
                Pill(activitySegments(emptyList(), GroupSummary(members = listOf(member)), boardSelected = selected.value, idle = true)) {
                    selected.value = !selected.value
                }
            }
        }
        for (size in listOf(360, 220)) {
            compose.runOnIdle { width.value = size.dp }
            val footer = compose.onNodeWithContentDescription("1 agent", substring = true)
            footer.assertIsDisplayed().assertHeightIsEqualTo(48.dp).assertIsNotSelected()
            footer.performTouchInput { click() }
            footer.assertIsSelected().performTouchInput { click() }
            footer.assertIsNotSelected()
        }
    }

    @Test fun checklistStaysOpenOnCompletionAndClearRequiresIdle() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val plan = mutableStateOf<Checklist?>(Checklist(listOf(Checklist.Step("Find flights"))))
        val idle = mutableStateOf(false)
        val detail = mutableStateOf<ActivityDetail?>(null)
        compose.setContent {
            Pill(activitySegments(emptyList(), GroupSummary(), checklist = plan.value, idle = idle.value)) { detail.value = it.sheet() }
            ActivitySheets(detail.value, app.agent, emptyList(), plan.value, idle.value, { plan.value = null }) {
                detail.value = null
            }
        }
        compose.onNodeWithContentDescription("Plan, 0/1 · Find flights").performClick()
        compose.onNodeWithText("Clear").assertIsNotEnabled()
        compose.runOnIdle { plan.value = Checklist(listOf(Checklist.Step("Find flights", true))) }
        compose.onNodeWithContentDescription("Plan, 0/1 · Find flights").assertDoesNotExist()
        compose.onNodeWithText("1 of 1 complete").assertExists()
        compose.runOnIdle { idle.value = true }
        compose.onNodeWithText("Clear").assertIsEnabled().performClick()
        compose.runOnIdle { assertNull(detail.value) }
    }

    @Test fun sheetTracksLiveCoastAndIndependentStops() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val poll = WatchView(newId(), newId(), "News", WatchTrigger.Poll(30), "return false",
            System.currentTimeMillis() + HOUR, liveUntil = System.currentTimeMillis() + 900000)
        val screen = poll.copy(id = newId(), purpose = "Reader", on = WatchTrigger.Screen,
            app = "Reader", display = 7, liveUntil = null)
        val watches = mutableStateOf(listOf(poll, screen))
        val detail = mutableStateOf<ActivityDetail?>(null)
        compose.setContent {
            Pill(activitySegments(watches.value, GroupSummary())) { detail.value = it.sheet() }
            if (detail.value != null && watches.value.isNotEmpty()) {
                WatchSheet(app.agent, watches.value, { detail.value = null }) { w ->
                    watches.value = watches.value.filterNot { it.id == w.id }
                }
            } else ActivitySheets(detail.value, app.agent, watches.value, null, true, {}) { detail.value = null }
        }
        compose.onNodeWithContentDescription("2 watches", substring = true).performClick()
        compose.onNodeWithText("Live for", substring = true).assertExists()
        compose.runOnIdle { watches.value = listOf(poll.copy(liveUntil = null, checking = true), screen) }
        compose.onNodeWithText("Go live").assertExists()
        compose.onAllNodesWithText("Check now")[0].assertIsNotEnabled()
        compose.onAllNodesWithText("Stop watching")[0].performScrollTo().performClick()
        compose.onNodeWithText("View screen").assertExists()
        compose.runOnIdle { watches.value = listOf(screen.copy(status = WatchStatus.Completed, pending = 1, expired = true)) }
        compose.onNodeWithText("View screen").assertDoesNotExist()
        compose.onNodeWithText("Screen closed. Update saved for this chat.").assertExists()
        compose.onNodeWithText("Cancel pending update").performScrollTo().performClick()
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
        val view = WatchView(chat, newId(), "Waiting for completion", WatchTrigger.Screen,
            "return false", System.currentTimeMillis() + 300000, app = "Example", display = 7)
        compose.setContent {
            Column {
                val watch = view.takeIf { watching.value }
                Pill(activitySegments(listOfNotNull(watch), GroupSummary())) { detail.value = it.sheet() }
                if (watch != null && detail.value == ActivityDetail.Watches) {
                    WatchSheet(app.agent, listOf(watch), { detail.value = null }) { watching.value = false }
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
        compose.onNodeWithContentDescription("Watch, Screen", substring = true).performClick()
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
class WatchDeviceTest {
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
