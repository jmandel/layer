package dev.mandel.layer.leaf

import android.app.Activity
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.core.EdgeSlide.Step
import dev.mandel.layer.leaf.reader.*
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class EdgeSlideTest {
    private fun slide(x: Float = 20f, y: Float = 500f) =
        EdgeSlide(44f, 24f, 8f, 340).apply { down(x, y, 400f, 1000f, 0) }

    @Test fun bothSideStripsStayClearOfTopAndBottom() {
        fun at(x: Float, y: Float = 500f) = edgeAt(x, y, 400f, 1000f, 44f, 24f)
        assertEquals(listOf(Edge.Left, Edge.Left, null, null, null, Edge.Right, Edge.Right),
            listOf(0f, 44f, 45f, 200f, 355f, 356f, 400f).map { at(it) })
        for (x in listOf(5f, 395f)) {
            assertNull(at(x, 23f))
            assertNull(at(x, 977f))
            assertNotNull(at(x, 24f))
            assertNotNull(at(x, 976f))
        }
    }

    @Test fun onlyClearVerticalMovementLocks() {
        val vertical = slide()
        assertEquals(Step.Pass, vertical.move(20f, 492f, 10, 1))
        assertEquals(Step.Lock, vertical.move(24f, 488f, 20, 1))
        assertEquals(Step.Swallow, vertical.end())
        for ((x, y) in listOf(40f to 500f, 40f to 520f, 32f to 482f)) {
            val swipe = slide()
            assertEquals(Step.Pass, swipe.move(x, y, 10, 1))
            // A page swipe never becomes a slide later in the same touch.
            assertEquals(Step.Pass, swipe.move(20f, 100f, 20, 1))
            assertEquals(Step.Pass, swipe.end())
        }
        assertEquals(Step.Pass, slide(x = 200f).move(200f, 300f, 10, 1))
    }

    @Test fun holdsAndSecondFingersBelongToThePage() {
        val held = slide()
        assertEquals(Step.Pass, held.move(20f, 400f, 340, 1))
        assertFalse(held.armed)
        val pinch = slide()
        assertEquals(Step.Pass, pinch.move(20f, 500f, 10, 2))
        assertEquals(Step.Pass, pinch.move(20f, 400f, 20, 1))
        // The page already received a cancel, so it must not see the rest of this touch.
        val late = slide()
        assertEquals(Step.Lock, late.move(20f, 480f, 10, 1))
        assertEquals(Step.Swallow, late.move(20f, 470f, 20, 2))
        assertEquals(Step.Swallow, late.move(20f, 400f, 30, 1))
        assertEquals(Step.Swallow, late.end())
    }

    @Test fun sixtyPercentOfTheSurfaceCoversTheRange() {
        val slide = slide()
        slide.move(20f, 480f, 10, 1)
        assertEquals(Step.Slide, slide.move(20f, 180f, 20, 1))
        assertEquals(.5f, slide.change, .001f)
        slide.move(20f, 780f, 30, 1)
        assertEquals(-1f, slide.change, .001f)
    }

    @Test fun seedPrefersTheOverrideAndNeverReachesZero() {
        assertEquals(.7f, currentBrightness(.7f, .3f, 20))
        assertEquals(.3f, currentBrightness(-1f, .3f, 20))
        assertEquals(.2f, currentBrightness(-1f, -1f, 51), .001f)
        assertEquals(.2f, currentBrightness(-1f, Float.NaN, 51), .001f)
        assertEquals(.01f, currentBrightness(-1f, 0f, 128))
        assertEquals(.01f, currentBrightness(-1f, -1f, 0))
        assertEquals(1f, currentBrightness(-1f, -1f, 4000))
    }

    @Test fun levelsRoundTripWithinTheRange() {
        assertEquals(.01f, brightnessAt(0f))
        assertEquals(1f, brightnessAt(1f))
        assertEquals(0f, levelAt(0f))
        val levels = List(101) { it / 100f }
        for (level in levels) assertEquals(level, levelAt(brightnessAt(level)), .001f)
        assertEquals(levels.map(::brightnessAt).sorted(), levels.map(::brightnessAt))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-mdpi")
class BrightnessTest {
    @get:Rule val ui = createEmptyComposeRule()

    private class Finger(val send: (MotionEvent) -> Unit) {
        val start = SystemClock.uptimeMillis()
        var time = start
        fun send(action: Int, vararg points: Pair<Float, Float>) {
            time += 10
            val ids = Array(points.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val at = Array(points.size) { i -> MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f } }
            val event = MotionEvent.obtain(start, time, action, points.size, ids, at, 0, 0, 1f, 1f, 0, 0, 0x1002, 0)
            send(event)
            event.recycle()
        }
        fun down(x: Float, y: Float) = send(MotionEvent.ACTION_DOWN, x to y)
        fun move(x: Float, y: Float) = send(MotionEvent.ACTION_MOVE, x to y)
        fun up(x: Float, y: Float) = send(MotionEvent.ACTION_UP, x to y)
    }

    @Test fun pageSeesOneCancelAndNothingAfterASlide() {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val seen = mutableListOf<Int>()
        val page = object : View(activity) {
            override fun onTouchEvent(event: MotionEvent): Boolean = seen.add(event.actionMasked)
        }
        var on = true
        var slides = 0
        val brightness = Brightness(activity.window)
        val host = BrightnessSlide(activity, brightness).apply {
            addView(page)
            enabled = { on }
            onSlide = { slides++ }
        }
        activity.setContentView(host)
        host.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        host.layout(0, 0, 360, 800)
        fun value() = activity.window.attributes.screenBrightness
        fun finger() = Finger { host.dispatchTouchEvent(it) }.also { seen.clear() }
        Settings.System.putFloat(activity.contentResolver, "screen_brightness_float", .25f)
        try {
            for (x in listOf(10f, 350f)) finger().run {
                brightness.restore()
                down(x, 400f)
                move(x, 360f)
                assertEquals(.25f, value(), .001f)
                assertEquals(if (x < 100) Edge.Left else Edge.Right, brightness.edge)
                move(x, 300f)
                assertTrue(value() > .25f)
                move(x, 790f)
                assertEquals(.01f, value())
                move(x, 1f)
                assertEquals(1f, value())
                up(x, 1f)
                assertNull(brightness.edge)
                assertEquals(1f, value())
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), seen)
            }
            assertEquals(2, slides)
            brightness.restore()
            finger().run { down(10f, 400f); up(10f, 400f) }
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), seen)
            finger().run {
                down(10f, 400f)
                send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 10f to 400f, 200f to 400f)
                send(MotionEvent.ACTION_MOVE, 10f to 300f, 200f to 500f)
                send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 10f to 300f, 200f to 500f)
                up(10f, 300f)
            }
            assertFalse(MotionEvent.ACTION_CANCEL in seen)
            finger().run { down(10f, 400f); time += ViewConfiguration.getLongPressTimeout(); move(10f, 300f); up(10f, 300f) }
            assertFalse(MotionEvent.ACTION_CANCEL in seen)
            on = false
            finger().run { down(10f, 400f); move(10f, 300f); up(10f, 300f) }
            assertFalse(MotionEvent.ACTION_CANCEL in seen)
            assertEquals(2, slides)
            assertEquals(BRIGHTNESS_OVERRIDE_NONE, value())
        } finally {
            window.pause().stop().destroy()
            // Undelivered snapshot writes would keep every later Compose test from idling.
            ui.waitForIdle()
        }
    }

    @Test fun pdfGesturesKeepTapsAndSwipesButNotSlides() {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = window.get()
        var taps = 0
        val pager = PagerState { 5 }
        val host = BrightnessSlide(activity, Brightness(activity.window)).apply {
            enabled = { true }
            addView(ComposeView(activity).apply {
                setContent {
                    HorizontalPager(pager, Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().pointerInput(Unit) { pdfTaps({ taps++; true }, {}) })
                    }
                }
            })
        }
        ui.runOnUiThread { activity.setContentView(host) }
        ui.waitForIdle()
        fun touch(block: Finger.() -> Unit) {
            ui.runOnUiThread { Finger { host.dispatchTouchEvent(it) }.block() }
            ui.waitForIdle()
        }
        try {
            touch { down(350f, 400f); up(350f, 400f) }
            assertEquals(1, taps)
            touch { down(350f, 400f); move(350f, 350f); move(200f, 300f); move(20f, 200f); up(20f, 200f) }
            assertEquals(1, taps)
            assertEquals(0, pager.currentPage)
            assertTrue(activity.window.attributes.screenBrightness > 0)
            touch { down(350f, 400f); for (x in 340 downTo 20 step 20) move(x.toFloat(), 400f); up(20f, 400f) }
            assertEquals(1, taps)
            assertEquals(1, pager.currentPage)
        } finally {
            window.pause().stop().destroy()
            ui.waitForIdle()
        }
    }

    @Test fun leavingTheAppOrBookRestoresSystemBrightness() {
        val host = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = host.get()
        host.windowFocusChanged(true)
        val controller = activity.controller
        val book = Book("river", "River", "", "epub", 0L, true, false, emptySet(), emptyList())
        val reader = runBlocking { Books(activity).open(epub(activity.cacheDir)).reader() }
        val track = ui.onNodeWithContentDescription("Brightness")
        fun system(value: Float) = Settings.System.putFloat(activity.contentResolver, "screen_brightness_float", value)
        fun value() = activity.window.attributes.screenBrightness
        fun touch(block: Finger.() -> Unit) {
            ui.runOnUiThread { Finger { activity.dispatchTouchEvent(it) }.block() }
            ui.waitForIdle()
        }
        fun restored() = ui.runOnIdle { assertEquals(BRIGHTNESS_OVERRIDE_NONE, value()) }
        try {
            system(.25f)
            controller.opened.value = Open(book, reader, emptyMap())
            ui.waitForIdle()
            track.assertDoesNotExist()
            val page = activity.supportFragmentManager.findFragmentByTag("reader")
            val finger = Finger { activity.dispatchTouchEvent(it) }
            ui.runOnUiThread { finger.down(10f, 400f) }
            ui.runOnIdle { assertTrue(reader.userNavigation) }
            ui.runOnUiThread { finger.move(10f, 380f) }
            ui.runOnIdle {
                assertFalse(reader.userNavigation)
                assertEquals(.25f, value(), .001f)
            }
            ui.runOnUiThread { finger.move(10f, 280f) }
            track.assertIsDisplayed()
            val bright = value()
            assertTrue(bright > .25f)
            val shown = track.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
            assertEquals(levelAt(bright), shown, .001f)
            assertFalse(reader.chrome)

            // Losing the foreground ends a slide that is still under the finger.
            ui.runOnUiThread { host.pause() }
            restored()
            ui.runOnUiThread { finger.move(10f, 200f); finger.up(10f, 200f) }
            restored()
            ui.mainClock.advanceTimeBy(2000)
            track.assertDoesNotExist()
            system(.5f)
            ui.runOnUiThread { host.resume() }
            touch { down(350f, 400f); move(350f, 380f) }
            assertEquals(.5f, value(), .001f)
            ui.runOnUiThread { host.pause() }
            touch { down(350f, 400f); move(350f, 380f); up(350f, 380f) }
            assertEquals(.5f, value(), .001f)
            ui.runOnUiThread { host.stop() }
            restored()
            ui.runOnUiThread { host.start().resume() }

            ui.runOnIdle { reader.chrome = true }
            touch { down(10f, 400f); move(10f, 300f); up(10f, 300f) }
            restored()
            ui.runOnIdle { reader.chrome = false }
            touch { down(10f, 400f); move(10f, 380f); move(10f, 300f); up(10f, 300f) }
            assertTrue(value() > .5f)
            assertSame(page, activity.supportFragmentManager.findFragmentByTag("reader"))
            ui.runOnIdle { controller.close(keepPage = true) }
            restored()
            ui.runOnIdle { controller.open(book) }
            restored()
            touch { down(10f, 400f); move(10f, 380f); up(10f, 380f) }
            assertEquals(.5f, value(), .001f)
            ui.runOnIdle { controller.opened.value = null }
            restored()
        } finally {
            host.pause().stop().destroy()
            ui.waitForIdle()
            runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
            reader.book.close()
            controller.db.close()
        }
    }
}
