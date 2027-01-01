package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.IHelmServer
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WatchTest {
    private fun options() = JSONObject().put("purpose", "Waiting").put("on", JSONObject().put("screen", true)).put("check", "return false")

    @Test fun screenListShowsChecksWithoutPredicateData() {
        val json = WatchView("chat", "id", "Export", WatchTrigger.Screen, "secret", 1000L, checks = 3).json()
        assertEquals(3, json.getInt("checks"))
        assertEquals(0, json.getInt("droppedCount"))
        assertFalse(json.has("state") || "secret" in json.toString())
    }

    @Test fun initialStateIsAPrivateBoundedJsonSnapshot() = runBlocking {
        assertEquals("{}", WatchSpec.parse(options()).initialState)
        for (bad in listOf(JSONObject.NULL, "{}", 1, org.json.JSONArray(), JSONObject().put("x", "é".repeat(32768))))
            assertTrue(runCatching { WatchSpec.parse(options().put("state", bad)) }.isFailure)
        val seed = JSONObject("""{"baseline":{"count":12}}""")
        val spec = WatchSpec.parse(options().put("state", seed)
            .put("check", "return ++state.baseline.count === 13 ? false : {count:state.baseline.count}"))
        seed.getJSONObject("baseline").put("count", 0)
        val runtime = WatchRuntime(spec, { _, _ -> }, { _, _, _ -> error("file") },
            { error("recent") }, evaluate = WatchProbe::evaluate)
        val first = runtime.check(event("start"), sample)
        assertNull(first.observation)
        assertEquals(14, JSONObject(runtime.check(event("screen"), sample, first).observation!!).getInt("count"))
    }

    @Test fun bridgeRejectsLossyStateBeforeSerialization() = runBlocking {
        var calls = 0
        val js = JsSession({ java.io.File("src/main/assets/prelude.js").readText() }) { _, _ -> calls++; "{}" }
        try {
            for (state in listOf("{x:NaN}", "{x:Infinity}", "{x:undefined}", "{x:new Date()}", "{get x(){return 1}}")) {
                js.run("""watch({purpose:"Test", on:{screen:true}, state:$state, check:"return false"})""", 3000) {}
                assertTrue(state, js.failed)
            }
            assertEquals(0, calls)
        } finally { js.close() }
    }

    @Test fun defaultsAndStrictLimits() {
        assertFalse(WatchSpec.parse(options()).repeat)
        for (key in listOf("repeat", "prompt", "check"))
            assertTrue(runCatching { WatchSpec.parse(options().put(key, JSONObject.NULL)) }.isFailure)
        for ((k, v) in listOf("purpose" to " ", "purpose" to "a".repeat(161), "check" to "é".repeat(4097), "id" to "x"))
            assertTrue(runCatching { WatchSpec.parse(options().put(k, v)) }.isFailure)
    }

    @Test fun singleTriggerAndRepeatRules() {
        val on = JSONObject("""{"screen":true,"everySeconds":15}""")
        assertTrue(runCatching { WatchSpec.parse(options().put("on", on)) }.isFailure)
        assertTrue(runCatching { WatchSpec.parse(options().put("repeat", true)) }.isFailure)
        val timer = JSONObject("""{"purpose":"Later","on":{"afterSeconds":5}}""")
        assertEquals(WatchTrigger.Timer(6000, 5000), WatchSpec.parse(timer, 1000).on)
        assertTrue(runCatching { WatchSpec.parse(timer.put("repeat", true)) }.isFailure)
        for (raw in listOf("{}", "{screen:false}", "{screen:'true'}", "{everySeconds:14}", "{everySeconds:61}",
            "{everySeconds:15.5}", "{screen:true,extra:true}", "{notification:{app:'org.foo',extra:true}}"))
            assertTrue(raw, runCatching { WatchSpec.parse(options().put("on", JSONObject(raw))) }.isFailure)
        assertTrue(runCatching { WatchSpec.parse(options().apply { remove("check") }) }.isFailure)
    }

    private fun cdp(on: String) = JSONObject().put("purpose", "Export").put("on", JSONObject().put("cdp", JSONObject(on)))

    @Test fun browserTriggerIsStrictAndSurvivesStorage() {
        val spec = WatchSpec.parse(cdp("""{tab:"t1",methods:["Network.responseReceived"],match:"/ready/i",since:7}"""))
        val on = WatchTrigger.Cdp("t1", listOf("Network.responseReceived"), "/ready/i", 7)
        assertEquals(on, spec.on)
        assertNull("The event is evidence enough", spec.check)
        val named = spec.copy(on = on.copy(tabLabel = "example.org"), check = "return true", prompt = "Go on")
        assertEquals(named, WatchSpec.decode(named.encode()))
        assertEquals("example.org", named.on.tabName)
        assertEquals("tab", on.tabName)

        val bare = WatchSpec.parse(cdp("""{tab:"t1"}"""))
        assertEquals(WatchTrigger.Cdp("t1"), bare.on)
        assertEquals(bare, WatchSpec.decode(bare.encode()))
        assertEquals(listOf("Network."), (WatchSpec.parse(cdp("""{tab:"t1",methods:"Network."}""")).on as WatchTrigger.Cdp).methods)

        val many = List(17) { "\"Network.e$it\"" }.joinToString(",", "[", "]")
        for (bad in listOf("{}", """{tab:" "}""", """{tab:{tab:"t1"}}""", """{tab:"t1",methods:["Network"]}""", """{tab:"t1",methods:[1]}""",
            """{tab:"t1",methods:$many}""", """{tab:"t1",methods:{}}""", """{tab:"t1",match:""}""", """{tab:"t1",match:"/(/"}""",
            """{tab:"t1",match:"${"x".repeat(513)}"}""", """{tab:"t1",since:-1}""", """{tab:"t1",since:1.5}""", """{tab:"t1",extra:1}"""))
            assertTrue(bad, runCatching { WatchSpec.parse(cdp(bad)) }.isFailure)
        assertTrue("One shot", runCatching { WatchSpec.parse(cdp("""{tab:"t1"}""").put("repeat", true)) }.isFailure)
    }

    @Test fun deadlinesHaveLimitsByTrigger() {
        fun spec(on: String, seconds: Any? = null, repeat: Boolean = false) = WatchSpec.parse(JSONObject().put("purpose", "Wait")
            .put("on", JSONObject(on)).put("timeoutSeconds", seconds).apply {
                if (repeat) put("repeat", true)
                if ("afterSeconds" !in on) put("check", "return false")
            })
        val cdp = """{cdp:{tab:"t1"}}"""
        val poll = "{everySeconds:15}"
        assertEquals(300, spec(cdp).timeoutSeconds)
        for (on in listOf(poll, "{screen:true}", "{notification:{app:'org.foo'}}")) assertNull(on, spec(on).timeoutSeconds)
        for ((on, most) in listOf(cdp to 1_800, "{screen:true}" to 300, poll to 86_400, "{notification:{app:'org.foo'}}" to 86_400)) {
            assertEquals(1, spec(on, 1).timeoutSeconds)
            assertEquals(most, spec(on, most).timeoutSeconds)
            for (bad in listOf(0, most + 1, 1.5, "60")) assertTrue("$on $bad", runCatching { spec(on, bad) }.isFailure)
        }
        val saved = spec(poll, 60)
        assertEquals(saved, WatchSpec.decode(saved.encode()))
        assertTrue("A standing watch has no end", runCatching { spec(poll, 60, repeat = true) }.isFailure)
        assertTrue("A timer is its own deadline", runCatching { spec("{afterSeconds:5}", 60) }.isFailure)
    }

    @Test fun bridgeTakesTabObjectsAndPatterns() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val js = JsSession({ java.io.File("src/main/assets/prelude.js").readText() }) { _, args -> calls += args; "{}" }
        try {
            js.run("""watch({purpose:"Test", on:{cdp:{tab:{tab:"t9",url:"https://example.org"}, match:/done\/[0-9]+/i, since:3}}})""", 3000) {}
            assertFalse(js.failed)
            val on = calls.single().getJSONObject("on").getJSONObject("cdp")
            assertEquals("t9", on.getString("tab"))
            assertEquals("""/done\/[0-9]+/i""", on.getString("match"))
            assertEquals(WatchTrigger.Cdp("t9", match = """/done\/[0-9]+/i""", since = 3), WatchSpec.parse(calls.single()).on)
            js.run("""watch({purpose:"Test", on:{cdp:{match:"x"}}})""", 3000) {}
            assertTrue("No tab", js.failed)
            assertEquals(1, calls.size)
        } finally { js.close() }
    }

    @Test fun browserChecksSeeOnlyTheEventAndNeverReachOut() = runBlocking {
        val event = event("cdp").put("cdp", JSONObject("""{seq:5,method:"Network.responseReceived",
            params:{requestId:"r1",response:{url:"https://example.org/ready",status:200}}}"""))
        val reached = mutableListOf<String>()
        suspend fun check(code: String?) = WatchRuntime(WatchSpec("Wait", WatchTrigger.Cdp("t1"), check = code),
            { group, _ -> reached += group.name }, { _, _, _ -> reached += "file"; "" }, { reached += "recent"; JSONObject() },
            { reached += "http"; JSONObject() }, WatchProbe::evaluate).check(event, stored = WatchEvaluation("{}", null, true, false))
        assertEquals(5, JSONObject(check(null).observation!!).getInt("seq"))
        assertNull(check("return event.cdp.params.response.status === 500").observation)
        val plain = JSONObject(check("return event.cdp.params.response.status === 200").observation!!)
        assertEquals("A bare true still says what it was", "https://example.org/ready", plain.getString("url"))
        val own = check("state.id = event.cdp.params.requestId; return {id: state.id}")
        assertEquals("r1", JSONObject(own.observation!!).getString("id"))
        assertFalse(own.privateData)
        for (code in listOf("http('https://example.org/?' + event.cdp.params.requestId)", "linux.stat('a')", "notifications.recent('a.b')"))
            assertTrue(code, runCatching { check("$code; return true") }.isFailure)
        assertTrue("$reached", reached.isEmpty())
    }

    @Test fun onlyBrowserWakesNameATab() {
        val wake = WatchWake("chat", "w", "Export", "unavailable", watchedTabId = "t9")
        assertEquals("t9", wake.json().getString("tab"))
        assertTrue("watchWake.tab" in wake.context() && "unavailable" in wake.context())
        val other = wake.copy(watchedTabId = null)
        assertFalse(other.json().has("tab"))
        assertFalse("watchWake.tab" in other.context())
        val view = WatchView("chat", "w", "Export", WatchTrigger.Cdp("t9"), "", 1000L)
        assertEquals("cdp", view.json().getString("mode"))
        assertEquals("t9", view.json().getString("tab"))
        assertFalse(view.json().getBoolean("survivesRestart"))
    }

    private val sample = JSONObject("""{"app":"task","lines":["Complete"],"text":"Complete","truncated":false}""")
    private fun event(kind: String) = JSONObject().put("kind", kind)
    private fun runtime(code: String, on: WatchTrigger = WatchTrigger.Poll(15),
        file: suspend (String, Boolean, Int?) -> Any = { _, _, _ -> error("Unexpected file") },
        fetch: suspend (String) -> JSONObject = { error("Unexpected HTTP") }) =
        WatchRuntime(WatchSpec("Wait", on, check = code), { _, _ -> }, file, { JSONObject().put("limit", it.getInt("limit")) },
            fetch, WatchProbe::evaluate)

    private suspend fun evaluate(code: String) = runtime(code, WatchTrigger.Screen).check(event("start"), sample).observation

    @Test fun isolatedDeepFrozenPredicateHasNoForegroundBindings() = runBlocking {
        val result = evaluate("""
            const sample = ui.snapshot()
            if (!Object.isFrozen(event) || !Object.isFrozen(sample) || !Object.isFrozen(sample.lines)) throw Error()
            if ([typeof ui.tap,typeof live,typeof sh,typeof keep,typeof scratch,typeof now,
                typeof schedule,typeof routine,typeof notify,typeof db,typeof _call].some(x=>x!=="undefined")) throw Error()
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
        val baseline = watch.check(event("start"))
        assertNull(baseline.observation)
        assertNull(watch.check(event("timer"), stored = baseline).observation)
        version++
        val result = JSONObject(watch.check(event("timer"), stored = baseline).observation!!)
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
        for (on in listOf(WatchTrigger.Screen, WatchTrigger.Notification(NotificationFilter.parse(JSONObject("{packageName:'a.b'}"))))) {
            assertTrue(runCatching { runtime("return $http", on, fetch = web).check(event("start"), null) }.isFailure)
        }
        val watch = runtime("if(event.kind==='start'){state.secret=notifications.recent('a.b').limit;return false} return $http", fetch = web)
        val baseline = watch.check(event("start"))
        assertNull(baseline.observation)
        assertTrue(runCatching { watch.check(event("timer"), stored = baseline) }.isFailure)
        assertEquals(0, calls)
        val reverse = runtime("$http;return linux.stat('file')", file = { _, _, _ -> JSONObject() }, fetch = web)
        assertTrue(runCatching { reverse.check(event("start"), null) }.isFailure)
        for (url in listOf("http://example.org", "https://user:pass@example.org", "file:///tmp/path"))
            assertTrue(runCatching { WatchRuntime.publicHost(url) }.isFailure)
    }

    @Test fun errorsAreBoundedUntrustedAndDoNotExposePredicateData() {
        val error = watchError("a".repeat(300) + "\ntrace")
        val wake = WatchWake("id", "token", "Wait", "error", org.json.JSONArray().put(JSONObject(error)))
        assertEquals(240, wake.observations.getJSONObject(0).getString("error").length)
        assertTrue("untrusted" in wake.context() && "error" in wake.context())
        assertFalse("state" in wake.context())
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
        val baseline = watch.check(event("start"))
        assertNull(baseline.observation)
        assertTrue(runCatching { watch.check(event("timer"), stored = baseline) }.isFailure)
        assertEquals(2, JSONObject(watch.check(event("manual"), stored = baseline).observation!!).getInt("n"))
        var reads = 0
        val web = runtime("""
            if(event.kind==="start") http("https://example.org/")
            else linux.stat("private")
            return false
        """, file = { _, _, _ -> reads++; JSONObject() }, fetch = { throw java.net.SocketTimeoutException() })
        assertTrue(runCatching { web.check(event("start"), null) }.isFailure)
        assertTrue(runCatching { web.check(event("manual"), stored = baseline.copy(web = true)) }.isFailure)
        assertEquals(0, reads)
    }

    @Test fun linuxReadsAreBoundedAndConfined() = runBlocking {
        val watch = runtime("return {s:linux.stat('dir/log'),text:linux.read('dir/log',{tailBytes:4})}", file = { path, stat, tail ->
            assertEquals("dir/log", path)
            if (stat) JSONObject().put("exists", true) else { assertEquals(4, tail); "done" }
        })
        val result = JSONObject(watch.check(event("start")).observation!!)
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

    @Test fun boundedWindowParsingLegacyDecodeAndCompileOnly() = runBlocking {
        val now = 1_800_000_000_000L
        val day = 24 * HOUR
        fun req(on: String, from: Any? = null, until: Any? = null, repeat: Boolean = false, timeout: Any? = null) =
            JSONObject().put("purpose", "Window").put("on", JSONObject(on)).apply {
                if (from != null) put("from", from)
                if (until != null) put("until", until)
                if (repeat) put("repeat", true)
                if (timeout != null) put("timeoutSeconds", timeout)
                if ("everySeconds" in on || "screen" in on) put("check", "return false")
            }

        // Valid combinations on notification and everySeconds
        val notif = """{notification:{app:"org.example.shop"}}"""
        val poll = """{everySeconds:30}"""
        val both = WatchSpec.parse(req(notif, from = now + HOUR, until = now + 6 * HOUR, repeat = true), now)
        assertEquals(now + HOUR, both.from)
        assertEquals(now + 6 * HOUR, both.until)
        assertEquals(both, WatchSpec.decode(both.encode()))

        val untilOnly = WatchSpec.parse(req(poll, until = now + 2 * HOUR), now)
        assertNull(untilOnly.from)
        assertEquals(now + 2 * HOUR, untilOnly.until)
        assertEquals(untilOnly, WatchSpec.decode(untilOnly.encode()))

        val fromOnly = WatchSpec.parse(req(notif, from = now + 3 * HOUR, repeat = true), now)
        assertEquals(now + 3 * HOUR, fromOnly.from)
        assertNull(fromOnly.until)
        assertEquals(fromOnly, WatchSpec.decode(fromOnly.encode()))

        // Past from within 24h normalizes to null ("already started")
        val recentFrom = WatchSpec.parse(req(notif, from = now - HOUR, until = now + HOUR, repeat = true), now)
        assertNull(recentFrom.from)
        assertEquals(now + HOUR, recentFrom.until)

        // Boundary limits: 7 days ahead and 7 days long accepted; +1 ms rejected
        val maxWindow = WatchSpec.parse(req(notif, from = now + 7 * day, until = now + 14 * day, repeat = true), now)
        assertEquals(now + 7 * day, maxWindow.from)
        assertEquals(now + 14 * day, maxWindow.until)
        assertTrue(runCatching { WatchSpec.parse(req(notif, from = now + 7 * day + 1), now) }.isFailure)
        assertTrue(runCatching { WatchSpec.parse(req(notif, from = now + HOUR, until = now + HOUR + 7 * day + 1), now) }.isFailure)
        assertTrue("Epoch seconds mistake rejected", runCatching { WatchSpec.parse(req(notif, from = now / 1000L), now) }.isFailure)
        assertTrue(runCatching { WatchSpec.parse(req(notif, from = now - day - 1), now) }.isFailure)
        assertTrue(runCatching { WatchSpec.parse(req(notif, until = now), now) }.isFailure)
        assertTrue(runCatching { WatchSpec.parse(req(notif, from = now + 2 * HOUR, until = now + 2 * HOUR), now) }.isFailure)
        assertTrue(runCatching { WatchSpec.parse(req(notif, from = now + HOUR, timeout = 60), now) }.isFailure)
        assertTrue(runCatching { WatchSpec.parse(req(notif, until = now + HOUR, timeout = 60), now) }.isFailure)

        // Disallowed triggers
        for (other in listOf("""{screen:true}""", """{cdp:{tab:"t1"}}""", """{afterSeconds:60}""", """{at:${now + 60_000}}""")) {
            assertTrue("from $other", runCatching { WatchSpec.parse(req(other, from = now + HOUR), now) }.isFailure)
            assertTrue("until $other", runCatching { WatchSpec.parse(req(other, until = now + HOUR), now) }.isFailure)
        }

        // Legacy serialized specs (no from/until keys) decode unchanged
        val legacyNotif = """{"purpose":"Shopper","repeat":true,"filter":{"packageName":"com.instacart.client"},"prompt":"Watch"}"""
        val decodedNotif = WatchSpec.decode(legacyNotif)
        assertNull(decodedNotif.from)
        assertNull(decodedNotif.until)
        assertTrue(decodedNotif.repeat)
        assertEquals("com.instacart.client", decodedNotif.on.notification?.packageName)

        val legacyTimer = """{"purpose":"Cutoff","repeat":false,"due":1798833600000}"""
        val decodedTimer = WatchSpec.decode(legacyTimer)
        assertNull(decodedTimer.from)
        assertNull(decodedTimer.until)
        assertEquals(WatchTrigger.Timer(1798833600000L, null), decodedTimer.on)

        val legacyTask = """{"purpose":"Linux task finished","repeat":true,"taskExit":true}"""
        assertEquals(WatchTrigger.TaskExit, WatchSpec.decode(legacyTask).on)

        // Compile-only check validates syntax without executing body or calling observe
        var observed = 0
        val compiled = WatchProbe.evaluate(JSONObject().put("code", "http('https://example.org'); return true")
            .put("state", "{}").put("compileOnly", true)) { observed++; JSONObject() }
        assertTrue(compiled.getBoolean("compiled"))
        assertEquals(0, observed)
        assertTrue(runCatching {
            WatchProbe.evaluate(JSONObject().put("code", "if (").put("state", "{}").put("compileOnly", true))
        }.isFailure)
    }
}
