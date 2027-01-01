package dev.mandel.layer.helm.web

import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal class WebPage(private val session: CdpSession) {
    private val epoch = AtomicLong()
    val generation get() = epoch.get()
    private var snapshot: WebSnapshot? = null
    private val refs = mutableMapOf<WebTarget.Node, String>()
    private var nextRef = 0
    @Volatile private var mainFrameId: String? = null
    @Volatile private var awaitingCommit = false

    fun navigationStarted() {
        awaitingCommit = true
        epoch.incrementAndGet()
    }

    fun event(name: String, params: JSONObject) {
        when (name) {
            "Page.frameNavigated" -> {
                val frame = params.optJSONObject("frame") ?: return
                if (frame.has("parentId")) return
                mainFrameId = frame.getString("id")
                epoch.incrementAndGet()
                awaitingCommit = false
            }
            "Page.navigatedWithinDocument" -> {
                if (params.optString("frameId") != mainFrameId) return
                awaitingCommit = false
            }
        }
    }

    suspend fun navigate(url: String) {
        val (method, params) = when (url) {
            "reload" -> "Page.reload" to JSONObject()
            "back", "forward" -> {
                val history = session.call("Page.getNavigationHistory")
                val index = history.getInt("currentIndex") + if (url == "back") -1 else 1
                val entry = history.getJSONArray("entries").optJSONObject(index) ?: error("Cannot go $url")
                "Page.navigateToHistoryEntry" to json("entryId" to entry.getInt("id"))
            }
            else -> "Page.navigate" to json("url" to validateHttpUrl(url))
        }
        navigationStarted()
        try {
            val result = session.call(method, params)
            check(!result.has("errorText")) { result.optString("errorText") }
        } catch (e: Throwable) {
            awaitingCommit = false
            throw e
        }
        waitReady()
    }

    private suspend fun evaluate(expression: String) = session.call("Runtime.evaluate",
        json("expression" to expression, "returnByValue" to true)).getJSONObject("result").opt("value")

    suspend fun waitReady(timeoutMs: Long = 10_000): Boolean = withTimeoutOrNull(timeoutMs) {
        var ready = false
        while (!ready) {
            ready = !awaitingCommit && try {
                evaluate("(''+document.readyState).slice(0,32)") in listOf("interactive", "complete")
            } catch (_: CdpError) { false }
            if (!ready) delay(50)
        }
        true
    } ?: false

    suspend fun frameTree(): JSONObject {
        val version = generation
        val tree = session.call("Page.getFrameTree").getJSONObject("frameTree")
        if (generation == version) mainFrameId = tree.getJSONObject("frame").getString("id")
        return tree
    }

    private suspend fun capture(): WebSnapshot {
        val version = generation
        val frames = mutableListOf<AxFrame>()
        suspend fun collect(tree: JSONObject, child: Boolean) {
            val id = tree.getJSONObject("frame").getString("id")
            val params = json("frameId" to id)
            val owner = if (child) session.call("DOM.getFrameOwner", params).getInt("backendNodeId") else null
            frames += AxFrame(id, session.call("Accessibility.getFullAXTree", params).getJSONArray("nodes"), owner)
            tree.optJSONArray("childFrames")?.objects()?.forEach {
                runCatching { collect(it, true) }.onFailure { e ->
                    if (e !is CdpError) throw e
                }
            }
        }
        collect(frameTree(), false)
        check(generation == version) { "Page changed during snapshot — call web.see(tab) again" }
        refs.keys.removeAll { it.generation != version }
        return WebSnapshot(frames, version) { refs.getOrPut(it) { "@${++nextRef}" } }.also { snapshot = it }
    }

    private suspend fun stableSnapshot(): WebSnapshot {
        val start = System.nanoTime()
        var pause = 150L
        while (true) {
            try {
                return capture()
            } catch (e: Exception) {
                val transient = when (e) {
                    is CdpError -> isTransient(e.message.orEmpty())
                    is IllegalStateException -> e.message.orEmpty().startsWith("Page changed during snapshot")
                    else -> false
                }
                if (!transient || (System.nanoTime() - start) / 1_000_000 + pause > 3000) throw e
                delay(pause)
                pause = (pause + 50).coerceAtMost(300)
            }
        }
    }

    suspend fun see(opts: JSONObject = JSONObject(), emptySettleMs: Long = 1_500L): String {
        val maxChars = opts.optInt("maxChars", 12_000)
        val within = opts.optString("within").ifEmpty { null }
        val around = opts.optString("around").ifEmpty { null }
        var rendered = stableSnapshot().render(maxChars, within, around)
        // Freshly opened SPAs often reach readyState="interactive"/"complete" before mounting any AX nodes.
        if (rendered.isBlank() && within == null && around == null && maxChars > 0 && emptySettleMs > 0) {
            val start = System.nanoTime()
            while (rendered.isBlank() && (System.nanoTime() - start) / 1_000_000 < emptySettleMs) {
                delay(150)
                rendered = stableSnapshot().render(maxChars, null, null)
            }
        }
        return rendered
    }

    private suspend fun tree(query: Any): WebSnapshot {
        webRef(query)?.let { ref ->
            return snapshot?.takeIf { it.generation == generation } ?: stale(ref)
        }
        if (query is JSONObject && (query.has("css") || query.has("x"))) return WebSnapshot(emptyList(), generation)
        return stableSnapshot()
    }

    private suspend fun css(selector: String): List<Int> {
        val root = session.call("DOM.getDocument").getJSONObject("root").getInt("nodeId")
        val ids = session.call("DOM.querySelectorAll", json("nodeId" to root, "selector" to selector)).getJSONArray("nodeIds")
        return (0 until ids.length()).map { ids.getInt(it) }
    }

    suspend fun find(query: Any, opts: JSONObject = JSONObject()): JSONArray {
        val tree = tree(query)
        val result = JSONArray()
        val limit = opts.optInt("limit", 50).coerceIn(1, 500)
        for (match in tree.findAll(query).take(limit)) when (match) {
            is WebTarget.Node -> result.put(tree.describe(match))
            is WebTarget.Css -> css(match.selector).take(limit).forEach { result.put(query) }
            is WebTarget.Point -> if (hit(match) > 0) result.put(query)
        }
        return result
    }

    private fun isTransient(message: String): Boolean =
        !message.contains("selector", true) && listOf("Cannot find context", "Execution context",
            "context destroyed", "No node with given id", "No node found at given location",
            "Could not find node", "Frame", "detached",
            "Inspected target navigated", "Page changed during snapshot").any { message.contains(it, true) }

    suspend fun wait(query: Any, seconds: Double = 10.0): JSONArray =
        withTimeoutOrNull((seconds.coerceIn(0.01, 120.0) * 1000).toLong()) {
            suspend fun poll() = try {
                find(query)
            } catch (e: CdpError) {
                if (!isTransient(e.message.orEmpty())) throw e
                JSONArray()
            } catch (e: IllegalStateException) {
                if (!e.message.orEmpty().startsWith("Page changed during snapshot")) throw e
                JSONArray()
            }
            var result = poll()
            var pause = 50L
            while (result.length() == 0) {
                delay(pause)
                pause = (pause * 2).coerceAtMost(300)
                result = poll()
            }
            result
        } ?: JSONArray()

    private suspend fun hit(point: WebTarget.Point): Int {
        val viewport = session.call("Page.getLayoutMetrics").optJSONObject("cssLayoutViewport")
        val x = point.x + (viewport?.optDouble("pageX", 0.0) ?: 0.0)
        val y = point.y + (viewport?.optDouble("pageY", 0.0) ?: 0.0)
        return session.call("DOM.getNodeForLocation",
            json("x" to x.roundToInt(), "y" to y.roundToInt())).getInt("backendNodeId")
    }

    private suspend fun backend(target: WebTarget): Int = when (target) {
        is WebTarget.Node -> target.backendDOMNodeId
        is WebTarget.Css -> {
            val id = css(target.selector).firstOrNull() ?: error("No matching CSS element")
            session.call("DOM.describeNode", json("nodeId" to id)).getJSONObject("node").getInt("backendNodeId")
        }
        is WebTarget.Point -> hit(target)
    }

    private suspend fun center(target: Any, checkHit: Boolean): WebTarget.Point {
        val canRetry = webRef(target) == null
        var attempts = 0
        while (true) {
            try {
                val resolved = tree(target).resolve(target, generation)
                if (resolved is WebTarget.Point) return resolved
                val id = backend(resolved)
                val params = json("backendNodeId" to id)
                session.call("DOM.scrollIntoViewIfNeeded", params)
                val quad = try {
                    session.call("DOM.getContentQuads", params).optJSONArray("quads")?.optJSONArray(0)
                } catch (_: CdpError) { null }
                    ?: session.call("DOM.getBoxModel", params).getJSONObject("model").getJSONArray("content")
                fun axis(i: Int) = (0..3).sumOf { quad.getDouble(i + it * 2) } / 4
                val point = WebTarget.Point(axis(0), axis(1))
                if (checkHit) {
                    val actual = hit(point)
                    if (actual != id || session.call("DOM.describeNode", params).getJSONObject("node").optInt("nodeType") == 3) {
                        check(related(id, actual)) { "Target covered by another element — check for an overlay or banner" }
                    }
                }
                return point
            } catch (e: CdpError) {
                if (!isTransient(e.message.orEmpty())) throw e
                if (canRetry && ++attempts <= 1) {
                    delay(80)
                    continue
                }
                error("Element detached — call web.see(tab) for fresh refs")
            }
        }
    }

    private suspend fun related(target: Int, hit: Int): Boolean {
        suspend fun resolve(id: Int) = session.call("DOM.resolveNode",
            json("backendNodeId" to id, "objectGroup" to "hit")).getJSONObject("object").getString("objectId")
        try {
            val result = session.call("Runtime.callFunctionOn", json("objectId" to resolve(target),
                "arguments" to JSONArray().put(json("objectId" to resolve(hit))), "returnByValue" to true,
                "functionDeclaration" to """
                    function(hit) {
                      function contains(root, el) {
                        for (; el; el = el.assignedSlot || el.parentNode || el.host)
                          if (el === root) return true;
                        return false;
                      }
                      return contains(this, hit) || contains(hit, this);
                    }
                """.trimIndent()))
            return result.getJSONObject("result").optBoolean("value")
        } catch (_: CdpError) {
            return false // Different execution contexts cannot share object references.
        } finally {
            release("hit")
        }
    }

    private suspend fun release(group: String) = withContext(NonCancellable) {
        runCatching { session.call("Runtime.releaseObjectGroup", json("objectGroup" to group), 1000) }
    }

    private suspend fun action(block: suspend () -> Unit): JSONObject {
        val before = generation
        block()
        delay(120)
        val info = runCatching { evaluate("({url:(''+location.href).slice(0,4096),title:(''+document.title).slice(0,512)})") }
            .onFailure { if (it is CancellationException) throw it }.getOrNull() as? JSONObject
            ?: return json("url" to "", "title" to "", "navigated" to true)
        return info.put("navigated", generation != before)
    }

    suspend fun click(target: Any) = action {
        val point = center(target, true)
        suspend fun dispatch(type: String) {
            val event = json("type" to type, "x" to point.x, "y" to point.y)
            if (type != "mouseMoved") event.put("button", "left").put("clickCount", 1)
            session.call("Input.dispatchMouseEvent", event)
        }
        dispatch("mouseMoved")
        var pressed = false
        try {
            pressed = true
            dispatch("mousePressed")
        } finally {
            if (pressed) withContext(NonCancellable) {
                withTimeoutOrNull(1000) { runCatching { dispatch("mouseReleased") } }
            }
        }
    }

    suspend fun type(target: Any, text: String, append: Boolean = false, enter: Boolean = false) = action {
        val id = backend(tree(target).resolve(target, generation))
        session.call("Emulation.setFocusEmulationEnabled", json("enabled" to true))
        session.call("DOM.focus", json("backendNodeId" to id))
        if (!append) {
            session.call("Input.dispatchKeyEvent", json("type" to "rawKeyDown", "key" to "a",
                "code" to "KeyA", "windowsVirtualKeyCode" to 65, "modifiers" to 2, "commands" to JSONArray().put("selectAll")))
            session.call("Input.dispatchKeyEvent", json("type" to "keyUp", "key" to "a", "code" to "KeyA"))
            press("Backspace")
        }
        session.call("Input.insertText", json("text" to text))
        if (enter) press("Enter")
    }

    private suspend fun press(key: String) {
        val codes = mapOf("Enter" to 13, "Escape" to 27, "Tab" to 9, "Backspace" to 8, "Delete" to 46,
            "ArrowUp" to 38, "ArrowDown" to 40, "ArrowLeft" to 37, "ArrowRight" to 39,
            "PageUp" to 33, "PageDown" to 34, "Space" to 32)
        val value = if (key == "Space") " " else key
        val code = codes[key] ?: run {
            require(value.codePointCount(0, value.length) == 1 && !Character.isISOControl(value.codePointAt(0))) {
                "Unsupported key"
            }
            if (value[0] !in 'a'..'z' && value[0] !in 'A'..'Z' && value[0] !in '0'..'9') {
                session.call("Input.insertText", json("text" to value))
                return
            }
            value[0].uppercaseChar().code
        }
        val text = if (key == "Enter") "\r" else value.takeIf { it.length == 1 }
        for (down in listOf(true, false)) session.call("Input.dispatchKeyEvent", json(
            "type" to if (down) "keyDown" else "keyUp", "key" to value, "windowsVirtualKeyCode" to code,
            "text" to text?.takeIf { down }))
    }

    suspend fun key(key: String) = action { press(key) }

    suspend fun scroll(dy: Int, target: Any? = null) = action {
        if (target == null) evaluate("void window.scrollBy(0,$dy)")
        else {
            val p = center(target, false)
            session.call("Input.dispatchMouseEvent", json("type" to "mouseWheel", "x" to p.x, "y" to p.y,
                "deltaX" to 0, "deltaY" to dy))
        }
    }

    suspend fun eval(expression: String, arg: Any? = null, isFunction: Boolean = false, timeoutMs: Long = 10_000): Any {
        var inCallFunction = false
        try {
            return withTimeout(timeoutMs) {
                suspend fun runtime(method: String, params: JSONObject): JSONObject {
                    val reply = session.call(method, params, timeoutMs)
                    reply.optJSONObject("exceptionDetails")?.let {
                        val message = it.optJSONObject("exception")?.optString("description") ?: it.optString("text")
                        error(message + if (isFunction && "ReferenceError" in message) " — pass external values via arg" else "")
                    }
                    return reply.getJSONObject("result")
                }
                val remote = runtime("Runtime.evaluate", json(
                    "expression" to if (isFunction) "globalThis" else expression,
                    "timeout" to timeoutMs.toDouble(), "awaitPromise" to !isFunction, "returnByValue" to false,
                    "allowUnsafeEvalBlockedByCSP" to true, "objectGroup" to "helm"))
                if (!remote.has("objectId")) {
                    val value = remote.opt("value") ?: JSONObject.NULL
                    if (value is String) check(JSONObject.quote(value).toByteArray().size <= 65536) { "Result exceeds 64 KiB" }
                    return@withTimeout value
                }
                val value = if (isFunction) "await ($expression\n)(__arg)" else "this"
                val declaration = """
                    async function(__arg) {
                      const __json = '' + (JSON.stringify($value) ?? 'null');
                      if (new TextEncoder().encode(__json).length > 65536) throw Error('Result exceeds 64 KiB');
                      return __json.slice(0, 65537);
                    }
                """.trimIndent()
                val params = json("objectId" to remote.getString("objectId"), "functionDeclaration" to declaration,
                    "awaitPromise" to true, "returnByValue" to true)
                if (isFunction) params.put("arguments", JSONArray().put(json("value" to (arg ?: JSONObject.NULL))))
                inCallFunction = true
                val raw = runtime("Runtime.callFunctionOn", params).getString("value")
                inCallFunction = false
                parseBoundedJson(raw)
            }
        } catch (e: CancellationException) {
            if (inCallFunction) withContext(NonCancellable) {
                runCatching { session.call("Runtime.terminateExecution", timeoutMs = 1000) }
            }
            throw e
        } finally {
            release("helm")
        }
    }

    private fun parseBoundedJson(raw: String): Any {
        check(raw.toByteArray().size <= 65_536) { "Result exceeds 64 KiB" }
        var depth = 0
        var inString = false
        var escaped = false
        for (c in raw) {
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '[', '{' -> check(++depth <= 64) { "Result exceeds maximum JSON nesting depth" }
                ']', '}' -> depth = (depth - 1).coerceAtLeast(0)
            }
        }
        return try {
            JSONTokener(raw).nextValue()
        } catch (_: StackOverflowError) {
            error("Result exceeds maximum JSON nesting depth")
        }
    }

    suspend fun screenshot(fullPage: Boolean = false): ByteArray {
        val params = json("format" to "jpeg", "quality" to 75, "captureBeyondViewport" to fullPage)
        if (fullPage) {
            val size = session.call("Page.getLayoutMetrics").getJSONObject("cssContentSize")
            val w = size.getDouble("width")
            val h = size.getDouble("height")
            val scale = minOf(1.0, 4096.0 / maxOf(w, h))
            params.put("clip", json("x" to 0, "y" to 0, "width" to w, "height" to h, "scale" to scale))
        }
        return Base64.getDecoder().decode(session.call("Page.captureScreenshot", params).getString("data"))
    }
}
