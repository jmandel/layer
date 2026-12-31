package dev.mandel.layer.scroll.net

import android.net.Uri
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import java.util.concurrent.atomic.AtomicInteger

/** Keep the lazy detail browser measured even behind an opaque Compose surface. A route
 * requested before AndroidView attaches waits for the first non-empty layout. */
internal class XRouteViewport(private val host: FrameLayout, create: () -> WebView) {
    private val lazyView = lazy {
        create().also {
            it.visibility = View.INVISIBLE
            host.addView(it)
            fit(it)
        }
    }
    val view get() = lazyView.value
    val existing get() = if (lazyView.isInitialized()) view else null
    val size get() = existing?.let { "${it.width}x${it.height}" } ?: "0x0"
    var generation = 0
        private set
    val active get() = target != null
    private var pending: String? = null
    private var target: String? = null

    init {
        host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            existing?.let {
                fit(it)
                loadWhenSized(it)
            }
        }
    }

    private fun fit(child: WebView) {
        val w = host.width
        val h = host.height
        if (w <= 0 || h <= 0 || (child.width == w && child.height == h)) return
        child.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        child.layout(0, 0, w, h)
    }

    private fun loadWhenSized(child: WebView) {
        val url = pending ?: return
        if (!active || child.width <= 0 || child.height <= 0) return
        pending = null
        child.loadUrl(url)
    }

    fun matches(url: String): Boolean {
        val expected = Uri.parse(target ?: return false).path?.trimEnd('/')
        val actual = Uri.parse(url).path?.trimEnd('/')
        if (actual == expected) return true
        val id = expected?.substringAfter("/status/", "")?.substringBefore('/') ?: return false
        return id.isNotEmpty() && actual?.substringAfter("/status/", "")?.substringBefore('/') == id
    }

    fun open(url: String): Int {
        generation = generations.incrementAndGet()
        target = url
        view.stopLoading()
        view.visibility = View.VISIBLE
        view.onResume()
        navigate(url)
        return generation
    }

    fun navigate(url: String) {
        pending = url
        loadWhenSized(view)
    }

    fun close() {
        generation = generations.incrementAndGet()
        pending = null
        target = null
        existing?.apply {
            stopLoading()
            loadUrl("about:blank")
            onPause()
            visibility = View.INVISIBLE
        }
    }

    private companion object {
        // The application store outlives an Activity and its WebViews.
        val generations = AtomicInteger()
    }
}
