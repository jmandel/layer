package dev.mandel.layer.scroll.model

/** Only exact, network-local edges count. No joining posts by time, shared root or handle.
 * For a fork, the first direct self-reply continues the run. Other branches keep their own rows.
 */
class ThreadIndex(val source: List<Post>) {
    private val byId = source.associateBy { it.network to it.nativeId }
    private val children = source.filter { it.parentId != null }.groupBy { it.network to it.parentId }
    private val anchors = mutableMapOf<String, String>()
    private val counts = mutableMapOf<String, Int>()
    val posts: List<Post>

    init {
        val edges = mutableMapOf<String, Post>()
        for ((key, replies) in children) {
            val parent = byId[key] ?: continue
            if (parent.repostedBy != null) continue
            val next = replies.filter { it.repostedBy == null && parent.author.sameAs(it.author) }
                .minByOrNull { it.createdAtMs } ?: continue
            edges[parent.postKey] = next
        }
        // Nodes in a malformed cycle have no starting point, so remain visible.
        val incoming = edges.values.mapTo(hashSetOf()) { it.postKey }
        for (root in source) {
            if (root.postKey in incoming) continue
            var current = root
            var count = 1
            while (true) {
                current = edges[current.postKey] ?: break
                anchors[current.postKey] = root.postKey
                count++
            }
            if (count > 1) counts[root.postKey] = count
        }
        posts = source.filterNot { it.postKey in anchors }
    }

    fun anchor(key: String) = anchors[key] ?: key
    fun count(key: String) = counts[key] ?: 1

    fun seed(focus: Post): ThreadState {
        val seen = mutableSetOf(focus.postKey)
        val parents = generateSequence(focus) { post ->
            post.parentId?.let { byId[post.network to it] }?.takeIf { seen.add(it.postKey) }
        }.drop(1).map(::ThreadNode).toList().asReversed()
        fun replies(post: Post, depth: Int): List<ThreadNode> {
            if (depth == 0) return emptyList()
            return children[post.network to post.nativeId].orEmpty().mapNotNull { child ->
                if (!seen.add(child.postKey)) return@mapNotNull null
                val nested = replies(child, depth - 1)
                ThreadNode(child.postKey, child, nested, truncated =
                    (child.counts?.replies ?: 0) > nested.size ||
                        (depth == 1 && children.containsKey(child.network to child.nativeId)))
            }
        }
        return ThreadState(focus.postKey, parents, focus, replies(focus, 64))
    }
}

/** Route-scoped X observations can arrive in overlapping pages, or without the focal article.
 * Retain known IDs when a later DOM snapshot has less information. Never infer a self-thread
 * from adjacent timeline posts or from an unrelated late reply on a status page.
 */
fun ThreadState.mergeX(batch: List<Post>): ThreadState {
    val target = focus ?: return this
    val pivot = batch.indexOfFirst { it.postKey == focusKey }
    val updated = batch.getOrNull(pivot) ?: target
    val ancestors = parents.associateBy { it.postKey }.toMutableMap()
    val posts = linkedMapOf<String, Post>()
    fun collect(node: ThreadNode) {
        node.post?.let { posts[it.postKey] = it }
        node.children.forEach(::collect)
    }
    replies.forEach(::collect)
    if (pivot > 0) {
        for (post in batch.take(pivot)) {
            ancestors[post.postKey] = ThreadNode(post)
            posts.remove(post.postKey)
        }
    }
    var lastObserved: Post? = null
    var preceding: Post? = if (pivot >= 0) updated else null
    for (post in batch.drop(pivot + 1)) {
        if (post.postKey == focusKey || post.postKey in ancestors) continue
        val old = posts[post.postKey]
        val before = preceding
        val inferred = before?.takeIf {
            post.author.sameAs(it.author) && post.repostedBy == null &&
                (post.replyToHandle == null || post.replyToHandle.equals(it.author.handle, true)) &&
                (post.rootId == null || post.rootId == (updated.rootId ?: updated.nativeId))
        }
        val adjacent = lastObserved?.takeIf {
            !it.author.sameAs(updated.author) && post.replyToHandle.equals(it.author.handle, true)
        }
        val parent = post.parentId ?: old?.parentId ?: inferred?.nativeId ?: adjacent?.nativeId
        val merged = post.copy(parentId = parent, rootId = post.rootId ?: old?.rootId)
        posts[post.postKey] = merged
        lastObserved = merged
        preceding = merged.takeIf { inferred != null && parent == before.nativeId }
    }
    val byParent = posts.values.groupBy { it.parentId }
    val ids = posts.values.mapTo(hashSetOf()) { it.nativeId }
    val seen = mutableSetOf<String>()
    fun build(post: Post, depth: Int): ThreadNode? {
        if (!seen.add(post.postKey)) return null
        val children = if (depth >= 64) emptyList() else
            byParent[post.nativeId].orEmpty().mapNotNull { build(it, depth + 1) }
        return ThreadNode(post.postKey, post, children,
            truncated = (post.counts?.replies ?: 0) > children.size,
            linked = post.parentId == updated.nativeId || post.parentId in ids)
    }
    val roots = posts.values.filter { it.parentId !in ids }.mapNotNull { build(it, 0) }
    return copy(parents = ancestors.values.toList(), focus = updated, replies = roots, loading = false)
}
