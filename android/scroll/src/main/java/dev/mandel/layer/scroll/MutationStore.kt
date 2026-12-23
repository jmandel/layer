package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.BlueskySession
import dev.mandel.layer.scroll.model.Counts
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.ProfileState
import dev.mandel.layer.scroll.model.ThreadState
import dev.mandel.layer.scroll.net.BlueskyClient
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class MutationStore(
    private val scope: CoroutineScope,
    private val repo: ScrollRepository,
    private val bsky: BlueskyClient,
    private val _bskySession: StateFlow<BlueskySession?>,
    private val _statusMessage: MutableStateFlow<String?>,
    private val _thread: MutableStateFlow<ThreadState?>,
    private val _profile: MutableStateFlow<ProfileState?>,
    private val refreshOpenBlueskyThread: (Post) -> Unit,
) {
    private val inFlightLikes = Collections.synchronizedSet(HashSet<String>())
    private val inFlightReposts = Collections.synchronizedSet(HashSet<String>())
    private val inFlightFollows = Collections.synchronizedSet(HashSet<String>())
    fun toggleFollow() {
        val cur = _profile.value ?: return
        if (cur.profile.network != Network.BLUESKY || cur.isSelf || _bskySession.value == null) return
        val did = cur.profile.id.takeIf { it.startsWith("did:") } ?: return
        if (!inFlightFollows.add(did)) return
        val wasFollowing = cur.profile.isFollowing
        val prevUri = cur.profile.followUri
        val key = cur.actorKey

        _profile.value = cur.copy(
            followBusy = true,
            profile = cur.profile.copy(
                followUri = if (wasFollowing) null else "pending",
                followersCount = (cur.profile.followersCount + if (wasFollowing) -1 else 1).coerceAtLeast(0),
            ),
        )
        scope.launch {
            try {
                if (wasFollowing) {
                    prevUri?.let { bsky.unfollow(it) }
                    val latest = _profile.value
                    if (latest?.actorKey == key) {
                        _profile.value = latest.copy(
                            followBusy = false,
                            profile = latest.profile.copy(followUri = null),
                        )
                    }
                    _statusMessage.value = "Unfollowed @${cur.profile.handle}"
                } else {
                    val uri = bsky.follow(did)
                    val latest = _profile.value
                    if (latest?.actorKey == key) {
                        _profile.value = latest.copy(
                            followBusy = false,
                            profile = latest.profile.copy(followUri = uri),
                        )
                    }
                    _statusMessage.value = "Following @${cur.profile.handle}"
                }
            } catch (e: Exception) {
                val latest = _profile.value
                if (latest?.actorKey == key) {
                    _profile.value = latest.copy(
                        followBusy = false,
                        profile = latest.profile.copy(
                            followUri = prevUri,
                            followersCount = (latest.profile.followersCount + if (wasFollowing) 1 else -1).coerceAtLeast(0),
                        ),
                    )
                }
                _statusMessage.value = "Follow update failed"
            } finally {
                inFlightFollows.remove(did)
            }
        }
    }

    fun toggleLike(post: Post) {
        if (post.network != Network.BLUESKY || _bskySession.value == null) return
        val viewer = post.viewer ?: return
        if (!inFlightLikes.add(post.postKey)) return
        val wasLiked = viewer.isLiked
        val prevLikeUri = viewer.likeUri

        val patched = patchPostInMemory(post) { cur ->
            val v = cur.viewer ?: viewer
            val c = cur.counts ?: Counts()
            cur.copy(
                viewer = v.copy(likeUri = if (wasLiked) null else "pending"),
                counts = c.copy(likes = (c.likes + if (wasLiked) -1 else 1).coerceAtLeast(0)),
            )
        }
        scope.launch {
            try {
                patched?.let { repo.persistPost(it) }
                if (wasLiked) {
                    prevLikeUri?.let { bsky.unlike(it) }
                    val settled = patchPostInMemory(post) { cur ->
                        cur.copy(viewer = (cur.viewer ?: viewer).copy(likeUri = null))
                    }
                    settled?.let { repo.persistPost(it) }
                } else {
                    val uri = bsky.like(post)
                    val settled = patchPostInMemory(post) { cur ->
                        cur.copy(viewer = (cur.viewer ?: viewer).copy(likeUri = uri))
                    }
                    settled?.let { repo.persistPost(it) }
                }
            } catch (e: Exception) {
                val reverted = patchPostInMemory(post) { cur ->
                    val v = cur.viewer ?: viewer
                    val c = cur.counts ?: Counts()
                    cur.copy(
                        viewer = v.copy(likeUri = prevLikeUri),
                        counts = c.copy(likes = (c.likes + if (wasLiked) 1 else -1).coerceAtLeast(0)),
                    )
                }
                reverted?.let { repo.persistPost(it) }
                _statusMessage.value = "Like failed"
            } finally {
                inFlightLikes.remove(post.postKey)
            }
        }
    }

    fun toggleRepost(post: Post) {
        if (post.network != Network.BLUESKY || _bskySession.value == null) return
        val viewer = post.viewer ?: return
        if (!inFlightReposts.add(post.postKey)) return
        val wasReposted = viewer.isReposted
        val prevRepostUri = viewer.repostUri

        val patched = patchPostInMemory(post) { cur ->
            val v = cur.viewer ?: viewer
            val c = cur.counts ?: Counts()
            cur.copy(
                viewer = v.copy(repostUri = if (wasReposted) null else "pending"),
                counts = c.copy(reposts = (c.reposts + if (wasReposted) -1 else 1).coerceAtLeast(0)),
            )
        }
        scope.launch {
            try {
                patched?.let { repo.persistPost(it) }
                if (wasReposted) {
                    prevRepostUri?.let { bsky.unrepost(it) }
                    val settled = patchPostInMemory(post) { cur ->
                        cur.copy(viewer = (cur.viewer ?: viewer).copy(repostUri = null))
                    }
                    settled?.let { repo.persistPost(it) }
                } else {
                    val uri = bsky.repost(post)
                    val settled = patchPostInMemory(post) { cur ->
                        cur.copy(viewer = (cur.viewer ?: viewer).copy(repostUri = uri))
                    }
                    settled?.let { repo.persistPost(it) }
                }
            } catch (e: Exception) {
                val reverted = patchPostInMemory(post) { cur ->
                    val v = cur.viewer ?: viewer
                    val c = cur.counts ?: Counts()
                    cur.copy(
                        viewer = v.copy(repostUri = prevRepostUri),
                        counts = c.copy(reposts = (c.reposts + if (wasReposted) 1 else -1).coerceAtLeast(0)),
                    )
                }
                reverted?.let { repo.persistPost(it) }
                _statusMessage.value = "Repost failed"
            } finally {
                inFlightReposts.remove(post.postKey)
            }
        }
    }

    fun sendReply(parent: Post, text: String, onDone: (Result<Unit>) -> Unit) {
        if (parent.network != Network.BLUESKY || text.isBlank()) return
        scope.launch {
            val res = runCatching {
                bsky.reply(parent, text)
                val patched = patchPostInMemory(parent) { cur ->
                    val c = cur.counts ?: Counts()
                    cur.copy(counts = c.copy(replies = c.replies + 1))
                }
                patched?.let { repo.persistPost(it) }
                val openFocus = _thread.value?.focus
                if (openFocus != null && openFocus.network == Network.BLUESKY) {
                    refreshOpenBlueskyThread(openFocus)
                }
            }
            if (res.isSuccess) _statusMessage.value = "Reply sent"
            withContext(Dispatchers.Main) { onDone(res) }
        }
    }

    private fun patchPostInMemory(seed: Post, transform: (Post) -> Post): Post? {
        val postKey = seed.postKey
        val updated = repo.transformPostInMemory(postKey, transform) ?: transform(seed)
        val curThread = _thread.value
        if (curThread != null) {
            _thread.value = curThread.copy(
                parents = curThread.parents.map { if (it.postKey == postKey) updated else it },
                focus = curThread.focus?.let { if (it.postKey == postKey) updated else it },
                replies = curThread.replies.map { if (it.postKey == postKey) updated else it },
            )
        }
        val curProfile = _profile.value
        if (curProfile != null && curProfile.posts.any { it.postKey == postKey }) {
            _profile.value = curProfile.copy(
                posts = curProfile.posts.map { if (it.postKey == postKey) updated else it },
            )
        }
        return updated
    }
}
