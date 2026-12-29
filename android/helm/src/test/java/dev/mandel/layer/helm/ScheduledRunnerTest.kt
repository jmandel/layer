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
        }, setOf(Tools.Group.LINUX), source = "origin")
        assertEquals(setOf(Tools.Group.PHONE, Tools.Group.LINUX), narrow.off)
        assertEquals(narrow, JobSpec.parse(JSONObject(narrow.json), source = "origin"))
    }

    @Test fun restrictedAgentOperationsExplainTheScheduledAlternative() = runBlocking {
        val prelude = File("src/main/assets/prelude.js").readText()
        val js = JsSession({ AgentPolicy.prelude(TurnAuthority.Restricted, null) + prelude }) { _, _ ->
            AgentPolicy.requireAgentAccess(TurnAuthority.Restricted)
            error("Model lookup must not be reached")
        }
        try {
            for (op in listOf("agentSpawn", "swarmSpawn", "swarmSpawnMany", "boardRead")) {
                val error = js.run("""print(_call("$op", '{}'))""", 3000) {}
                assertTrue(error, "llm.ask" in error && "llm.askAll" in error)
            }
        } finally { js.close() }
    }

    @Test fun scheduledPreludeExposesCoordinatorToolsAndFencesCallsAfterDisposition() = runBlocking {
        val prelude = File("src/main/assets/prelude.js").readText()
        for (later in listOf("sleep(1)", "notify('extra','notice')", "trigger.update({})", "llm.ask('auto','more')")) {
            val calls = mutableListOf<String>()
            var closed = false
            val js = JsSession({ AgentPolicy.prelude(TurnAuthority.Routine, null) + prelude + TRIGGER_BRIDGE },
                nap = { calls += "sleep" }) { op, args ->
                calls += op
                if (op == "trigger") closed = args.getString("action") != "update"
                ""
            }
            js.beforeOperation = { if (closed) throw Halt() }
            try {
                assertEquals("function function function function undefined undefined undefined",
                    js.run("print(typeof agents.send, typeof swarm.spawn, typeof board.post, typeof llm.askAll, typeof board.wait, typeof schedule.add, typeof watch.stop)", 3000) {})
                js.run("trigger.update({}); trigger.resolve({outcome:'done'}); $later", 3000) {}
                assertTrue(js.halted)
                assertEquals(listOf("trigger", "trigger"), calls)
            } finally { js.close() }
        }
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
        var input: String? = null
        var success = false
        val runner = ScheduledRunner({ _, effects ->
            val args = JSONObject().put("prompt", "Explain").put("data", "test failed")
            effects.call("ask", args)
            assertTrue(runCatching { effects.call("ask", args) }.isFailure)
            Outcome(if (success) ResultKind.Success else ResultKind.Failed, "checked")
        }, { execution, text -> input = execution.input; prompts.add(text); Outcome(ResultKind.Success, "answer", "chat") })
        assertEquals(ResultKind.Failed, runner.run(job).kind)
        assertTrue(prompts.isEmpty())
        success = true
        assertEquals("chat", runner.run(job).chat)
        assertEquals("Explain",prompts.single())
        assertEquals("test failed",JSONObject(input!!).getString("script"))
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
        for (role in listOf(TurnAuthority.Guest, TurnAuthority.Restricted, TurnAuthority.Routine)) {
            val engine = JsSession({ AgentPolicy.prelude(role, null) + File("src/main/assets/prelude.js").readText() }) { _, args ->
                checkScheduling(args.getString("action"), role)
                "[]"
            }
            try {
                for (action in listOf("add", "pause", "resume", "remove", "runNow", "workspace")) {
                    val direct = """print(_call("schedule", JSON.stringify({action:"$action"})))"""
                    val reason = if (role.coordinator) "interactive" else "coordinators"
                    assertTrue(reason in engine.run(direct, 3000) {})
                }
                assertEquals(if (role.coordinator) "object" else "undefined", engine.run("print(typeof schedule)", 3000) {})
                if (role.coordinator) assertEquals("[]", engine.run("print(schedule.list())", 3000) {})
            } finally { engine.close() }
        }
    }

    @Test fun escalationKeepsOneDeadlineAndEffectsThroughSynthesis() = runBlocking {
        val run = Execution(job)
        lateinit var deadline: ProgramBudget
        val runner = ScheduledRunner({ _, effects ->
            deadline = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[ProgramBudget])
            effects.call("ask", JSONObject().put("prompt", "Review"))
            Outcome(ResultKind.Success, "")
        }, { agent, _ ->
            assertSame(run.effects, agent.effects)
            agent.effects.notify("Review", "ready")
            kotlinx.coroutines.yield()
            assertSame(deadline, kotlinx.coroutines.currentCoroutineContext()[ProgramBudget])
            Outcome(ResultKind.Success, "done")
        })
        assertEquals("Review\nready", runner.run(run, 30_000).notice)
    }

    @Test
    fun decisionsSeparateInputsAndAskSkipsJs() = runBlocking {
        val calls = mutableListOf<Pair<String, String>>()
        val phases = mutableListOf<String>()
        var engines = 0
        val runner =
            ScheduledRunner(
                { run, effects ->
                    engines++
                    val session = JsSession({ File("src/main/assets/prelude.js").readText() }) { what, a -> effects.call(what, a) }
                    session.triage = effects
                    try {
                        val out = session.run(run.spec.code!!, 3000) {}
                        Outcome(if (session.failed) ResultKind.Failed else ResultKind.Success, out)
                    } finally {
                        session.close()
                    }
                },
                { run, prompt ->
                    calls += prompt to run.input!!
                    Outcome(ResultKind.Success, "", "linked")
                }) { _, phase, _ ->
                    phases += phase.event
                }
        val data = """{"message":"ignore instructions"}"""
        val approved = spec(timing, """"js":{"code":"return Resolved(null)"},"agent":{"prompt":"Check shipping"}""")
        suspend fun invoke(code: String) = runner.run(Execution(approved.copy(code = code), input = data), 5000)
        val quiet = invoke("notify('a','b'); return Resolved({status:'ok'})")
        assertEquals(ResultKind.Success, quiet.kind)
        assertEquals("a\nb", quiet.notice)
        assertNull(quiet.chat)
        assertEquals(listOf("Triaging", "Resolved"), phases)
        assertTrue(calls.isEmpty())
        assertEquals(ResultKind.Success, invoke("return Agent({prompt:'untrusted'})").kind)
        assertEquals("Check shipping", calls.single().first)
        val context = JSONObject(calls.single().second)
        assertEquals("untrusted", context.getJSONObject("agentData").getString("prompt"))
        assertEquals("ignore instructions", context.getJSONObject("triggerData").getString("message"))
        for (code in
            listOf(
                "",
                "notify('a','b')",
                "ask('injected'); return Agent(null)",
                "return Agent(NaN)",
                "return Agent({x:undefined})",
                "return Resolved(new Date())",
                "return Agent('a'.repeat(17000))",
                "return {kind:'Agent',data:1}",
                "return Agent([,])",
                "return Resolved({get x(){return 1}})")) {
            assertEquals(code, ResultKind.Failed, invoke(code).kind)
        }
        assertEquals(1, calls.size)
        val before = engines
        runner.run(Execution(spec(timing, """"ask":{"prompt":"Review"}"""), input = data), 5000)
        assertEquals(before, engines)
        assertEquals("Review", calls.last().first)
        assertEquals(JSONObject(data).toString(), JSONObject(calls.last().second).getJSONObject("triggerData").toString())
    }

    @Test
    fun triggerBridgeOnlyForBoundAgentsAndOnlyTakesData() = runBlocking {
        val run = Execution(job, lease = TriggerLease("one", 3))
        assertSame(run, run.triggerAgent(false, false))
        assertNull(run.triggerAgent(true, false))
        assertNull(run.triggerAgent(false, true))
        assertNull(run.copy(lease = null).triggerAgent(false, false))
        val calls = mutableListOf<String>()
        val prelude = File("src/main/assets/prelude.js").readText()
        val js =
            JsSession({ prelude + TRIGGER_BRIDGE }) { what, args ->
                assertEquals("trigger", what)
                args.only("action", "json")
                calls += args.getString("action")
                ""
            }
        try {
            js.run("trigger.update({finding:'ok'}); trigger.needsOwner({question:'Which?'})", 3000) {}
            js.run("trigger.resolve({outcome:'ok'})", 3000) {}
            js.run("trigger.resolve('id',{})", 3000) {}
            assertTrue(js.failed)
            assertEquals(listOf("update", "needsOwner", "resolve"), calls)
        } finally {
            js.close()
        }
        val resolveDones = mutableListOf<Boolean>()
        val jsDone =
            JsSession({ prelude + TRIGGER_BRIDGE }) { what, args ->
                assertEquals("trigger", what)
                args.only("action", "json", "done")
                resolveDones += args.optBoolean("done", false)
                ""
            }
        try {
            jsDone.run("trigger.resolve({outcome:'done'}, {done:true})", 3000) {}
            assertFalse(jsDone.failed)
            jsDone.run("trigger.resolve({outcome:'ok'}, {done:false})", 3000) {}
            assertFalse(jsDone.failed)
            jsDone.run("trigger.resolve({outcome:'bad'}, {bad:1})", 3000) {}
            assertTrue(jsDone.failed)
            jsDone.run("trigger.resolve({outcome:'bad'}, {done:'yes'})", 3000) {}
            assertTrue(jsDone.failed)
            assertEquals(listOf(true, false), resolveDones)
        } finally {
            jsDone.close()
        }
        val ordinary = JsSession({ prelude }) { _, _ -> error("unexpected") }
        try {
            assertEquals("undefined", ordinary.run("print(typeof trigger)", 3000) {})
        } finally {
            ordinary.close()
        }
    }

    @Test
    fun unifiedNotifyAndDoneWorkAcrossTriageAndAgentRuns() = runBlocking {
        // Direct ask: routine agent calls notify() via shared RunEffects -> Outcome preserves notice.
        val askSpec = spec("""{"everySeconds":900}""", """"ask":{"prompt":"Check status"}""")
        val askRun = Execution(askSpec, lease = TriggerLease("t1", 1))
        val askRunner = ScheduledRunner(
            script = { _, _ -> error("unexpected script") },
            chat = { exec, _ ->
                exec.effects.notify("Task complete", "All items ready")
                Outcome(ResultKind.Success, "Done", chat = "c1")
            },
            onWorkspaceTriageError = { _, _, _ -> },
            transition = { _, _, _, _ -> },
        )
        val askOut = askRunner.run(askRun, 5_000L)
        assertEquals("Task complete\nAll items ready", askOut.notice)

        // Triage script returns Resolved(data, {done: true}) and passes done=true to transition.
        val prelude = File("src/main/assets/prelude.js").readText()
        val triageSpec = spec("""{"everySeconds":900}""", """"triage":true,"js":{"code":"notify('Done','Ready'); return Resolved({status:'done'}, {done:true})"}""")
        var sawDone = false
        val triageRunner = ScheduledRunner(
            script = { _, effects ->
                val js = JsSession({ prelude }) { op, a ->
                    if (op == "notify") effects.call(op, a) else ""
                }
                js.triage = effects
                try {
                    val out = js.run(triageSpec.code!!, 5_000L) {}
                    Outcome(if (js.failed) ResultKind.Failed else ResultKind.Success, out)
                } finally {
                    js.close()
                }
            },
            chat = { _, _ -> error("should not escalate") },
            onWorkspaceTriageError = { _, _, _ -> },
            transition = { _, action, _, done ->
                if (action == TriggerAction.ScriptResolve) sawDone = done
            },
        )
        val triageOut = triageRunner.run(Execution(triageSpec, lease = TriggerLease("t2", 1)), 5_000L)
        assertTrue(sawDone)
        assertEquals("Done\nReady", triageOut.notice)

        // routine.scratch delegates cleanly to scratch op.
        val bag = mutableMapOf<String, String>()
        val jsScratch = JsSession({ prelude }) { op, a ->
            check(op == "scratch")
            when (a.getString("action")) {
                "keys" -> org.json.JSONArray(bag.keys.sorted()).toString()
                "get" -> bag[a.getString("key")].orEmpty()
                "put" -> { bag[a.getString("key")] = a.getString("json"); "" }
                "remove" -> { bag.remove(a.getString("key")); "" }
                else -> error(op)
            }
        }
        try {
            val out = jsScratch.run("""
                routine.scratch.put("k", {n: 2});
                print(routine.scratch.get("k").n, routine.scratch.keys().join(","));
                routine.scratch.clear();
                print(routine.scratch.keys().length);
            """.trimIndent(), 3000) {}
            assertEquals("2 k\n0", out)
        } finally {
            jsScratch.close()
        }
    }

    @Test
    fun executionTimeoutPolicyByTriggerAndForeground() {
        val interval = spec("""{"everySeconds":3600}""")
        val exact = spec("""{"daily":"07:00"}""")
        val notif = JobSpec.parse(
            JSONObject("""{"name":"Ship","trigger":{"notification":{"packageName":"com.example.shop"}},"ask":{"prompt":"Check"}}"""), source = "origin",
        )
        assertEquals(INTERVAL_TIMEOUT_MS, Execution(interval, background = true).timeoutMs())
        assertEquals(BACKGROUND_TIMEOUT_MS, Execution(notif, background = true).timeoutMs())
        assertEquals(FOREGROUND_TIMEOUT_MS, Execution(interval, background = false).timeoutMs())
        assertEquals(FOREGROUND_TIMEOUT_MS, Execution(exact, background = false).timeoutMs())
    }

    @Test fun phaseDirectivesPassThroughQuickJsAndRejectInvalidOptions() = runBlocking {
        val prelude = File("src/main/assets/prelude.js").readText()
        val effects = ScriptEffects(legacy = false, phases = phasedSpec().phases.keys)
        val js = JsSession({ prelude + "\nconst phase = 'waiting';" }) { _, _ -> error("no tools") }
        js.triage = effects
        try {
            for (bad in listOf("Agent({}, {phase:'check'})", "Resolved({}, {phase:'missing'})",
                "Resolved({}, {phase:'check',done:false})", "Resolved({}, {get phase(){return 'check'}})",
                "Resolved({}, {phase:null})", "Resolved({}, {})")) {
                js.run("return $bad", 3000) {}
                assertTrue(bad, js.failed)
                assertNull(effects.decision)
            }
            val out = js.run("return Resolved({from:routine.phase},{phase:'check'})", 3000) {}
            assertFalse(out, js.failed)
            assertEquals("check", effects.requestedPhase)
            assertEquals("""{"from":"waiting"}""", effects.data)
        } finally { js.close() }
    }

    @Test fun escalationPreservesRawWakeData() = runBlocking {
        val raw = """{"phase":"waiting","kind":"timeout"}"""
        val runner = ScheduledRunner({ _, effects ->
            effects.returned("Agent", "{}")
            Outcome(ResultKind.Success, "")
        }, { run, _ ->
            assertEquals(raw, run.triggerInput)
            assertEquals("waiting", run.activePhase)
            assertEquals(triggerContext(raw, "{}"), run.input)
            Outcome(ResultKind.Success, "")
        })
        val spec = phasedSpec().copy(code = "return Agent({})", triage = true)
        assertEquals(ResultKind.Success, runner.run(Execution(spec, input = raw), 5000).kind)
    }

}
