package dev.mandel.layer.leaf

import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.ActionMode
import android.view.KeyEvent
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.view.WindowCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.inference.*
import dev.mandel.layer.leaf.core.Book
import dev.mandel.layer.leaf.core.Boundary
import dev.mandel.layer.leaf.core.Passage
import dev.mandel.layer.leaf.reader.Books
import dev.mandel.layer.leaf.reader.ImageHit
import dev.mandel.layer.leaf.reader.PdfSelection
import dev.mandel.layer.leaf.reader.SelectionAction
import dev.mandel.layer.leaf.reader.Target
import dev.mandel.layer.leaf.reader.Viewport
import dev.mandel.layer.leaf.reader.epubMenu
import dev.mandel.layer.leaf.reader.reader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ActivityTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun floatingSelectionCopiesHighlightsAndAsksDirectly() {
        val host = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = host.get()
        host.windowFocusChanged(true)
        val controller = activity.controller
        val book = Book("river", "River", "", "EPUB", 0L, true, false, emptySet(), emptyList())
        val reader = runBlocking { Books(activity).open(epub(activity.cacheDir)).reader() }
        val quote = "diddle diddle"
        val locator = reader.location.copy(text = reader.location.text.copy(highlight = quote))
        var verified = 0
        var cut: Boundary? = Boundary(0, selection = quote)
        val callback = reader.epubMenu(activity.lifecycleScope, { locator }, {
            assertEquals(locator, it)
            verified++
            cut
        })
        fun select(index: Int) {
            ui.runOnIdle {
                val mode = requireNotNull(activity.startActionMode(callback, ActionMode.TYPE_FLOATING))
                val menu = mode.menu
                val items = List(menu.size()) { menu.getItem(it) }
                assertEquals(listOf("Copy", "Highlight", "Ask"), items.map { it.title })
                assertTrue(menu.performIdentifierAction(items[index].itemId, 0))
            }
            ui.waitForIdle()
        }
        try {
            controller.opened.value = Open(book, reader, emptyMap())
            select(0)
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            assertEquals(quote, clipboard.primaryClip!!.getItemAt(0).text.toString())
            ui.onNodeWithText("Copied").assertExists()
            ui.onNodeWithText("Save highlight").assertDoesNotExist()
            ui.onNodeWithText("Selected text").assertDoesNotExist()
            select(1)
            ui.onNodeWithText(quote).assertExists()
            ui.onNodeWithText("Margin note").assertExists()
            ui.onNodeWithText("Save highlight").assertExists()
            ui.onNodeWithText("Selected text").assertDoesNotExist()
            ui.onNodeWithContentDescription("Close").performClick()
            assertEquals(0, verified)
            select(2)
            assertEquals(1, verified)
            ui.onNodeWithText("Selected text").assertIsDisplayed()
            ui.onNodeWithText(quote).assertIsDisplayed()
            ui.onNodeWithText("Ask about this passage…").assertExists()
            ui.onNodeWithText("Save highlight").assertDoesNotExist()
            ui.onNodeWithContentDescription("Close").performClick()
            cut = null
            select(2)
            assertEquals(2, verified)
            ui.onNodeWithText("Selected text").assertDoesNotExist()
            ui.onNodeWithText("Couldn’t verify the passage. Select it again to ask.").assertExists()
        } finally {
            host.pause().stop().destroy()
            ui.waitForIdle()
            runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
            reader.book.close()
            controller.db.close()
        }
    }

    @Test fun pdfToolbarKeepsTheSelectedPageAndDismissesAfterEachAction() {
        val host = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        val activity = host.get()
        host.windowFocusChanged(true)
        val view = activity.window.decorView
        val bounds = Rect(250, 100, 290, 135)
        val passage = Passage(9, 4, 17, "diddle diddle")
        val hit = PdfSelection(passage, "Hey diddle diddle, the cat", bounds)
        try {
            for (action in SelectionAction.entries) {
                var dismissed = false
                val calls = mutableListOf<SelectionAction>()
                val callback = hit.menu(activity.lifecycleScope, { selected, range, cut ->
                    calls += selected
                    assertEquals(passage, range)
                    assertEquals(if (action == SelectionAction.Ask) Boundary(9, selection = passage.quote) else null, cut)
                }) { dismissed = true }
                val mode = requireNotNull(view.startActionMode(callback, ActionMode.TYPE_FLOATING))
                val anchor = Rect()
                callback.onGetContentRect(mode, view, anchor)
                assertEquals(bounds, anchor)
                val item = mode.menu.getItem(action.ordinal)
                assertTrue(mode.menu.performIdentifierAction(item.itemId, 0))
                ui.waitForIdle()
                assertEquals(listOf(action), calls)
                assertTrue(dismissed)
            }
        } finally { host.pause().stop().destroy() }
    }

    @Test fun settingsAndAppearanceShareVolumeTurnsAcrossParkedReader() {
        val host = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = host.get()
        host.windowFocusChanged(true)
        val controller = activity.controller
        val book = Book("river", "River", "", "epub", 0L, true, false, emptySet(), emptyList())
        val reader = runBlocking { Books(activity).open(epub(activity.cacheDir)).reader() }
        val volume = ui.onNodeWithText("Volume buttons turn pages")
        try {
            controller.opened.value = Open(book, reader, emptyMap())
            ui.runOnIdle {
                assertNull(activity.volume)
                controller.close(keepPage = true)
            }
            ui.onNodeWithContentDescription("Settings").performClick()
            ui.onNodeWithText("Confirm before each cloud request").assertDoesNotExist()
            volume.assertIsDisplayed().assertIsOff().performClick().assertIsOn()
            ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            ui.runOnIdle {
                assertTrue(controller.readingPreferences.getBoolean("volume", false))
                assertNull(activity.volume)
                controller.open(book)
            }
            ui.runOnIdle {
                assertSame(reader, controller.opened.value!!.reader)
                assertNotNull(activity.volume)
                reader.tap(.5f)
            }
            ui.onNodeWithText("Aa").performClick()
            volume.performScrollTo().assertIsOn().performClick().assertIsOff()
            ui.onNodeWithContentDescription("Close").performClick()
            ui.runOnIdle {
                assertNull(activity.volume)
                assertFalse(controller.readingPreferences.getBoolean("volume", true))
                controller.close(keepPage = true)
            }
            ui.onNodeWithContentDescription("Settings").performClick()
            volume.assertIsOff()
        } finally {
            host.pause().stop().destroy()
            ui.waitForIdle()
            runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
            reader.book.close()
            controller.db.close()
        }
    }

    @Test fun lightboxKeepsDarkSystemBarsAndRestoresReadingPalette() {
        val host = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = host.get()
        host.windowFocusChanged(true)
        val controller = activity.controller
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        val book = Book("river", "River", "", "epub", 0L, true, false, emptySet(), emptyList())
        val reader = runBlocking { Books(activity).open(epub(activity.cacheDir)).reader() }
        fun checkBars(light: Boolean) = ui.runOnIdle {
            assertEquals(light, bars.isAppearanceLightStatusBars)
            assertEquals(light, bars.isAppearanceLightNavigationBars)
        }
        for (palette in 0..3) {
            ui.runOnIdle {
                controller.readingPreferences.edit().putInt("palette", palette).apply()
                controller.opened.value = Open(book, reader, emptyMap())
            }
            checkBars(palette < 2)
            ui.runOnIdle { reader.image = ImageHit("one.xhtml", "images/map.svg", alt = "Map") }
            ui.onNodeWithContentDescription("Map").assertIsDisplayed()
            checkBars(false)
            ui.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
            ui.onNodeWithContentDescription("Map").assertDoesNotExist()
            checkBars(palette < 2)
            ui.runOnIdle { controller.opened.value = null }
        }
        host.pause().stop().destroy()
        ui.waitForIdle()
        runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
        reader.book.close()
        controller.db.close()
    }

    // Exercise the real LayerInference callbackFlow with a remote cancel that cannot
    // finish until after the activity has proved that the sheet is already gone.
    private class SlowCancel : ILayerInference.Stub() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var onMain = false
        @Volatile var timedOut = false
        override fun getProtocolVersion() = InferenceWire.PROTOCOL_VERSION
        override fun getCapabilities(callback: IInferenceCallback) {
            val local = ModelInfo("gemma", Provider.GEMMA, "local", "Gemma", setOf(InputModality.TEXT))
            callback.onEvent(InferenceWire.encodeCapabilities(
                Capabilities(1, listOf(local), emptyList(), emptyMap(), true, false)))
        }
        override fun submit(requestId: String, request: Bundle, fds: Array<ParcelFileDescriptor>?, callback: IInferenceCallback) {
            callback.onEvent(InferenceWire.encodeEvent(InferenceEvent.Progress("Opening Gemma…")))
        }
        override fun cancel(requestId: String) {
            onMain = Looper.myLooper() == Looper.getMainLooper()
            entered.countDown()
            timedOut = !release.await(5, TimeUnit.SECONDS)
        }
        override fun reprioritize(requestId: String, anchorMs: Long) {}
        override fun prewarm(modelId: String?, chat: Boolean) {}
        override fun searchCloudModels(query: Bundle?, callback: IInferenceCallback?) {}
        override fun setCloudModelOffered(accountId: String?, modelId: String?, offered: Boolean, callback: IInferenceCallback?) {}
        override fun setCloudModelOffer(offer: Bundle?, callback: IInferenceCallback?) {}
    }

    @Test @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun foldedPanelsKeepTheLivePage() = checkReaderPanels(360, false)

    @Test @Config(qualifiers = "w673dp-h840dp-mdpi")
    fun unfoldedPanelsKeepTheLivePage() = checkReaderPanels(673, true)

    @OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)
    private fun checkReaderPanels(width: Int, paired: Boolean) {
        val host = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = host.get()
        host.windowFocusChanged(true)
        val controller = activity.controller
        val book = Book("river", "The River", "Nell", "epub", 0L, true, false, emptySet(), emptyList())
        val reader = runBlocking { Books(activity).open(epub(activity.cacheDir)).reader() }
        controller.opened.value = Open(book, reader, emptyMap())
        ui.waitForIdle()
        fun fragment() = checkNotNull(activity.supportFragmentManager.findFragmentByTag("reader"))
        fun bounds() = activity.findViewById<View>(R.id.navigator).run {
            val xy = IntArray(2)
            getLocationInWindow(xy)
            listOf(xy[0], xy[1], width, height)
        }
        val original = fragment()
        val page = original.requireView()
        val initial = bounds()
        val manager = activity.supportFragmentManager
        var recreations = 0
        val lifecycle = object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentPreAttached(fm: FragmentManager, f: Fragment, context: Context) {
                if (f.javaClass == original.javaClass) recreations++
            }
        }
        manager.registerFragmentLifecycleCallbacks(lifecycle, false)
        val close = ui.onNodeWithContentDescription("Close")
        fun unchanged() = ui.runOnIdle {
            assertEquals(0, recreations)
            assertSame(original, fragment())
            assertSame(page, fragment().requireView())
            assertSame(original, reader.navigator)
            assertEquals(initial, bounds())
            assertEquals(paired, reader.paired)
            assertEquals(Viewport.Full, reader.viewport)
        }
        fun oneFrame(visible: Boolean, input: () -> Unit) {
            ui.mainClock.autoAdvance = false
            try {
                val before = ui.mainClock.currentTime
                input()
                // Drain input and snapshot notifications with the frame clock paused.
                ui.waitForIdle()
                assertEquals(before, ui.mainClock.currentTime)
                ui.mainClock.advanceTimeByFrame()
                if (visible) close.assertIsDisplayed() else close.assertDoesNotExist()
                unchanged()
            } finally { ui.mainClock.autoAdvance = true }
        }
        fun dismiss(back: Boolean = false) {
            close.assertIsDisplayed()
            unchanged()
            oneFrame(visible = false) {
                if (back) ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
                else close.performSemanticsAction(SemanticsActions.OnClick)
            }
        }
        val quote = "diddle diddle"
        fun select(action: SelectionAction, verify: suspend () -> Boundary?) = oneFrame(visible = true) {
            ui.runOnUiThread {
                val loc = reader.location
                val target = Target(loc.copy(text = loc.text.copy(highlight = quote)))
                activity.lifecycleScope.launch { reader.selected(action, target, verify) }
            }
        }
        try {
            assertEquals(width, initial[2])
            assertTrue(page.width > 0 && page.height > 0)
            unchanged()
            repeat(2) {
                ui.runOnIdle { reader.tap(.5f) }
                val menu = ui.onNodeWithContentDescription("Add bookmark")
                if (it == 0) menu.assertIsDisplayed() else menu.assertIsNotDisplayed()
                unchanged()
            }
            for (tool in listOf("Contents", "Search", "Aa")) {
                ui.runOnIdle { reader.tap(.5f) }
                oneFrame(visible = true) { ui.onNodeWithText(tool).performSemanticsAction(SemanticsActions.OnClick) }
                dismiss()
            }
            select(SelectionAction.Highlight) { error("Highlight should not need context") }
            ui.onNodeWithText("Save highlight").assertExists()
            dismiss()
            val pending = CompletableDeferred<Boundary?>()
            select(SelectionAction.Ask) { pending.await() }
            ui.onNodeWithText(quote).assertIsDisplayed()
            ui.onNodeWithText("Checking reading position…").assertIsDisplayed()
            dismiss()
            val cut = Boundary(0, selection = quote)
            ui.runOnIdle { pending.complete(cut) }
            close.assertDoesNotExist()
            select(SelectionAction.Ask) { cut }
            ui.onNodeWithText("Ask about this passage…").assertExists()
            dismiss(back = !paired)

            val service = SlowCancel()
            val name = ComponentName(LayerClient.LAYER_PACKAGE, LayerInference.SERVICE_CLASS)
            shadowOf(activity.packageManager).addServiceIfNotPresent(name)
            val app = shadowOf(activity.application)
            app.setComponentNameAndServiceForBindService(name, service)
            assertTrue(LayerInference.isAvailable(activity))
            fun awaitText(text: String) = ui.waitUntil(5000) {
                ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
            try {
                select(SelectionAction.Ask) { cut }
                awaitText("On device · Gemma")
                ui.onNodeWithText("Explain").performScrollTo().performClick()
                ui.onNodeWithText("Ask").performScrollTo().performClick()
                awaitText("Opening Gemma…")
                dismiss(back = paired)
                assertTrue(service.entered.await(2, TimeUnit.SECONDS))
                assertFalse(service.onMain)
                assertFalse(service.timedOut)
                assertTrue(app.boundServiceConnections.isNotEmpty())
            } finally { service.release.countDown() }
            ui.waitUntil(5000) { app.boundServiceConnections.isEmpty() }
            ui.runOnIdle { controller.close(keepPage = true) }
            ui.runOnIdle { controller.open(book) }
            unchanged()
            assertFalse(controller.opened.value!!.parked)
        } finally {
            manager.unregisterFragmentLifecycleCallbacks(lifecycle)
            host.pause().stop().destroy()
            ui.waitForIdle()
            runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
            reader.book.close()
            controller.db.close()
        }
    }

    @Test fun turnsCoalesceAndFlushWithoutInvalidatingLibraryOrMarks() {
        val host = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = host.get()
        val controller = activity.controller
        val db = controller.db
        val book = Book("river", "River", "", "epub", 0L, true, false, emptySet(), emptyList())
        val reader = runBlocking { Books(activity).open(epub(activity.cacheDir)).reader() }
        val open = Open(book, reader, emptyMap())
        val before = db.changes.value
        val library = db.libraryChanges.value
        val marks = db.markChanges.value
        for (loc in reader.positions) controller.save(open, loc)
        assertEquals(before, db.changes.value)
        runBlocking { controller.flushPlace()!!.join() }
        assertNull(controller.flushPlace())
        assertEquals(before + 1, db.changes.value)
        assertEquals(library, db.libraryChanges.value)
        assertEquals(marks, db.markChanges.value)
        assertEquals(1L, open.clock[db.writer])
        val state = db.rows(dev.mandel.layer.leaf.db.POSITION).single().fields.getValue("state")
        assertEquals(reader.positions.last().toJSON().toString(), org.json.JSONObject(state).getString("value"))
        controller.save(open, reader.positions.first())
        host.pause().stop()
        runBlocking { controller.edit { }.join() }
        assertEquals(2L, open.clock[db.writer])
        host.destroy()
        ui.waitForIdle()
        runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
        reader.book.close()
        db.close()
    }

    @Test fun reviewOnlyContentStreamsAndConsumePairedKeys() {
        val uri = Uri.parse("content://books/one")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "application/epub+zip"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uri,uri,Uri.parse("file:///bad")))
        }
        val host = Robolectric.buildActivity(MainActivity::class.java,intent).setup()
        val activity = host.get()
        assertEquals(listOf(uri),activity.incoming)
        host.windowFocusChanged(true)
        val turns = mutableListOf<Int>()
        activity.volume = { turns += it }
        val up = KeyEvent.KEYCODE_VOLUME_UP
        assertTrue(activity.onKeyDown(up, KeyEvent(KeyEvent.ACTION_DOWN, up)))
        assertTrue(activity.onKeyUp(up, KeyEvent(KeyEvent.ACTION_UP, up)))
        val key = KeyEvent.KEYCODE_VOLUME_DOWN
        assertTrue(activity.onKeyDown(key,KeyEvent(KeyEvent.ACTION_DOWN,key)))
        assertTrue(activity.onKeyDown(key,KeyEvent(0,0,KeyEvent.ACTION_DOWN,key,1)))
        activity.volume = null
        assertTrue(activity.onKeyUp(key,KeyEvent(KeyEvent.ACTION_UP,key)))
        assertEquals(listOf(-1, 1), turns)
        val controller = activity.controller
        host.pause().stop().destroy()
        ui.waitForIdle()
        runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
        controller.db.close()
    }
}
