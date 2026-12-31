package dev.mandel.layer.scroll

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.client.feedback.ShakeFeedback
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.net.XWebViewBridge
import dev.mandel.layer.scroll.sync.OLD_POSITION
import dev.mandel.layer.scroll.sync.OLD_SAVED
import dev.mandel.layer.scroll.sync.POSITION
import dev.mandel.layer.scroll.sync.SAVED
import dev.mandel.layer.scroll.ui.PostActions
import dev.mandel.layer.scroll.ui.ScrollRoot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var session: LayerSession
    private lateinit var actions: PostActions
    private val controller get() = (application as ScrollApp).controller

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        session = LayerSession(this, listOf(SAVED, POSITION, OLD_SAVED, OLD_POSITION)) { controller.sync() }
        lifecycle.addObserver(session)
        actions = PostActions(controller, ::openExternalUrl, ::sharePost)
        ShakeFeedback.attach(
            activity = this,
            appName = "Scroll",
            screenProvider = {
                when {
                    controller.x.xOverlayOpen.value -> "XOverlay"
                    controller.profile.value != null -> "Profile"
                    controller.thread.value != null -> "Thread"
                    else -> "Feed"
                }
            },
            stateProvider = { debugState(controller) },
        )

        setContent {
            ScrollRoot(controller, (application as ScrollApp).images, actions)
            LaunchedEffect(Unit) {
                val script = withContext(Dispatchers.IO) {
                    listOf("timeline", "page").joinToString("\n") {
                        assets.open("x/$it.js").bufferedReader().use { stream -> stream.readText() }
                    }
                }
                // Keep the first two frames independent of Chromium startup.
                withFrameNanos { }
                withFrameNanos { }
                // Keep Chromium out of the startup path until the user has opened X.
                val previouslyUsed = withContext(Dispatchers.IO) {
                    controller.repo.getMeta("x_used") == "1"
                }
                if (!previouslyUsed) {
                    snapshotFlow { actions.needsBrowser }.first { it }
                    withContext(Dispatchers.IO) { controller.repo.setMeta("x_used", "1") }
                    withFrameNanos { }
                    withFrameNanos { }
                }
                val bridge = createBridge(script)
                val signedIn = try {
                    bridge.restoreSession()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    bridge.destroy()
                    throw cancelled
                }
                controller.x.onXSessionDetected(signedIn)
                actions.attach(bridge)
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    bridge.onStart()
                }
            }
        }
    }

    private fun createBridge(script: String) =
        XWebViewBridge(
            context = this,
            observer = script,
            onHomeRawBatch = { raw -> controller.x.onXHomeRawBatch(raw) { n -> actions.bridge?.notifyNewHomePosts(n) } },
            onRouteRawBatch = { gen, raw -> controller.x.onXRouteRawBatch(gen, raw) },
            onAuthRequired = { controller.x.onXSessionDetected(false) },
            onAuthCleared = { controller.x.onXSessionDetected(true) },
            onHomePageLoading = { loading -> controller.x.onXHomePageLoading(loading) },
            onRoutePageLoading = controller.x::onXRoutePageLoading,
            onHomePumpState = { pumping, yielded, manual -> controller.x.onXHomePumpState(pumping, yielded, manual) },
            onExternalUrl = { url -> openExternalUrl(url) },
        )

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) session.active()
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        controller.sync()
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
        actions.bridge?.onStart()
    }

    override fun onStop() {
        actions.bridge?.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        actions.bridge?.destroy()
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

    private fun debugState(controller: ScrollController): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out["tab"] = controller.debugTab
        out["filter"] = controller.debugFilter
        val bridge = actions.bridge
        out["x_state"] = controller.x.xState.value.name.lowercase()
        out["xState"] = controller.x.xState.value.name
        out["routeActive"] = (bridge?.routeActive == true).toString()
        out["routeGen"] = (bridge?.routeGen ?: 0).toString()
        out["routeBatches"] = controller.x.routeBatches.toString()
        out["routePosts"] = controller.x.routePosts.toString()
        out["routeSize"] = bridge?.routeSize ?: "0x0"
        out["bsky_signed_in"] = (controller.feed.bskySession.value != null).toString()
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
        out["layer_mode"] = controller.layerMode.value.name.lowercase()
        controller.reader.layerAiCaps.value?.let { caps ->
            out["ai_local"] = caps.localGranted.toString()
            out["ai_cloud"] = caps.cloudGranted.toString()
        }
        return out
    }
}
