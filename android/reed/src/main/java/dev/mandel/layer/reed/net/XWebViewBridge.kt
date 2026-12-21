package dev.mandel.layer.reed.net

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.mandel.layer.reed.BuildConfig

/**
 * Owns one persistent `WebView` for the Activity's lifetime, strictly origin-scoped
 * to `https://x.com` via `WebViewCompat`.
 *
 * - User signs in interactively in the visible WebView (zero anti-bot bypass).
 * - Passive `MutationObserver` reports rendered timeline tweets via `addWebMessageListener`.
 * - Pauses timers and rendering in `onStop` so there is zero background activity.
 */
class XWebViewBridge(
    context: Context,
    private val onRawBatch: (String) -> Unit,
    private val onAuthRequired: () -> Unit,
    private val onAuthCleared: () -> Unit,
    private val onPageState: (loading: Boolean, url: String) -> Unit,
    private val onExternalUrl: (String) -> Unit,
) {
    val webView: WebView = createWebView(context)
    private var loadedOnce = false

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView {
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        val wv = WebView(context)
        // Explicit MATCH_PARENT is required inside Compose AndroidView: without it,
        // AndroidView defaults to WRAP_CONTENT which puts Chromium WebView into
        // wrap-content mode and forces CSS 100vh / 100dvh to 0px (breaking X's login modal).
        wv.layoutParams = ViewGroup.LayoutParams(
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
                onRawBatch(data)
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, XDomParser.OBSERVER_JS, origins)
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                if (BuildConfig.DEBUG) {
                    Log.w("ReedWebView", "CONSOLE [${msg.messageLevel()}] ${msg.message()} (${msg.sourceId()}:${msg.lineNumber()})")
                }
                return super.onConsoleMessage(msg)
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (BuildConfig.DEBUG) {
                    Log.e("ReedWebView", "ERR main=${request.isForMainFrame} ${request.url} -> ${error.errorCode} ${error.description}")
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (BuildConfig.DEBUG) {
                    Log.w("ReedWebView", "HTTP ${errorResponse.statusCode} main=${request.isForMainFrame} ${request.url}")
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Never intercept subframes (embedded challenges, video players, cards).
                if (!request.isForMainFrame) return false
                val url = request.url ?: return false
                val host = url.host?.lowercase().orEmpty()
                val allowed = host == "x.com" || host.endsWith(".x.com") ||
                    host == "twitter.com" || host.endsWith(".twitter.com")
                if (allowed) return false
                // Only hand off externally on real user gestures or navigation redirects.
                if ((url.scheme == "http" || url.scheme == "https") && (request.hasGesture() || request.isRedirect)) {
                    onExternalUrl(url.toString())
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                val u = url.orEmpty()
                onPageState(true, u)
                checkAuthUrl(u)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                val u = url.orEmpty()
                onPageState(false, u)
                checkAuthUrl(u)
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) && isXUrl(u)) {
                    view.evaluateJavascript(XDomParser.OBSERVER_JS, null)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                val u = url.orEmpty()
                checkAuthUrl(u)
                onPageState(false, u)
            }
        }
        return wv
    }

    fun hasSessionCookie(): Boolean {
        val cookie = CookieManager.getInstance().getCookie("https://x.com").orEmpty()
        return cookie.contains("auth_token=") || cookie.contains("twid=")
    }

    fun refreshHome() {
        loadedOnce = true
        webView.loadUrl("https://x.com/home")
    }

    fun openSignIn() {
        loadedOnce = true
        webView.loadUrl("https://x.com/i/flow/login")
    }

    fun openUrl(url: String) {
        loadedOnce = true
        val target = if (url.startsWith("https://x.com") || url.startsWith("https://twitter.com")) {
            url.replace("https://twitter.com", "https://x.com")
        } else {
            "https://x.com/home"
        }
        webView.loadUrl(target)
    }

    fun ensureLoadedIfSignedIn() {
        if (!loadedOnce && hasSessionCookie()) {
            refreshHome()
        }
    }

    fun onStart() {
        webView.onResume()
        webView.resumeTimers()
    }

    fun onStop() {
        webView.onPause()
        webView.pauseTimers()
    }

    fun clearSession() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        loadedOnce = false
        webView.loadUrl("about:blank")
    }

    fun destroy() {
        webView.stopLoading()
        webView.destroy()
    }

    private fun isXUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        return host == "x.com" || host == "mobile.x.com"
    }

    private fun checkAuthUrl(url: String) {
        val path = runCatching { Uri.parse(url).path.orEmpty() }.getOrDefault("")
        if (path.startsWith("/i/flow/") || path.startsWith("/i/jf/onboarding") || path.startsWith("/login") || path.startsWith("/account/access")) {
            onAuthRequired()
        } else if (path.startsWith("/home") && hasSessionCookie()) {
            onAuthCleared()
        }
    }
}
