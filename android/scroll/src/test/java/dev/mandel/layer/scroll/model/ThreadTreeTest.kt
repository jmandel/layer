package dev.mandel.layer.scroll.model

import dev.mandel.layer.scroll.net.BlueskyParser
import dev.mandel.layer.scroll.net.XDomParser
import org.junit.Assert.*
import org.junit.Test

class ThreadTreeTest {
    private val op = Author(Network.BLUESKY, "op", "op", "Writer")
    private val reader = op.copy(id = "reader", handle = "reader")
    private val friend = op.copy(id = "friend", handle = "friend", following = true)

    private fun post(id: Int, parent: Int? = null, author: Author = op) = Post(
        postKey = "${author.network.wire}:$id", network = author.network, nativeId = "$id",
        author = author, text = "Post $id", url = "", parentId = parent?.toString(),
        createdAtMs = id.toLong(), sortAtMs = id.toLong(),
    )

    private fun List<ThreadNode>.ids() = map { it.post?.nativeId }
    private fun ThreadReading.discussion() = branches.map { it.node }.ids()

    @Test fun nestedBlueskyStubsRetainChildrenAndFollowingMetadata() {
        val parsed = BlueskyParser.parseThread("""
            {"thread":{
              "parent":{"blocked":true,"uri":"p"},
              "post":{"uri":"a","author":{"did":"alice"}},
              "replies":[{"post":{"uri":"b","author":{"did":"bob"}},
                "replies":[{"uri":"gone","notFound":true,
                  "replies":[{"post":{"uri":"c","replyCount":3,
                    "author":{"did":"cam","viewer":{"following":"at://me/follow/3"}}}}]}]},
                {"uri":"d","${'$'}type":"app.bsky.feed.defs#blockedPost"}]
            }}
        """)
        assertEquals(MissingPost.BLOCKED, parsed.parents.single().missing)
        assertEquals(MissingPost.BLOCKED, parsed.replies.last().missing)
        val missing = parsed.replies.first().children.single()
        assertEquals(MissingPost.NOT_FOUND, missing.missing)
        val leaf = missing.children.single()
        assertTrue(leaf.truncated)
        assertTrue(leaf.post!!.author.following)
        assertTrue(PostCodec.decode(PostCodec.encode(leaf.post))!!.author.following)
        val rows = ThreadState("bsky:a", focus = parsed.focus, replies = parsed.replies).reading().branches
        assertEquals(listOf(0, 1, 2, 0), rows.map { it.depth })
        assertTrue(rows[2].more)
    }

    @Test fun missingFocusIsExplicitAndDoesNotReuseCachedBody() {
        val parsed = BlueskyParser.parseThread("""{"thread":{"uri":"missing","notFound":true}}""")
        assertNull(parsed.focus)
        assertEquals(MissingPost.NOT_FOUND, parsed.missing)
    }

    @Test fun selfRunSpansFocusWithoutSwallowingCommentersOrAuthorAnswers() {
        val posts = listOf(post(1), post(2, 1), post(3, 2), post(4, 3), post(5, 3, reader),
            post(6, 5), post(7, 4, friend), post(8, 4))
        val view = ThreadIndex(posts).seed(posts[2]).reading()
        assertEquals(listOf("1", "2", "3", "4", "8"), view.stream.ids())
        assertEquals(2, view.focusIndex)
        assertTrue(view.articleAvailable)
        assertEquals(listOf("5", "6", "7"), view.discussion())
        assertTrue(view.branches[1].author)
    }

    @Test fun aDifferentWriterOrMissingAncestorBreaksTheArticleRun() {
        val posts = listOf(post(1), post(2, 1, reader), post(3, 2), post(4, 3))
        val state = ThreadIndex(posts).seed(posts[2])
        assertFalse(state.reading().articleAvailable)
        assertFalse(state.copy(parents = listOf(ThreadNode("stub", null))).reading().articleAvailable)
    }

    @Test fun rollupPreservesOtherPostsRepliesRepostsAndRootOrder() {
        val repost = post(9, 3).copy(repostedBy = reader)
        val posts = listOf(repost, post(8, 3, reader), post(7), post(6, 2),
            post(5, 2, friend), post(4, 2), post(3), post(2, 1), post(1))
        val index = ThreadIndex(posts)
        assertEquals(listOf("9", "8", "7", "6", "5", "3", "1"), index.posts.map { it.nativeId })
        assertEquals("bsky:1", index.anchor("bsky:4"))
        assertEquals(3, index.count("bsky:1"))
        assertEquals(1, index.count("bsky:6"))
    }

    @Test fun missingLinksSharedRootsAndCyclesNeverHideRows() {
        val posts = listOf(post(1, 2), post(2, 1), post(3, 9).copy(rootId = "1"),
            post(4, 1, op.copy(network = Network.X)))
        val index = ThreadIndex(posts)
        assertEquals(posts, index.posts)
        assertEquals(1, index.seed(posts.first()).parents.size)
    }

