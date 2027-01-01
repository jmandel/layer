package dev.mandel.layer.helm.web

import android.content.MutableContextWrapper
import android.os.Looper
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import java.util.concurrent.TimeUnit
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers.*
import dev.mandel.layer.helm.Tools
import dev.mandel.layer.helm.TurnAuthority
import kotlinx.coroutines.*
import dev.mandel.layer.helm.needsBrowser
import dev.mandel.layer.helm.shouldTrimBrowser
import org.junit.Assert.*
import org.junit.Test

class WebToolsTest {
    @Test fun sweepOnlySelectsUnleasedEphemeralProfiles() {
        val names = listOf(PERSISTENT_PROFILE, "Default", "helm_eph_0", "helm_eph_old", "helm_eph_live")
        assertEquals(listOf("helm_eph_0", "helm_eph_old"), orphanProfiles(names, listOf("helm_eph_live")))
    }

    @Test fun ownerControlledPopupsShareRootBudget() {
        val root = BrowserTabSummary("root", "chat", ownerControl = true)
        val child = root.copy(id = "child", openerId = root.id)
        val nested = root.copy(id = "nested", openerId = child.id)
        val other = root.copy(id = "other")
        val tabs = listOf(root, child, nested, other)
        for (tab in listOf(root, child, nested)) assertFalse(canOpenPopup(tab, tabs))
        assertTrue(canOpenPopup(other, tabs))
        assertTrue(canOpenPopup(child, tabs - nested))
    }

    @Test fun onlyTheChatsOwnGuestTabsCanUseTheSavedBrowser() {
        val own = BrowserTabSummary("tab", "chat", ownerControl = true, ephemeral = true)
        assertTrue(canUseSavedBrowser(own, "chat"))
        assertFalse(canUseSavedBrowser(own.copy(chatId = "subagent"), "chat"))
        assertFalse(canUseSavedBrowser(own.copy(ephemeral = false), "chat"))
    }

    @Test fun ownerLocationIsPrivateUntilReturn() {
        val tab = BrowserTabSummary("tab", "chat", "https://example.org/?code=private", "Private",
            ownerControl = true, handoffReason = "Sign in")
        val summary = tab.toJson(redactForAgent = true)
        assertFalse(summary.has("url") || summary.has("title"))
        assertTrue(summary.getBoolean("ownerControl"))
        assertEquals("Sign in", summary.getString("handoffReason"))
        assertEquals(tab.url, tab.toJson().getString("url"))
        assertEquals(tab.title, tab.copy(ownerControl = false).toJson(redactForAgent = true).getString("title"))
    }

    @Test(timeout = 1000) fun hostileScriptsAreBounded() {
        assertTrue(needsBrowser(200, "text/html", "<script>".repeat(12800)))
        assertFalse(needsBrowser(200, "text/html", "a".repeat(32768) + "enable javascript"))
    }

    @Test fun trimOnlyIdleHeadlessTabsUnderPressure() {
        assertEquals(listOf(10, 15, 40, 80), (0..100).filter(::shouldTrimBrowser))
        assertTrue(canEvict(false, false, null, false))
        assertFalse(canEvict(true, false, null, false))
        assertFalse(canEvict(false, true, null, false))
        assertFalse(canEvict(false, false, Job(), false))
        assertFalse(canEvict(false, false, null, true))
        assertFalse(canEvict(false, false, null, false, opening = true))
        assertFalse(canEvict(false, false, null, false, watched = true))
    }

    @Test fun aWokenTurnReachesTheWatchedTabAndNoOther() {
        val saved = BrowserOwner("chat", "chat", BrowserAccess.PERSISTENT)
        val guest = BrowserOwner("chat", "chat:old-run", BrowserAccess.EPHEMERAL)
        val woken = BrowserOwner("chat", "chat:wake", BrowserAccess.EPHEMERAL, watchedTab = "t1")
        assertTrue("Signed in", woken.canAccess(saved, false, "t1"))
        assertTrue("Opened by an earlier run", woken.canAccess(guest, true, "t1"))
        assertFalse(woken.canAccess(saved, false, "t2"))
        assertFalse(woken.canAccess(guest, true, "t2"))
        assertFalse(woken.canAccess(saved, false))
        assertFalse(woken.canAccess(saved.copy(chatId = "other"), false, "t1"))
        assertFalse(woken.copy(access = BrowserAccess.NONE).canAccess(saved, false, "t1"))
        assertFalse(woken.copy(watchedTab = null).canAccess(saved, false, "t1"))
    }

