package dev.mandel.layer.scroll

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.reading
import dev.mandel.layer.scroll.net.XWebViewBridge
import dev.mandel.layer.scroll.ui.PostActions
import dev.mandel.layer.scroll.ui.ScrollRoot
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class RouteTestActivity : ComponentActivity()

/** Debug-only self-instrumentation. Run in a fresh emulator profile, without an X session.
 * Chromium serves every request from local fixtures. No change to production origins or JS.
 */
class XRouteCheck : Instrumentation() {
    private var cold = false
    override fun onCreate(arguments: Bundle?) {
        cold = arguments?.getString("cold") == "true"
        start()
    }

    private val report = Bundle()
    private val batches = AtomicInteger()
    @Volatile private var finished = false

    override fun onStart() {
        try {
            exercise()
            report.putString("result", "PASS")
            finish(Activity.RESULT_OK, report)
        } catch (t: Throwable) {
            report.putString("failure", t.stackTraceToString())
            finish(Activity.RESULT_CANCELED, report)
        }
    }

    private fun await(label: String, ready: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 12_000
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < until) { "Timed out at $label, batches=${batches.get()}" }
            SystemClock.sleep(50)
        }
    }

    private fun capture(name: String) {
        SystemClock.sleep(350)
        val image = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        image.recycle()
    }

    private fun exercise() {
        waitForIdleSync()
        val app = targetContext.applicationContext as ScrollApp
        val controller = app.controller
        val store = controller.x
        val activity = startActivitySync(Intent(app, RouteTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as RouteTestActivity
        val actions = PostActions(controller, {}, {})
        val script = listOf("timeline", "page").joinToString("\n") {
            app.assets.open("x/$it.js").bufferedReader().use { r -> r.readText() }
        }
        lateinit var bridge: XWebViewBridge
        lateinit var route: WebView
        val focus = Post("x:101", Network.X, "101", "https://x.com/ink/status/101",
            Author(Network.X, "ink", "ink", "Ink Studio"), "A field guide to color.", createdAtMs = 1, sortAtMs = 1)
        runOnMainSync {
            bridge = XWebViewBridge(activity, script, {}, { gen, raw ->
                batches.incrementAndGet()
                store.onXRouteRawBatch(gen, raw)
            }, {}, {}, {}, { gen, busy ->
                store.onXRoutePageLoading(gen, busy)
                if (!busy) finished = true
            }, { _, _, _ -> }, {})
            bridge.hostView.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View, child: View) {
                    route = child as WebView
                    route.webViewClient = LocalPage(route.webViewClient)
                }
                override fun onChildViewRemoved(parent: View, child: View) = Unit
            })
            activity.enableEdgeToEdge()
            activity.setContent { ScrollRoot(controller, app.images, actions) }
            if (cold) {
                actions.onOpenPost(focus)
                check(controller.thread.value?.loading == true && bridge.hostView.childCount == 1)
                store.onXSessionDetected(true)
            }
            actions.attach(bridge)
            bridge.onStart()
        }
        await("measured AndroidView") { bridge.hostView.width > 0 && bridge.hostView.height > 0 }
        runOnMainSync {
            if (!cold) {
                check(bridge.hostView.childCount == 1)
                store.onXSessionDetected(true)
                actions.onOpenPost(focus)
            }
            check(bridge.homeWebView.url.isNullOrBlank())
            report.putBoolean("cold", cold)
            report.putString("firstLayout", bridge.routeSize)
            report.putString("host", "${bridge.hostView.width}x${bridge.hostView.height}")
            report.putString("chromium", WebView.getCurrentWebViewPackage()?.versionName)
        }
        check(report.getString("host") == report.getString("firstLayout"))
        check(route.measuredWidth == bridge.hostView.width && route.measuredHeight == bridge.hostView.height)
        check(bridge.homeWebView.visibility == View.INVISIBLE)
        await("shell and DOM focus") { finished && controller.thread.value?.focus?.text == "A field guide to color. Part one." }
        check(controller.thread.value?.loading == true)
        report.putBoolean("busyAfterShell", true)
        await("DOM continuations") { controller.thread.value?.reading()?.articleAvailable == true }
        check(controller.thread.value?.loading == false)
        await("TweetDetail") { controller.thread.value?.reading()?.branches?.lastOrNull()?.author == true }
        val view = checkNotNull(controller.thread.value).reading()
        check(view.stream.map { it.postKey } == listOf("x:101", "x:102", "x:103"))
        check(view.branches.map { it.depth } == listOf(0, 1))
        check(view.branches.first().node.post?.author?.following == true)
        report.putInt("stream", view.stream.size)
        report.putInt("replies", view.branches.size)
        report.putInt("routeBatches", store.routeBatches)
        report.putInt("routePosts", store.routePosts)
        check(batches.get() >= 3)
        capture("webview-thread")
        runOnMainSync { actions.backDetail() }
        var blank = false
        await("blank route") {
            runOnMainSync { blank = route.url == "about:blank" }
            blank
        }
        check(bridge.homeWebView.visibility == View.VISIBLE)
        runOnMainSync {
            actions.onOpenPost(focus)
            check(bridge.routeSize == report.getString("host"))
        }
        await("reopen") { controller.thread.value?.reading()?.branches?.size == 2 }
        runOnMainSync {
            actions.backDetail()
            bridge.destroy()
            activity.finish()
        }
        report.putBoolean("reopened", true)
    }

    private inner class LocalPage(private val delegate: WebViewClient) : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val file = when (request.url.path) {
                "/ink/status/101" -> "thread.html"
                "/graphql/test/TweetDetail" -> "detail.json"
                else -> return WebResourceResponse("text/plain", "UTF-8", "".byteInputStream())
            }
            return WebResourceResponse(if (file.endsWith("html")) "text/html" else "application/json",
                "UTF-8", targetContext.assets.open("route/$file"))
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) =
            delegate.onPageStarted(view, url, favicon)

        override fun onPageFinished(view: WebView, url: String?) = delegate.onPageFinished(view, url)
    }
}
