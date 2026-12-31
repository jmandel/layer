package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.Box
import dev.mandel.layer.helm.server.Light
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.mandel.layer.helm.server.El
import dev.mandel.layer.helm.server.Reading
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.assertNull

class ScreenHandoffTest {
    @Test
    fun lightDetectsPureBlackSecureFrame() {
        val black = Light.of(Box(0, 0, 1080, 2340)) { _, _ -> 0x000000 }
        assertTrue(black.isBlack)

        val faint = Light.of(Box(0, 0, 1080, 2340)) { x, y -> if (x > 500 && y > 1000) 0x101010 else 0x000000 }
        assertFalse(faint.isBlack)
    }

    @Test
    fun onlyRepeatedScreenInteractionsWithoutProgressSuggestHandoff() {
        val first = HandoffHint.nextErrors(0, true, true, true)
        assertEquals(1, first)
        assertFalse(HandoffHint.shouldSuggest(PreviewAvailability.Unavailable, first))
        assertEquals(first, HandoffHint.nextErrors(first, false, true, true))
        val errors = HandoffHint.nextErrors(first, true, true, true)
        assertTrue(HandoffHint.shouldSuggest(PreviewAvailability.Unavailable, errors))
        assertFalse(HandoffHint.shouldSuggest(PreviewAvailability.Unknown, errors))
        assertFalse(HandoffHint.shouldSuggest(PreviewAvailability.Visible, errors))
        assertEquals(0, HandoffHint.nextErrors(errors, true, false, true))
        assertEquals(0, HandoffHint.nextErrors(errors, true, true, false))
    }

    @Test fun defaultQueueTimingRemainsAfter() {
        assertEquals(How.AFTER, DEFAULT_ENQUEUED_HOW)
        assertEquals("When done", How.AFTER.queueLabel(false))
        assertEquals("After you return the app", How.AFTER.queueLabel(true))
        assertEquals("Next step", How.NEXT.queueLabel(true))
    }

    private val opening = ScreenOwnership.Helm.open("chat", 8, "pkg")!!
    private fun receipt(status: String, task: Int = 42, visible: Boolean = true) =
        JSONObject().put("status", status).put("pkg", "pkg").put("taskId", task).put("visible", visible)
    private val held = opening.complete(receipt("onPhone")) as ScreenOwnership.OnPhone

    @Test fun handoffBindsTokenAndOnlyReturnsOnce() {
        assertEquals(ScreenOwnership.Helm, ScreenOwnership.Helm.preview(true).preview(false))
        assertNull(opening.open("chat", 8, "pkg"))
        assertNull(held.open("chat", 8, "pkg"))
        assertEquals(held, held.preview(false))
        assertNull(held.requestReturn(opening.token))
        assertNull(held.requestReturn(held.token.replace("/8/", "/9/")))
        assertNull(held.requestReturn(held.token.replace("chat", "other")))
        assertNull(held.requestReturn(held.token.replace("/42", "/43")))
        val returning = held.requestReturn(held.token)!!
        assertNull(returning.requestReturn(held.token))
        assertEquals(ScreenOwnership.Helm, returning.complete(receipt("returned")))
        assertNull(ScreenOwnership.Helm.requestReturn(held.token))
    }

    @Test fun failedOrMismatchedReceiptsNeverResume() {
        val failure = opening.complete(receipt("onPhone", visible = false)) as ScreenOwnership.RecoveryRequired
        assertEquals(42, failure.taskId)
        assertTrue(failure.retry().complete(receipt("onPhone", 43)) is ScreenOwnership.RecoveryRequired)
        val returning = held.requestReturn(held.token)!!
        for (bad in listOf(null, JSONObject(), receipt("returned", 43), receipt("returned", visible = false),
            receipt("returned").put("pkg", "other"), receipt("failed"))) {
            val retry = returning.complete(bad) as ScreenOwnership.RecoveryRequired
            assertEquals(returning, retry.retry())
        }
    }

    @Test fun closedRequiresExplicitFreshLaunch() {
        val closed = held.requestReturn(held.token)!!.complete(receipt("closed", visible = false)) as ScreenOwnership.RecoveryRequired
        assertEquals(ScreenOwnership.Reason.Closed, closed.reason)
        assertNull(closed.requestReturn(held.token))
        assertTrue(closed.retry().complete(receipt("returned")) is ScreenOwnership.RecoveryRequired)
        assertEquals(ScreenOwnership.Helm, closed.retry().complete(receipt("reopened")))
    }