    @Test fun staleContainerCannotDetachNewViewport() {
        val old = Any()
        val current = Any()
        assertTrue(ownsContainer(current, current, current))
        assertFalse(ownsContainer(current, current, old))
        assertFalse(ownsContainer(old, current, old))
    }

    @Test fun localCancellationLeavesCallerActive() = runBlocking {
        suspend fun failure(owner: Boolean, live: Boolean) = runCatching {
            browserOperation("t", { owner }, { live }) {
                if (owner || !live) cancel()
                withTimeout(10) { awaitCancellation() }
            }
        }.exceptionOrNull()
        assertEquals("Owner took control of tab t", failure(true, true)?.message)
        assertEquals("Tab closed", failure(false, false)?.message)
        val timeout = failure(false, true)
        assertTrue(timeout is IllegalStateException && timeout !is CancellationException)
        assertEquals("Browser operation timed out", timeout?.message)
        assertTrue(isActive)
    }

    @Test fun allAuthoritiesAndRestrictions() {
        for (authority in TurnAuthority.entries) for (mask in 0..7) {
            val off = if (mask and 1 != 0) setOf(Tools.Group.WEB) else emptySet()
            val expected = when {
                mask != 0 -> BrowserAccess.NONE
                authority in setOf(TurnAuthority.Interactive, TurnAuthority.Resumption) -> BrowserAccess.PERSISTENT
                authority in setOf(TurnAuthority.Child, TurnAuthority.Routine) -> BrowserAccess.EPHEMERAL
                else -> BrowserAccess.NONE
            }
            assertEquals("$authority/$mask", expected, browserAccess(authority, off, mask and 2 != 0, mask and 4 == 0))
        }
    }

    @Test fun browserAddressDefaultsToHttpsAndRejectsNonWebSchemes() {
        assertEquals("https://example.org/path", normalizeBrowserUrl(" example.org/path "))
        assertEquals("https://localhost:8443", normalizeBrowserUrl("localhost:8443"))
        assertEquals("http://example.org", normalizeBrowserUrl("http://example.org"))
        for (input in listOf("", "bad host", "javascript:123", "file:///tmp", "ftp://example.org")) {
            assertThrows(IllegalArgumentException::class.java) { normalizeBrowserUrl(input) }
        }
    }

