package dev.mandel.layer.scroll.model

enum class MissingPost(val label: String) {
    BLOCKED("Blocked post"),
    NOT_FOUND("Post deleted or unavailable"),
    UNKNOWN("Post unavailable"),
}

/** A placeholder keeps its place in the conversation, including any accessible children. */
data class ThreadNode(
    val postKey: String,
    val post: Post?,
    val children: List<ThreadNode> = emptyList(),
    val missing: MissingPost? = null,
    val truncated: Boolean = false,
    val linked: Boolean = true,
) {
    constructor(post: Post) : this(post.postKey, post)

    val descendants: Int = children.sumOf { 1 + it.descendants }

    fun patch(updated: Post): ThreadNode = copy(
        post = if (postKey == updated.postKey && post != null) updated else post,
        children = children.map { it.patch(updated) },
    )
}

data class ReadingPosition(
    val firstKey: String? = null,
    val offset: Int = 0,
    val article: Boolean = false,
    val collapsed: Set<String> = emptySet(),
)

/** Back restores the actual tree and reading position, even offline. No UI objects or routes. */
class ThreadFrame(val state: ThreadState, val position: ReadingPosition)

data class ThreadState(
    val focusKey: String,
    val parents: List<ThreadNode> = emptyList(),
    val focus: Post? = null,
    val replies: List<ThreadNode> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val missing: MissingPost? = null,
    val previous: ThreadFrame? = null,
    val restore: ReadingPosition = ReadingPosition(),
) {
    fun back(): ThreadState? = previous?.let { it.state.copy(restore = it.position) }

    fun patch(updated: Post): ThreadState = copy(
        focus = if (focusKey == updated.postKey && focus != null) updated else focus,
        parents = parents.map { it.patch(updated) },
        replies = replies.map { it.patch(updated) },
        previous = previous?.let { ThreadFrame(it.state.patch(updated), it.position) },
    )

    /** Seed from the selected subtree, retaining even uncacheable blocked ancestors. */
    fun drill(post: Post, position: ReadingPosition, fallback: () -> ThreadState): ThreadState {
        val path = parents.toMutableList()
        path.add(ThreadNode(focusKey, focus, missing = missing))
        fun find(nodes: List<ThreadNode>): ThreadState? {
            for (node in nodes) {
                if (node.postKey == post.postKey) {
                    return ThreadState(post.postKey, path.toList(), post, node.children)
                }
                path.add(node.copy(children = emptyList()))
                val found = find(node.children)
                if (found != null) return found
                path.removeAt(path.lastIndex)
            }
            return null
        }
        // Going up to a live ancestor should work even if that post isn't in the feed cache.
        val ancestor = parents.indexOfFirst { it.postKey == post.postKey }
        val next = if (ancestor >= 0) {
            val cached = fallback()
            var child = ThreadNode(focusKey, focus, replies, missing)
            for (parent in parents.drop(ancestor + 1).asReversed()) {
                child = parent.copy(children = listOf(child))
            }
            ThreadState(post.postKey, parents.take(ancestor), post,
                listOf(child) + cached.replies.filterNot { it.postKey == child.postKey })
        } else find(replies) ?: fallback()
        return next.copy(previous = ThreadFrame(this, position))
    }
}

internal fun Author.sameAs(other: Author?): Boolean =
    other != null && network == other.network && id.isNotBlank() && id == other.id

data class BranchRow(
    val node: ThreadNode,
    val depth: Int,
    val author: Boolean,
    val collapsed: Boolean,
    val more: Boolean,
)

data class ThreadReading(
    val stream: List<ThreadNode>,
    val focusIndex: Int,
    val selfStart: Int,
    val branches: List<BranchRow>,
) {
    val articleAvailable: Boolean get() = stream.size - selfStart >= 3

    // LazyColumn keys survive hydration. This also restores exact positions when recreating a pane.
    fun anchorIndex(key: String?): Int {
        if (key == null) return focusIndex
        val index = stream.indexOfFirst { it.postKey == key }
        if (index >= 0) return index
        if (key == REPLIES_KEY && branches.isNotEmpty()) return stream.size
        val reply = branches.indexOfFirst { it.node.postKey == key }
        return if (reply >= 0) stream.size + 1 + reply else focusIndex
    }
}

const val REPLIES_KEY = "discussion"
private const val MAX_INDENT = 3

fun Set<String>.toggleBranch(key: String): Set<String> = if (key in this) this - key else this + key

/** Only an unbroken sequence of direct self-replies can join the reading stream.
 * A later answer to another reader remains under that reader. */
fun ThreadState.reading(collapsed: Set<String> = emptySet()): ThreadReading {
    val stream = parents.toMutableList()
    stream.add(ThreadNode(focusKey, focus, missing = missing))
    val writer = focus?.author
    val op = if (parents.isEmpty()) writer else parents.first().post?.author
    var start = parents.size
    while (start > 0 && writer?.sameAs(parents[start - 1].post?.author) == true) start--
    val discussion = mutableListOf<ThreadNode>()
    var children = replies
    while (children.isNotEmpty()) {
        val next = children.filter { it.linked && writer?.sameAs(it.post?.author) == true }
            .minByOrNull { it.post!!.createdAtMs }
        discussion.addAll(children.filterNot { it === next })
        if (next == null) break
        stream.add(next)
        children = next.children
    }

    // Stable sibling ranking. Bubble an author's answer up with its question, never out of it.
    val ranks = mutableMapOf<String, Int>()
    fun rank(node: ThreadNode): Int {
        val author = node.post?.author
        val own = when {
            op?.sameAs(author) == true -> 0
            author?.following == true -> 1
            else -> 2
        }
        val best = minOf(own, node.children.minOfOrNull(::rank) ?: own)
        ranks[node.postKey] = best
        return best
    }
    discussion.forEach(::rank)
    val rows = mutableListOf<BranchRow>()
    fun visit(nodes: List<ThreadNode>, depth: Int) {
        for (node in nodes.sortedBy { ranks[it.postKey] }) {
            val folded = node.postKey in collapsed && node.children.isNotEmpty()
            // A stub cannot be refocused. Keep traversing through it at the capped indent.
            val stop = depth >= MAX_INDENT && node.children.isNotEmpty() && node.post != null
            rows.add(BranchRow(node, depth, op?.sameAs(node.post?.author) == true, folded,
                !folded && (stop || node.truncated)))
            if (!folded && !stop) visit(node.children, (depth + 1).coerceAtMost(MAX_INDENT))
        }
    }
    visit(discussion, 0)
    return ThreadReading(stream, parents.size, start, rows)
}
