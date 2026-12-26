package dev.mandel.layer.helm

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CapturesTest {
    @Test
    fun nativeImagePasteFailsButHtmlStillWorks() {
        assertTrue(runCatching { validatePaste(JSONObject().put("image", "helm-cache:abc")) }.isFailure)
        validatePaste(JSONObject().put("text", "a").put("html", "<b>a</b>"))
    }

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var time = 500L
    private val cache = Captures(app, scope) { time }

    private fun image(color: Int = Color.BLUE) = Bitmap.createBitmap(10, 12, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun save() = JSONObject(cache.save(image(), null, JSONObject()) { true })

    @After
    fun close() {
        scope.cancel()
        cache.close()
    }

    @Test
    fun screenPixelsAreHalfOpen() {
        assertEquals(Rect(0, 2, 5, 12), crop(JSONArray("[-1,2,5,15]"), 10, 12))
        for (bad in listOf("[4,2,4,6]", "[0,0.1,5,6]", "[9,4,2,5]", "[10,0,14,12]")) assertTrue(
            runCatching { crop(JSONArray(bad), 10, 12) }.isFailure)
    }

    @Test
    fun protectedAndChangedFramesFailClosed() {
        assertTrue(runCatching { runBlocking { visiblePreview { PreviewAvailability.Unavailable } } }.isFailure)
        for (color in listOf(Color.BLACK, Color.TRANSPARENT)) assertTrue(
            runCatching { cache.save(image(color), null, JSONObject()) { true } }.isFailure)
        assertTrue(runCatching { cache.save(image(), null, JSONObject()) { false } }.isFailure)
    }

    @Test
    fun linuxSourceIsPrivateAndExpires() {
        val info = save()
        val path = info.getString("path")
        assertTrue(path.startsWith(CACHE))
        val file = cache.resolve(path)
        assertEquals(info.getLong("bytes"), file.length())
        assertTrue(file.parentFile!!.parentFile == app.cacheDir.resolve("captures"))
        assertTrue(runCatching { Captures(app, scope).resolve(path) }.isFailure)
        time = info.getLong("expiresAt")
        assertTrue(runCatching { cache.resolve(path) }.isFailure)
        assertFalse(file.exists())
    }

    @Test
    fun crashAndNormalCleanup() {
        val file = cache.resolve(save().getString("path"))
        Captures.sweep(app)
        assertFalse(file.exists())
        val fresh = cache.resolve(save().getString("path"))
        cache.close()
        assertFalse(fresh.exists())
    }
}