    @Test fun urlSchemesAndMalformedUris() {
        for (url in listOf("", "  ", "file:///sdcard", "content://a", "javascript:alert(1)", "chrome://settings",
            "data:,hi", "ftp://x", "https:foo", "http://", "http://a b", "https://x:99999", "https://x:", "https://x:-1",
            "https://x:abc", "https://x:+80", "https:///path", "https://x/?q=a b", "https://x/#\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { validateHttpUrl(url) }
        }
        for (url in listOf("HTTP://localhost:8080/a", "https://example.org/?x=1#ok",
            "https://a_b.test:8080/?x=|{}[]#[]|{}")) assertEquals(url, validateHttpUrl(url))
    }

    @Test fun labelsAndAuthorizationForEveryOperation() = runBlocking {
        val mutations = "open goto click type key scroll eval cdp handoff close".split(" ")
        val reads = "tabs see find wait cdpEvents look".split(" ")
        assertEquals((reads + mutations).toSet(), WebTools.actions.keys)
        var count = 0
        val backend = WebBrowserBackend { _, action, _ -> count++; action.jsName }
        for (name in WebTools.actions.keys) {
            val args = json("action" to name, "text" to "secret", "url" to "https://secret.test/",
                "reason" to "Sign in", "method" to "Network.enable")
            val expectedLabel = when (name) {
                "cdp" -> "web.cdp(Network.enable)"
                in mutations -> "web.$name"
                else -> null
            }
            assertEquals(expectedLabel, WebTools.stepLabel(args))
            assertEquals(WebTools.stepLabel(args), dev.mandel.layer.helm.Told.step("web", args))
            for (access in BrowserAccess.entries) {
                val before = count
                val result = runCatching { WebTools.dispatch(backend, BrowserOwner("chat", "run", access), args) }
                if (access == BrowserAccess.NONE) {
                    assertTrue(result.isFailure)
                    assertEquals(before, count)
                } else assertEquals(name, result.getOrThrow())
            }
        }
    }

    @Test fun aHandoffSaysWhatTheOwnerShouldDo() = runBlocking {
        val backend = WebBrowserBackend { _, _, _ -> error("Not to be asked") }
        val owner = BrowserOwner("chat", "chat", BrowserAccess.PERSISTENT)
        for (reason in listOf(null, "", " \n")) {
            val args = json("action" to "handoff", "tab" to "t").apply { if (reason != null) put("reason", reason) }
            assertEquals(HANDOFF_NEEDS_REASON, runCatching { WebTools.dispatch(backend, owner, args) }.exceptionOrNull()?.message)
        }
    }

    @Test fun navigationAndParallelOpenValidateBeforeDispatch() = runBlocking {
        val owner = BrowserOwner("c", "c", BrowserAccess.PERSISTENT)
        val seen = mutableListOf<String>()
        val bothStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val backend = WebBrowserBackend { _, action, args ->
            if (action == WebAction.GOTO) args.getString("url")
            else openParallel(openUrls(args)) {
                seen += it
                if (seen.size == 2) bothStarted.complete(Unit)
                bothStarted.await()
                json("tab" to it, "ephemeral" to args.getBoolean("ephemeral"))
            }
        }
        suspend fun go(url: String) = WebTools.dispatch(backend, owner, json("action" to "goto", "url" to url))
        for (url in listOf("back", "forward", "reload", "https://example.org")) assertEquals(url, go(url))
        assertTrue(runCatching { go("javascript:void(0)") }.isFailure)
        suspend fun batch(urls: List<String>) = WebTools.dispatch(backend, owner,
            json("action" to "open", "urls" to org.json.JSONArray(urls), "ephemeral" to true)) as org.json.JSONArray
        val urls = List(6) { "https://site$it.test" }
        for (invalid in listOf(emptyList(), urls + "file:///bad"))
            assertTrue(runCatching { batch(invalid) }.isFailure)
        assertTrue(seen.isEmpty())
        val result = kotlinx.coroutines.withTimeout(2000) { batch(urls) }
        assertEquals(urls, List(result.length()) { result.getJSONObject(it).getString("tab") })
        assertTrue(result.getJSONObject(1).getBoolean("ephemeral"))
    }

    @Test fun takeoverLeavesOtherOpensRunning() = runBlocking {
        val results = openParallel(listOf("a", "b"), onFailure = { url, error ->
            json("url" to url, "error" to error.message)
        }) { url ->
            browserOperation(url, { url == "a" }, { true }) {
                if (url == "a") cancel()
                yield()
                json("tab" to url)
            }
        }
        assertEquals("Owner took control of tab a", results.getJSONObject(0).getString("error"))
        assertEquals("b", results.getJSONObject(1).getString("tab"))
    }

    @Test fun tabsFollowChatOrLeaseAndExposeHistory() {
        val chat = BrowserOwner("chat", "chat", BrowserAccess.PERSISTENT)
        val run = BrowserOwner("chat", "chat:run", BrowserAccess.EPHEMERAL)
        assertTrue(chat.canAccess(chat.copy(ownerKey = "old"), false))
        assertFalse(chat.canAccess(chat.copy(chatId = "other"), false))
        assertFalse(run.canAccess(chat, false))
        assertFalse(run.canAccess(chat, true))
        assertFalse(chat.canAccess(run, true))
        assertTrue(chat.canAccess(chat, true))
        assertTrue(run.canAccess(run, true))
        assertFalse(run.copy(access = BrowserAccess.NONE).canAccess(run, true))
        val tab = BrowserTabSummary("id", "chat", ephemeral = true, openerId = "parent", canGoForward = true).toJson()
        assertEquals("parent", tab.getString("openerId"))
        assertTrue(tab.getBoolean("ephemeral") && tab.getBoolean("canGoForward") && !tab.getBoolean("canGoBack"))
    }

    @Test fun unattendedLeaseCleanupPreservesInteractiveGuestTabs() {
        assertTrue(matchesEphemeralLease("chat", "chat:run1", runsOnly = true))
        assertFalse(matchesEphemeralLease("chat", "chat", runsOnly = true))
        assertFalse(matchesEphemeralLease("chat", "chat2:run1", runsOnly = true))
        assertTrue(matchesEphemeralLease("chat", "chat", runsOnly = false))
        assertTrue(matchesEphemeralLease("chat", "chat:run1", runsOnly = false))
    }

    @Test fun openBatchPreservesCompletedTabsOnCancellationAndBoundsConcurrency() = runBlocking {
        class FakeTab(val name: String, var ownerControl: Boolean = false, var reserved: Boolean = true)
        val permits = kotlinx.coroutines.sync.Semaphore(2)
        val tabs = List(4) { FakeTab("t$it") }
        val closed = mutableListOf<String>()
        var inFlight = 0
        var peak = 0
        val thirdStarted = CompletableDeferred<Unit>()
        val job = launch {
            openBatch(
                items = tabs.mapIndexed { i, t -> t to "https://example.org/$i" },
                multiUrl = true,
                permits = permits,
                isOwnerControlled = { it.ownerControl },
                closeTab = { closed += it.name },
                releaseReservation = { it.reserved = false },
            ) { tab, url ->
                inFlight++
                if (inFlight > peak) peak = inFlight
                try {
                    when (tab.name) {
                        "t0", "t1" -> {
                            yield()
                            json("tab" to tab.name, "url" to url)
                        }
                        "t2" -> {
                            tab.ownerControl = true
                            thirdStarted.complete(Unit)
                            awaitCancellation()
                        }
                        else -> awaitCancellation()
                    }
                } finally {
                    inFlight--
                }
            }
        }
        withTimeout(2_000) { thirdStarted.await() }
        job.cancelAndJoin()
        assertTrue("Expected peak concurrency <= 2, got $peak", peak <= 2)
        // t0 and t1 finished cleanly; t2 was taken over by owner; only unfinished agent tab t3 closes.
        assertEquals(listOf("t3"), closed)
        assertTrue("All batch reservations must be released on cancel", tabs.none { it.reserved })
    }

    @Test fun openBatchKeepsSuccessfulSiblingsOnPerUrlFailureInOrder() = runBlocking {
        val permits = kotlinx.coroutines.sync.Semaphore(2)
        val closed = mutableListOf<String>()
        val released = mutableListOf<String>()
        val result = openBatch(
            items = listOf("a" to "https://a.test", "b" to "https://b.test", "c" to "https://c.test"),
            multiUrl = true,
            permits = permits,
            isOwnerControlled = { false },
            closeTab = { closed += it },
            releaseReservation = { released += it },
        ) { tab, url ->
            if (tab == "b") throw IllegalStateException("timeout")
            json("tab" to tab, "url" to url)
        }
        assertEquals(3, result.length())
        assertEquals("a", result.getJSONObject(0).getString("tab"))
        assertEquals("timeout", result.getJSONObject(1).getString("error"))
        assertEquals("c", result.getJSONObject(2).getString("tab"))
        assertEquals(listOf("b"), closed)
        assertEquals(listOf("a", "b", "c"), released)
    }
}

@RunWith(RobolectricTestRunner::class)
class BrowserParkingTest {
    private val app = RuntimeEnvironment.getApplication()
    private val browser = Browser.get(app)
    private val owner = BrowserOwner("chat", "chat", BrowserAccess.PERSISTENT)
    private val live = getField<MutableMap<String, Any>>(browser, "live")

