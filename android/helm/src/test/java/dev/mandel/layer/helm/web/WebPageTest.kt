package dev.mandel.layer.helm.web

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WebPageTest {
    private class Fake : CdpSession {
        override val isOpen = true
        override fun close() {}
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val methods get() = calls.map { it.first }
        var ready = "loading"
        var hit = 1
        var viewport = JSONObject()
        var box = false
        var before: (String) -> Unit = {}
        var role = "button"
        var emptyAxCalls = 0
        var evaluate: suspend () -> JSONObject = { json("result" to json("value" to "42")) }
        override suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            currentCoroutineContext().ensureActive()
            calls += method to params
            before(method)
            val quad = JSONArray("[0,0,40,0,40,20,0,20]")
            return when (method) {
                "Page.getNavigationHistory" -> json("currentIndex" to 1,
                    "entries" to JSONArray(listOf(7, 8, 9).map { json("id" to it) }))
                "Page.getFrameTree" -> json("frameTree" to json("frame" to json("id" to "main"),
                    "childFrames" to JSONArray().put(json("frame" to json("id" to "sub")))))
                "DOM.getFrameOwner" -> json("backendNodeId" to 2)
                "Accessibility.getFullAXTree" -> json("nodes" to if (emptyAxCalls > 0) {
                    emptyAxCalls--
                    JSONArray()
                } else if (params.getString("frameId") == "main")
                    nodes(ax(1, role, "Go"), ax(2, "Iframe")) else nodes(ax(3, "textbox", "Search")))
                "Runtime.evaluate" -> json("result" to when (params.getString("expression")) {
                    "(''+document.readyState).slice(0,32)" -> json("value" to ready)
                    "42" -> json("value" to 42)
                    "while(true){}" -> awaitCancellation()
                    "document.body", "globalThis" -> json("objectId" to "window")
                    else -> json("value" to json("url" to "https://example.org/", "title" to "Example"))
                })
                "DOM.getContentQuads" -> if (box) throw CdpError("no quads") else json("quads" to JSONArray().put(quad))
                "DOM.getBoxModel" -> json("model" to json("content" to quad))
                "DOM.getNodeForLocation" -> json("backendNodeId" to hit)
                "DOM.resolveNode" -> json("object" to json("objectId" to params.getInt("backendNodeId").toString()))
                "DOM.describeNode" -> json("node" to json("backendNodeId" to 1, "nodeType" to if (role == "StaticText") 3 else 1))
                "DOM.getDocument" -> json("root" to json("nodeId" to 11))
                "DOM.querySelectorAll" -> json("nodeIds" to JSONArray().put(12))
                "Runtime.callFunctionOn" -> evaluate()
                "Page.getLayoutMetrics" -> json("cssLayoutViewport" to viewport, "cssContentSize" to json("width" to 6000, "height" to 50000, "x" to 0, "y" to 0))
                "Page.captureScreenshot" -> json("data" to "/9j/2Q==")
                else -> JSONObject()
            }
        }
    }

    private val fake = Fake()
    private val page = WebPage(fake)

    @Test fun numericClickReusesSnapshotAndRejectsStaleRefs() = runBlocking {
        page.see()
        val before = fake.methods.size
        page.click(1)
        assertFalse("Page.getFrameTree" in fake.methods.drop(before))
        assertTrue("Input.dispatchMouseEvent" in fake.methods)
        page.navigationStarted()
        assertTrue(runCatching { page.find(1.0) }.exceptionOrNull()?.message.orEmpty().contains("stale ref"))
    }

    @Test fun seeAndNonRefLookupRetryDuringNavigation() = runBlocking {
        var attempts = 0
        fake.before = { method ->
            if (method == "Page.getFrameTree") when (++attempts) {
                1 -> page.navigationStarted()
                3 -> throw CdpError("Execution context was destroyed")
            }
        }
        assertTrue(page.see().contains("Go"))
        assertEquals(1, page.find("Go").length())
        assertEquals(4, attempts)
    }

    @Test fun historyNavigationAndReloadWaitForCommit() = runBlocking {
        fake.ready = "complete"
        for ((url, entry) in listOf("back" to 7, "forward" to 9, "reload" to null)) {
            fake.calls.clear()
            val navigation = launch(start = CoroutineStart.UNDISPATCHED) { page.navigate(url) }
            if (entry == null) assertEquals(listOf("Page.reload"), fake.methods)
            else {
                assertEquals(listOf("Page.getNavigationHistory", "Page.navigateToHistoryEntry"), fake.methods)
                assertEquals(entry, fake.calls.last().second.getInt("entryId"))
            }
            page.event("Page.frameNavigated", json("frame" to json("id" to "main")))
            navigation.join()
            assertEquals("Runtime.evaluate", fake.methods.last())
        }
    }

    @Test fun waitsForCommitAndReadyStateWithDeadline() = runBlocking {
        page.navigationStarted()
        assertFalse(page.waitReady(60))
        assertTrue(fake.calls.isEmpty())
        page.event("Page.frameNavigated", json("frame" to json("id" to "main")))
        launch { delay(75); fake.ready = "interactive" }
        assertTrue(page.waitReady(1000))
        assertTrue(fake.calls.size >= 2)
    }

    @Test fun framesFindWaitAndStaleRefs() = runBlocking {
        assertTrue(page.see().contains("@3 textbox Search"))
        assertEquals(1, page.find("Search").length())
        assertEquals(1, page.find("/^search/i").length())
        assertEquals(1, page.wait("/^Go$/", 1.0).length())
        assertEquals(0, page.wait("absent", 0.08).length())
        // Same-document SPA replaceState/pushState keeps live DOM refs valid.
        page.event("Page.navigatedWithinDocument", json("frameId" to "main"))
        assertEquals("Example", page.click("@1").getString("title"))
        // Full document navigation invalidates prior refs.
        page.event("Page.frameNavigated", json("frame" to json("id" to "main")))
        val failure = runCatching { page.click("@1") }.exceptionOrNull()
        assertEquals("stale ref @1 — call web.see(tab) for fresh refs", failure?.message)
        assertTrue(page.see().contains("@4 button Go"))
    }

    @Test fun scrollHitTestAndTrustedClick() = runBlocking {
        page.see()
        fake.calls.clear()
        fake.viewport = json("pageX" to 23.6, "pageY" to 200.2)
        val result = page.click("@1")
        assertFalse(result.getBoolean("navigated"))
        assertEquals("Example", result.getString("title"))
        assertEquals(listOf("DOM.scrollIntoViewIfNeeded", "DOM.getContentQuads", "Page.getLayoutMetrics",
            "DOM.getNodeForLocation"), fake.methods.take(4))
        val hit = fake.calls.single { it.first == "DOM.getNodeForLocation" }.second
        assertEquals(44, hit.getInt("x"))
        assertEquals(210, hit.getInt("y"))
        val events = fake.calls.filter { it.first == "Input.dispatchMouseEvent" }.map { it.second }
        assertEquals(listOf("mouseMoved", "mousePressed", "mouseReleased"), events.map { it.getString("type") })
        assertTrue(events.all { it.getInt("x") == 20 && it.getInt("y") == 10 })
    }

    @Test fun cancellationAfterPressStillReleases() = runBlocking {
        val click = launch {
            fake.before = {
                if (it == "Input.dispatchMouseEvent" && fake.calls.last().second.getString("type") == "mousePressed")
                    cancel()
            }
            page.click("Go")
        }
        click.join()
        assertTrue(click.isCancelled)
        assertEquals("mouseReleased", fake.calls.last().second.getString("type"))
    }

    @Test fun invalidSelectorFailsOnFirstAttempt() = runBlocking {
        val invalid = CdpError("not a valid selector")
        fake.before = { if (it == "DOM.querySelectorAll") throw invalid }
        val error = runCatching { page.wait(json("css" to "["), 1.0) }.exceptionOrNull()
        assertTrue(error is CdpError)
        assertEquals(invalid.message, error?.message)
        assertEquals(1, fake.methods.count { it == "DOM.querySelectorAll" })
    }

    @Test fun cssBoxFallbackRejectsOverlay() = runBlocking {
        fake.box = true
        fake.hit = 88
        val error = runCatching { page.click(json("css" to "button")) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("covered"))
        assertTrue("DOM.getBoxModel" in fake.methods)
        assertFalse("Input.dispatchMouseEvent" in fake.methods)
    }

    @Test fun focusReplaceEnterAndAppend() = runBlocking {
        page.type("Search", "hello", enter = true)
        val input = fake.methods.indexOf("Input.insertText")
        assertTrue(fake.methods.indexOf("DOM.focus") in 0 until input)
        assertTrue(fake.calls.single { it.first == "Emulation.setFocusEmulationEnabled" }.second.getBoolean("enabled"))
        assertEquals("hello", fake.calls[input].second.getString("text"))
        assertEquals("Backspace", fake.calls[input - 1].second.getString("key"))
        assertEquals("Enter", fake.calls[input + 1].second.getString("key"))
        fake.calls.clear()
        page.type(json("x" to 5, "y" to 7), "!", append = true)
        assertFalse("Input.dispatchKeyEvent" in fake.methods)
    }

    @Test fun evalArgumentsAreDataAndCapRunsInPage() = runBlocking {
        val arg = json("text" to "'); secret(); //")
        assertEquals(42, page.eval("x => x", arg, true))
        val params = fake.calls.single { it.first == "Runtime.callFunctionOn" }.second
        val js = params.getString("functionDeclaration")
        assertFalse(js.contains("secret") || js.contains("eval"))
        assertTrue(js.contains("x => x"))
        assertTrue(js.contains("TextEncoder") && js.contains("65536"))
        assertTrue(params.getBoolean("awaitPromise"))
        assertEquals(arg, params.getJSONArray("arguments").getJSONObject(0).get("value"))
    }

    @Test fun evalHintsAndTimeoutCleanup() = runBlocking {
        fake.evaluate = { json("exceptionDetails" to json("exception" to json("description" to "ReferenceError: missing"))) }
        val error = runCatching { page.eval("() => missing", isFunction = true) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("pass external values via arg"))
        fake.evaluate = { awaitCancellation() }
        val timeout = runCatching { page.eval("while(true){}", timeoutMs = 50) }.exceptionOrNull()
        assertTrue(timeout is TimeoutCancellationException)
        assertFalse("Runtime.terminateExecution" in fake.methods)
        assertEquals(50.0, fake.calls.last { it.first == "Runtime.evaluate" }.second.getDouble("timeout"), 0.0)
    }

    @Test fun directEvaluationReturnsPrimitivesAndCapsRemoteObjects() = runBlocking {
        assertEquals(42, page.eval("42"))
        val params = fake.calls.first().second
        assertEquals("42", params.getString("expression"))
        assertTrue(params.getBoolean("awaitPromise") && params.getBoolean("allowUnsafeEvalBlockedByCSP"))
        assertFalse(params.getBoolean("returnByValue"))
        assertFalse("Runtime.callFunctionOn" in fake.methods)
        page.eval("document.body")
        val js = fake.calls.single { it.first == "Runtime.callFunctionOn" }.second.getString("functionDeclaration")
        assertTrue("JSON.stringify(this)" in js && "65536" in js)
    }

    @Test fun textParentAndShadowDescendantPassHitTest() = runBlocking {
        for (role in listOf("StaticText", "button")) {
            fake.calls.clear()
            fake.role = role
            fake.hit = 99
            fake.evaluate = { json("result" to json("value" to true)) }
            page.click("Go")
            val params = fake.calls.single { it.first == "Runtime.callFunctionOn" }.second
            assertEquals("1", params.getString("objectId"))
            assertEquals("99", params.getJSONArray("arguments").getJSONObject(0).getString("objectId"))
            val js = params.getString("functionDeclaration")
            assertTrue("el.parentNode || el.host" in js && "contains(this, hit) || contains(hit, this)" in js)
            assertTrue("Input.dispatchMouseEvent" in fake.methods)
        }
    }

    @Test fun subframesCannotCommitOrInvalidateMainFrame() = runBlocking {
        page.see()
        fun ad() {
            page.event("Page.frameNavigated", json("frame" to json("id" to "sub", "parentId" to "main")))
            page.event("Page.navigatedWithinDocument", json("frameId" to "sub"))
        }
        ad()
        assertEquals(1, page.find("@1").length())
        page.navigationStarted()
        fake.ready = "complete"
        ad()
        assertFalse(page.waitReady(60))
        page.event("Page.navigatedWithinDocument", json("frameId" to "main"))
        assertTrue(page.waitReady(100))
    }

    @Test fun waitRetriesNavigationAndSkipsMissingChild() = runBlocking {
        var attempts = 0
        fake.before = {
            if (it == "Page.getFrameTree" && ++attempts == 1) throw CdpError("context destroyed")
            if (it == "DOM.getFrameOwner") {
                if (attempts == 2) page.event("Page.frameNavigated", json("frame" to json("id" to "main")))
                throw CdpError("frame detached")
            }
        }
        assertEquals(1, page.wait("Go", 2.0).length())
        assertEquals(3, attempts)
    }

    @Test fun punctuationAndLostContextAfterDispatch() = runBlocking {
        fake.before = { if (it == "Runtime.evaluate") throw CdpError("context destroyed") }
        val result = page.key(".")
        assertEquals(".", fake.calls.first().second.getString("text"))
        assertEquals(listOf("Input.insertText", "Runtime.evaluate"), fake.methods)
        assertTrue(result.getBoolean("navigated"))
        assertEquals("", result.getString("url"))
        assertEquals("", result.getString("title"))
    }

    @Test fun jpegAndFullPageClip() = runBlocking {
        assertArrayEquals(byteArrayOf(-1, -40, -1, -39), page.screenshot(true))
        val params = fake.calls.last().second
        assertEquals("jpeg", params.getString("format"))
        assertEquals(75, params.getInt("quality"))
        val clip = params.getJSONObject("clip")
        assertEquals(6000, clip.getInt("width"))
        assertEquals(50000, clip.getInt("height"))
        assertEquals(4096.0 / 50000, clip.getDouble("scale"), 0.0)
    }

    @Test fun specialAndPrintableKeysAndWheel() = runBlocking {
        page.key("PageDown")
        page.key("x")
        val keys = fake.calls.filter { it.first == "Input.dispatchKeyEvent" }.map { it.second }
        assertEquals(listOf("keyDown", "keyUp", "keyDown", "keyUp"), keys.map { it.getString("type") })
        assertEquals(34, keys.first().getInt("windowsVirtualKeyCode"))
        assertEquals("x", keys[2].getString("text"))
        page.scroll(200, json("x" to 10, "y" to 25))
        val wheel = fake.calls.single { it.first == "Input.dispatchMouseEvent" }.second
        assertEquals("mouseWheel", wheel.getString("type"))
        assertEquals(200, wheel.getInt("deltaY"))
    }

    @Test fun evalEnforcesKotlinSizeDepthAndTerminatesHungFunction() = runBlocking {
        fake.evaluate = { json("result" to json("value" to "[".repeat(100) + "]".repeat(100))) }
        val deep = runCatching { page.eval("document.body") }.exceptionOrNull()
        assertTrue(deep is IllegalStateException && deep.message!!.contains("nesting depth"))

        fake.evaluate = { json("result" to json("value" to "\"" + "a".repeat(70_000) + "\"")) }
        val big = runCatching { page.eval("document.body") }.exceptionOrNull()
        assertTrue(big is IllegalStateException && big.message!!.contains("64 KiB"))

        fake.calls.clear()
        fake.evaluate = { awaitCancellation() }
        val hung = runCatching { page.eval("() => { while (true) {} }", isFunction = true, timeoutMs = 40) }.exceptionOrNull()
        assertTrue(hung is TimeoutCancellationException)
        assertTrue("Runtime.terminateExecution" in fake.methods)
    }

    @Test fun clickRetriesTransientNoNodeFoundAtLocationForQueriesAndTranslatesError() = runBlocking {
        var hitCalls = 0
        fake.before = {
            if (it == "DOM.getNodeForLocation" && ++hitCalls == 1) {
                throw CdpError("""{"code":-32000,"message":"No node found at given location"}""")
            }
        }
        val ok = page.click("Go")
        assertEquals(2, hitCalls)
        assertTrue(ok.has("url"))

        fake.before = {
            if (it == "DOM.getNodeForLocation") {
                throw CdpError("""{"code":-32000,"message":"No node found at given location"}""")
            }
        }
        val err = runCatching { page.click("Go") }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertTrue("Element detached" in err!!.message!!)
    }

    @Test fun seeSettlesBrieflyWhenFreshSpaAxTreeIsInitiallyEmpty() = runBlocking {
        // Two frames per snapshot: 2 empty snapshots = 4 empty getFullAXTree calls, then hydrated content appears.
        fake.emptyAxCalls = 4
        val text = page.see(emptySettleMs = 800)
        assertTrue("Expected hydrated AX content after settle: $text", text.contains("Go"))
        assertEquals(6, fake.methods.count { it == "Accessibility.getFullAXTree" })

        // Truly empty page returns "" after the short settle deadline instead of hanging.
        fake.emptyAxCalls = 100
        assertEquals("", page.see(emptySettleMs = 200))
    }
}
