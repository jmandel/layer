package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.ToolUse
import dev.mandel.layer.client.inference.Usage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
class TrialTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun clock(now: Long = 10_000L) = ClockReading(now, ZoneId.of("UTC"), 1_000L, 1)

    private fun makePlan(store: JobStore, mode: String = "THIS_CHAT", source: String = "chat-parent"): Plan {
        val raw = JSONObject(
            """{"name":"Airport ride","threadMode":"$mode","when":{"everySeconds":3600},"ask":{"prompt":"Check Uber and Lyft fares"}}""",
        )
        val spec = JobSpec.parse(raw, source = source)
        val prop = store.propose(source, "add", null, spec, clock())
        return store.install(prop, clock()) {}
    }

    @Test fun trialProgramsCannotReachLiveWorkersEvenThroughRawCalls() = runBlocking {
        val role = TurnAuthority.Restricted
        var mutations = 0
        val js = JsSession({ AgentPolicy.prelude(role, null) + File("src/main/assets/prelude.js").readText() }) { _, _ ->
            AgentPolicy.requireAgentAccess(role)
            mutations++
            "{}"
        }
        try {
            for (code in listOf("agents.spawn({})", "swarm.spawn({})", "swarm.spawnMany({n:1})", "board.post('hello')",
                "_op('agentSpawn')", "_op('swarmSpawn')", "_op('swarmSpawnMany')", "_op('boardPost')")) {
                js.run(code, 3000) {}
                assertTrue(code, js.failed)
            }
            assertEquals(0, mutations)
        } finally { js.close() }
    }

    @Test
    fun trialStateIsolatesScratchWorkspaceAndLinuxDirFromProduction() {
        val store = JobStore(File(temp.root, "prod.db")) { 10_000L }
        store.use { s ->
            val p = makePlan(s)
            s.setWorkspacePlaybook(p.id, "Original playbook", "Owner")
            s.writeWorkspaceFile(p.id, "uber.js", "module.exports = () => 80;", "Owner")

            val (ws, files) = s.workspace(p.id) to s.workspaceFiles(p.id)
            val trialState = TrialState.create(
                plan = p,
                trialId = "t1",
                workspace = ws,
                files = files,
                scratchEntries = listOf("lastFare" to "80"),
                now = { 20_000L },
            )
            trialState.use { ts ->
                // Info points to attempt-scoped Linux dir, NOT production /work/routine-<jobId>
                val info = JSONObject(ts.workspace(JSONObject().put("action", "info"), "Routine"))
                assertEquals("/work/trial-t1", info.getString("dir"))

                // Mutate private scratch, playbook, files, notices
                ts.scratch(JSONObject().put("action", "put").put("key", "lastFare").put("json", "65"))
                ts.scratch(JSONObject().put("action", "put").put("key", "provider").put("json", "\"Uber\""))
                ts.workspace(JSONObject().put("action", "setPlaybook").put("text", "Updated playbook"), "Routine")
                ts.workspace(JSONObject().put("action", "write").put("path", "uber.js").put("text", "module.exports = () => 65;"), "Routine")
                ts.workspace(JSONObject().put("action", "write").put("path", "triage.js").put("text", "module.exports = () => Resolved({ok:true});"), "Routine")
                ts.workspace(JSONObject().put("action", "setTriage").put("path", "triage.js"), "Routine")
                ts.recordNotice("Deal", "UberX \$65")

                assertEquals(2, ts.scratchChangesJson().length())
                assertEquals(4, ts.workspaceChangesJson().length())
                assertEquals(1, ts.notificationsJson().length())

                // Production JobStore remained completely untouched!
                val prodWs = s.workspace(p.id)
                assertEquals("Original playbook", prodWs.playbook)
                assertNull(prodWs.triage)
                assertEquals("module.exports = () => 80;", s.workspaceFile(p.id, "uber.js")!!.body)
                assertNull(s.workspaceFile(p.id, "triage.js"))
            }
        }
    }

    @Test
    fun thisChatSnapshotExcludesActiveAuthoringTurn() {
        val store = JobStore(File(temp.root, "snap.db")) { 10_000L }
        store.use { s ->
            val p = makePlan(s, mode = "THIS_CHAT", source = "personal-1")
            val e1 = Entry(id = "e1", parent = null, kind = Entry.Kind.OWNER, text = "Watch Uber hourly", turn = "t1")
            val e2 = Entry(id = "e2", parent = "e1", kind = Entry.Kind.SAY, text = "Routine created.", turn = "t1")
            val e3 = Entry(id = "e3", parent = "e2", kind = Entry.Kind.OWNER, text = "Test it", turn = "t2")
            val e4 = Entry(
                id = "e4",
                parent = "e3",
                kind = Entry.Kind.TOOL,
                turn = "t2",
                tool = ToolRun("c1", "js", """{"about":"Testing","code":"schedule.trial(...)"}""", state = ToolRun.State.RUNNING),
            )
            val parentChat = Chat("personal-1", "Rides", entries = listOf(e1, e2, e3, e4), leaf = "e4")

            val snap = TrialSession.snapshotChat("trial-1", p, parentChat, parentActiveTurnId = "t2", historyMode = "auto")
            assertEquals(listOf("e1", "e2"), snap.path.map { it.id })
            assertEquals("e2", snap.leaf)

            val fresh = TrialSession.snapshotChat("trial-2", p, parentChat, parentActiveTurnId = "t2", historyMode = "fresh")
            assertTrue(fresh.path.isEmpty())
            assertNull(fresh.leaf)
            val independent = makePlan(s, mode = "NEW_CHAT", source = "personal-1")
            assertTrue(TrialSession.snapshotChat("trial-3", independent, parentChat, "t2", "auto").path.isEmpty())
        }
    }

    @Test fun trialDispositionSkipsSiblingsAndPresentsOneFinalReply() = runBlocking {
        JobStore(File(temp.root, "reply.db")).use { store ->
            val p = makePlan(store)
            val state = TrialState.create(p, "trial", store.workspace(p.id), emptyList(), emptyList())
            var asks = 0
            var tools = 0
            val session = TrialSession("trial", p.source, state, Execution(p.spec, dryRun = true),
                Chat("trial", p.spec.name), null, object : TrialDriver {
                    override fun clock() = 1_000L
                    override fun online() = true
                    override fun ask(session: TrialSession) = flow<InferenceEvent> {
                        if (++asks == 1) {
                            for (id in listOf("first", "second"))
                                emit(InferenceEvent.ToolCall(ToolUse(id, "js", """{"about":"Resolve","code":"trigger.resolve({})"}""")))
                        } else {
                            check(session.execution.effects.disposition != null)
                            emit(InferenceEvent.Delta("The fare is 25."))
                        }
                        emit(InferenceEvent.Completed(Usage()))
                    }
                    override suspend fun runTriage(session: TrialSession, effective: EffectiveScript, effects: ScriptEffects): Outcome =
                        error("Unexpected script")
                    override suspend fun runTool(session: TrialSession, call: Entry): Pair<String, String?> {
                        tools++
                        state.trigger.transition(TriggerAction.Resolve, "Agent", """{"outcome":"25"}""", true)
                        return "ok" to null
                    }
                    override suspend fun cleanup(session: TrialSession) {}
                })
            try {
                assertEquals("call", session.step().getString("kind"))
                assertFalse(session.run().getBoolean("done"))
                val done = session.step()
                assertEquals("The fare is 25.", done.getString("text"))
                assertEquals("Resolved", done.getJSONObject("trigger").getString("state"))
                assertEquals("done", session.step().getString("kind"))
                assertEquals(2, asks)
                assertEquals(1, tools)
            } finally { session.close() }
        }
    }

    @Test
    fun forwardOnlySteppingSupportsTriageMultiCallSyntheticReplyLiveRunAndUnresolved() = runBlocking {
        val store = JobStore(File(temp.root, "step.db")) { 10_000L }
        store.use { s ->
            val p = makePlan(s)
            s.writeWorkspaceFile(p.id, "triage.js", "module.exports = () => Resolved({ok:true});", "Owner")
            s.setWorkspaceTriage(p.id, "triage.js", "Owner")

            // 1. Triage proposal is reviewable; synthetic Resolved skips model calls completely
            var asks = 0
            var toolRuns = 0
            val state1 = TrialState.create(p, "t1", s.workspace(p.id), s.workspaceFiles(p.id), emptyList())
            val session1 = TrialSession(
                id = "t1",
                parentChatId = "chat-parent",
                state = state1,
                initialExecution = Execution(p.spec, jobId = p.id, revision = p.revision, source = p.source, dryRun = true),
                initialChat = Chat("t1", p.spec.name, model = p.spec.model, off = p.spec.off),
                promptOverride = null,
                driver = object : TrialDriver {
                    override fun clock() = 1_000L
                    override fun online() = true
                    override fun ask(session: TrialSession): Flow<InferenceEvent> { asks++; error("Should not call model") }
                    override suspend fun runTriage(session: TrialSession, effective: EffectiveScript, effects: ScriptEffects): Outcome = error("Should not run live")
                    override suspend fun runTool(session: TrialSession, call: Entry): Pair<String, String?> = error("Should not run tool")
                    override suspend fun cleanup(session: TrialSession) {}
                },
            )
            val prop1 = session1.step()
            assertEquals("triage", prop1.getString("kind"))
            assertEquals("triage.js", prop1.getString("file"))
            // Calling step() twice is idempotent and never auto-executes
            assertEquals("triage", session1.step().getString("kind"))
            val res1 = session1.reply(JSONObject().put("decision", "Resolved").put("data", JSONObject().put("ok", true)))
            assertTrue(res1.getBoolean("done"))
            assertEquals("Resolved", res1.getJSONObject("trigger").getString("state"))
            assertEquals(0, asks)
            session1.close()
            assertTrue(runCatching { session1.step() }.isFailure)

            // 2. Broken live triage auto-disables in TrialState ONLY and escalates to multi-call model turn
            val state2 = TrialState.create(p, "t2", s.workspace(p.id), s.workspaceFiles(p.id), emptyList())
            var cleaned = false
            val session2 = TrialSession(
                id = "t2",
                parentChatId = "chat-parent",
                state = state2,
                initialExecution = Execution(p.spec, jobId = p.id, revision = p.revision, source = p.source, dryRun = true),
                initialChat = Chat("t2", p.spec.name, model = p.spec.model, off = p.spec.off),
                promptOverride = "Custom test prompt",
                driver = object : TrialDriver {
                    override fun clock() = 1_000L
                    override fun online() = true
                    override fun ask(session: TrialSession): Flow<InferenceEvent> {
                        asks++
                        return flow {
                            if (asks == 1) {
                                emit(InferenceEvent.Delta("Checking both apps."))
                                emit(InferenceEvent.ToolCall(ToolUse("c1", "js", """{"about":"Check Uber","code":"ui.open('Uber')"}""")))
                                emit(InferenceEvent.ToolCall(ToolUse("c2", "js", """{"about":"Check Lyft","code":"ui.open('Lyft')"}""")))
                                emit(InferenceEvent.Completed(Usage(inputTokens = 100, outputTokens = 20)))
                            } else {
                                emit(InferenceEvent.Delta("Done checking."))
                                emit(InferenceEvent.Completed(Usage(inputTokens = 120, outputTokens = 10)))
                            }
                        }
                    }
                    override suspend fun runTriage(session: TrialSession, effective: EffectiveScript, effects: ScriptEffects): Outcome =
                        Outcome(ResultKind.Failed, "error: triage.js: boom")
                    override suspend fun runTool(session: TrialSession, call: Entry): Pair<String, String?> {
                        toolRuns++
                        return "Lyft: \$90" to null
                    }
                    override suspend fun cleanup(session: TrialSession) { cleaned = true }
                },
            )
            assertEquals("triage", session2.step().getString("kind"))
            val triageRes = session2.run()
            assertFalse(triageRes.getBoolean("done"))
            assertEquals("model", triageRes.getString("next"))
            assertTrue(triageRes.getString("wouldDisableTriage").contains("triage.js"))
            // Production triage is still enabled!
            assertEquals("triage.js", s.workspace(p.id).triage)

            // First call proposed; synthetic reply does NOT execute toolRuns
            val call1 = session2.step()
            assertEquals("call", call1.getString("kind"))
            assertEquals("Check Uber", call1.getString("about"))
            assertEquals(1, call1.getInt("queuedRemaining"))
            val rep1 = session2.reply(JSONObject().put("output", "UberX: \$65"))
            assertEquals("synthetic", rep1.getString("source"))
            assertEquals(0, toolRuns)

            // Second queued call surfaced WITHOUT extra inference
            val call2 = session2.step()
            assertEquals(1, asks)
            assertEquals("Check Lyft", call2.getString("about"))
            val run2 = session2.run()
            assertEquals("live", run2.getString("source"))
            assertEquals(1, toolRuns)

            // Final model turn finishes without trigger.resolve() -> Unresolved!
            val done = session2.step()
            assertEquals("done", done.getString("kind"))
            assertEquals("Unresolved", done.getJSONObject("trigger").getString("state"))
            assertFalse(done.getBoolean("wouldFinish"))
            assertEquals(2, asks)
            assertEquals("done", session2.inspect().getString("status"))
            session2.close()
            assertTrue(cleaned)

            // Triage synthetic reply with done=true sets wouldFinish without modifying the real Plan.
            val st3 = TrialState.create(p, "t-finish", s.workspace(p.id), s.workspaceFiles(p.id), emptyList())
            val session3 = TrialSession(
                id = "t-finish",
                parentChatId = "chat-1",
                state = st3,
                initialExecution = Execution(p.spec, jobId = p.id, revision = p.revision, source = p.source, dryRun = true),
                initialChat = Chat("t-finish", p.spec.name),
                promptOverride = null,
                driver = object : TrialDriver {
                    override fun clock(): Long = 0L
                    override fun online(): Boolean = true
                    override fun ask(session: TrialSession): Flow<InferenceEvent> = error("unused")
                    override suspend fun runTriage(session: TrialSession, effective: EffectiveScript, effects: ScriptEffects): Outcome = error("unused")
                    override suspend fun runTool(session: TrialSession, call: Entry): Pair<String, String?> = error("unused")
                    override suspend fun cleanup(session: TrialSession) {}
                },
            )
            assertEquals("triage", session3.step().getString("kind"))
            val res3 = session3.reply(JSONObject().put("decision", "Resolved").put("data", JSONObject().put("ok", true)).put("done", true))
            assertTrue(res3.getBoolean("done"))
            assertTrue(res3.getBoolean("wouldFinish"))
            assertTrue(session3.inspect().getBoolean("wouldFinish"))
            assertEquals(JobState.Active, s.get(p.id)!!.state)
            session3.close()
        }
    }

    @Test fun privatePhaseScratchAndSuccessorPreview() = runBlocking {
        JobStore(File(temp.root, "phases.db")).use { store ->
            val p = store.change(store.propose("chat", "add", null, phasedSpec("chat"), clock()), clock())!!
            store.writeWorkspaceFile(p.id, "check.js", "module.exports = () => Resolved(null)", "Owner")
            store.setWorkspaceTriage(p.id, "check.js", "Owner")
            fun seed(phase: String?, scratch: Map<String, String>) = TrialState.create(p, "trial", store.workspace(p.id),
                store.workspaceFiles(p.id), listOf("old" to "1", "other" to "2"), phaseOverride = phase, scratchOverrides = scratch)
            assertTrue(runCatching { seed("unknown", emptyMap()) }.isFailure)
            assertTrue(runCatching { seed(null, mapOf("x" to "x".repeat(131073))) }.isFailure)
            seed(null, emptyMap()).use { assertEquals("waiting", it.plan.activePhase) }
            TrialState.create(p.copy(previousShortWake = 1000, lastShortWake = 31000), "budget",
                store.workspace(p.id), emptyList(), emptyList(), now = { 31000L }).use {
                val next = it.preview(JSONObject(), resolved = true).getJSONObject("nextWakeup")
                assertEquals(901000L, next.getLong("due"))
                assertEquals(30, next.getInt("afterSeconds"))
            }
            val state = seed("check", mapOf("old" to "null", "attempts" to "3"))
            fun read(k: String) = state.scratch(JSONObject().put("action", "get").put("key", k))
            assertEquals("null", read("old"))
            assertEquals("2", read("other"))
            assertEquals("3", read("attempts"))
            assertEquals(0, state.scratchChangesJson().length())
            val session = TrialSession("trial", "chat", state, Execution(p.spec), Chat("trial", "Trial"), null,
                object : TrialDriver {
                    override fun clock() = 0L
                    override fun online() = true
                    override fun ask(session: TrialSession): Flow<InferenceEvent> = error("unused")
                    override suspend fun runTriage(session: TrialSession, effective: EffectiveScript, effects: ScriptEffects): Outcome = error("unused")
                    override suspend fun runTool(session: TrialSession, call: Entry): Pair<String, String?> = error("unused")
                    override suspend fun cleanup(session: TrialSession) {}
                })
            try {
                session.step()
                val reply = JSONObject().put("decision", "Resolved").put("phase", "missing").put("data", "ok")
                assertTrue(runCatching { session.reply(reply) }.isFailure)
                assertFalse(session.inspect().getBoolean("wouldRearm"))
                val result = session.reply(reply.put("phase", "waiting"))
                assertEquals("waiting", result.getString("requestedPhase"))
                assertEquals(JSONObject.quote("ok"), state.trigger.lastData)
                val preview = session.inspect()
                assertEquals("check", preview.getString("phase"))
                assertEquals("waiting", preview.getString("nextPhase"))
                assertEquals(30, preview.getJSONObject("nextWakeup").getInt("afterSeconds"))
                assertTrue(preview.getBoolean("wouldRearm"))
                assertFalse(preview.getBoolean("wouldFinish"))
                assertEquals(p, store.get(p.id))
            } finally { session.close() }
        }
    }

}
