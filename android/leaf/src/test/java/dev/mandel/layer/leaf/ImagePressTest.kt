package dev.mandel.layer.leaf

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.ValueCallback
import android.webkit.WebView
import dev.mandel.layer.leaf.reader.ImageHit
import dev.mandel.layer.leaf.reader.ImagePress
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImagePressTest {
    @Test fun onlyStationaryImageHoldsCancelThePageGesture() {
        val host = Robolectric.buildActivity(Activity::class.java).create()
        val activity = host.get()
        val opened = mutableListOf<ImageHit>()
        val overlay = ImagePress(activity).apply { onImage = { opened.add(it) } }
        val touches = mutableListOf<Int>()
        var probes = 0
        var image = false
        val page = object : WebView(activity) {
            override fun getUrl() = "https://readium/publication/one.xhtml"
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                probes++
                callback?.onReceiveValue(when {
                    !image -> "null"
                    "if (!false)" in script -> "true"
                    else -> """{"page":"one.xhtml","source":"map.png","svg":false}"""
                })
            }
            override fun onTouchEvent(event: MotionEvent): Boolean {
                touches.add(event.actionMasked)
                return true
            }
        }
        overlay.addView(page)
        activity.setContentView(overlay)
        host.start().resume().visible()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        overlay.layout(0, 0, 800, 1000)
        // Robolectric's WebView has no Chromium layout pass.
        page.right = 800
        page.bottom = 1000
        fun send(action: Int, x: Float = 80f) {
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(now, now, action, x, 50f, 0)
            overlay.dispatchTouchEvent(event)
            event.recycle()
        }
        fun waitForHold() = shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(ViewConfiguration.getLongPressTimeout().toLong() + 100))
        send(MotionEvent.ACTION_DOWN)
        waitForHold()
        send(MotionEvent.ACTION_UP)
        assertEquals(1, probes)
        image = true
        probes = 0
        send(MotionEvent.ACTION_DOWN)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        send(MotionEvent.ACTION_UP)
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE, 220f)
        waitForHold()
        send(MotionEvent.ACTION_UP)
        assertEquals(3, touches.count { it == MotionEvent.ACTION_UP })
        assertTrue(opened.isEmpty())
        assertEquals(0, probes)
        send(MotionEvent.ACTION_DOWN)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160))
        assertEquals(1, probes)
        waitForHold()
        send(MotionEvent.ACTION_UP)
        assertEquals(2, probes)
        assertEquals("map.png", opened.single().source)
        assertEquals(MotionEvent.ACTION_CANCEL, touches.last())
        host.pause().stop().destroy()
    }
}
