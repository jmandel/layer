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
