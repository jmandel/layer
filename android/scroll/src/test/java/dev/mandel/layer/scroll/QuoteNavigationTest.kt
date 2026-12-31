package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.model.*
import dev.mandel.layer.scroll.net.BlueskyParser
import dev.mandel.layer.scroll.net.XDomParser
import dev.mandel.layer.scroll.ui.PostActions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class QuoteNavigationTest {
    private val atUri = "at://did:plc:writer/app.bsky.feed.post/abc"
    private val quote = QuotePost("bsky:$atUri", Author(Network.BLUESKY, "did:plc:writer", "writer.test", "Writer"),
        "Original", "https://bsky.app/profile/writer.test/post/abc")
    private val xAuthor = Author(Network.X, "ink", "ink", "Ink")

    @Test fun blueskyQuoteUsesAtUriAndHydratesThroughTheThreadEndpoint() = runBlocking {
        val uri = AtomicReference<String>()
        val gate = CountDownLatch(1)
        val (controller, _, _) = buildController { request ->
            if (request.url.encodedPath.endsWith("getPostThread")) {
                uri.set(request.url.queryParameter("uri"))
                gate.await(3, TimeUnit.SECONDS)
                jsonOk(request, """{"thread":{"post":{"uri":"$atUri","author":{"did":"did:plc:writer"},
                    "record":{"text":"Hydrated"}}}}""")
            } else jsonOk(request, """{"feed":[]}""")
        }
        controller.start()
        controller.awaitHydrated()
        val actions = PostActions(controller, { fail("Unexpected external URL") }, {})
        actions.onOpenQuote(quote, actions::onOpenPost)
        try {
            assertEquals(atUri, controller.thread.value?.focus?.nativeId)
            assertEquals("Original", controller.thread.value?.focus?.text)
            assertTrue(controller.thread.value!!.loading)
        } finally {
            gate.countDown()
        }
        waitUntil { controller.thread.value?.focus?.text == "Hydrated" }
        assertEquals(atUri, uri.get())
    }

    @Test fun recordQuotePreservesMediaAndCreationTimeAcrossSavedStorage() {
        val parsed = BlueskyParser.parseThread("""
          {"thread":{"post":{"uri":"at://did:plc:reader/app.bsky.feed.post/xyz",
            "author":{"did":"did:plc:reader"},
            "embed":{"${'$'}type":"app.bsky.embed.record#view","record":{
              "${'$'}type":"app.bsky.embed.record#viewRecord","uri":"$atUri",
              "author":{"did":"did:plc:writer","handle":"writer.test","displayName":"Writer"},
              "value":{"text":"Original","createdAt":"2026-01-01T00:00:00Z"},
              "embeds":[{"${'$'}type":"app.bsky.embed.images#view","images":[
                {"fullsize":"https://example.test/photo","thumb":"https://example.test/thumb"}]}]
            }}}}}
        """).focus!!
        val saved = PostCodec.decode(PostCodec.encode(parsed))!!.quote!!
        val seed = saved.resolve(emptyList())!!
        assertEquals(quote.postKey, seed.postKey)
        assertEquals(quote.author, seed.author)
        assertEquals(quote.text, seed.text)
        assertEquals(quote.url, seed.url)
        assertEquals("https://example.test/photo", seed.media.single().url)
        assertEquals(1767225600000L, seed.createdAtMs)
    }

    @Test fun cachedQuoteUsesFullPostAndBackRestoresQuotingThread() {
        val (controller, repo, _) = buildController(session = null)
        val full = sampleBskyPost(3).copy(nativeId = atUri, postKey = quote.postKey, text = "Complete post")
        repo.upsertPosts(listOf(full))
        val root = sampleBskyPost(2).copy(quote = quote)
        val actions = PostActions(controller, { fail("Unexpected external URL") }, {})
        actions.onOpenPost(root)
        val position = ReadingPosition(root.postKey, 83, article = true, collapsed = setOf("branch"))
        actions.onOpenQuote(quote) { actions.drill(it, position) }
        assertEquals(full, controller.thread.value?.focus)
        actions.backDetail()
        assertEquals(root, controller.thread.value?.focus)
        assertEquals(position, controller.thread.value?.restore)
        actions.backDetail()
        assertNull(controller.thread.value)
    }

    @Test fun oldSavedXQuoteRoutesByPermalinkAndBackRebindsOriginalStatus() {
        val (controller, _, _) = buildController(session = null)
        val actions = PostActions(controller, { fail("Unexpected external URL") }, {})
        val old = QuotePost("x:quote:ink:-12345", xAuthor, "Excerpt", "https://x.com/ink/status/42?s=20")
        val root = sampleXPost("101").copy(quote = old)
        actions.onOpenPost(root)
        val position = ReadingPosition(root.postKey, 31)
        actions.onOpenQuote(old) { actions.drill(it, position) }
        val pending = controller.x.activeXRouteTarget as XStore.XRouteTarget.Thread
        assertEquals("42", pending.statusId)
        assertTrue(actions.needsBrowser)
        var url = ""
        controller.x.attachRoute { url = it; 7 }
        assertEquals(old.url, url)
        assertEquals("x:42", controller.thread.value?.focusKey)
        actions.backDetail()
        assertEquals(root.url, controller.x.activeXRouteTarget?.url)
        assertEquals(position, controller.thread.value?.restore)
    }

    @Test fun xQuoteWithOnlyIdGetsCanonicalUrlAndSurvivesDomRefresh() {
        val outer = XDomParser.parseBatch("""{"posts":[{"handle":"lin","id":"101",
          "createdAt":"2026-01-02T00:00:00Z","quote":{"handle":"ink","id":"42","text":"Quote",
          "createdAt":"2026-01-01T00:00:00Z","media":[{"url":"https://example.test/image"}]}}]}""")
            .posts.single()
        val saved = PostCodec.decode(PostCodec.encode(outer))!!.quote!!
        val seed = saved.resolve(emptyList())!!
        assertEquals("x:42", seed.postKey)
        assertEquals("https://x.com/ink/status/42", seed.url)
        assertEquals(1767225600000L, seed.createdAtMs)
        assertEquals("https://example.test/image", seed.media.single().url)
        val dom = outer.copy(quote = QuotePost("x:quote:ink:98", xAuthor, "Quote"))
        assertEquals(saved, dom.withXContext(outer).quote)
        val cached = sampleXPost("42", "ink")
        assertSame(cached, saved.resolve(listOf(cached)))
    }

    @Test fun unresolvableQuotesOnlyUseNonblankExternalLinks() {
        val (controller, _, _) = buildController(session = null)
        val external = mutableListOf<String>()
        val actions = PostActions(controller, { external.add(it) }, {})
        val unknown = QuotePost("x:quote:ink:42", xAuthor, "Unlinked")
        actions.onOpenQuote(unknown, actions::onOpenPost)
        actions.onOpenQuote(unknown.copy(url = "https://example.test/ink/status/42"), actions::onOpenPost)
        actions.onOpenQuote(quote.copy(postKey = "bsky:invalid"), actions::onOpenPost)
        assertEquals(listOf("https://example.test/ink/status/42", quote.url), external)
        assertNull(controller.thread.value)
    }
}