    // Supply a local WebView in place of AndroidX multi-profile creation and CDP discovery.
    private fun tab(): Pair<String, WebView> {
        val constructor = Browser::class.java.declaredClasses.single { it.simpleName == "Tab" }
            .declaredConstructors.single().apply { isAccessible = true }
        val tab = constructor.newInstance(browser, owner, PERSISTENT_PROFILE, null, null, null)
        val view = WebView(MutableContextWrapper(app))
        setField(tab, "view", view)
        val id = getField<String>(tab, "id")
        live[id] = tab
        callInstanceMethod<Unit>(tab, "finishOpening")
        return id to view
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    @Test fun operationRestartsGrace() = runBlocking {
        val (id, view) = tab()
        advance(4_000)
        val pending = getField<Job>(live.getValue(id), "parkJob")
        browser.execute(owner, WebAction.HANDOFF, json("tab" to id))
        assertTrue(pending.isCancelled)
        advance(4_999)
        assertEquals(View.VISIBLE, view.visibility)
        advance(1)
        assertEquals(View.GONE, view.visibility)
        assertTrue(shadowOf(view).wasOnPauseCalled())
        browser.closeTab(id)
    }

    @Test fun operationWakesParkedTab() = runBlocking {
        val (id, view) = tab()
        advance(5_000)
        assertEquals(View.GONE, view.visibility)
        browser.execute(owner, WebAction.HANDOFF, json("tab" to id))
        assertEquals(View.VISIBLE, view.visibility)
        assertTrue(shadowOf(view).wasOnResumeCalled())
        browser.closeTab(id)
    }

    @Test fun foregroundStaysAwakeUntilDetached() = runBlocking {
        val (id, view) = tab()
        advance(5_000)
        val container = FrameLayout(app)
        browser.attachToUi(id, app, container)
        assertEquals(View.VISIBLE, view.visibility)
        setField(getField<WebDisplay>(browser, "display"), "root", FrameLayout(app))
        browser.detachFromUi(id, container)
        val pending = getField<Job>(live.getValue(id), "parkJob")
        advance(1_000)
        browser.attachToUi(id, app, container)
        assertTrue(pending.isCancelled)
        advance(5_000)
        assertEquals(View.VISIBLE, view.visibility)
        browser.detachFromUi(id, container)
        advance(5_000)
        assertEquals(View.GONE, view.visibility)
        browser.closeTab(id)
    }

    private class OpenSocket : CdpSession {
        override var isOpen = true
        override suspend fun call(method: String, params: org.json.JSONObject, timeoutMs: Long) = json()
        override fun close() { isOpen = false }
    }

    private fun openRaw(id: String) = RawCdpSession(OpenSocket()).also { setField(live.getValue(id), "rawCdp", it) }

    // Here, as on the phone, org.json is Android's own.
    @Test fun patternsFindUrlsInAndroidJson() = runBlocking {
        val raw = RawCdpSession(OpenSocket())
        raw.onEvent("Network.responseReceived", json("response" to json("url" to "https://example.org/api/orders")))
        for (match in listOf("/\\/api\\//", "https://example.org/api/orders"))
            assertEquals(match, 1, raw.events(match = match).getJSONArray("events").length())
    }

    @Test fun watchedTabStaysAwakeUntilItsTurnIsOver() = runBlocking {
        val (id, view) = tab()
        assertFalse("Nothing enabled", browser.hasOpenRawCdp(owner, id))
        val raw = openRaw(id)
        assertTrue(browser.hasOpenRawCdp(owner, id))
        val seen = mutableListOf<Long>()
        browser.subscribeCdp(owner, id, "w", 0, emptyList(), null, { seen += it.seq }) {}
        advance(20_000)
        assertEquals(View.VISIBLE, view.visibility)
        raw.onEvent("Page.loadEventFired", json())
        browser.unsubscribeCdp(id, "w")
        advance(20_000)
        raw.onEvent("Page.loadEventFired", json())
        assertEquals(listOf(1L), seen)
        assertEquals("The woken turn may still come", View.VISIBLE, view.visibility)
        browser.unpinWatch(id, "w")
        advance(5_000)
        assertEquals(View.GONE, view.visibility)
        browser.closeTab(id)
    }

    @Test fun watchesLearnWhyTheirTabWentAway() = runBlocking {
        suspend fun end(act: suspend (String) -> Unit): CdpWatchEnd {
            val (id, _) = tab()
            val raw = openRaw(id)
            val ended = mutableListOf<CdpWatchEnd>()
            browser.subscribeCdp(owner, id, "w", 0, emptyList(), null, {}) { ended += it }
            act(id)
            advance(1)
            assertFalse(raw.isOpen)
            browser.closeTab(id)
            return ended.single()
        }
        assertEquals(CdpWatchEnd.OwnerControl, end { browser.takeControl(it) })
        assertEquals(CdpWatchEnd.Closed, end { browser.closeTab(it) })
        assertEquals(CdpWatchEnd.Unavailable, end { (live.getValue(it) as WebHost.Client).close(true) })
    }

    private fun info(id: String) = browser.tabs.value.single { it.id == id }

    @Test fun autofillIsForTheOwnerAndTheirAnswerIsToldOnce() = runBlocking {
        val (id, view) = tab()
        browser.execute(owner, WebAction.HANDOFF, json("tab" to id, "reason" to "Sign in"))
        assertEquals("Sign in", info(id).handoffReason)
        assertTrue(info(id).handoffAt > 0)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_YES, view.importantForAutofill)
        browser.takeControl(id)
        assertNull(info(id).handoffReason)
        assertTrue("Taking it isn't giving it back", browser.returnToAgent(id))
        assertFalse(info(id).ownerControl)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, view.importantForAutofill)
        assertFalse(browser.returnToAgent(id))
        browser.takeControl(id)
        assertFalse("Nobody asked", browser.returnToAgent(id))
        browser.closeTab(id)
    }

