package dev.mandel.layer.reed

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.net.XWebViewBridge
import dev.mandel.layer.reed.ui.ReedAppUi

class MainActivity : ComponentActivity() {
    private lateinit var xBridge: XWebViewBridge

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as ReedApp
        val controller = app.controller

        xBridge = XWebViewBridge(
            context = this,
            onRawBatch = { raw -> controller.onXRawBatch(raw) },
            onAuthRequired = { controller.onXSessionDetected(false) },
            onAuthCleared = { controller.onXSessionDetected(true) },
            onPageState = { loading, _ -> controller.onXPageLoading(loading) },
            onExternalUrl = { url -> openExternalUrl(url) },
        )

        val hasXCookie = xBridge.hasSessionCookie()
        controller.onXSessionDetected(hasXCookie)
        if (hasXCookie) {
            xBridge.ensureLoadedIfSignedIn()
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        controller.xOverlayOpen.value && xBridge.webView.canGoBack() -> xBridge.webView.goBack()
                        controller.xOverlayOpen.value -> controller.hideXOverlay()
                        controller.profile.value != null -> controller.closeProfile()
                        controller.thread.value != null -> controller.closeThread()
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                }
            },
        )

        setContent {
            val xOverlayOpen by controller.xOverlayOpen.collectAsState()
            val xOverlayTitle by controller.xOverlayTitle.collectAsState()
            val layerMode by controller.layerMode.collectAsState()
            ReedAppUi(
                controller = controller,
                images = app.images,
                xBridge = xBridge,
                xOverlayOpen = xOverlayOpen,
                xOverlayTitle = xOverlayTitle,
                layerMode = layerMode,
                onShowXOverlay = { title ->
                    controller.showXOverlay(title)
                    if (xBridge.webView.url.isNullOrBlank() || xBridge.webView.url == "about:blank") {
                        xBridge.refreshHome()
                    }
                },
                onHideXOverlay = { controller.hideXOverlay() },
                onRefreshAll = {
                    controller.refreshBluesky()
                    if (xBridge.hasSessionCookie()) {
                        xBridge.refreshHome()
                    }
                },
                onOpenXSignIn = {
                    controller.showXOverlay("Sign in to X")
                    xBridge.openSignIn()
                },
                onOpenInX = { post ->
                    controller.showXOverlay("@${post.author.handle.removePrefix("@")}")
                    xBridge.openUrl(post.url)
                },
                onOpenAuthor = { author -> openAuthor(controller, author) },
                onOpenMention = { network, target -> openMention(controller, network, target) },
                onSignOutX = {
                    xBridge.clearSession()
                    controller.clearXCache()
                },
                onOpenUrl = { url -> openExternalUrl(url) },
                onShare = { post -> sharePost(post) },
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val night = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    override fun onStart() {
        super.onStart()
        xBridge.onStart()
    }

    override fun onStop() {
        xBridge.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        xBridge.destroy()
        super.onDestroy()
    }

    private fun openAuthor(controller: ReedController, author: Author) {
        if (author.network == Network.BLUESKY) {
            if (controller.xOverlayOpen.value) controller.hideXOverlay()
            controller.openProfile(author)
        } else {
            val handle = author.handle.trim().removePrefix("@")
            if (handle.isNotBlank()) {
                controller.showXOverlay("@$handle")
                xBridge.openUrl("https://x.com/$handle")
            }
        }
    }

    private fun openMention(controller: ReedController, network: Network, target: String) {
        if (network == Network.BLUESKY) {
            if (controller.xOverlayOpen.value) controller.hideXOverlay()
            controller.openBlueskyActor(target)
        } else {
            val url = if (target.startsWith("https://") || target.startsWith("http://")) {
                target
            } else {
                "https://x.com/${target.trim().removePrefix("@")}"
            }
            val handle = Uri.parse(url).pathSegments.firstOrNull().orEmpty().removePrefix("@")
            controller.showXOverlay(if (handle.isNotBlank()) "@$handle" else "X")
            xBridge.openUrl(url)
        }
    }

    private fun openExternalUrl(url: String) {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val scheme = uri.scheme?.lowercase()
        // Restrict outbound links to web URLs so untrusted post facets cannot launch arbitrary app intents.
        if (scheme != "http" && scheme != "https") return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        }
    }

    private fun sharePost(post: Post) {
        val text = buildString {
            if (post.text.isNotBlank()) {
                append(post.text.take(200))
                append("\n\n")
            }
            append(post.url)
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Share post")) }
    }
}
