package dev.mandel.layer.leaf

import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.view.WindowCompat
import dev.mandel.layer.leaf.core.Book
import dev.mandel.layer.leaf.reader.Books
import dev.mandel.layer.leaf.reader.ImageHit
import dev.mandel.layer.leaf.reader.reader
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ActivityTest {
    @get:Rule val ui = createEmptyComposeRule()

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

    @Test fun togglingReaderChromeKeepsNavigatorAndPageBounds() {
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
        assertTrue(page.width > 0 && page.height > 0)
        repeat(2) {
            ui.runOnIdle { reader.tap(.5f) }
            val menu = ui.onNodeWithContentDescription("Add bookmark")
            if (it == 0) menu.assertIsDisplayed() else menu.assertIsNotDisplayed()
            ui.runOnIdle {
                assertSame(original, fragment())
                assertSame(page, fragment().requireView())
                assertEquals(initial, bounds())
            }
        }
        for (tool in listOf("Contents", "Search", "Aa")) {
            ui.runOnIdle { reader.tap(.5f) }
            ui.onNodeWithText(tool).performClick()
            ui.onNodeWithContentDescription("Close").assertIsDisplayed()
            ui.runOnIdle {
                assertSame(original, fragment())
                assertEquals(initial, bounds())
            }
            ui.onNodeWithContentDescription("Close").performClick()
        }
        ui.runOnIdle { controller.close(keepPage = true) }
        ui.runOnIdle { controller.open(book) }
        ui.runOnIdle {
            assertSame(original, fragment())
            assertEquals(initial, bounds())
            assertFalse(controller.opened.value!!.parked)
        }
        host.pause().stop().destroy()
        ui.waitForIdle()
        runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
        reader.book.close()
        controller.db.close()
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
