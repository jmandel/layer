package dev.mandel.layer.helm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Programs, in the real engine with the real prelude. */
class JsSessionTest {
    private val calls = CopyOnWriteArrayList<String>()
    /** The owner says something once this many calls were made. */
    private var after = Int.MAX_VALUE
    private val js = JsSession({ File("src/main/assets/prelude.js").readText() }, nap = { if (calls.size >= after) throw Halt() else delay(it) }) { what, a ->
        if (calls.size >= after) throw Halt()
        calls += a.optString("command", what)
        "ok"
    }

    private fun run(code: String, ms: Long = 20_000) = runBlocking { withTimeout(30_000) { js.run(code, ms) {} } }

    @Test fun aProgramRunsAndKeeps() {
        assertEquals("ok", run("keep.x = 4; print(sh('a'))"))
        assertEquals("4", run("print(keep.x)"))
        assertFalse(js.halted)
    }

    /** What the model gets is as it was before there was somewhere to keep the rest. */
    @Test fun allThatsPrintedIsKeptAndTheModelGetsItsEnds() {
        val all = (0 until 5000).joinToString("\n") { "line $it" }
        val said = run("for (let i = 0; i < 5000; i++) print('line ' + i)")
        assertEquals(all.take(9333) + "\n… ${all.length - 14000} characters left out …\n" + all.takeLast(4666), said)
        assertEquals(all, js.whole())
        run("print('x'.repeat(14000))"); assertEquals(null, js.whole())
        run("print('x'.repeat(3000000))"); assertEquals(1_000_000, js.whole()!!.length)
    }

    @Test fun haltingEndsAProgramThatCatchesEverything() {
        after = 3
        val said = run("keep.n = 0; for (;;) { try { sh('go'); keep.n++; print('did ' + keep.n) } catch (e) { print('caught ' + e) } finally { print('') } }")
        assertTrue(js.halted)
        assertEquals("did 1\n\ndid 2\n\ndid 3", said)
        assertEquals(3, calls.size)
        // What it kept is still there for the next.
        after = Int.MAX_VALUE
        assertEquals("3", run("print(keep.n)"))
        assertFalse(js.halted)
        assertEquals("error: Error: no", run("throw new Error('no')").lines().first())
    }

    @Test fun haltingEndsOneThatCatchesInAsyncFunctions() {
        after = 2
        run("const f = async () => { for (;;) { try { sh('go') } catch {} } }; for (;;) { try { await f() } catch {} }")
        assertTrue(js.halted)
        assertEquals(2, calls.size)
        after = Int.MAX_VALUE
        assertEquals("fine", run("print('fine')"))
    }

    @Test fun haltingOneThatThenEndsByItself() {
        after = 1
        assertEquals("one", run("sh('a'); print('one'); try { sh('b') } catch {} print('two')"))
        assertTrue(js.halted)
        after = Int.MAX_VALUE
        assertEquals("fine", run("print('fine')"))
    }

    @Test fun haltingEndsASleep() {
        after = 1
        assertEquals("", run("sh('a'); sleep(50); print('slept')"))
        assertTrue(js.halted)
    }

    @Test fun beingCutOffMidCallLeavesWhatItPrinted() = runBlocking {
        val inCall = CompletableDeferred<Unit>()
        val s = JsSession({ File("src/main/assets/prelude.js").readText() }) { _, _ -> inCall.complete(Unit); awaitCancellation() }
        val run = async(Dispatchers.Default) { s.run("print('before'); for (;;) { try { sh('a') } catch { print('caught') } }", 60_000) {} }
        inCall.await()
        withTimeout(5_000) { run.cancelAndJoin(); s.close() }
        assertEquals("before", s.said())
    }

    @Test fun theTimeLimitStillHolds() {
        assertTrue(run("for (;;) {}", 300).startsWith("error: still running after"))
        assertEquals("fine", run("print('fine')"))
    }
}
