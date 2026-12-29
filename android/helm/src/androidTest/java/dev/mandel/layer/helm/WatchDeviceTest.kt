package dev.mandel.layer.helm

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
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

    @Test fun stripeKeepsAllDestinationsVisibleAtBothWidths() {
        val watch = WatchView("root", "watch", "News", WatchTrigger.Poll(30), "return false", Long.MAX_VALUE)
        val member = AgentMember("root", "child", "root", "agent", AgentKind.SWARM, "read", MemberState.Working, 1, null, true)
        val plan = Checklist(listOf(Checklist.Step("x".repeat(120))))
        val width = mutableStateOf(360.dp)
        val kinds = mutableStateOf(ActivityKind.entries.toList())
        compose.setContent {
            Column(Modifier.width(width.value)) {
                ChatActivityStripe(
                    listOfNotNull(watch.takeIf { ActivityKind.Watch in kinds.value }),
                    GroupSummary(members = listOfNotNull(member.takeIf { ActivityKind.Board in kinds.value })),
                    16.dp, {}, {}, checklist = plan.takeIf { ActivityKind.Plan in kinds.value },
                    screenLive = ActivityKind.Screen in kinds.value,
                    previewPorts = if (ActivityKind.Preview in kinds.value) listOf(8080) else emptyList())
            }
        }
        for (size in listOf(220, 360)) for (mask in 1 until (1 shl ActivityKind.entries.size)) {
            val visible = ActivityKind.entries.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
            compose.runOnIdle { width.value = size.dp; kinds.value = visible }
            val bounds = visible.map { kind ->
                val prefix = when (kind) {
                    ActivityKind.Plan -> "Plan,"
                    ActivityKind.Watch -> "Watch,"
                    ActivityKind.Board -> "Subagent board,"
                    ActivityKind.Screen -> "Screen live"
                    ActivityKind.Preview -> "Open or stop previews,"
                }
                compose.onNodeWithContentDescription(prefix, substring = true).assertIsDisplayed()
                    .fetchSemanticsNode().boundsInRoot
            }
            assertTrue(bounds.zipWithNext().all { (a, b) -> a.right <= b.left || a.bottom <= b.top })
        }
    }

    @Test fun finishedDirectFooterOpensAndTogglesAtBothWidths() {
        val member = AgentMember("root", "child", "root", "agent", AgentKind.DIRECT, "read", MemberState.Stopped, 1, null, false)
        val width = mutableStateOf(360.dp)
        val selected = mutableStateOf(false)
        compose.setContent {
            Column(Modifier.width(width.value)) {
                ChatActivityStripe(emptyList(), GroupSummary(members = listOf(member)), 16.dp, {},
                    { selected.value = !selected.value }, boardSelected = selected.value, idle = true)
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
            ChatActivityStripe(emptyList(), GroupSummary(), 16.dp, { detail.value = it }, {},
                checklist = plan.value, idle = idle.value)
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
            ChatActivityStripe(watches.value, GroupSummary(), 16.dp, { detail.value = it }, {})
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
                ChatActivityStripe(listOfNotNull(watch), GroupSummary(), 16.dp, { detail.value = it }, {})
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
