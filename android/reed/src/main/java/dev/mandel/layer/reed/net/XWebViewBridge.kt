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
 * Keeps `homeWebView` at `alpha = 1f` behind the opaque Compose surface so Chromium's
 * `IntersectionObserver` & `rAF` fire reliably during active read-ahead paging, then calls
 * `homeWebView.onPause()` after a short idle grace period so reading/scrolling has 0% GPU/CPU cost.
 */
class XWebViewBridge(
    context: Context,
    private val onHomeRawBatch: (String) -> Unit,
    private val onRouteRawBatch: (gen: Int, raw: String) -> Unit,
    private val onAuthRequired: () -> Unit,
    private val onAuthCleared: () -> Unit,
    private val onHomePageLoading: (Boolean) -> Unit,
    private val onRoutePageLoading: (Boolean) -> Unit,
    private val onHomePumpState: (pumping: Boolean, yieldedNew: Boolean, manual: Boolean) -> Unit,
    private val onExternalUrl: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    val hostView: FrameLayout = FrameLayout(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }

    val homeWebView: WebView = createWebView(context, isRoute = false)
    val routeWebView: WebView = createWebView(context, isRoute = true)

    private var homeLoadedOnce = false
    private var overlayVisible = false
    private var showingRouteInOverlay = false
    private var routeActive = false
    private var routeGen = 0
    private var lastRouteScrollAt = 0L

    // Active read-ahead pump state for homeWebView.
    private var pumpToken = 0
    private var pumping = false
    private var pumpManual = false
    private var pumpNewCount = 0
    private var pumpTargetNew = 0
    private var lastPumpFinishAt = 0L

    private val idlePauseHomeRunnable = Runnable {
        if (!overlayVisible && !routeActive && !pumping) {
            homeWebView.onPause()
        }
    }

    init {
        hostView.addView(homeWebView)
        routeWebView.visibility = View.INVISIBLE
        hostView.addView(routeWebView)
    }

    val activeWebView: WebView
        get() = if (showingRouteInOverlay) routeWebView else homeWebView

    fun setOverlayVisible(visible: Boolean, showRoute: Boolean = showingRouteInOverlay) {
        overlayVisible = visible
        showingRouteInOverlay = showRoute
        if (visible) {
            mainHandler.removeCallbacks(idlePauseHomeRunnable)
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
            homeWebView.visibility = if (routeActive) View.INVISIBLE else View.VISIBLE
            routeWebView.visibility = if (routeActive) View.VISIBLE else View.INVISIBLE
            if (!routeActive && !pumping) {
                scheduleIdlePauseHome()
            }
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
                    // X's first HomeTimeline GraphQL fetch delivers ~25-35 tweets immediately;
                    // jump to bottom once right after so Page 2 (~60 total) is ready before you scroll.
                    mainHandler.postDelayed({
                        if (!routeActive && hasSessionCookie()) {
                            pumpHomeMore(manual = false, targetNew = 15, maxSteps = 4)
                        }
                    }, 700L)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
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
        stopPump(notify = false)
        mainHandler.removeCallbacks(idlePauseHomeRunnable)
        homeWebView.onResume()
        homeWebView.loadUrl("https://x.com/home")
    }

    fun openSignIn() {
        homeLoadedOnce = true
        stopPump(notify = false)
        mainHandler.removeCallbacks(idlePauseHomeRunnable)
        showingRouteInOverlay = false
        homeWebView.onResume()
        homeWebView.loadUrl("https://x.com/i/flow/login")
    }

    /** Opens a thread or profile inside the dedicated `routeWebView`, preserving `homeWebView` scroll state. */
    fun openRoute(url: String): Int {
        stopPump(notify = false)
        mainHandler.removeCallbacks(idlePauseHomeRunnable)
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
        if (overlayVisible) {
            homeWebView.onResume()
        } else {
            scheduleIdlePauseHome()
        }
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

    /**
     * Proactively advances `homeWebView` in smooth steps until at least [targetNew] newly discovered
     * X posts arrive (or [maxSteps] complete), then pauses `homeWebView` again when idle.
     *
     * When [manual] is true (user tapped "Load older"), bypasses cooldown and pumps harder so
     * already-cached tweets are skipped quickly and the button shows immediate feedback.
     */
    fun pumpHomeMore(manual: Boolean, targetNew: Int = 12, maxSteps: Int = 7) {
        val run = {
            if (routeActive || !hasSessionCookie()) {
                if (manual) onHomePumpState(false, false, true)
            } else if (!homeLoadedOnce) {
                refreshHome()
            } else if (pumping) {
                if (manual && !pumpManual) {
                    pumpManual = true
                    onHomePumpState(true, pumpNewCount > 0, true)
                }
            } else if (manual || System.currentTimeMillis() - lastPumpFinishAt >= AUTO_PUMP_COOLDOWN_MS) {
                mainHandler.removeCallbacks(idlePauseHomeRunnable)
                homeWebView.onResume()
                val token = ++pumpToken
                pumping = true
                pumpManual = manual
                pumpNewCount = 0
                pumpTargetNew = targetNew
                onHomePumpState(true, false, manual)
                runPumpStep(token, step = 0, maxSteps = maxSteps)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else mainHandler.post(run)
    }

    /** Called by controller whenever genuinely new (previously unseen) X home posts are inserted. */
    fun notifyNewHomePosts(count: Int) {
        if (count <= 0) return
        mainHandler.post {
            if (!pumping) return@post
            pumpNewCount += count
            if (pumpNewCount >= pumpTargetNew) {
                stopPump(notify = true)
            }
        }
    }

    private fun runPumpStep(token: Int, step: Int, maxSteps: Int) {
        if (token != pumpToken || !pumping || routeActive || !hasSessionCookie()) return
        if (step >= maxSteps) {
            stopPump(notify = true)
            return
        }
        // Jump straight to the bottom of X's timeline so X's infinite-scroll sentinel immediately
        // fires its next HomeTimeline GraphQL page (~25-40 full tweets in one ~300ms fetch).
        homeWebView.evaluateJavascript(JUMP_BOTTOM_JS, null)
        mainHandler.postDelayed({
            runPumpStep(token, step + 1, maxSteps)
        }, PUMP_STEP_DELAY_MS)
    }

    private fun stopPump(notify: Boolean) {
        val wasPumping = pumping
        val yielded = pumpNewCount > 0
        val wasManual = pumpManual
        pumpToken++
        pumping = false
        pumpManual = false
        pumpNewCount = 0
        lastPumpFinishAt = System.currentTimeMillis()
        if (notify && wasPumping) {
            onHomePumpState(false, yielded, wasManual)
        }
        if (!overlayVisible && !routeActive) {
            scheduleIdlePauseHome()
        }
    }

    private fun scheduleIdlePauseHome() {
        mainHandler.removeCallbacks(idlePauseHomeRunnable)
        mainHandler.postDelayed(idlePauseHomeRunnable, IDLE_PAUSE_DELAY_MS)
    }

    /** Gently advances `routeWebView` to load additional replies or profile posts when user nears bottom. */
    fun scrollRouteMore() {
        if (!routeActive || !hasSessionCookie()) return
        val now = System.currentTimeMillis()
        if (now - lastRouteScrollAt < ROUTE_SCROLL_COOLDOWN_MS) return
        lastRouteScrollAt = now
        mainHandler.post {
            if (routeActive) {
                routeWebView.onResume()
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
            if (!overlayVisible && !pumping) scheduleIdlePauseHome()
        }
    }

    fun onStop() {
        stopPump(notify = true)
        mainHandler.removeCallbacks(idlePauseHomeRunnable)
        homeWebView.onPause()
        routeWebView.onPause()
        homeWebView.pauseTimers()
    }

    fun clearSession() {
        stopPump(notify = true)
        mainHandler.removeCallbacks(idlePauseHomeRunnable)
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
        stopPump(notify = false)
        mainHandler.removeCallbacks(idlePauseHomeRunnable)
        homeWebView.stopLoading()
        routeWebView.stopLoading()
        homeWebView.destroy()
        routeWebView.destroy()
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
            stopPump(notify = true)
            onAuthRequired()
        } else if (path.startsWith("/home") && hasSessionCookie()) {
            onAuthCleared()
        }
    }

    companion object {
        private const val PUMP_STEP_DELAY_MS = 500L
        private const val AUTO_PUMP_COOLDOWN_MS = 1000L
        private const val ROUTE_SCROLL_COOLDOWN_MS = 700L
        private const val IDLE_PAUSE_DELAY_MS = 3000L
        private const val JUMP_BOTTOM_JS =
            "(function(){try{var el=document.scrollingElement||document.documentElement;var h=Math.max(el.scrollHeight,document.body?document.body.scrollHeight:0);window.scrollTo(0,Math.max(0,h-window.innerHeight));window.scrollBy(0,400);window.dispatchEvent(new Event('scroll'));}catch(e){}})();"
        private const val SCROLL_STEP_JS =
            "(function(){try{var dy=Math.max(620,Math.round(window.innerHeight*0.95));window.scrollBy(0,dy);window.dispatchEvent(new Event('scroll'));}catch(e){}})();"
    }
}
