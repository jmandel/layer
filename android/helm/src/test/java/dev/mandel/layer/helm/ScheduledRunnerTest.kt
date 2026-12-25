package dev.mandel.layer.helm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ScheduledRunnerTest {
    private val timing = """{"everySeconds":900}"""
    private val job = spec(timing)

    @Test fun normalToolsWithMemoryOptInAndNoDefaultTurnLimit() {
        assertEquals(setOf(Tools.Group.MEMORY), job.off)
        assertNull(job.maxSteps)
        val all = spec(timing, """"ask":{"prompt":"go","memory":true}""")
        assertTrue(all.off.isEmpty())
        val narrow = JobSpec.parse(JSONObject(all.json).apply {
            getJSONObject("ask").put("off", org.json.JSONArray(listOf("SCREENS")))
        }, setOf(Tools.Group.LINUX))
        assertEquals(setOf(Tools.Group.SCREENS, Tools.Group.LINUX), narrow.off)
        assertEquals(narrow, JobSpec.parse(JSONObject(narrow.json)))
    }

    @Test fun preludeRunsKnownStepsWithoutInference() = runBlocking {
        val calls = mutableListOf<String>()
        val runner = ScheduledRunner({ spec, effects ->
            val session = JsSession({ File("src/main/assets/prelude.js").readText() }) { what, a ->
                calls.add(what)
                if (what == "notify") effects.call(what, a) else "ok"
            }
            try {
                val program = """sh("date"); http("https://example.org"); linux("ls"); ui.open("Example"); notify("Hi","Done"); print(42)"""
                assertTrue(calls.none { call -> spec.off.any { call in it.calls } })
                Outcome(ResultKind.Success, session.run(program, 3000) {})
            } finally { session.close() }
        }, { _, _ -> error("Unexpected model call") })
        val result = runner.run(job)
        assertEquals("42", result.text)
        assertEquals("Hi\nDone", result.notice)
        assertEquals(listOf("sh", "http", "linux", "open", "notify"), calls)
    }

    @Test fun oneEscalationAfterSuccessOnly() = runBlocking {
        val prompts = mutableListOf<String>()
        var success = false
        val runner = ScheduledRunner({ _, effects ->
            val args = JSONObject().put("prompt", "Explain").put("data", "test failed")
            effects.call("ask", args)
            assertTrue(runCatching { effects.call("ask", args) }.isFailure)
            Outcome(if (success) ResultKind.Success else ResultKind.Failed, "checked")
        }, { _, text -> prompts.add(text); Outcome(ResultKind.Success, "answer", "chat") })
        assertEquals(ResultKind.Failed, runner.run(job).kind)
        assertTrue(prompts.isEmpty())
        success = true
        assertEquals("chat", runner.run(job).chat)
        assertTrue(prompts.single().contains("test failed"))
    }

    @Test fun stopCancelsEvenWhileWaiting() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var ended = false
        val runner = ScheduledRunner({ _, _ ->
            try { started.complete(Unit); awaitCancellation() } finally { ended = true }
        }, { _, _ -> error("unexpected") })
        val work = async { runner.run(job) }
        started.await()
        work.cancelAndJoin()
        assertTrue(ended)
        assertEquals(ResultKind.Failed, runner.run(job, 20).kind)
    }

    @Test fun nativeChecksApplyEvenToRawCallsAndGuests() = runBlocking {
        for (guest in listOf(false, true)) {
            val engine = JsSession({ File("src/main/assets/prelude.js").readText() }) { _, args ->
                checkScheduling(args.getString("action"), !guest, guest)
                "[]"
            }
            try {
                for (action in listOf("add", "pause", "resume", "remove", "runNow")) {
                    val direct = """print(_call("schedule", JSON.stringify({action:"$action"})))"""
                    assertTrue(engine.run(direct, 3000) {}.contains("interactive chat"))
                    assertTrue(engine.run("schedule.$action('id')", 3000) {}.contains("interactive chat"))
                }
                assertEquals("[]", engine.run("print(schedule.list())", 3000) {})
            } finally { engine.close() }
        }
    }
}
