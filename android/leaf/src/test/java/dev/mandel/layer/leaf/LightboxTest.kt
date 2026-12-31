package dev.mandel.layer.leaf

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.view.drawToBitmap
import dev.mandel.layer.leaf.core.Zoom
import dev.mandel.layer.leaf.core.fitScale
import dev.mandel.layer.leaf.reader.*
import dev.mandel.layer.leaf.ui.Lightbox
import dev.mandel.layer.leaf.ui.Look
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class ZoomTest {
    @Test fun fitAndClampOnBothAxes() {
        val window = Size(400f, 800f)
        val map = Size(1000f, 500f)
        val center = Offset(200f, 400f)
        val drag = Offset(9000f, -9000f)
        assertEquals(.4f, fitScale(window, map))
        assertEquals(Zoom(), Zoom().transform(window, map, center, drag, 1f))
        val zoom = Zoom().transform(window, map, center, drag, 2f)
        assertEquals(Offset(200f, 0f), zoom.pan)
        val limit = zoom.transform(window, map, center, drag, 8f)
        assertEquals(6f, limit.scale)
        assertEquals(1000f, limit.pan.x, .001f)
        assertEquals(-200f, limit.pan.y, .001f)
        assertEquals(Zoom(), limit.transform(window, map, center, drag, .01f))
    }

    @Test fun zoomKeepsFocusUnderMovingFingers() {
        val window = Size(800f, 800f)
        val point = Offset(600f, 300f)
        val zoom = Zoom().transform(window, window, point, Offset(20f, 8f), 2f)
        assertEquals(Offset(-180f, 108f), zoom.pan)
    }

    @Test fun onlyArchivePathsResolve() {
        val page = "OPS/text/book.xhtml"
        assertEquals("OPS/img/a b.jpg", imagePath(page, "../img/a%20b.jpg?x=1#here"))
        assertEquals("OPS/text/a b.png", imagePath(page, "a b.png"))
        assertEquals("img/a.png", imagePath(page, "/publication/img/a.png"))
        for (href in listOf("https://example.org/a", "http://a/x", "//example.org/x", "file:///local",
                "content://books/a", "javascript:x", "blob:https://a", "/etc/a", "../../../a",
                "%2e%2e/x", "a%5Cb.png", "data:text/plain,hello", "/publication/../a")) {
            assertNull(href, imagePath(page, href))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LightboxTest {
    @get:Rule val ui = createComposeRule()

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun transparentImagesKeepReaderPaperAcrossPalettes() {
        var palette by mutableIntStateOf(0)
        lateinit var view: View
        ui.setContent {
            view = LocalView.current
            Lightbox("Map", ComposeColor(Look(palette).paper), palette >= 2, {}) {
                object : ColorDrawable(Color.TRANSPARENT) {
                    override fun getIntrinsicWidth() = 900
                    override fun getIntrinsicHeight() = 200
                }
            }
        }
        val papers = listOf(0xfffdfbf6, 0xfff4e6cb, 0xff1b1d20, 0xff000000)
        for ((index, paper) in papers.withIndex()) {
            ui.runOnIdle { palette = index }
            val pixels = ui.runOnIdle { view.drawToBitmap() }
            assertEquals(paper.toInt(), pixels.getPixel(pixels.width / 2, pixels.height / 2))
            assertEquals(if (index < 2) Color.BLACK else paper.toInt(), pixels.getPixel(1, 1))
        }
    }

    @Test fun longPressAndBackCloseWithoutPageTaps() {
        var showing by mutableStateOf(true)
        var taps = 0
        lateinit var back: OnBackPressedDispatcher
        ui.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            Box(Modifier.fillMaxSize().clickable { taps++ })
            if (showing) Lightbox("Map", ComposeColor.Black, true, { showing = false }) {
                object : ColorDrawable(Color.BLUE) {
                    override fun getIntrinsicWidth() = 900
                    override fun getIntrinsicHeight() = 400
                }
            }
        }
        val image = ui.onNodeWithContentDescription("Map")
        image.performTouchInput {
            pinch(percentOffset(.4f, .5f), percentOffset(.6f, .5f),
                percentOffset(.15f, .5f), percentOffset(.85f, .5f))
        }
        image.assertIsDisplayed().performTouchInput { doubleClick() }
        image.assertIsDisplayed().performTouchInput { swipeLeft() }
        image.assertIsDisplayed().performTouchInput { longClick() }
        image.assertDoesNotExist()
        ui.runOnIdle { showing = true }
        image.assertIsDisplayed()
        ui.runOnIdle { back.onBackPressed() }
        image.assertDoesNotExist()
        ui.runOnIdle { assertEquals(0, taps) }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun localPublicationSvgAndDataImages() {
        val app = RuntimeEnvironment.getApplication()
        runBlocking {
            Books(app).open(epub(app.cacheDir)).use { book ->
                suspend fun load(source: String, svg: Boolean = false) =
                    book.publication.image(ImageHit("one.xhtml", source, svg))
                val map = load("images/map.svg")
                assertEquals(2f, map.intrinsicWidth.toFloat() / map.intrinsicHeight, .01f)
                val inline = load("""<svg xmlns="http://www.w3.org/2000/svg" width="200" height="100">
                    <circle cx="30" cy="30" r="10"/></svg>""", true)
                assertEquals(200, inline.intrinsicWidth)
                assertEquals(1, load("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=").intrinsicWidth)
                for (href in listOf("https://example.org/map.svg", "one.xhtml", "data:text/html,x", "missing.jpg"))
                    assertTrue(runCatching { load(href) }.isFailure)
            }
        }
    }
}
