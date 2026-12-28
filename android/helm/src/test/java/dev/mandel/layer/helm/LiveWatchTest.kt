package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.IHelmServer
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveWatchTest {
    private fun options() = JSONObject().put("purpose", "Waiting").put("on", JSONObject().put("screen", true)).put("code", "return false")

    @Test fun initialStateIsAPrivateBoundedJsonSnapshot() = runBlocking {
        assertEquals("{}", LiveWatchSpec.parse(options()).initialState)
        for (bad in listOf(JSONObject.NULL, "{}", 1, org.json.JSONArray(), JSONObject().put("x", "é".repeat(32768))))
            assertTrue(runCatching { LiveWatchSpec.parse(options().put("state", bad)) }.isFailure)
        val seed = JSONObject("""{"baseline":{"count":12}}""")
        val spec = LiveWatchSpec.parse(options().put("state", seed)
            .put("code", "return ++state.baseline.count === 13 ? false : {count:state.baseline.count}"))
        seed.getJSONObject("baseline").put("count", 0)
        val runtime = LiveWatchRuntime(spec, { _, _ -> }, { _, _, _ -> error("file") },
            { error("recent") }, evaluate = WatchProbe::evaluate)
        assertNull(runtime.check(event("start"), sample))
        assertEquals(14, JSONObject(runtime.check(event("screen"), sample)!!).getInt("count"))
    }

    @Test fun bridgeRejectsLossyStateBeforeSerialization() = runBlocking {
        var calls = 0
        val js = JsSession({ java.io.File("src/main/assets/prelude.js").readText() }) { _, _ -> calls++; "{}" }
        try {
            for (state in listOf("{x:NaN}", "{x:Infinity}", "{x:undefined}", "{x:new Date()}", "{get x(){return 1}}")) {
                js.run("""live.watch({purpose:"Test", on:{screen:true}, state:$state, code:"return false"})""", 3000) {}
                assertTrue(state, js.failed)
            }
            assertEquals(0, calls)
        } finally { js.close() }
    }

    @Test fun defaultsAndStrictLimits() {
        assertEquals(300, LiveWatchSpec.parse(options()).seconds)
        for (n in listOf(5, 600)) assertEquals(n, LiveWatchSpec.parse(options().put("timeoutSeconds", n)).seconds)
        for (v in listOf(4, 601, "10", 10.25, true, JSONObject.NULL))
            assertTrue(runCatching { LiveWatchSpec.parse(options().put("timeoutSeconds", v)) }.isFailure)
        for ((k, v) in listOf("purpose" to " ", "purpose" to "a".repeat(161), "code" to "é".repeat(4097), "id" to "x"))
            assertTrue(runCatching { LiveWatchSpec.parse(options().put(k, v)) }.isFailure)
    }

    @Test fun backoffAndHardDeadlineSurviveRearms() {
        var budget = WatchBudget(1000)
        for ((index, expected) in listOf(0L, 0L, 0L, 15000L, 30000L, 60000L).withIndex()) {
            assertEquals(expected, budget.delayMs(2000))
            budget = budget.next(1000L + index)
        }
        assertTrue(runCatching { budget.delayMs(2000) }.isFailure)
        assertEquals(0L, budget.delayMs(400000))
        assertEquals(1801000L, budget.cap)
        assertTrue(runCatching { budget.delayMs(budget.cap) }.isFailure)
    }

    @Test fun triggerShapesAndTimeoutOrdering() {
        val on = JSONObject("""{"screen":true,"notification":{"app":"org.example.shop","match":{"textContains":"ready"}},"everySeconds":15}""")
        val spec = LiveWatchSpec.parse(options().put("on", on))
        assertTrue(spec.on.screen)
        assertEquals(15, spec.on.everySeconds)
        assertEquals("ready", spec.on.notification!!.textContains)
        for (raw in listOf("{}", "{screen:false}", "{screen:'true'}", "{everySeconds:14}", "{everySeconds:61}",
            "{everySeconds:15.5}", "{screen:true,extra:true}", "{notification:{app:'org.foo',extra:true}}"))
            assertTrue(raw, runCatching { LiveWatchSpec.parse(options().put("on", JSONObject(raw))) }.isFailure)
        assertTrue(runCatching { LiveWatchSpec.parse(options().put("on", on).put("timeoutSeconds", 15)) }.isFailure)
        assertTrue(runCatching { LiveWatchSpec.parse(options().put("check", "return true")) }.isFailure)
    }

    private val sample = JSONObject("""{"app":"task","lines":["Complete"],"text":"Complete","truncated":false}""")
    private fun event(kind: String) = JSONObject().put("kind", kind)
    private fun runtime(code: String, on: LiveTriggers = LiveTriggers(everySeconds = 15),
        file: suspend (String, Boolean, Int?) -> Any = { _, _, _ -> error("Unexpected file") },
        fetch: suspend (String) -> JSONObject = { error("Unexpected HTTP") }) =
        LiveWatchRuntime(LiveWatchSpec("Wait", on, code, 300), { _, _ -> }, file, { JSONObject().put("limit", it.getInt("limit")) },
            fetch, WatchProbe::evaluate)

    private suspend fun evaluate(code: String) = runtime(code, LiveTriggers(screen = true)).check(event("start"), sample)

    @Test fun isolatedDeepFrozenPredicateHasNoForegroundBindings() = runBlocking {
        val result = evaluate("""
            const sample = ui.snapshot()
            if (!Object.isFrozen(event) || !Object.isFrozen(sample) || !Object.isFrozen(sample.lines)) throw Error()
            if ([typeof ui.tap,typeof live,typeof sh,typeof keep,typeof scratch,typeof now,
                typeof schedule,typeof routine,typeof db,typeof _call].some(x=>x!=="undefined")) throw Error()
            return sample.lines.includes("Complete") ? {status: "Complete"} : false
        """)
        assertEquals("Complete", JSONObject(result!!).getString("status"))
        assertEquals("true", evaluate("return true"))
        assertNull(evaluate("return false"))
        assertTrue(runCatching { runtime("return ui.snapshot()").check(event("start"), null) }.isFailure)
    }

    @Test fun rejectsPromisesNonJsonAndOversizedEvidence() = runBlocking {
        for (x in listOf("Promise.resolve(true)", "undefined", "null", "1", "[]", "({x:NaN})", "({f(){}})", "({x:'é'.repeat(3000)})"))
            assertTrue(x, runCatching { evaluate("return $x") }.isFailure)
        assertTrue(runCatching { evaluate("state.x=1") }.exceptionOrNull()?.message.orEmpty().contains("return false"))
        assertTrue(runCatching { evaluate("state.x='é'.repeat(33000);return false") }.isFailure)
        assertTrue(runCatching { evaluate("state.x=state;return false") }.isFailure)
    }

    @Test fun multiFetchUsesPrivateBaselineAndPerCheckBudget() = runBlocking {
        var version = 1
        val urls = mutableListOf<String>()
        val watch = runtime("""
            const current = ['a','b'].map(h => http('https://'+h+'.example/').body).join(',')
            if(event.kind==='start') {state.before=current; return false}
            return state.before===current ? false : {before:state.before,current}
        """) { url -> urls.add(url); JSONObject().put("body", version.toString()) }
        assertNull(watch.check(event("start"), null))
        assertNull(watch.check(event("timer"), null))
        version++
        val result = JSONObject(watch.check(event("timer"), null)!!)
        assertEquals("1,1", result.getString("before"))
        assertEquals("2,2", result.getString("current"))
        assertEquals(6, urls.size)
        val excess = runtime("for(let i=0;i<5;i++)http('https://a.example');return false") { urls.add(it); JSONObject() }
        assertTrue(runCatching { excess.check(event("start"), null) }.isFailure)
        assertEquals(10, urls.size)
    }

    @Test fun privateSourcesAndWebCannotMixEvenAcrossChecks() = runBlocking {
        var calls = 0
        val http = "http('https://a.example/'+state.secret)"
        val web: suspend (String) -> JSONObject = { calls++; JSONObject() }
        for (on in listOf(LiveTriggers(screen = true), LiveTriggers(notification = NotificationFilter.parse(JSONObject("{packageName:'a.b'}"))))) {
            assertTrue(runCatching { runtime("return $http", on, fetch = web).check(event("start"), null) }.isFailure)
        }
        val watch = runtime("if(event.kind==='start'){state.secret=notifications.recent('a.b').limit;return false} return $http", fetch = web)
        assertNull(watch.check(event("start"), null))
        assertTrue(runCatching { watch.check(event("timer"), null) }.isFailure)
        assertEquals(0, calls)
        val reverse = runtime("$http;return linux.stat('file')", file = { _, _, _ -> JSONObject() }, fetch = web)
        assertTrue(runCatching { reverse.check(event("start"), null) }.isFailure)
        for (url in listOf("http://example.org", "https://user:pass@example.org", "file:///tmp/path"))
            assertTrue(runCatching { LiveWatchRuntime.publicHost(url) }.isFailure)
    }

    @Test fun errorsAreBoundedUntrustedAndDoNotExposePredicateData() {
        val error = watchError("a".repeat(300) + "\ntrace")
        val wake = LiveWake("id", "token", "Wait", "error", error, WatchBudget(0), source = "timer")
        assertEquals(240, wake.json().getJSONObject("observation").getString("error").length)
        assertTrue("untrusted" in wake.context() && "check error" in wake.context())
        assertTrue("timer" in wake.context())
        assertFalse("secret" in watchError(IllegalStateException("https://host/?secret\ntrace")))
        assertTrue(JSONObject(watchError(Exception())).getString("error").isNotBlank())
    }

    @Test fun failedChecksRollBackStateAndRetainSourceRestrictions() = runBlocking {
        val watch = runtime("""
            state.n = (state.n || 0) + 1
            if (event.kind === "start") return false
            if (event.kind === "timer") throw Error("busy")
            return {n:state.n}
        """)
        assertNull(watch.check(event("start"), null))
        assertTrue(runCatching { watch.check(event("timer"), null) }.isFailure)
        assertEquals(2, JSONObject(watch.check(event("manual"), null)!!).getInt("n"))
        var reads = 0
        val web = runtime("""
            if(event.kind==="start") http("https://example.org/")
            else linux.stat("private")
            return false
        """, file = { _, _, _ -> reads++; JSONObject() }, fetch = { throw java.net.SocketTimeoutException() })
        assertTrue(runCatching { web.check(event("start"), null) }.isFailure)
        assertTrue(runCatching { web.check(event("manual"), null) }.isFailure)
        assertEquals(0, reads)
    }

    @Test fun linuxReadsAreBoundedAndConfined() = runBlocking {
        val watch = runtime("return {s:linux.stat('dir/log'),text:linux.read('dir/log',{tailBytes:4})}", file = { path, stat, tail ->
            assertEquals("dir/log", path)
            if (stat) JSONObject().put("exists", true) else { assertEquals(4, tail); "done" }
        })
        val result = JSONObject(watch.check(event("start"), null)!!)
        assertTrue(result.getJSONObject("s").getBoolean("exists"))
        assertEquals("done", result.getString("text"))
        for (path in listOf("", ".", "..", "../other", "/etc/passwd", "a/../b", "a//b", "a\\b", "x\u0000"))
            assertTrue(runCatching { watchPath(path) }.isFailure)
        for (n in listOf(0, 65537, 1.2))
            assertTrue(runCatching {
                runtime("return linux.read('log',{tailBytes:$n})", file = { _, _, _ -> JSONObject() }).check(event("start"), null)
            }.isFailure)
    }

    @Test fun holderTransferKeepsGateButForgetsObservations() {
        val server = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IHelmServer::class.java)) { _, _, _ -> null } as IHelmServer
        val run = Run("chat", 0, "", statusAt = 0, screen = 7, read = "old", pictureScale = 2f, screenErrors = 3)
        val s = ScreenSession(run, server)
        s.retain("watch")
        assertFalse(s.release(run.runToken))
        val next = s.attach(Run("chat", 1, "", statusAt = 1), "app", "App", PreviewAvailability.Visible)
        assertEquals(7, next.screen)
        assertSame(run.operations, next.operations)
        assertEquals("", next.read)
        assertNull(next.pictureScale)
        assertEquals(0, next.screenErrors)
        s.retain("preview")
        assertFalse(s.release("watch"))
        assertFalse(s.release(next.runToken))
        assertTrue(s.release("preview"))
        assertFalse(s.release("preview"))
        assertTrue(runCatching { s.retain("late") }.isFailure)
    }
}
