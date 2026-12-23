package dev.mandel.layer.scroll.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.mandel.layer.scroll.ScrollController
import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.QuotePost
import dev.mandel.layer.scroll.model.ReadingPosition
import dev.mandel.layer.scroll.model.resolve
import dev.mandel.layer.scroll.net.XWebViewBridge

/** Activity-bound UI actions. Stores have no Activity or WebView references. */
@Stable
internal class PostActions(
    private val controller: ScrollController,
    val onOpenUrl: (String) -> Unit,
    val onShare: (Post) -> Unit,
) {
    var bridge by mutableStateOf<XWebViewBridge?>(null)
        private set
    private var deferred: ((XWebViewBridge) -> Unit)? = null
    var viewer by mutableStateOf<MediaViewerTarget?>(null)
    var reply by mutableStateOf<Post?>(null)
    var accounts by mutableStateOf(false)

    var needsBrowser by mutableStateOf(false)
        private set

    fun attach(value: XWebViewBridge) {
        bridge = value
        controller.x.attachRoute(value::openRoute)
        deferred?.invoke(value)
        deferred = null
    }

    private fun withBridge(action: (XWebViewBridge) -> Unit) {
        needsBrowser = true
        bridge?.let(action) ?: run { deferred = action }
    }

    fun openX(signIn: Boolean = false) {
        accounts = false
        controller.x.showXOverlay(if (signIn) "Sign in to X" else "X")
        withBridge {
            if (signIn) it.openSignIn()
            else if (it.homeWebView.url.isNullOrBlank() || it.homeWebView.url == "about:blank") it.refreshHome(explicit = true)
        }
    }

    fun closeX() {
        if (bridge == null) deferred = null
        if (controller.x.xOverlayRoute.value) {
            if (controller.x.activeXRouteTarget == null) bridge?.closeRoute()
            else if (bridge?.atRouteTarget == false) retryRoute()
        }
        controller.x.hideXOverlay()
    }

    fun showRoute(handle: String, url: String) {
        controller.x.showXOverlay("@" + handle.removePrefix("@"), useRoute = true)
        withBridge { it.openOverlayUrl(url) }
    }

    private fun route(url: String): Int {
        bridge?.let { return it.openRoute(url) }
        needsBrowser = true
        return -1
    }

    fun retryRoute() = controller.x.attachRoute(::route)

    fun onOpenInX(post: Post) = showRoute(post.author.handle, post.url)
    fun onOpenAuthor(author: Author) = controller.detail.openProfile(author, ::route)
    fun onOpenMention(network: Network, handle: String) = controller.detail.openActorMention(network, handle, ::route)
    fun onToggleSaved(post: Post) = controller.toggleSaved(post)
    fun onToggleLike(post: Post) {
        if (controller.feed.bskySession.value == null) accounts = true else controller.mutations.toggleLike(post)
    }
    fun onToggleRepost(post: Post) {
        if (controller.feed.bskySession.value == null) accounts = true else controller.mutations.toggleRepost(post)
    }

    fun onOpenQuote(quote: QuotePost, open: (Post) -> Unit) {
        val target = quote.resolve(controller.posts.value)
        if (target != null) open(target)
        else if (quote.url.isNotBlank()) onOpenUrl(quote.url)
    }

    fun onOpenPost(post: Post) {
        if (controller.profile.value != null) controller.detail.closeProfile { bridge?.closeRoute() }
        if (post.network != Network.X && controller.thread.value?.focus?.network == Network.X) {
            controller.detail.closeThread { bridge?.closeRoute() }
        }
        controller.detail.openThread(post, ::route)
    }

    fun drill(post: Post, from: ReadingPosition) = controller.detail.openThread(post, ::route, from)

    fun backDetail() {
        deferred = null
        if (controller.profile.value != null) controller.detail.closeProfile(::route) { bridge?.closeRoute() }
        else controller.detail.backThread(::route) { bridge?.closeRoute() }
    }

    fun onOpenMedia(post: Post, index: Int, reader: Boolean) {
        if (!reader && post.media.getOrNull(index)?.isVideo == true) {
            if (post.network == Network.X) onOpenInX(post) else onOpenUrl(post.url)
        } else {
            viewer = MediaViewerTarget(post, index, reader)
        }
    }

    fun onReply(post: Post) {
        if (controller.feed.bskySession.value == null) accounts = true else reply = post
    }
}
