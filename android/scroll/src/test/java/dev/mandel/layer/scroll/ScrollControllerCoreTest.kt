package dev.mandel.layer.scroll

import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.scroll.ai.AiBackend
import dev.mandel.layer.scroll.ai.AiDescribeState
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.BlueskySession
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.ReadingPosition
import dev.mandel.layer.scroll.model.reading
import dev.mandel.layer.scroll.net.BlueskyClient
import dev.mandel.layer.scroll.sync.ScrollLayerSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ScrollControllerCoreTest {

    private fun jsonOk(req: Request, body: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        .build()

    private fun testSession() = BlueskySession(
        did = "did:plc:me",
        handle = "me.bsky.social",
        pds = "https://bsky.social",
        accessJwt = "jwt-access",
        refreshJwt = "jwt-refresh",
    )

    private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(10L)
            }
        }
    }

    private fun buildController(
        store: InMemoryScrollStore = InMemoryScrollStore(),
        layerGateway: FakeLayerGateway = FakeLayerGateway().apply { available = false },
        session: BlueskySession? = testSession(),
        aiReader: AiReaderBackend? = null,
        httpHandler: (Request) -> Response = { req -> jsonOk(req, """{"feed":[]}""") },
    ): Triple<ScrollController, ScrollRepository, FakeLayerGateway> {
        val repo = ScrollRepository(store)
        val storedSession = arrayOf(session)
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> httpHandler(chain.request()) })
            .build()
        val bsky = BlueskyClient(
            http = http,
            loadSession = { storedSession[0] },
            saveSession = { storedSession[0] = it },
            clearSession = { storedSession[0] = null },
        )
        val layerSync = ScrollLayerSync(repo, layerGateway)
        val controller = ScrollController(
            repo = repo,
            bsky = bsky,
            layerSync = layerSync,
            imageReader = aiReader,
            ioDispatcher = Dispatchers.IO,
            parseDispatcher = Dispatchers.Default,
        )
        return Triple(controller, repo, layerGateway)
    }

    // ---- R2: Bluesky refresh paging & persistent FeedGap ----

    @Test
    fun r2RefreshPagesBackUntilKnownPostWithNoGap() = runBlocking {
        val store = InMemoryScrollStore()
        // Pre-seed known older post #100 and bottom cursor "cursor-bottom".
        val knownOld = sampleBskyPost(100, sortAtMs = 100_000L)
        store.upsertPosts(listOf(knownOld), nowMs = 100_000L)
        store.setMeta("bsky_cursor", "cursor-bottom")

        // Server has 120 new posts (220 down to 101) followed by known post 100 across 3 pages.
        val page1 = (220 downTo 171).map { sampleBskyPost(it, sortAtMs = it * 1_000L) }
        val page2 = (170 downTo 121).map { sampleBskyPost(it, sortAtMs = it * 1_000L) }
        val page3 = (120 downTo 100).map { sampleBskyPost(it, sortAtMs = it * 1_000L) }

        val requestedCursors = CopyOnWriteArrayList<String>()
        val (controller, repo, _) = buildController(store = store) { req ->
            val cursor = req.url.queryParameter("cursor") ?: "FIRST"
            requestedCursors += cursor
            when (cursor) {
                "FIRST" -> jsonOk(req, bskyTimelineJson(page1, "c1"))
                "c1" -> jsonOk(req, bskyTimelineJson(page2, "c2"))
                "c2" -> jsonOk(req, bskyTimelineJson(page3, "c3"))
                else -> error("Unexpected cursor: $cursor")
            }
        }

        controller.start()
        controller.awaitHydrated()
        waitUntil { !controller.feed.bskyRefreshing.value && requestedCursors.size >= 3 }

        assertEquals(listOf("FIRST", "c1", "c2"), requestedCursors)
        assertEquals(121, repo.posts.value.size)
        assertTrue("Gap should not exist when known post was reached", controller.feedGaps.value.isEmpty())
        assertEquals("Bottom cursor must not be clobbered by top refresh", "cursor-bottom", controller.feed.bskyCursor.value)
    }

    @Test
    fun r2RefreshHitsPageCapPersistsGapAndFillGapBridgesIt() = runBlocking {
        val store = InMemoryScrollStore()
        val knownOld = sampleBskyPost(100, sortAtMs = 100_000L)
        store.upsertPosts(listOf(knownOld), nowMs = 100_000L)
        store.setMeta("bsky_cursor", "cursor-bottom")

        // 7 pages of 50 posts (450 down to 101) before hitting knownOld (100) on page 7!
        val pages = mapOf(
            "FIRST" to ((450 downTo 401).map { sampleBskyPost(it, sortAtMs = it * 1_000L) } to "c1"),
            "c1" to ((400 downTo 351).map { sampleBskyPost(it, sortAtMs = it * 1_000L) } to "c2"),
            "c2" to ((350 downTo 301).map { sampleBskyPost(it, sortAtMs = it * 1_000L) } to "c3"),
            "c3" to ((300 downTo 251).map { sampleBskyPost(it, sortAtMs = it * 1_000L) } to "c4"),
            "c4" to ((250 downTo 201).map { sampleBskyPost(it, sortAtMs = it * 1_000L) } to "c5"),
            "c5" to ((200 downTo 151).map { sampleBskyPost(it, sortAtMs = it * 1_000L) } to "c6"),
            "c6" to ((150 downTo 100).map { sampleBskyPost(it, sortAtMs = it * 1_000L) } to "c7"),
        )
        val requestedCursors = CopyOnWriteArrayList<String>()

        val (controller, repo, _) = buildController(store = store) { req ->
            val cursor = req.url.queryParameter("cursor") ?: "FIRST"
            requestedCursors += cursor
            val (posts, next) = pages[cursor] ?: error("Unexpected cursor $cursor")
            jsonOk(req, bskyTimelineJson(posts, next))
        }

        controller.start()
        controller.awaitHydrated()
        waitUntil { !controller.feed.bskyRefreshing.value && requestedCursors.size >= 5 }

        // Refresh stopped at MAX_REFRESH_PAGES (5 pages = 250 posts) and persisted 1 FeedGap!
        assertEquals(listOf("FIRST", "c1", "c2", "c3", "c4"), requestedCursors)
        assertEquals(1, controller.feedGaps.value.size)
        val gap = controller.feedGaps.value.single()
        assertEquals(sampleBskyPost(201).postKey, gap.afterPostId)
        assertEquals("c5", gap.cursor)
        assertEquals(Network.BLUESKY, gap.source)

        // Verify gap persists across cold restart (re-hydrating a fresh ScrollRepository on the same store).
        val restartedRepo = ScrollRepository(store).apply { hydrate() }
        assertEquals(listOf(gap), restartedRepo.feedGaps.value)

        // Now user taps "Load missed posts" -> fillGap bridges c5 and c6 to knownOld (100) and clears the gap!
        controller.feed.fillGap(gap)
        waitUntil { controller.feedGaps.value.isEmpty() && controller.feed.fillingGapIds.value.isEmpty() }

        assertEquals(listOf("FIRST", "c1", "c2", "c3", "c4", "c5", "c6"), requestedCursors)
        assertEquals(351, repo.posts.value.size)
        assertTrue(controller.feedGaps.value.isEmpty())
    }

    // ---- R3: Reading anchor persistence & reading-driven "Caught up" ----

    @Test
    fun r3RefreshDoesNotAdvanceCaughtUpAndReadingPositionSurvivesRestart() = runBlocking {
        val store = InMemoryScrollStore()
        val oldPost = sampleBskyPost(10, sortAtMs = 10_000L)
        store.upsertPosts(listOf(oldPost), nowMs = 10_000L)
        store.setMeta("caught_up_ms", "10000")

        val newPost1 = sampleBskyPost(20, sortAtMs = 20_000L)
        val newPost2 = sampleBskyPost(30, sortAtMs = 30_000L)
        val layerGateway = FakeLayerGateway().apply { available = true }

        val (controller, repo, _) = buildController(
            store = store,
            layerGateway = layerGateway,
        ) { req ->
            jsonOk(req, bskyTimelineJson(listOf(newPost2, newPost1, oldPost), "c-end"))
        }

        controller.start()
        controller.awaitHydrated()
        waitUntil { !controller.feed.bskyRefreshing.value && repo.posts.value.size == 3 }

        // R3: Refresh must NOT have jumped caughtUpMs past 10_000L!
        assertEquals(10_000L, controller.caughtUpMs.value)

        // User reads up to newPost1 (20_000L) with scroll offset 144px on ALL tab.
        controller.recordReadingPosition(
            tabKey = "ALL",
            topPostId = newPost1.postKey,
            offsetPx = 144,
            topPostCreatedAtMs = newPost1.sortAtMs,
        )
        waitUntil { controller.savedReadingAnchors.value["ALL"]?.topPostId == newPost1.postKey }
        waitUntil { controller.caughtUpMs.value == 20_000L }

        val anchor1 = controller.savedReadingAnchors.value["ALL"]
        assertNotNull(anchor1)
        assertEquals(144, anchor1?.offsetPx)
        assertEquals(20_000L, anchor1?.caughtUpMs)

        // User scrolls DOWN to older post (oldPost, 10_000L) to re-read:
        // topPostId & offsetPx update, but caughtUpMs stays monotonically at 20_000L!
        controller.recordReadingPosition(
            tabKey = "ALL",
            topPostId = oldPost.postKey,
            offsetPx = 32,
            topPostCreatedAtMs = oldPost.sortAtMs,
        )
        waitUntil { controller.savedReadingAnchors.value["ALL"]?.topPostId == oldPost.postKey }

        val anchor2 = controller.savedReadingAnchors.value["ALL"]!!
        assertEquals(oldPost.postKey, anchor2.topPostId)
        assertEquals(32, anchor2.offsetPx)
        assertEquals(20_000L, anchor2.caughtUpMs)
        assertEquals(20_000L, controller.caughtUpMs.value)

        // Simulate app swipe-away & cold restart: new repository hydrates exact saved reading anchor.
        val restartedRepo = ScrollRepository(store).apply { hydrate() }
        assertEquals(anchor2, restartedRepo.savedReadingAnchors.value["ALL"])
        assertEquals(20_000L, restartedRepo.caughtUpMs.value)
    }

    @Test
    fun hydratedThreadRetainsFocusAndBackRestoresPriorReadingPosition() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        val middle = sampleBskyPost(2)
        val (controller, _, _) = buildController { request ->
            if (request.url.encodedPath.endsWith("getPostThread")) {
                gate.await(4, java.util.concurrent.TimeUnit.SECONDS)
                jsonOk(request, """{"thread":{
                    "parent":{"post":{"uri":"first","author":{"did":"did:plc:alice"}}},
                    "post":{"uri":"${middle.nativeId}","author":{"did":"did:plc:alice"}},
                    "replies":[{"post":{"uri":"third","author":{"did":"did:plc:alice"}}}]
                }}""")
            } else jsonOk(request, """{"feed":[]}""")
        }
        controller.start()
        controller.awaitHydrated()
        controller.detail.openThread(middle)
        val seed = controller.thread.value!!
        assertEquals(middle, seed.focus)
        assertEquals(0, seed.reading().focusIndex)
        gate.countDown()
        waitUntil { controller.thread.value?.loading == false }
        val hydrated = controller.thread.value!!
        assertEquals(1, hydrated.reading().anchorIndex(seed.focusKey))
        assertTrue(hydrated.reading().articleAvailable)
        val saved = ReadingPosition(seed.focusKey, 17, article = true)
        controller.detail.openThread(hydrated.replies.single().post!!, from = saved)
        assertEquals("bsky:third", controller.thread.value?.focusKey)
        controller.detail.backThread({ 0 }, {})
        assertEquals(saved, controller.thread.value?.restore)
        assertEquals(seed.focusKey, controller.thread.value?.focusKey)
        controller.detail.backThread({ 0 }, {})
        assertEquals(null, controller.thread.value)
    }

    // ---- R4: X profile -> thread reply leak prevention ----

    @Test
    fun r4ClosingXProfileInvalidatesRouteAndBlocksLingeringProfilePostsFromLeakingIntoThread() = runBlocking {
        val (controller, _, _) = buildController(session = null)
        controller.start()
        controller.awaitHydrated()
        controller.x.onXSessionDetected(true)

        val genCounter = AtomicInteger(0)
        var closeRouteCalls = 0

        val focusPost = sampleXPost(id = "111", handle = "alice", sortAtMs = 1_700_000_000_000L)
        controller.detail.openThread(focusPost, openXRoute = { genCounter.incrementAndGet() })
        val threadGen = genCounter.get()
        assertEquals("x:111", controller.thread.value?.focusKey)

        // Legitimate initial thread batch for /alice/status/111.
        val replyJson = makeXBatchJson(
            path = "/alice/status/111",
            posts = listOf(
                Triple("111", "alice", "2025-01-01T00:00:00Z"),
                Triple("112", "carol", "2025-01-01T00:01:00Z"),
            ),
        )
        controller.x.onXRouteRawBatch(threadGen, replyJson)
        waitUntil { controller.thread.value?.replies?.size == 1 }
        assertEquals(listOf("x:112"), controller.thread.value?.replies?.map { it.postKey })

        // User opens Bob's X profile on top of Alice's X thread.
        controller.detail.openProfile(
            Author(Network.X, "bob", "bob", "Bob"),
            openXRoute = { genCounter.incrementAndGet() },
        )
        val profileGen = genCounter.get()
        assertTrue(profileGen > threadGen)

        // User closes Bob's profile while Alice's X thread is still open underneath!
        controller.detail.closeProfile { closeRouteCalls++ }
        assertEquals("closeProfile must close stale X profile route", 1, closeRouteCalls)

        // Lingering profile batch arrives with the old profileGen: MUST be dropped!
        val lingeringProfileBatch = makeXBatchJson(
            path = "/bob",
            posts = listOf(Triple("901", "bob", "2025-01-01T00:02:00Z")),
        )
        controller.x.onXRouteRawBatch(profileGen, lingeringProfileBatch)
        delay(80L)
        assertEquals(
            "Lingering profile posts must NEVER leak into underlying thread replies",
            listOf("x:112"),
            controller.thread.value?.replies?.map { it.postKey },
        )

        // Even if route is re-synced back to Alice's thread, a mismatched batch from /bob or another thread MUST be rejected!
        controller.detail.openProfile(
            Author(Network.X, "bob", "bob", "Bob"),
            openXRoute = { genCounter.incrementAndGet() },
        )
        controller.detail.closeProfile(openXRoute = { genCounter.incrementAndGet() })
        val resumedThreadGen = genCounter.get()

        controller.x.onXRouteRawBatch(resumedThreadGen, lingeringProfileBatch)
        val wrongThreadBatch = makeXBatchJson(
            path = "/dave/status/999",
            posts = listOf(Triple("998", "dave", "2025-01-01T00:03:00Z")),
        )
        controller.x.onXRouteRawBatch(resumedThreadGen, wrongThreadBatch)
        delay(80L)
        assertEquals(
            "Mismatched path batches must never pollute open thread replies",
            listOf("x:112"),
            controller.thread.value?.replies?.map { it.postKey },
        )

        // Genuine scrolled reply batch on /alice/status/111 (without focus tweet in DOM) IS still accepted!
        val scrolledReplyBatch = makeXBatchJson(
            path = "/alice/status/111",
            posts = listOf(Triple("113", "erin", "2025-01-01T00:04:00Z")),
        )
        controller.x.onXRouteRawBatch(resumedThreadGen, scrolledReplyBatch)
        waitUntil { controller.thread.value?.replies?.size == 2 }
        assertEquals(listOf("x:112", "x:113"), controller.thread.value?.replies?.map { it.postKey })
    }

    // ---- A6: Rapid model switching A -> B -> C & clean cancelAiDescription ----

    @Test
    fun a6RapidModelSwitchABCLeavesOnlyCAndCancelsB() = runBlocking {
        val url = "https://example.com/chart.png"
        val profileA = sampleProfile("model-a", local = true)
        val profileB = sampleProfile("model-b", local = true)
        val profileC = sampleProfile("model-c", local = false)
        val caps = Capabilities(
            protocolVersion = 1,
            models = emptyList(),
            profiles = listOf(profileA, profileB, profileC),
            defaults = emptyMap(),
            localGranted = true,
            cloudGranted = true,
        )

        val started = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val cancelled = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val release = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        for (id in listOf("model-a", "model-b", "model-c")) {
            started[id] = CompletableDeferred()
            cancelled[id] = CompletableDeferred()
            release[id] = CompletableDeferred()
        }

        val backend = FakeAiReaderBackend(
            caps = caps,
            layerFlowFactory = { _, profile, _ ->
                flow {
                    emit(AiDescribeState.Checking("Running ${profile.id}"))
                    started[profile.id]!!.complete(Unit)
                    try {
                        release[profile.id]!!.await()
                        emit(AiDescribeState.Ready("Result from ${profile.id}", AiBackend.LAYER, profile.label))
                    } catch (e: CancellationException) {
                        cancelled[profile.id]!!.complete(Unit)
                        throw e
                    }
                }
            },
        )

        val (controller, repo, _) = buildController(session = null, aiReader = backend)
        controller.start()
        controller.awaitHydrated()

        // Start A
        controller.reader.requestAiDescription(url = url, force = true, explicitProfileId = "model-a")
        withTimeout(2_000L) { started["model-a"]!!.await() }

        // Switch A -> B: A cancels and its finally runs AFTER B is registered!
        controller.reader.requestAiDescription(url = url, force = true, explicitProfileId = "model-b")
        withTimeout(2_000L) { cancelled["model-a"]!!.await() }
        withTimeout(2_000L) { started["model-b"]!!.await() }

        // Switch B -> C: because A's finally used aiJobs.remove(url, jobA), B MUST still be in aiJobs and get cancelled!
        controller.reader.requestAiDescription(url = url, force = true, explicitProfileId = "model-c")
        withTimeout(2_000L) { cancelled["model-b"]!!.await() }
        withTimeout(2_000L) { started["model-c"]!!.await() }

        // Release C (and B if it hadn't been cancelled).
        release["model-b"]!!.complete(Unit)
        release["model-c"]!!.complete(Unit)

        waitUntil { controller.reader.aiDescribeStates.value[url] is AiDescribeState.Ready }
        val finalState = controller.reader.aiDescribeStates.value[url] as AiDescribeState.Ready
        assertEquals("Result from model-c", finalState.text)
        assertEquals("Result from model-c", repo.getImageInsight(url)?.aiDescription)
    }

    @Test
    fun a6CancelAiDescriptionCleanlyCancelsLayerAndGeminiNano() = runBlocking {
        val layerUrl = "https://example.com/layer.png"
        val nanoUrl = "https://example.com/nano.png"
        val localProfile = sampleProfile("gemma-4-e2b", local = true)
        val caps = Capabilities(
            protocolVersion = 1,
            models = emptyList(),
            profiles = listOf(localProfile),
            defaults = emptyMap(),
            localGranted = true,
            cloudGranted = false,
        )

        val layerStarted = CompletableDeferred<Unit>()
        val layerCancelled = CompletableDeferred<Unit>()
        val nanoStarted = CompletableDeferred<Unit>()
        val nanoCancelled = CompletableDeferred<Unit>()

        val backend = FakeAiReaderBackend(
            caps = caps,
            layerFlowFactory = { _, _, _ ->
                flow {
                    emit(AiDescribeState.Streaming("Partial layer...", AiBackend.LAYER, "Gemma 4"))
                    layerStarted.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        layerCancelled.complete(Unit)
                        throw e
                    }
                }
            },
            nanoFlowFactory = { _, _ ->
                flow {
                    emit(AiDescribeState.Streaming("Partial nano...", AiBackend.PROMPT))
                    nanoStarted.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        nanoCancelled.complete(Unit)
                        throw e
                    }
                }
            },
        )

        val (controller, repo, _) = buildController(session = null, aiReader = backend)
        controller.start()
        controller.awaitHydrated()

        // Cancel in-flight Layer inference.
        controller.reader.requestAiDescription(url = layerUrl, force = true, explicitProfileId = "gemma-4-e2b")
        withTimeout(2_000L) { layerStarted.await() }
        waitUntil { controller.reader.aiDescribeStates.value[layerUrl] is AiDescribeState.Streaming }
        controller.reader.cancelAiDescription(layerUrl)
        withTimeout(2_000L) { layerCancelled.await() }
        assertFalse(controller.reader.aiDescribeStates.value.containsKey(layerUrl))
        assertEquals(null, repo.getImageInsight(layerUrl)?.aiDescription)

        // Cancel in-flight Gemini Nano inference.
        controller.reader.requestAiDescription(
            url = nanoUrl,
            force = true,
            explicitProfileId = ModelPolicy.GEMINI_NANO_PROFILE_ID,
        )
        withTimeout(2_000L) { nanoStarted.await() }
        waitUntil { controller.reader.aiDescribeStates.value[nanoUrl] is AiDescribeState.Streaming }
        controller.reader.cancelAiDescription(nanoUrl)
        withTimeout(2_000L) { nanoCancelled.await() }
        assertFalse(controller.reader.aiDescribeStates.value.containsKey(nanoUrl))
        assertEquals(null, repo.getImageInsight(nanoUrl)?.aiDescription)
    }

    private fun makeXBatchJson(path: String, posts: List<Triple<String, String, String>>): String {
        val arr = JSONArray()
        for ((id, handle, createdAt) in posts) {
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("handle", handle)
                    .put("name", handle)
                    .put("createdAt", createdAt)
                    .put("text", "Tweet $id by $handle"),
            )
        }
        return JSONObject()
            .put("path", path)
            .put("posts", arr)
            .toString()
    }
}