    @Test fun aCardLendsThePageUntilThePaneCloses() = runBlocking {
        val (id, _) = tab()
        val card = TabCard("card", "chat", "step", id, TabCard.Kind.REVIEW, "Check it", "https://example.org/", "Form", false, 1)
        browser.openCard(card, owner, busy = true)
        assertFalse("Helm is using it", info(id).ownerControl)
        browser.openCard(card, owner, busy = false)
        assertTrue(info(id).ownerControl && info(id).onLoan && !info(id).taken)
        assertEquals(id, browser.selected.value["chat"])
        browser.paneOpened("chat")
        browser.paneClosed("chat")
        browser.paneOpened("chat")
        advance(400)
        assertTrue("Only laid out anew", info(id).onLoan)
        browser.paneClosed("chat")
        advance(400)
        assertFalse(info(id).ownerControl)
        assertNull(browser.selected.value["chat"])

        browser.openCard(card, owner, busy = false)
        browser.takeControl(id)
        browser.returnLoans("chat")
        assertTrue("Taken for good", info(id).taken)
        browser.closeTab(id)
    }

    @Test fun whatArrivesDoesNotTakeThePageAway() = runBlocking {
        val (a, _) = tab()
        val (b, _) = tab()
        browser.select("chat", a)
        browser.execute(owner, WebAction.HANDOFF, json("tab" to b, "reason" to "Sign in"))
        browser.settle("chat", listOf(a, b))
        assertEquals(a, browser.selected.value["chat"])
        browser.closeTab(a)
        browser.settle("chat", listOf(b))
        assertEquals(b, browser.selected.value["chat"])
        browser.closeTab(b)
        browser.settle("chat", emptyList())
        assertNull(browser.selected.value["chat"])
    }

    @Test fun closeTabsCancelsOnlySelectedTimers() = runBlocking {
        val (a, first) = tab()
        val (b, _) = tab()
        val (other, view) = tab()
        val jobs = listOf(a, b).map { getField<Job>(live.getValue(it), "parkJob") }
        browser.closeTabs(listOf(a, b, a, "missing"))
        assertTrue(jobs.all { it.isCancelled })
        assertTrue(shadowOf(first).wasDestroyCalled())
        assertEquals(listOf(other), browser.tabs.value.map { it.id })
        advance(5_000)
        assertEquals(View.GONE, view.visibility)
        browser.closeTab(other)
    }
}
