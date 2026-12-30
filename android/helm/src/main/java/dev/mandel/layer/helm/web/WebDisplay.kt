package dev.mandel.layer.helm.web

import android.app.Presentation
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout

/** Main thread only. Foreground tabs keep their place in the display's lifetime. */
internal class WebDisplay(private val app: Context) {
    private var thread: HandlerThread? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var root: FrameLayout? = null
    private val tabs = mutableSetOf<WebView>()

    private fun start(): FrameLayout {
        root?.let { return it }
        try {
            val worker = HandlerThread("Helm web compositor").apply { start() }
            thread = worker
            val images = ImageReader.newInstance(1080, 2200, PixelFormat.RGBA_8888, 2)
            reader = images
            images.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(worker.looper))
            val screen = checkNotNull(app.getSystemService(DisplayManager::class.java)
                .createVirtualDisplay("Helm browser", 1080, 2200, 420, images.surface, 0))
            display = screen
            val window = Presentation(app, screen.display)
            presentation = window
            val host = FrameLayout(window.context)
            window.setContentView(host)
            window.show()
            root = host
            return host
        } catch (e: Throwable) {
            stop()
            throw e
        }
    }

    fun reparentToForeground(wv: WebView, activityContext: Context, hostContainer: ViewGroup) {
        (wv.parent as? ViewGroup)?.removeView(wv)
        (wv.context as MutableContextWrapper).baseContext = activityContext
        hostContainer.addView(wv, -1, -1)
        wake(wv)
    }

    fun wake(wv: WebView) {
        wv.visibility = View.VISIBLE
        wv.onResume()
    }

    fun park(wv: WebView) {
        wv.onPause()
        wv.visibility = View.GONE
    }

    fun returnToHeadless(wv: WebView) {
        val host = start()
        tabs.add(wv)
        reparentToForeground(wv, host.context, host)
    }

    fun detach(wv: WebView) {
        try {
            (wv.parent as? ViewGroup)?.removeView(wv)
            (wv.context as MutableContextWrapper).baseContext = app
        } finally {
            if (tabs.remove(wv) && tabs.isEmpty()) stop()
        }
    }

    private fun stop() {
        root = null
        presentation?.dismiss()
        presentation = null
        display?.release()
        display = null
        val images = reader
        reader = null
        images?.setOnImageAvailableListener(null, null)
        thread?.let {
            Handler(it.looper).post { images?.close() }
            it.quitSafely()
        }
        thread = null
    }
}