    @Test fun ranksWholeBranchesWithStableTies() {
        val posts = listOf(post(1), post(2, 1, reader), post(3, 1, friend),
            post(4, 1, reader), post(5, 4), post(6, 1, reader))
        val view = ThreadIndex(posts).seed(posts.first()).reading()
        assertEquals(listOf("4", "5", "3", "2", "6"), view.discussion())
        assertEquals(listOf(false, true, false, false, false), view.branches.map { it.author })
    }

    @Test fun foldingCountsAllDescendantsAndRetainsNestedCollapse() {
        val state = deep()
        val folded = emptySet<String>().toggleBranch("bsky:3").toggleBranch("bsky:2")
        val branch = state.reading(folded).branches.single()
        assertTrue(branch.collapsed)
        assertEquals(4, branch.node.descendants)
        val reopened = state.reading(folded.toggleBranch("bsky:2"))
        assertEquals(listOf("2", "3"), reopened.discussion())
        assertTrue(reopened.branches.last().collapsed)
    }

    private fun deep(): ThreadState {
        val posts = listOf(post(1), post(2, 1, reader), post(3, 2), post(4, 3, friend),
            post(5, 4, reader), post(6, 5))
        return ThreadIndex(posts).seed(posts.first())
    }

    @Test fun depthCapRefocusAndBackRestoreSubtreeAndOffset() {
        val root = deep()
        val rows = root.reading().branches
        assertEquals(listOf(0, 1, 2, 3), rows.map { it.depth })
        assertTrue(rows.last().more)
        val pos = ReadingPosition("bsky:4", 43, true, setOf("bsky:9"))
        val child = root.drill(rows.last().node.post!!, pos) { error("Lost selected subtree") }
        assertEquals(listOf("1", "2", "3", "4"), child.parents.ids())
        assertEquals(listOf("6"), child.reading().discussion())
        val grandchild = child.drill(post(6, 5), ReadingPosition()) { error("Missing reply") }
        val back = grandchild.back()!!.back()!!
        assertEquals(pos, back.restore)
        assertEquals(4, back.reading().anchorIndex(pos.firstKey))
        assertNull(back.back())
    }

    @Test fun anchorFollowsFocusKeyDuringHydrationAndFallsBackWhenRowDisappears() {
        val seed = ThreadState("bsky:4", focus = post(4, 3))
        val hydrated = seed.copy(parents = listOf(ThreadNode(post(1)), ThreadNode(post(3, 1))))
        for (state in listOf(seed, hydrated)) {
            val layout = state.reading()
            assertEquals("bsky:4", layout.stream[layout.anchorIndex(seed.focusKey)].postKey)
            assertEquals(layout.focusIndex, layout.anchorIndex("gone"))
        }
    }

    @Test fun xUsesConsecutiveAuthorRunThenOnlyObservedEdges() {
        val x = op.copy(network = Network.X)
        val focus = post(1, author = x)
        val reply = post(4, 1, reader.copy(network = Network.X))
        val state = ThreadState(focus.postKey, focus = focus).mergeX(
            listOf(focus, post(2, author = x), post(3, author = x), reply, post(5, author = x)))
        val next = state.mergeX(listOf(post(6, 4, x), reply))
        assertEquals(listOf("1", "2", "3"), next.reading().stream.ids())
        assertEquals(listOf("4", "6", "5"), next.reading().discussion())
        assertEquals(listOf(0, 1, 0), next.reading().branches.map { it.depth })
    }

    @Test fun xObservationPreservesParentIdsAndRelationship() {
        val parsed = XDomParser.parseBatch("""
            {"posts":[{"id":"22","createdAt":"2026-01-01T00:00:00Z","handle":"m",
            "rootId":"10","parentId":"21","isFollowing":true}]}
        """).posts.single()
        assertEquals("21", parsed.parentId)
        assertEquals("10", parsed.rootId)
        assertTrue(parsed.author.following)
    }

    @Test fun goingUpToALiveParentRetainsTheChildWithoutCachedEdges() {
        val root = post(1)
        val state = ThreadState("bsky:2", listOf(ThreadNode(root)), post(2, 1),
            listOf(ThreadNode(post(3, 2))))
        val next = state.drill(root, ReadingPosition()) { ThreadIndex(emptyList()).seed(root) }
        assertEquals(listOf("1", "2", "3"), next.reading().stream.ids())
    }

    @Test fun xReplyHandlesCanConfirmAParentButNeverOverrideAPostId() {
        val x = op.copy(network = Network.X)
        val focus = post(1, author = x)
        val reply = post(2, 1, reader.copy(network = Network.X))
        val answer = post(3, author = x).copy(replyToHandle = "reader")
        val state = ThreadState(focus.postKey, focus = focus)
        val route = state.mergeX(listOf(focus, reply, answer))
        assertEquals(listOf(0, 1), route.reading().branches.map { it.depth })
        val other = state.mergeX(listOf(focus, reply, answer.copy(parentId = "999")))
        assertEquals(listOf(0, 0), other.reading().branches.map { it.depth })
    }
}
