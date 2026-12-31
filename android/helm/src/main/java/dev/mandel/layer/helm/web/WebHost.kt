package dev.mandel.layer.helm.web

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.net.Uri
import android.os.Message
import android.webkit.*
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

internal const val PERSISTENT_PROFILE = "helm_browser"
internal const val EPHEMERAL_PREFIX = "helm_eph_"

/**
 * Lets every page be zoomed, as Chrome's "Force enable zoom" does. The head stays watched, because a page may write its
 * viewport later or put it back.
 */
internal const val FORCE_ZOOM = """(() => {
  const relax = meta => {
    const was = meta.getAttribute('content') || '';
    const now = was
      .replace(/user-scalable\s*=\s*(?:no|false|0(?:\.\d+)?)(?![\w.])/gi, 'user-scalable=yes')
      .replace(/maximum-scale\s*=\s*([\d.]+)/gi, (all, n) => Number(n) < 5 ? 'maximum-scale=5' : all);
    if (now !== was) meta.setAttribute('content', now);
  };
  const scan = () => document.querySelectorAll('meta[name="viewport" i]').forEach(relax);
  const watch = new MutationObserver(scan);
  const changes = {childList: true, subtree: true, attributes: true, attributeFilter: ['content']};
  watch.observe(document.documentElement || document, changes);
  scan();
  const ready = () => {
    scan();
    watch.disconnect();
    if (document.head) watch.observe(document.head, changes);
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', ready, {once: true});
  else ready();
})();"""

/** [activity] is the one in front, if any: only a view made with it can reach the phone's autofill service. */
internal class WebHost(private val app: Context, private val activity: () -> Activity?) {
    val isMultiProfileSupported by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)
    }

    fun flushCookies(profile: String) {
        ProfileStore.getInstance().getProfile(profile)?.cookieManager?.flush()
    }

    interface Client {
        val ownerControl: Boolean
        val isAttachedToActivity: Boolean
        val ownerChrome: WebChromeClient?
        fun popup(): WebView?
        fun close(crashed: Boolean)
        fun update(url: String?, title: String?, loading: Boolean, error: String? = null)
    }

    private fun named(profile: String): WebView {
        val context: Context = activity() ?: app
        require(profile == PERSISTENT_PROFILE || profile.startsWith(EPHEMERAL_PREFIX))
        check(isMultiProfileSupported)
        val view = WebView(MutableContextWrapper(context))
        try {
            WebViewCompat.setProfile(view, profile)
            return view
        } catch (e: Throwable) {
            view.destroy()
            throw e
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    fun create(profile: String, client: Client, bootstrap: String?): WebView {
        val view = named(profile)
        try {
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                userAgentString = userAgentString.replace("; wv)", ")").replace("Version/4.0 ", "")
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PAYMENT_REQUEST)) {
                WebSettingsCompat.setPaymentRequestEnabled(view.settings, true)
                WebSettingsCompat.setHasEnrolledInstrumentEnabled(view.settings, true)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
                WebViewCompat.addDocumentStartJavaScript(view, FORCE_ZOOM, setOf("*"))
            WebViewCompat.getProfile(view).cookieManager.apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(view, true)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
                WebViewCompat.setWebViewRenderProcessClient(view, object : androidx.webkit.WebViewRenderProcessClient() {
                    override fun onRenderProcessUnresponsive(view: WebView, renderer: androidx.webkit.WebViewRenderProcess?) {
                        renderer?.terminate()
                    }
                    override fun onRenderProcessResponsive(view: WebView, renderer: androidx.webkit.WebViewRenderProcess?) = Unit
                })
            }
            view.webChromeClient = chrome(client)
            view.webViewClient = object : WebViewClient() {
                // Serve the nonce locally so the target URL never depends on data: URL reporting or DNS.
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (request.isForMainFrame && request.url.toString() == bootstrap)
                        return WebResourceResponse("text/html", "UTF-8", "<!doctype html>".byteInputStream())
                    return null
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return false
                    return request.url.scheme?.lowercase() !in setOf("http", "https")
                }

                override fun onPageStarted(view: WebView, url: String?, icon: android.graphics.Bitmap?) =
                    client.update(url, null, true)

                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                    client.update(url, view.title, view.progress < 100)
                }

                override fun onPageFinished(view: WebView, url: String?) =
                    client.update(url, view.title, false)

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) client.update(request.url.toString(), null, false, error.description.toString())
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    client.close(true)
                    return true
                }
            }
            return view
        } catch (e: Throwable) {
            view.destroy()
            throw e
        }
    }

    private fun chrome(client: Client) = object : WebChromeClient() {
        override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean, result: Message): Boolean {
            if (!gesture) return false
            val transport = result.obj as? WebView.WebViewTransport ?: return false
            transport.webView = client.popup() ?: return false
            result.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) = client.close(false)

        private fun handleDialog(result: JsResult, unload: Boolean = false): Boolean {
            if (client.ownerControl && client.isAttachedToActivity) return false
            if (unload && !client.ownerControl) result.confirm() else result.cancel()
            return true
        }

        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult) = handleDialog(result)
        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult) = handleDialog(result)
        override fun onJsBeforeUnload(view: WebView, url: String, message: String, result: JsResult) = handleDialog(result, unload = true)
        override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult) =
            handleDialog(result)

        override fun onPermissionRequest(request: PermissionRequest) {
            client.ownerChrome?.takeIf { client.ownerControl }?.onPermissionRequest(request) ?: request.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            client.ownerChrome?.takeIf { client.ownerControl }?.onGeolocationPermissionsShowPrompt(origin, callback)
                ?: callback.invoke(origin, false, false)
        }

        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            if (client.ownerControl) client.ownerChrome?.let { return it.onShowFileChooser(view, callback, params) }
            callback.onReceiveValue(null)
            return true
        }
    }

    suspend fun deleteEphemeral(profile: String) {
        require(profile.startsWith(EPHEMERAL_PREFIX))
        val store = ProfileStore.getInstance()
        if (!runCatching { store.deleteProfile(profile) }.getOrDefault(false) &&
            profile in store.allProfileNames) clearProfileData(profile)
    }

    suspend fun sweepOrphans(leased: Collection<String>) {
        for (name in orphanProfiles(ProfileStore.getInstance().allProfileNames, leased)) deleteEphemeral(name)
    }

    suspend fun clearAllProfiles() {
        val names = ProfileStore.getInstance().allProfileNames.filter { it.startsWith(EPHEMERAL_PREFIX) }
        val failures = names.mapNotNull { runCatching { deleteEphemeral(it) }.exceptionOrNull() }
        clearProfileData(PERSISTENT_PROFILE)
        failures.firstOrNull()?.let { throw it }
    }

    private suspend fun clearProfileData(profileName: String) {
        val view = named(profileName)
        try {
            view.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) = true
            }
            val profile = WebViewCompat.getProfile(view)
            val storage = profile.webStorage
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
                suspendCancellableCoroutine<Unit> { done ->
                    WebStorageCompat.deleteBrowsingData(storage) { if (done.isActive) done.resume(Unit) }
                }
            }
            suspendCancellableCoroutine<Unit> { done ->
                profile.cookieManager.removeAllCookies { if (done.isActive) done.resume(Unit) }
            }
            profile.cookieManager.flush()
            storage.deleteAllData()
            profile.geolocationPermissions.clearAll()
            view.clearCache(true)
        } finally {
            view.destroy()
        }
    }
}