    @Test fun transferDrainsCurrentCallAndBlocksAllNewWorkUntilVerifiedReturn() = runBlocking {
        val store = Store(ChatDb(File("unused"), File("unused-old")))
        val run = Run("chat", 0, "working", statusAt = 0, screen = 8, screenErrors = 3)
        store.begin(run)
        val release = CompletableDeferred<Unit>()
        val active = launch(start = CoroutineStart.UNDISPATCHED) { store.withHelm("chat") { release.await() } }
        val reserved = store.transition("chat") { opening }!!
        assertEquals(0, reserved.screenErrors)
        assertTrue(run.operations.isLocked)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { store.withHelm("chat") { "dispatch" } }
        release.complete(Unit)
        active.join()
        for (state in listOf(held, held.requestReturn(held.token)!!, opening.complete(null), opening)) {
            store.transition("chat") { state }
            yield()
            assertFalse(waiting.isCompleted)
        }
        store.transition("chat") { held.requestReturn(held.token)!!.complete(receipt("returned")) }
        assertEquals("dispatch", withTimeout(1000) { waiting.await() })
    }

    @Test fun stopDuringTransferCannotBeUndoneByLateSuccess() = runBlocking {
        val store = Store(ChatDb(File("unused"), File("unused-old")))
        store.begin(Run("chat", 0, "working", statusAt = 0, screen = 8, ownership = opening))
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { store.withHelm("chat") { error("must not run") } }
        store.transition("chat") { ScreenOwnership.Stopped }
        store.transition("chat") { if (it.ownership == opening) held else null }
        waiting.join()
        assertTrue(waiting.isCancelled)
        assertEquals(ScreenOwnership.Stopped, store.run("chat")!!.ownership)
    }

    private val box = Box(0, 0, 100, 100)
    @Test fun privateValuesNeverReachDescriptionsOrFoldedLabels() {
        val secret = El(box, text = "secret", desc = "secret", more = "secret", state = "secret", hint = "secret",
            edit = true, kids = listOf(El(box, text = "secret")))
        for (field in listOf(secret.copy(password = true), secret.copy(sensitive = true))) {
            val reading = Reading(listOf(El(box, can = true, kids = listOf(field))))
            assertFalse(reading.text.contains("secret"))
            assertFalse(reading.describe(field, 1, 0).contains("secret"))
            assertFalse(reading.json { 1 }.contains("secret"))
        }
        assertFalse(Reading(listOf(secret)).json { 1 }.contains("secret"))
    }

    @Test fun semanticControlsFoldLabelsAndOmitProseAndOffscreenNodes() {
        val reading = Reading(listOf(El(box, text = "Heading"),
            El(box, can = true, kids = listOf(El(box, text = "Details"))),
            El(box, text = "Past", can = true, place = -1),
            El(box, edit = true, focused = true, text = "private", hint = "Email"),
            El(box, checkable = true, checked = true, enabled = false, desc = "Alerts"),
            El(box, edit = true, password = true, text = "secret")))
        var ref = 0
        val list = semanticControls(reading.json { ++ref })
        assertEquals(listOf("Details", "Email", "Alerts", "Password"), list.map { it.label })
        assertEquals(2, list.first().ref)
        assertTrue(list[1].field && list[1].focused)
        assertTrue(list[2].checked == true && !list[2].enabled)
    }

    @Test fun nonSensitiveEditFieldsKeepLabelsAndChildButtonsInJsonWhileRedactingTypedText() {
        val searchField = El(
            box, type = "EditText", edit = true, focused = true,
            text = "Marc", desc = "Search", hint = "Search",
            kids = listOf(
                El(box, type = "ImageButton", can = true, desc = "Close search"),
                El(box, type = "ImageButton", can = true, desc = "Clear search"),
                El(box, type = "TextView", text = "Marc"), // passive echo of typed value
            ),
        )
        val composeField = El(
            box, type = "EditText", edit = true,
            text = "a@b.c",
            kids = listOf(El(box, type = "TextView", text = "Email")),
        )
        var ref = 0
        val json = Reading(listOf(searchField, composeField)).json { ++ref }
        assertFalse("typed value must not leak into JSON", json.contains("Marc"))
        assertFalse("typed value must not leak into JSON", json.contains("a@b.c"))
        val controls = semanticControls(json)
        assertEquals(listOf("Search", "Close search", "Clear search", "Email"), controls.map { it.label })

        // Typing a short letter ("a") or the word "search" still preserves Search / Close search buttons.
        val shortTyped = semanticControls(Reading(listOf(searchField.copy(text = "a"))).json { ++ref })
        assertEquals(listOf("Search", "Close search", "Clear search"), shortTyped.map { it.label })
        val wordTyped = semanticControls(Reading(listOf(searchField.copy(text = "search"))).json { ++ref })
        assertTrue("Close search" in wordTyped.map { it.label } && "Clear search" in wordTyped.map { it.label })

        // Password and sensitive fields still wipe every label and child button.
        val secretWithBtn = searchField.copy(
            password = true,
            kids = listOf(El(box, type = "ImageButton", can = true, desc = "Reveal secret")),
        )
        val secretJson = Reading(listOf(secretWithBtn)).json { ++ref }
        assertFalse(secretJson.contains("Search"))
        assertFalse(secretJson.contains("Reveal secret"))
    }
}
