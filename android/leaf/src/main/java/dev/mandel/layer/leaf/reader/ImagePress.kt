package dev.mandel.layer.leaf.reader

import android.content.Context
import android.graphics.Matrix
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import org.json.JSONObject

// The hit test uses the touched WebView, not a guessed page width or column number.
// DOM coordinates are relative to the visual viewport, even after horizontal pagination.
private fun probe(x: Float, y: Float, details: Boolean) = """
(() => {
    if (location.origin !== 'https://readium' || !location.pathname.startsWith('/publication/')) return null;
    const v = visualViewport;
    const el = document.elementFromPoint(v.offsetLeft + $x * v.width, v.offsetTop + $y * v.height);
    if (!el || !window.getSelection()?.isCollapsed) return null;
    const svg = el.closest('svg');
    const image = el.closest('img, image') || (svg?.children.length === 1 && svg.querySelector('image'));
    if (!image && !svg) return null;
    if (!$details) return true;
    let source;
    if (image) {
        source = image.currentSrc || image.getAttribute('src') || image.getAttribute('href') ||
            image.getAttributeNS('http://www.w3.org/1999/xlink', 'href');
        if (!source) return null;
        if (source.startsWith(location.origin + '/publication/')) source = new URL(source).pathname;
    } else {
        source = new XMLSerializer().serializeToString(svg);
    }
    if (source.length > 4194304) return null;
    return {page: location.pathname.slice('/publication/'.length), source, svg: !image,
        alt: (image?.alt || svg?.querySelector('title')?.textContent || '').slice(0, 256)};
})()
"""

internal class ImagePress(context: Context) : FrameLayout(context) {
    var onImage: (ImageHit) -> Unit = {}

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private class Start(event: MotionEvent) {
        val time = event.eventTime
        val x = event.x
        val y = event.y
    }
    private var down: Start? = null
    private var hold: Runnable? = null
    private var consumed = false
    private val probeHold = Runnable {
        val start = down ?: return@Runnable
        val matrix = Matrix()
        transformMatrixToGlobal(matrix)
        val point = floatArrayOf(start.x, start.y)
        matrix.mapPoints(point)
        findImage(this, point, start)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clearHold()
                consumed = false
                down = Start(event)
                // Quick taps and swipes never walk the view tree or query the DOM.
                postDelayed(probeHold, 150)
            }
            MotionEvent.ACTION_MOVE -> down?.let {
                if (kotlin.math.hypot(event.x - it.x, event.y - it.y) > slop) clearHold()
            }
            else -> clearHold()
        }
        return consumed || super.dispatchTouchEvent(event)
    }

    private fun findImage(view: View, global: FloatArray, start: Start) {
        if (!view.isShown || view.alpha == 0f) return
        if (view !is WebView) {
            if (view is ViewGroup) for (i in 0 until view.childCount) findImage(view.getChildAt(i), global, start)
            return
        }
        val point = global.clone()
        Matrix().apply { view.transformMatrixToLocal(this); mapPoints(point) }
        val x = point[0] / view.width
        val y = point[1] / view.height
        if (x !in 0f..1f || y !in 0f..1f) return
        val page = view.url ?: return
        view.evaluateJavascript(probe(x, y, false)) { hit ->
            if (down !== start || hit != "true" || hold != null) return@evaluateJavascript
            // Cancel only confirmed stationary image holds, just before Chromium's
            // native context menu. Leave selection, short taps and swipes untouched.
            val at = start.time + ViewConfiguration.getLongPressTimeout() - 60
            val action = Runnable {
                if (down !== start || !view.isAttachedToWindow || view.url != page) return@Runnable
                consumed = true
                val cancel = MotionEvent.obtain(start.time, SystemClock.uptimeMillis(),
                    MotionEvent.ACTION_CANCEL, start.x, start.y, 0)
                try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                clearHold()
                view.evaluateJavascript(probe(x, y, true)) { result ->
                    if (consumed && view.isAttachedToWindow && view.url == page) {
                        val hit = runCatching {
                            val json = JSONObject(result)
                            ImageHit(json.getString("page"), json.getString("source"), json.getBoolean("svg"),
                                json.optString("alt"))
                        }.getOrNull()
                        if (hit != null) onImage(hit)
                    }
                }
            }
            hold = action
            postDelayed(action, (at - SystemClock.uptimeMillis()).coerceAtLeast(0))
        }
    }

    private fun clearHold() {
        removeCallbacks(probeHold)
        hold?.let(::removeCallbacks)
        hold = null
        down = null
    }

    override fun onDetachedFromWindow() {
        clearHold()
        super.onDetachedFromWindow()
    }
}
