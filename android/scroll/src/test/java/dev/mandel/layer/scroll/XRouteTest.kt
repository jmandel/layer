package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class XRouteTest {
    private val first = sampleXPost("101", "ink", 1_800_000_000_000)
    private val target = XStore.XRouteTarget.Thread("101", first.url)
    private val state = MutableStateFlow<ThreadState?>(ThreadState(first.postKey, focus = first))
    private val profile = MutableStateFlow<ProfileState?>(null)
    private val repo = ScrollRepository(InMemoryScrollStore())
    private val store = XStore(
        CoroutineScope(Dispatchers.Unconfined), CompletableDeferred(Unit), repo,
        java.util.concurrent.Executor { it.run() }.asCoroutineDispatcher(),
        MutableStateFlow(null), state, profile, settleMs = 150,
    )
    private val shell = """{"path":"/ink/status/101","posts":[
        {"id":"101","handle":"ink","createdAt":"2026-01-01T00:00:00Z"}]}"""
    private val module = """{"path":"/ink/status/101","profile":{"handle":"ink"},"posts":[
        {"id":"102","handle":"ink","createdAt":"2026-01-01T00:01:00Z"},
        {"id":"103","handle":"ink","createdAt":"2026-01-01T00:02:00Z"},
        {"id":"104","handle":"lin","createdAt":"2026-01-01T00:03:00Z","parentId":"101"}
    ]}"""

    private fun current() = checkNotNull(state.value)

    @Test fun mixedProfileBatchAfterFocusOnlyPreservesAuthorRunAndReplies() {
        store.bind(target) { 5 }
        store.onXRoutePageLoading(5, false)
        store.onXRouteRawBatch(5, shell)
        assertTrue(current().loading)
        store.onXRouteRawBatch(5, module)
        assertFalse(current().loading)
        assertEquals(2, store.routeBatches)
        assertEquals(4, store.routePosts)
        assertEquals(listOf("x:101", "x:102", "x:103"), current().reading().stream.map { it.postKey })
        assertEquals("x:104", current().reading().branches.single().node.postKey)
        store.onXRouteRawBatch(5, shell)
        assertTrue(current().reading().articleAvailable)
        assertFalse(current().loading)
    }

    @Test fun timeoutAllowsLateRepliesButCannotSettleTheNextRoute() = runBlocking {
        store.bind(target) { 1 }
        store.onXRoutePageLoading(1, false)
        store.onXRouteRawBatch(1, shell)
        assertTrue(current().loading)
        store.bind(target) { 2 }
        store.onXRouteRawBatch(1, module)
        store.onXRoutePageLoading(1, false)
        delay(300)
        assertTrue(current().loading)
        assertTrue(current().replies.isEmpty())
        store.onXRoutePageLoading(2, false)
        withTimeout(2000) { while (current().loading) delay(10) }
        store.onXRouteRawBatch(2, shell)
        assertFalse(current().loading)
        store.onXRouteRawBatch(2, module)
        assertTrue(current().reading().articleAvailable)
    }

    @Test fun attachAfterRestoreResumesOnlyTheCurrentRoute() {
        store.bind(target) { -1 }
        store.onXSessionDetected(true)
        assertTrue(current().loading)
        store.attachRoute { assertEquals(first.url, it); 4 }
        assertEquals(4, store.activeXRouteGen)
        assertTrue(current().loading)
        store.unbind()
        store.attachRoute { fail("Closed route was resurrected"); 5 }
        assertNull(store.activeXRouteTarget)
    }

    @Test fun deferredProfileWaitsForPostsEvenWhenUserMetadataArrivesFirst() {
        profile.value = ProfileState("x:ink", AuthorProfile(Network.X, "ink", "ink", "Ink"))
        store.bind(XStore.XRouteTarget.Profile("ink")) { -1 }
        store.onXSessionDetected(true)
        store.attachRoute { 3 }
        store.onXRoutePageLoading(3, false)
        store.onXRouteRawBatch(3, """{"path":"/ink","profile":{"handle":"ink"}}""")
        assertTrue(profile.value!!.loading)
        store.onXRouteRawBatch(3, shell.replace("/ink/status/101", "/ink"))
        assertFalse(profile.value!!.loading)
        assertEquals("x:101", profile.value!!.posts.single().postKey)
    }

    private fun post(id: Int, parent: Int? = null, handle: String = "ink") =
        sampleXPost("$id", handle, 1_800_000_000_000 + id).copy(parentId = parent?.toString())

    @Test fun splitDomBatchesExtendOnlyTheConsecutivePrefix() {
        val view = current().mergeX(listOf(first)).mergeX(listOf(post(102)))
            .mergeX(listOf(post(103), post(104, handle = "lin"))).mergeX(listOf(post(105))).reading()
        assertEquals(listOf("x:101", "x:102", "x:103"), view.stream.map { it.postKey })
        assertEquals(listOf("x:105", "x:104"), view.branches.map { it.node.postKey })
    }

    @Test fun graphCorrectsInferredParentAndSubsequentDomCannotEraseMetadata() {
        val second = post(102)
        val answer = post(103, 104).copy(rootId = "101", author = first.author.copy(following = true),
            text = "A long note of many words that should survive a later DOM excerpt")
        val graph = current().mergeX(listOf(first, second, post(103)))
            .mergeX(listOf(answer)).mergeX(listOf(post(104, 101, "lin")))
        val view = graph.mergeX(listOf(post(103).copy(text = "short"))).reading()
        assertEquals(2, view.stream.size)
        assertEquals(listOf(0, 1), view.branches.map { it.depth })
        assertEquals(answer, view.branches.last().node.post)
        repo.upsertPosts(listOf(answer))
        repo.upsertPosts(listOf(post(103).copy(text = "short")))
        assertEquals(answer, repo.posts.value.single())
    }

    @Test fun lateAncestorsAttachInOrderAndUnrelatedStatusIsIgnored() {
        val focused = post(103, 102).copy(rootId = "101")
        val state = ThreadState(focused.postKey, focus = focused, loading = true)
            .mergeX(listOf(post(102, 101))).mergeX(listOf(first))
            .mergeX(listOf(post(120).copy(rootId = "999")))
        assertEquals(listOf("x:101", "x:102"), state.parents.map { it.postKey })
        assertFalse(state.loading)
        assertTrue(state.replies.isEmpty())
    }

    @Test fun explicitDescendantsBeforeTheFocusAreNotAncestors() {
        val next = current().mergeX(listOf(post(103, 102), post(102, 101), first))
        assertTrue(next.parents.isEmpty())
        assertEquals(listOf("x:101", "x:102", "x:103"), next.reading().stream.map { it.postKey })
    }
}
