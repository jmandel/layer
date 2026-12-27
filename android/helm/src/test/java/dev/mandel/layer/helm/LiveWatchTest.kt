package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.IHelmServer
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveWatchTest {
    private fun options() = JSONObject().put("purpose", "Waiting").put("check", "return false")

    @Test fun defaultsAndStrictLimits() {
        assertEquals(300, LiveWatchSpec.parse(options()).seconds)
        for (n in listOf(5, 600)) assertEquals(n, LiveWatchSpec.parse(options().put("timeoutSeconds", n)).seconds)
        for (v in listOf(4, 601, "10", 10.25, true, JSONObject.NULL))
            assertTrue(runCatching { LiveWatchSpec.parse(options().put("timeoutSeconds", v)) }.isFailure)
        for ((k, v) in listOf("purpose" to " ", "purpose" to "a".repeat(161), "check" to "é".repeat(4097), "id" to "x"))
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

    private suspend fun evaluate(code: String) = WatchProbe.evaluate(JSONObject().put("mode", "screen")
        .put("check", code).put("sample", JSONObject("""{"app":"task","lines":["Complete"],"text":"Complete","truncated":false}""")))

    @Test fun isolatedDeepFrozenPredicateHasNoHostBindings() = runBlocking {
        val result = evaluate("""
            if (!Object.isFrozen(sample) || !Object.isFrozen(sample.lines)) throw Error()
            if ([typeof ui,typeof live,typeof sh,typeof keep,typeof scratch,typeof http,typeof now,
                typeof schedule,typeof routine,typeof db,typeof _call].some(x=>x!=="undefined")) throw Error()
            return sample.lines.includes("Complete") ? {status: "Complete"} : false
        """)
        assertTrue(result.getBoolean("triggered"))
        assertEquals("Complete", JSONObject(result.getString("value")).getString("status"))
        assertTrue(evaluate("return true").getBoolean("triggered"))
        for (v in listOf("false", "null")) assertFalse(evaluate("return $v").getBoolean("triggered"))
    }

    @Test fun rejectsPromisesNonJsonAndOversizedEvidence() = runBlocking {
        for (x in listOf("Promise.resolve(true)", "undefined", "1", "[]", "({x:NaN})", "({f(){}})", "({x:'é'.repeat(3000)})"))
            assertTrue(x, runCatching { evaluate("return $x") }.isFailure)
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
