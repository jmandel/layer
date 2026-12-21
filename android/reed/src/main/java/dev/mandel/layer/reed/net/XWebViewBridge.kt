package dev.mandel.layer.reed.net

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.mandel.layer.reed.BuildConfig

/**
 * Owns two strictly origin-scoped `WebView`s inside one `FrameLayout` host:
 * - `homeWebView`: dedicated to `https://x.com/home` so home timeline scroll & JS state stay intact.
 * - `routeWebView`: dedicated to single-post threads (`x.com/.../status/...`) and profiles (`x.com/<handle>`).
 *
 * Both share Chromium's `CookieManager` (one interactive sign-in covers both).
 * Batches are tagged by Kotlin (`HOME` vs `ROUTE(gen)`) so thread/profile views never pollute
 * the home timeline database. Zero anti-bot bypass; pauses timers completely in `onStop`.
 */
class XWebViewBridge(
    context: Context,
    private val onHomeRawBatch: (String) -> Unit,
    private val onRouteRawBatch: (gen: Int, raw: String) -> Unit,
    private val onAuthRequired: () -> Unit,
    private val onAuthCleared: () -> Unit,
    private val onHomePageLoading: (Boolean) -> Unit,
    private val onRoutePageLoading: (Boolean) -> Unit,
    private val onExternalUrl: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    val hostView: FrameLayout = FrameLayout(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        alpha = 0f
    }

    val homeWebView: WebView = createWebView(context, isRoute = false)
    val routeWebView: WebView = createWebView(context, isRoute = true)

    private var homeLoadedOnce = false
    private var showingRouteInOverlay = false
    private var routeActive = false
    private var routeGen = 0
    private var lastHomeScrollAt = 0L
    private var lastRouteScrollAt = 0L
    private var prefetchToken = 0

    init {
        hostView.addView(homeWebView)
        routeWebView.visibility = View.INVISIBLE
        hostView.addView(routeWebView)
    }

    val activeWebView: WebView
        get() = if (showingRouteInOverlay) routeWebView else homeWebView

    fun setOverlayVisible(visible: Boolean, showRoute: Boolean = showingRouteInOverlay) {
        showingRouteInOverlay = showRoute
        if (visible) {
            hostView.alpha = 1f
            if (showRoute) {
                routeWebView.visibility = View.VISIBLE
                homeWebView.visibility = View.INVISIBLE
                routeWebView.onResume()
            } else {
                homeWebView.visibility = View.VISIBLE
                routeWebView.visibility = View.INVISIBLE
                homeWebView.onResume()
            }
        } else {
            // Keep alpha=0f when hidden behind Compose so GPU skips WebView compositing during scrolling.
            hostView.alpha = 0f
            homeWebView.visibility = if (routeActive) View.INVISIBLE else View.VISIBLE
            routeWebView.visibility = if (routeActive) View.VISIBLE else View.INVISIBLE
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context, isRoute: Boolean): WebView {
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        val wv = WebView(context)
        // Explicit MATCH_PARENT is required inside Compose AndroidView so Chromium never enters
        // WRAP_CONTENT mode (which collapses CSS 100vh / 100dvh to 0px and hides X's login modal).
        wv.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        wv.setBackgroundColor(Color.TRANSPARENT)
        val settings = wv.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

        val origins = setOf("https://x.com", "https://mobile.x.com")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(wv, "reed", origins) { _, message, sourceOrigin, isMainFrame, _ ->
                if (!isMainFrame) return@addWebMessageListener
                val originStr = sourceOrigin.toString()
                if (originStr != "https://x.com" && originStr != "https://mobile.x.com") return@addWebMessageListener
                val data = message.data ?: return@addWebMessageListener
                if (isRoute) {
                    val gen = routeGen
                    if (routeActive) onRouteRawBatch(gen, data)
                } else {
                    onHomeRawBatch(data)
                }
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, XDomParser.OBSERVER_JS, origins)
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                if (BuildConfig.DEBUG) {
                    Log.w("ReedWebView", "CONSOLE[${if (isRoute) "R" else "H"}] [${msg.messageLevel()}] ${msg.message()}")
                }
                return super.onConsoleMessage(msg)
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (BuildConfig.DEBUG) {
                    Log.e("ReedWebView", "ERR[${if (isRoute) "R" else "H"}] main=${request.isForMainFrame} ${request.url} -> ${error.errorCode} ${error.description}")
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (BuildConfig.DEBUG) {
                    Log.w("ReedWebView", "HTTP[${if (isRoute) "R" else "H"}] ${errorResponse.statusCode} main=${request.isForMainFrame} ${request.url}")
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val url = request.url ?: return false
                val host = url.host?.lowercase().orEmpty()
                val allowed = host == "x.com" || host.endsWith(".x.com") ||
                    host == "twitter.com" || host.endsWith(".twitter.com")
                if (allowed) return false
                if ((url.scheme == "http" || url.scheme == "https") && (request.hasGesture() || request.isRedirect)) {
                    onExternalUrl(url.toString())
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                val u = url.orEmpty()
                if (isRoute) onRoutePageLoading(true) else onHomePageLoading(true)
                checkAuthUrl(u)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                val u = url.orEmpty()
                if (isRoute) onRoutePageLoading(false) else onHomePageLoading(false)
                checkAuthUrl(u)
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) && isXUrl(u)) {
                    view.evaluateJavascript(XDomParser.OBSERVER_JS, null)
                }
                if (!isRoute && isXHomeUrl(u) && hasSessionCookie()) {
                    scheduleInitialHomePrefetch()
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                // Only check auth transitions here — do not bounce loading state on SPA history updates.
                checkAuthUrl(url.orEmpty())
            }
        }
        return wv
    }

    fun hasSessionCookie(): Boolean {
        val cookie = CookieManager.getInstance().getCookie("https://x.com").orEmpty()
        return cookie.contains("auth_token=") || cookie.contains("twid=")
    }

    fun refreshHome() {
        homeLoadedOnce = true
        cancelPrefetch()
        homeWebView.onResume()
        homeWebView.loadUrl("https://x.com/home")
    }

    fun openSignIn() {
        homeLoadedOnce = true
        cancelPrefetch()
        showingRouteInOverlay = false
        homeWebView.onResume()
        homeWebView.loadUrl("https://x.com/i/flow/login")
    }

    /** Opens a thread or profile inside the dedicated `routeWebView`, preserving `homeWebView` scroll state. */
    fun openRoute(url: String): Int {
        cancelPrefetch()
        routeGen++
        routeActive = true
        showingRouteInOverlay = true
        homeWebView.onPause()
        routeWebView.visibility = View.VISIBLE
        routeWebView.onResume()
        routeWebView.loadUrl(normalizeXUrl(url))
        return routeGen
    }

    fun closeRoute() {
        routeGen++
        routeActive = false
        showingRouteInOverlay = false
        routeWebView.stopLoading()
        routeWebView.loadUrl("about:blank")
        routeWebView.onPause()
        routeWebView.visibility = View.INVISIBLE
        homeWebView.visibility = View.VISIBLE
        homeWebView.onResume()
    }

    fun openOverlayUrl(url: String) {
        val norm = normalizeXUrl(url)
        if (routeActive) {
            showingRouteInOverlay = true
            routeWebView.onResume()
            if (routeWebView.url != norm) routeWebView.loadUrl(norm)
        } else {
            openRoute(norm)
        }
    }

    /** Gently advances the hidden `homeWebView` by one viewport when user nears the bottom of Reed's feed. */
    fun scrollHomeMore() {
        if (routeActive || !homeLoadedOnce || !hasSessionCookie()) return
        val now = System.currentTimeMillis()
        if (now - lastHomeScrollAt < SCROLL_COOLDOWN_MS) return
        lastHomeScrollAt = now
        mainHandler.post {
            if (!routeActive) {
                homeWebView.evaluateJavascript(SCROLL_STEP_JS, null)
            }
        }
    }

    /** Gently advances `routeWebView` to load additional replies or profile posts when user nears bottom. */
    fun scrollRouteMore() {
        if (!routeActive || !hasSessionCookie()) return
        val now = System.currentTimeMillis()
        if (now - lastRouteScrollAt < SCROLL_COOLDOWN_MS) return
        lastRouteScrollAt = now
        mainHandler.post {
            if (routeActive) {
                routeWebView.evaluateJavascript(SCROLL_STEP_JS, null)
            }
        }
    }

    fun ensureLoadedIfSignedIn() {
        if (!homeLoadedOnce && hasSessionCookie()) {
            refreshHome()
        }
    }

    fun reloadActive() {
        activeWebView.reload()
    }

    fun canGoBackInOverlay(): Boolean = activeWebView.canGoBack()

    fun goBackInOverlay() {
        activeWebView.goBack()
    }

    fun onStart() {
        if (routeActive) {
            routeWebView.onResume()
            routeWebView.resumeTimers()
        } else {
            homeWebView.onResume()
            homeWebView.resumeTimers()
        }
    }

    fun onStop() {
        cancelPrefetch()
        homeWebView.onPause()
        routeWebView.onPause()
        homeWebView.pauseTimers()
    }

    fun clearSession() {
        cancelPrefetch()
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        homeLoadedOnce = false
        routeActive = false
        showingRouteInOverlay = false
        routeGen++
        homeWebView.loadUrl("about:blank")
        routeWebView.loadUrl("about:blank")
    }

    fun destroy() {
        cancelPrefetch()
        homeWebView.stopLoading()
        routeWebView.stopLoading()
        homeWebView.destroy()
        routeWebView.destroy()
    }

    /** Proactively advances 2 viewports on fresh `/home` load so ~25 posts are ready immediately. */
    private fun scheduleInitialHomePrefetch() {
        val token = ++prefetchToken
        mainHandler.postDelayed({
            if (token != prefetchToken || routeActive || !hasSessionCookie()) return@postDelayed
            homeWebView.evaluateJavascript(SCROLL_STEP_JS, null)
            mainHandler.postDelayed({
                if (token != prefetchToken || routeActive || !hasSessionCookie()) return@postDelayed
                homeWebView.evaluateJavascript(SCROLL_STEP_JS, null)
            }, 1300L)
        }, 1200L)
    }

    private fun cancelPrefetch() {
        prefetchToken++
    }

    private fun normalizeXUrl(url: String): String =
        if (url.startsWith("https://x.com") || url.startsWith("https://twitter.com")) {
            url.replace("https://twitter.com", "https://x.com")
        } else {
            "https://x.com/home"
        }

    private fun isXUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        return host == "x.com" || host == "mobile.x.com"
    }

    private fun isXHomeUrl(url: String): Boolean {
        if (!isXUrl(url)) return false
        val path = runCatching { Uri.parse(url).path.orEmpty() }.getOrDefault("")
        return path == "/home" || path == "/"
    }

    private fun checkAuthUrl(url: String) {
        val path = runCatching { Uri.parse(url).path.orEmpty() }.getOrDefault("")
        if (path.startsWith("/i/flow/") || path.startsWith("/i/jf/onboarding") || path.startsWith("/login") || path.startsWith("/account/access")) {
            cancelPrefetch()
            onAuthRequired()
        } else if (path.startsWith("/home") && hasSessionCookie()) {
            onAuthCleared()
        }
    }

    companion object {
        private const val SCROLL_COOLDOWN_MS = 1100L
        private const val SCROLL_STEP_JS =
            "(function(){try{window.scrollBy(0,Math.max(480,Math.round(window.innerHeight*0.85)));}catch(e){}})();"
    }
}
