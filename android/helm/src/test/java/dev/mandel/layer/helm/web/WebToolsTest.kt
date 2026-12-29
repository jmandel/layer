package dev.mandel.layer.helm.web

import dev.mandel.layer.helm.Tools
import dev.mandel.layer.helm.TurnAuthority
import kotlinx.coroutines.*
import dev.mandel.layer.helm.needsBrowser
import dev.mandel.layer.helm.shouldTrimBrowser
import org.junit.Assert.*
import org.junit.Test

class WebToolsTest {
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
                authority == TurnAuthority.Interactive -> BrowserAccess.PERSISTENT
                authority in setOf(TurnAuthority.Child, TurnAuthority.Routine, TurnAuthority.Resumption) -> BrowserAccess.EPHEMERAL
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
        val mutations = "open goto click type key scroll eval handoff close".split(" ")
        val reads = "tabs see find wait look".split(" ")
        assertEquals((reads + mutations).toSet(), WebTools.actions.keys)
        var count = 0
        val backend = WebBrowserBackend { _, action, _ -> count++; action.name.lowercase() }
        for (name in WebTools.actions.keys) {
            val args = json("action" to name, "text" to "secret", "url" to "https://secret.test/")
            assertEquals(if (name in mutations) "web.$name" else null, WebTools.stepLabel(args))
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
        val urls = listOf("https://a.test", "https://b.test")
        for (invalid in listOf(emptyList(), urls + "file:///bad", urls + urls + urls))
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
}
