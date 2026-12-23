package dev.mandel.layer.scroll.model

/** DOM excerpts have no conversation IDs or follow relationship. Keep richer observations
 * across batches, including on the focus and the ancestors, and across home cache refreshes. */
internal fun Post.withXContext(old: Post?): Post {
    if (old == null || network != Network.X) return this
    val excerpt = rootId == null && parentId == null
    val keepBody = excerpt && old.text.length > text.length
    return copy(
        parentId = parentId ?: old.parentId,
        rootId = rootId ?: old.rootId,
        replyToHandle = replyToHandle ?: old.replyToHandle,
        author = if (excerpt && old.author.following) author.copy(following = true) else author,
        text = if (keepBody) old.text else text,
        spans = if (keepBody) old.spans else spans,
        quote = if (excerpt && old.quote?.xStatusId != null) old.quote else quote ?: old.quote,
        card = card ?: old.card,
        media = media.ifEmpty { old.media },
    )
}

/** The caller has already verified this status route. DOM and TweetDetail can arrive in
 * either order. Rebuild edges from all known IDs so a late parent can adopt its children. */
fun ThreadState.mergeX(batch: List<Post>): ThreadState {
    val original = focus ?: return this
    val target = batch.firstOrNull { it.postKey == focusKey }?.withXContext(original) ?: original
    val ancestors = linkedMapOf<String, Post>()
    parents.mapNotNull { it.post }.forEach { ancestors[it.nativeId] = it }
    val posts = linkedMapOf<String, Post>()
    fun collect(node: ThreadNode) {
        node.post?.let { posts[it.nativeId] = it }
        node.children.forEach(::collect)
    }
    replies.forEach(::collect)

    val pivot = batch.indexOfFirst { it.postKey == focusKey }
    // Module order is not ancestry. Only use position for DOM-only articles with no IDs.
    val incomingById = batch.associateBy { it.nativeId }
    val parentIds = mutableSetOf<String>()
    var cursor = target.parentId
    while (cursor != null && cursor != target.nativeId && parentIds.add(cursor)) {
        cursor = incomingById[cursor]?.parentId ?: posts[cursor]?.parentId ?: ancestors[cursor]?.parentId
    }
    // Only extend the DOM-only prefix while the whole observed run is still consecutive.
    // Once a commenter intervenes, a later author response needs an explicit link.
    var previous: Post? = null
    var tail: Post? = target
    if (pivot < 0) {
        for (known in posts.values) {
            if (known.parentId != tail?.nativeId || !known.author.sameAs(target.author)) {
                tail = null
                break
            }
            tail = known
        }
    }
    for ((i, incoming) in batch.withIndex()) {
        if (incoming.postKey == focusKey) continue
        val id = incoming.nativeId
        val old = posts[id] ?: ancestors[id]
        val post = incoming.withXContext(old)
        if (post.rootId != null && target.rootId != null && post.rootId != target.rootId) continue
        val positional = post.parentId == null && post.rootId == null &&
            (i < pivot && id !in posts || pivot < 0 && id in ancestors)
        if (id in parentIds || positional) {
            ancestors[id] = post
            posts.remove(id)
            continue
        }
        ancestors.remove(id)
        val preceding = tail?.takeIf {
            i >= pivot && it.nativeId != id && post.author.sameAs(target.author) && post.repostedBy == null &&
                (post.replyToHandle == null || post.replyToHandle.equals(it.author.handle, true)) &&
                (post.rootId == null || post.rootId == (target.rootId ?: target.nativeId))
        }
        val adjacent = previous?.takeIf {
            !it.author.sameAs(target.author) && post.replyToHandle.equals(it.author.handle, true)
        }
        val linked = post.copy(parentId = post.parentId ?: preceding?.nativeId ?: adjacent?.nativeId)
        posts[id] = linked
        previous = linked
        if (i >= pivot && (old == null || pivot >= 0)) {
            tail = linked.takeIf { preceding != null && it.parentId == preceding.nativeId }
        }
    }

    // An incremental module may supply the ancestors without repeating the focus.
    val path = mutableListOf<Post>()
    val visited = mutableSetOf(target.nativeId)
    var parent = target.parentId
    while (parent != null && visited.add(parent)) {
        val post = posts.remove(parent) ?: ancestors.remove(parent) ?: break
        path.add(post)
        parent = post.parentId
    }
    val ordered = ancestors.values.toList() + path.asReversed()
    val byParent = posts.values.groupBy { it.parentId }
    val seen = mutableSetOf<String>()
    fun build(post: Post, depth: Int): ThreadNode? {
        if (!seen.add(post.postKey)) return null
        val children = if (depth >= 64) emptyList() else
            byParent[post.nativeId].orEmpty().mapNotNull { build(it, depth + 1) }
        return ThreadNode(post.postKey, post, children,
            truncated = (post.counts?.replies ?: 0) > children.size,
            linked = post.parentId == target.nativeId || post.parentId in posts)
    }
    val roots = posts.values.filter { it.parentId !in posts }.mapNotNull { build(it, 0) }
    return copy(parents = ordered.map(::ThreadNode), focus = target, replies = roots,
        loading = loading && ordered.isEmpty() && roots.isEmpty())
}
