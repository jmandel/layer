package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.AuthorProfile
import dev.mandel.layer.scroll.model.BlueskySession
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.ProfileState
import dev.mandel.layer.scroll.model.ReadingPosition
import dev.mandel.layer.scroll.model.ThreadIndex
import dev.mandel.layer.scroll.model.ThreadState
import dev.mandel.layer.scroll.net.BlueskyClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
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
    private val threads: StateFlow<ThreadIndex>,
) {
    private var profileJob: Job? = null
    private var threadJob: Job? = null

    fun openThread(
        post: Post,
        openXRoute: ((String) -> Int)? = null,
        from: ReadingPosition? = null,
    ) {
        threadJob?.cancel()
        val current = _thread.value
        val seed = { threads.value.seed(post) }
        val next = if (from != null && current != null) current.drill(post, from, seed) else seed()
        _thread.value = next.copy(loading = when (post.network) {
            Network.BLUESKY -> _bskySession.value != null
            Network.X -> true
        })
        if (post.network == Network.X) bindX(post, openXRoute) else refreshOpenBlueskyThread(post)
    }

    private fun bindX(post: Post, openXRoute: ((String) -> Int)?) {
        val url = post.url.ifBlank { "https://x.com/i/status/${post.nativeId}" }
        x.bind(XStore.XRouteTarget.Thread(post.nativeId, url), openXRoute)
    }

    fun backThread(openXRoute: (String) -> Int, closeXRoute: () -> Unit) {
        val previous = _thread.value?.back() ?: return closeThread(closeXRoute)
        threadJob?.cancel()
        _thread.value = previous
        val post = previous.focus ?: return
        if (post.network == Network.X) bindX(post, openXRoute)
        else if (previous.loading) refreshOpenBlueskyThread(post)
    }

    fun refreshOpenBlueskyThread(target: Post) {
        if (target.network != Network.BLUESKY || _bskySession.value == null) return
        val focusKey = _thread.value?.focusKey ?: target.postKey
        threadJob?.cancel()
        threadJob = scope.launch {
            try {
                val parsed = bsky.getPostThread(target.nativeId)
                _thread.update { current ->
                    if (current?.focusKey != focusKey) current else current.copy(
                        parents = parsed.parents,
                        focus = parsed.focus,
                        missing = parsed.missing,
                        replies = parsed.replies,
                        loading = false,
                        error = null,
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _thread.update { current ->
                    if (current?.focusKey != focusKey) current
                    else current.copy(loading = false, error = "Couldn't load thread")
                }
            }
        }
    }

    fun closeThread(onCloseXRoute: (() -> Unit)? = null) {
        threadJob?.cancel()
        val wasX = _thread.value?.focus?.network == Network.X
        _thread.value = null
        if (wasX && _profile.value?.profile?.network != Network.X) {
            x.unbind()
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
                Network.X -> true
            },
            isSelf = author.network == Network.BLUESKY && !selfDid.isNullOrBlank() && author.id == selfDid,
        )
        if (author.network == Network.X) {
            x.bind(XStore.XRouteTarget.Profile(handle), openXRoute)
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
            x.unbind()
            val underlyingThread = _thread.value?.focus?.takeIf { it.network == Network.X }
            if (underlyingThread != null && openXRoute != null && underlyingThread.url.isNotBlank()) {
                bindX(underlyingThread, openXRoute)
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
