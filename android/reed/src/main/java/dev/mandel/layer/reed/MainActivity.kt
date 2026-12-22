package dev.mandel.layer.reed

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import dev.mandel.layer.client.feedback.ShakeFeedback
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
        ShakeFeedback.attach(
            activity = this,
            appName = "Reed",
            screenProvider = {
                when {
                    controller.xOverlayOpen.value -> "XOverlay"
                    controller.profile.value != null -> "Profile"
                    controller.thread.value != null -> "Thread"
                    else -> "Feed"
                }
            },
            stateProvider = { reedDebugState(controller) },
        )

        xBridge = XWebViewBridge(
            context = this,
            onHomeRawBatch = { raw -> controller.onXHomeRawBatch(raw) { n -> xBridge.notifyNewHomePosts(n) } },
            onRouteRawBatch = { gen, raw -> controller.onXRouteRawBatch(gen, raw) },
            onAuthRequired = { controller.onXSessionDetected(false) },
            onAuthCleared = { controller.onXSessionDetected(true) },
            onHomePageLoading = { loading -> controller.onXHomePageLoading(loading) },
            onRoutePageLoading = { loading -> controller.onXRoutePageLoading(loading) },
            onHomePumpState = { pumping, yielded, manual -> controller.onXHomePumpState(pumping, yielded, manual) },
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
                        controller.xOverlayOpen.value && xBridge.canGoBackInOverlay() -> xBridge.goBackInOverlay()
                        controller.xOverlayOpen.value -> controller.hideXOverlay()
                        controller.profile.value != null -> controller.closeProfile { xBridge.closeRoute() }
                        controller.thread.value != null -> controller.closeThread { xBridge.closeRoute() }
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
            val xOverlayRoute by controller.xOverlayRoute.collectAsState()
            val xOverlayTitle by controller.xOverlayTitle.collectAsState()
            val layerMode by controller.layerMode.collectAsState()

            LaunchedEffect(xOverlayOpen, xOverlayRoute) {
                xBridge.setOverlayVisible(xOverlayOpen, xOverlayRoute)
            }

            ReedAppUi(
                controller = controller,
                images = app.images,
                xBridge = xBridge,
                xOverlayOpen = xOverlayOpen,
                xOverlayTitle = xOverlayTitle,
                layerMode = layerMode,
                onShowXOverlay = { title ->
                    controller.showXOverlay(title, useRoute = false)
                    if (xBridge.homeWebView.url.isNullOrBlank() || xBridge.homeWebView.url == "about:blank") {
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
                onLoadMoreX = { manual ->
                    xBridge.pumpHomeMore(manual = manual, targetNew = if (manual) 10 else 14, maxSteps = if (manual) 9 else 6)
                },
                onLoadMoreXRoute = { xBridge.scrollRouteMore() },
                onOpenXSignIn = {
                    controller.showXOverlay("Sign in to X", useRoute = false)
                    xBridge.openSignIn()
                },
                onOpenInX = { post ->
                    controller.showXOverlay("@${post.author.handle.removePrefix("@")}", useRoute = true)
                    xBridge.openOverlayUrl(post.url)
                },
                onOpenXProfileOverlay = { handle ->
                    val clean = handle.trim().removePrefix("@")
                    controller.showXOverlay("@$clean", useRoute = true)
                    xBridge.openOverlayUrl("https://x.com/$clean")
                },
                onOpenPost = { post ->
                    if (controller.xOverlayOpen.value) controller.hideXOverlay()
                    if (controller.profile.value != null) controller.closeProfile()
                    controller.openThread(post, openXRoute = { url -> xBridge.openRoute(url) })
                },
                onCloseThread = { controller.closeThread { xBridge.closeRoute() } },
                onOpenAuthor = { author ->
                    if (controller.xOverlayOpen.value) controller.hideXOverlay()
                    controller.openProfile(author, openXRoute = { url -> xBridge.openRoute(url) })
                },
                onCloseProfile = { controller.closeProfile { xBridge.closeRoute() } },
                onOpenMention = { network, target ->
                    if (controller.xOverlayOpen.value) controller.hideXOverlay()
                    controller.openActorMention(network, target, openXRoute = { url -> xBridge.openRoute(url) })
                },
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

    private fun reedDebugState(controller: ReedController): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out["tab"] = controller.debugTab
        out["filter"] = controller.debugFilter
        out["x_state"] = controller.xState.value.name.lowercase()
        out["bsky_signed_in"] = (controller.bskySession.value != null).toString()
        out["posts"] = controller.posts.value.size.toString()
        out["gaps"] = controller.feedGaps.value.size.toString()
        controller.thread.value?.let { t ->
            out["thread"] = when {
                t.error != null -> "error"
                t.loading -> "loading"
                else -> "open"
            }
        }
        controller.profile.value?.let { p ->
            out["profile"] = when {
                p.error != null -> "error"
                p.loading -> "loading"
                else -> "open"
            }
        }
        controller.statusMessage.value?.takeIf { it.isNotBlank() }?.let { out["status_msg"] = it }
        out["layer_mode"] = controller.layerMode.value.name.lowercase()
        controller.layerAiCaps.value?.let { caps ->
            out["ai_local"] = caps.localGranted.toString()
            out["ai_cloud"] = caps.cloudGranted.toString()
        }
        controller.selectedAiProfileId.value?.takeIf { it.isNotBlank() }?.let { out["ai_profile"] = it }
        return out
    }
}
