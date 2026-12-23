package dev.mandel.layer.scroll

import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.AuthorProfile
import dev.mandel.layer.scroll.model.BlueskySession
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.ProfileState
import dev.mandel.layer.scroll.model.ThreadState
import dev.mandel.layer.scroll.model.XBridgeState
import dev.mandel.layer.scroll.net.BlueskyClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal class DetailStore(
    private val scope: CoroutineScope,
    private val repo: ScrollRepository,
    private val bsky: BlueskyClient,
    private val _bskySession: StateFlow<BlueskySession?>,
    private val _statusMessage: MutableStateFlow<String?>,
    private val _thread: MutableStateFlow<ThreadState?>,
    private val _profile: MutableStateFlow<ProfileState?>,
    private val x: XStore,
) {
    private var profileJob: Job? = null
    private var threadJob: Job? = null

    fun openThread(post: Post, openXRoute: ((String) -> Int)? = null) {
        threadJob?.cancel()
        // Show locally available replies immediately, including when a session is offline.
        val nearby = repo.posts.value
        val direct = nearby.filter { it.network == post.network && it.parentId == post.nativeId }
        val parent = post.parentId?.let { id -> nearby.find { it.network == post.network && it.nativeId == id } }
        _thread.value = ThreadState(
            focusKey = post.postKey,
            focus = post,
            parents = listOfNotNull(parent),
            replies = direct,
            loading = when (post.network) {
                Network.BLUESKY -> _bskySession.value != null
                Network.X -> x.xState.value != XBridgeState.SIGNED_OUT
            },
        )
        if (post.network == Network.X) {
            x.activeXRouteTarget = XStore.XRouteTarget.Thread(statusId = post.nativeId, url = post.url)
            if (openXRoute != null && post.url.isNotBlank()) {
                x.activeXRouteGen = openXRoute(post.url)
            } else {
                x.activeXRouteGen++
            }
            return
        }
        refreshOpenBlueskyThread(post)
    }

    fun refreshOpenBlueskyThread(target: Post) {
        if (target.network != Network.BLUESKY || _bskySession.value == null) return
        val focusKey = _thread.value?.focusKey ?: target.postKey
        threadJob?.cancel()
        threadJob = scope.launch {
            try {
                val parsed = bsky.getPostThread(target.nativeId)
                if (_thread.value?.focusKey == focusKey) {
                    _thread.value = ThreadState(
                        focusKey = focusKey,
                        parents = parsed.parents,
                        focus = parsed.focus ?: _thread.value?.focus ?: target,
                        replies = parsed.replies,
                        loading = false,
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (_thread.value?.focusKey == focusKey) {
                    _thread.value = _thread.value?.copy(loading = false, error = "Couldn't load thread")
                }
            }
        }
    }

    fun closeThread(onCloseXRoute: (() -> Unit)? = null) {
        threadJob?.cancel()
        val wasX = _thread.value?.focus?.network == Network.X
        _thread.value = null
        if (wasX && _profile.value?.profile?.network != Network.X) {
            x.activeXRouteGen++
            x.activeXRouteTarget = null
            onCloseXRoute?.invoke()
        }
    }

    fun openProfile(author: Author, openXRoute: ((String) -> Int)? = null) {
        val handle = author.handle.trim().removePrefix("@")
        val actor = author.id.ifBlank { handle }.trim().removePrefix("@")
        if (actor.isBlank()) return
        val key = "${author.network.wire}:$actor"
        val cachedPosts = repo.posts.value.filter {
            it.network == author.network &&
                (it.author.id.equals(author.id, ignoreCase = true) ||
                    it.author.handle.equals(handle, ignoreCase = true))
        }
        val selfDid = _bskySession.value?.did
        val seed = AuthorProfile(
            network = author.network,
            id = author.id.ifBlank { handle.lowercase() },
            handle = handle,
            name = author.name.ifBlank { handle },
            avatarUrl = author.avatarUrl,
        )
        _profile.value = ProfileState(
            actorKey = key,
            profile = seed,
            posts = cachedPosts,
            loading = when (author.network) {
                Network.BLUESKY -> _bskySession.value != null
                Network.X -> x.xState.value != XBridgeState.SIGNED_OUT
            },
            isSelf = author.network == Network.BLUESKY && !selfDid.isNullOrBlank() && author.id == selfDid,
        )
        if (author.network == Network.X) {
            x.activeXRouteTarget = XStore.XRouteTarget.Profile(handle = handle)
            if (openXRoute != null && handle.isNotBlank()) {
                x.activeXRouteGen = openXRoute("https://x.com/$handle")
            } else {
                x.activeXRouteGen++
            }
            return
        }
        if (_bskySession.value == null) return
        profileJob?.cancel()
        profileJob = scope.launch {
            try {
                val prof = bsky.getProfile(actor)
                val feed = runCatching { bsky.getAuthorFeed(prof.id.ifBlank { actor }, cursor = null, limit = 30) }.getOrNull()
                if (_profile.value?.actorKey == key) {
                    _profile.value = ProfileState(
                        actorKey = key,
                        profile = prof,
                        posts = feed?.posts ?: cachedPosts,
                        cursor = feed?.cursor,
                        loading = false,
                        isSelf = prof.id == _bskySession.value?.did,
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (_profile.value?.actorKey == key) {
                    _profile.value = _profile.value?.copy(loading = false, error = "Couldn't load profile")
                }
            }
        }
    }

    fun openActorMention(network: Network, actorOrHandle: String, openXRoute: ((String) -> Int)? = null) {
        val clean = actorOrHandle.trim()
            .removePrefix("https://x.com/")
            .removePrefix("https://twitter.com/")
            .substringBefore('/')
            .substringBefore('?')
            .removePrefix("@")
        if (clean.isBlank()) return
        openProfile(
            Author(
                network = network,
                id = if (clean.startsWith("did:")) clean else clean.lowercase(),
                handle = if (clean.startsWith("did:")) "" else clean,
                name = clean,
            ),
            openXRoute = openXRoute,
        )
    }

    fun closeProfile(
        openXRoute: ((String) -> Int)? = null,
        onCloseXRoute: (() -> Unit)? = null,
    ) {
        profileJob?.cancel()
        val wasX = _profile.value?.profile?.network == Network.X
        _profile.value = null
        if (wasX) {
            // R4: Always invalidate the previous X profile route generation & target on close.
            x.activeXRouteGen++
            x.activeXRouteTarget = null
            val underlyingThread = _thread.value?.focus?.takeIf { it.network == Network.X }
            if (underlyingThread != null && openXRoute != null && underlyingThread.url.isNotBlank()) {
                x.activeXRouteTarget = XStore.XRouteTarget.Thread(
                    statusId = underlyingThread.nativeId,
                    url = underlyingThread.url,
                )
                x.activeXRouteGen = openXRoute(underlyingThread.url)
            } else {
                onCloseXRoute?.invoke()
            }
        }
    }

    fun loadMoreProfilePosts(onScrollXRoute: (() -> Unit)? = null) {
        val cur = _profile.value ?: return
        if (cur.profile.network == Network.X) {
            onScrollXRoute?.invoke()
            return
        }
        val cursor = cur.cursor ?: return
        if (cur.loadingMore || _bskySession.value == null) return
        val key = cur.actorKey
        _profile.value = cur.copy(loadingMore = true)
        scope.launch {
            try {
                val actor = cur.profile.id.ifBlank { cur.profile.handle }
                val page = bsky.getAuthorFeed(actor, cursor = cursor, limit = 30)
                val latest = _profile.value
                if (latest?.actorKey == key) {
                    val seen = latest.posts.mapTo(HashSet()) { it.postKey }
                    val merged = latest.posts + page.posts.filter { seen.add(it.postKey) }
                    _profile.value = latest.copy(posts = merged, cursor = page.cursor, loadingMore = false)
                }
            } catch (e: Exception) {
                val latest = _profile.value
                if (latest?.actorKey == key) {
                    _profile.value = latest.copy(loadingMore = false)
                }
                _statusMessage.value = "Couldn't load older posts"
            }
        }
    }

}
