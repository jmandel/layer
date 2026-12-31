package dev.mandel.layer.leaf.reader

import android.content.Context
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.widget.FrameLayout
import androidx.compose.runtime.*
import dev.mandel.layer.leaf.core.Edge
import dev.mandel.layer.leaf.core.EdgeSlide
import dev.mandel.layer.leaf.core.EdgeSlide.Step
import dev.mandel.layer.leaf.core.brightnessAt
import dev.mandel.layer.leaf.core.currentBrightness
import dev.mandel.layer.leaf.core.levelAt

/** The window's own attribute is the only record of an override, so [restore] forgets it completely. */
internal class Brightness(private val window: Window) {
    /** The side being slid, or null. */
    var edge by mutableStateOf<Edge?>(null)
        private set
    var level by mutableFloatStateOf(0f)
        private set

    fun start(side: Edge) {
        val resolver = window.context.contentResolver
        // The float key is hidden, and Android may refuse to read it.
        val precise = runCatching { Settings.System.getFloat(resolver, "screen_brightness_float", -1f) }.getOrDefault(-1f)
        val coarse = runCatching { Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128) }.getOrDefault(128)
        val now = currentBrightness(window.attributes.screenBrightness, precise, coarse)
        level = levelAt(now)
        edge = side
        apply(now)
    }

    /** True on arriving at either end. Does nothing once the slide has ended or been restored. */
    fun move(change: Float): Boolean {
        if (edge == null) return false
        val next = (level + change).coerceIn(0f, 1f)
        if (next == level) return false
        level = next
        apply(brightnessAt(next))
        return next == 0f || next == 1f
    }

    fun end() { edge = null }

    fun restore() {
        end()
        apply(BRIGHTNESS_OVERRIDE_NONE)
    }

    private fun apply(value: Float) {
        val attributes = window.attributes
        if (attributes.screenBrightness == value) return
        attributes.screenBrightness = value
        window.attributes = attributes
    }
}

/** Wraps the EPUB or PDF page and takes over only touches that become an edge slide. */
internal class BrightnessSlide(context: Context, private val brightness: Brightness) : FrameLayout(context) {
    var enabled: () -> Boolean = { false }
    var onSlide: () -> Unit = {}

    private val density = resources.displayMetrics.density
    // ImagePress claims a held image this much before the platform long press.
    private val slide = EdgeSlide(44 * density, 24 * density,
        ViewConfiguration.get(context).scaledTouchSlop.toFloat(), ViewConfiguration.getLongPressTimeout() - 60L)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val step = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                brightness.end()
                slide.end()
                if (enabled()) slide.down(event.x, event.y, width.toFloat(), height.toFloat(), event.eventTime)
                Step.Pass
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> slide.end()
            else -> {
                if (slide.armed && !enabled()) slide.end()
                slide.move(event.x, event.y, event.eventTime, event.pointerCount)
            }
        }
        when (step) {
            // Stay in the gesture even where the page itself ignores the touch.
            Step.Pass -> return super.dispatchTouchEvent(event) || slide.armed
            Step.Lock -> {
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                onSlide()
                brightness.start(slide.edge)
            }
            Step.Slide -> if (brightness.move(slide.change)) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            Step.Swallow -> brightness.end()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        slide.end()
        brightness.end()
        super.onDetachedFromWindow()
    }
}
