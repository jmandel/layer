package dev.mandel.layer.helm

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ProgramBudgetTest {
    private fun engine() = JsSession({ File("src/main/assets/prelude.js").readText() }) { op, _ ->
        when (op) {
            "http" -> awaitCancellation()
            "capabilities" -> Tools.capabilities(emptySet(), false, Linux.State.READY).toString()
            else -> "ok"
        }
    }

    @Test fun deadlineIsMonotonicAndBounded() {
        var clock = 99L
        val b = ProgramBudget(200) { clock }
        assertEquals(200, b.left())
        clock += 60
        assertEquals(140, b.limit(300))
        assertEquals(30, b.limit(30))
        clock += 300
        assertEquals(0, b.left())
        assertEquals(120, ProgramBudget.modelSeconds(JSONObject()))
        assertEquals(3600, ProgramBudget.modelSeconds(JSONObject().put("seconds", 9000)))
        for (n in listOf(0, -1, 0.5, "20")) assertTrue(runCatching { ProgramBudget.modelSeconds(JSONObject().put("seconds", n)) }.isFailure)
    }

    @Test fun modelExtensionAndLiveFunctionsUseTheCurrentProgramClock() = runBlocking {
        val js = engine()
        try {
            val args = JSONObject().put("seconds", 10).put("code", "keep.fmt = xs => xs.join(','); print(timeLeft())")
            val result = js.model(args) {}
            assertTrue(result.lineSequence().first().toLong() in 110000..120000)
            assertTrue(result.contains("raised to 120"))
            assertEquals("one,two", js.run("print(keep.fmt(['one','two']))", 1000) {})
            val longer = js.model(args.put("seconds", 240).put("code", "print(timeLeft())")) {}
            assertTrue(longer.toLong() in 230000..240000)
            val timing = js.run("let a=timeLeft(); sleep(.05); print(timeLeft() < a)", 1000) {}
            assertEquals("true", timing)
        } finally { js.close() }
    }

    @Test fun directProgramsKeepShortLimitsAndJobsBoundModelExtensions() = runBlocking {
        val js = engine()
        try {
            val result = js.run("print('begin'); sleep(10); print('late')", 150) {}
            assertTrue(result.startsWith("error: still running"))
            assertTrue(result.endsWith("begin"))
            val value = withContext(ProgramBudget(3000)) {
                js.model(JSONObject().put("seconds", 3600).put("code", "print(timeLeft())")) {}
            }
            assertTrue(value.toLong() in 1..3000)
        } finally { js.close() }
    }

    @Test fun timeoutIncludesConfirmedUncertainAndPrintedWorkWithoutArguments() = runBlocking {
        val js = engine()
        try {
            val result = js.run("write('private', 'secret');print('saved');http('private-url')", 300) {}
            assertTrue(result, result.contains("last thing it did: write"))
            assertTrue(result.contains("middle of http"))
            assertTrue(result.endsWith("saved"))
            assertFalse(result.contains("private") || result.contains("secret"))
            assertTrue(js.failed)
            assertEquals("ok", js.run("print('ok')", 1000) {})
            assertFalse(js.cutOff().contains("write"))
        } finally { js.close() }
    }

    @Test fun capabilitiesReflectEffectiveToolsWithoutRequiringPhoneControl() = runBlocking {
        val js = engine()
        try {
            val json = JSONObject(js.run("print(capabilities())", 3000) {})
            assertFalse(json.getBoolean("phoneControl"))
            assertTrue(json.getBoolean("scratch"))
            assertEquals("READY", json.getString("linux"))
            fun tools(o: JSONObject) = o.getJSONArray("tools").let { a -> (0 until a.length()).map { a.getString(it) } }
            assertTrue(tools(json).containsAll(listOf("http", "linux", "linux.write", "linux.read", "linux.edit")))
            assertFalse("sh" in tools(json) || "copy" in tools(json) || "ui" in tools(json))
            val off = Tools.capabilities(Tools.Group.entries.toSet(), true, Linux.State.READY)
            assertEquals("DISABLED", off.getString("linux"))
            assertFalse(tools(off).any { it.startsWith("linux") || it in listOf("http", "ui", "learn", "copy") })
            assertTrue("look" in tools(json))
            assertFalse("look" in tools(off))
            val linuxOnly = setOf(Tools.Group.PHONE)
            assertTrue("look" in tools(Tools.capabilities(linuxOnly, true, Linux.State.READY)))
            assertFalse("look" in tools(Tools.capabilities(linuxOnly, true, Linux.State.NONE)))
            assertEquals(1, tools(Tools.capabilities(emptySet(), true, Linux.State.READY)).count { it == "look" })
            assertTrue("copy" in tools(Tools.capabilities(emptySet(), true, Linux.State.READY)))
            assertFalse("linux" in tools(Tools.capabilities(emptySet(), true, Linux.State.SETTING_UP)))
            assertFalse("schedule.add" in tools(Tools.capabilities(emptySet(), true, Linux.State.READY, guest = true)))
            val last = Tools.capabilities(emptySet(), true, Linux.State.READY, authority = TurnAuthority.Resumption)
            assertTrue("watch.list" in tools(last) && tools(last).containsAll(listOf("swarm.spawn", "swarm.spawnMany")))
            assertFalse("watch" in tools(last) || "schedule.add" in tools(last))
            val script = Tools.capabilities(setOf(Tools.Group.MEMORY), true, Linux.State.READY,
                job = spec("""{"inSeconds":60}"""), script = true)
            assertTrue("notify" in tools(script) && "db" !in tools(script) && "watch" !in tools(script))
        } finally { js.close() }
    }
}
