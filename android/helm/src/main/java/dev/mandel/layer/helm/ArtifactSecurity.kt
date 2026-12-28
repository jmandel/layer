package dev.mandel.layer.helm

import android.content.Context
import android.net.Uri
import android.os.Message
import android.webkit.*
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

internal const val HTML_CSP = "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; media-src data: blob:; connect-src 'none'; object-src 'none'; frame-src 'none'; worker-src 'none'; base-uri 'none'; form-action 'none'"
internal const val CHART_CSP = "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src data: blob:; connect-src 'self'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'"
internal const val CHART_ORIGIN = "https://charts.helm.invalid"
private val libraries = setOf("vega.min.js", "vega-lite.min.js", "vega-interpreter.min.js", "vega-tooltip.min.js")
private val cleared = AtomicBoolean()

internal fun artifactOrigin(id: String): String {
    require(id.matches(Regex("[a-zA-Z0-9_-]{1,128}")) && !id.equals("charts", true))
    return "https://${id.lowercase()}.helm.invalid"
}

internal fun libraryAt(origin: String, url: String) = libraries.find { url == "$origin/_lib/$it" }

internal fun externalHost(url: String, gesture: Boolean): String? {
    if (!gesture) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in listOf("http", "https") || uri.rawUserInfo != null) return null
    return uri.host?.lowercase()?.trimEnd('.')?.takeUnless { it == "helm.invalid" || it.endsWith(".helm.invalid") }
}

@Suppress("DEPRECATION", "SetJavaScriptEnabled")
internal fun sandboxWebView(
    context: Context, origin: String, html: File? = null,
    zoomable: Boolean = true,
    external: (String, String) -> Unit = { _, _ -> },
    loaded: (WebView) -> Unit = {}, gone: () -> Unit,
): WebView {
    val entry = origin + if (html == null) "/host.html" else "/index.html"
    if (cleared.compareAndSet(false, true)) WebStorage.getInstance().deleteAllData()
    return WebView(context).apply {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            databaseEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            if (zoomable) {
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            }
        }
        setDownloadListener { _, _, _, _, _ -> }
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean, result: Message) = false
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                callback.onReceiveValue(null)
                return true
            }
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
                callback.invoke(origin, false, false)
        }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val url = request.url.toString()
                val lib = libraryAt(origin, url)
                val response = runCatching {
                    when {
                        request.method != "GET" -> null
                        url == entry && request.isForMainFrame -> WebResourceResponse("text/html", "UTF-8", 200, "OK",
                            mapOf("Content-Security-Policy" to if (html == null) CHART_CSP else HTML_CSP,
                                "Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"),
                            html?.inputStream() ?: context.assets.open("charts/host.html"))
                        lib != null && !request.isForMainFrame ->
                            WebResourceResponse("application/javascript", "UTF-8", context.assets.open("charts/$lib"))
                        else -> null
                    }
                }.getOrNull()
                return response ?: WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), byteArrayOf().inputStream())
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (html != null && request.isForMainFrame) externalHost(url, request.hasGesture())?.let { external(it, url) }
                return true
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (url == entry && view.url == entry) loaded(view)
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                gone()
                return true
            }
        }
        loadUrl(entry)
    }
}
