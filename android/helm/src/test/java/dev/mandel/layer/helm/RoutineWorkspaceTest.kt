package dev.mandel.layer.helm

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
class RoutineWorkspaceTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun clock(now: Long = 10_000L) = ClockReading(now, ZoneId.of("UTC"), 1_000L, 1)

    private fun addRecurringRoutine(store: JobStore, source: String, mode: String): Plan {
        val raw = JSONObject(
            """{"name":"Hourly check","threadMode":"$mode","when":{"everySeconds":3600},"ask":{"prompt":"Check status"}}""",
        )
        val spec = JobSpec.parse(raw, source = source)
        val prop = store.propose(source, "add", null, spec, clock())
        return store.install(prop, clock()) {}
    }

    @Test
    fun pathNormalizationAndLimitsEnforced() {
        assertEquals("check.js", RoutineWorkspace.normalizePath("./check.js"))
        assertEquals("lib/helpers.js", RoutineWorkspace.normalizePath("/lib/helpers.js"))
        for (bad in listOf("", "  ", "..", "a/../b.js", "a//b.js", "a\\b.js", ".helm-rev", "dir/")) {
            assertTrue("Expected failure for '$bad'", runCatching { RoutineWorkspace.normalizePath(bad) }.isFailure)
        }

        val store = JobStore(File(temp.root, "limits.db")) { 1_000L }
        store.use { s ->
            val p = addRecurringRoutine(s, "chat-1", "SHARED")
            // Playbook 8 KiB cap
            assertTrue(runCatching { s.setWorkspacePlaybook(p.id, "a".repeat(RoutineWorkspace.MAX_PLAYBOOK_BYTES + 1), "Owner") }.isFailure)
            val saved = s.setWorkspacePlaybook(p.id, "Use check.js first.", "Owner")
            assertEquals(1L, saved.revision)

            // Concurrent edit revision conflict
            assertTrue(runCatching { s.setWorkspacePlaybook(p.id, "Conflict", "Owner", expectedRevision = 0L) }.isFailure)
            val updated = s.setWorkspacePlaybook(p.id, "Updated", "Owner", expectedRevision = 1L)
            assertEquals(2L, updated.revision)

            // NUL byte rejected
            assertTrue(runCatching { s.writeWorkspaceFile(p.id, "bad.js", "a\u0000b", "Routine") }.isFailure)

            // Triage must exist and be .js
            s.writeWorkspaceFile(p.id, "notes.txt", "hello", "Routine")
            assertTrue(runCatching { s.setWorkspaceTriage(p.id, "notes.txt", "Routine") }.isFailure)
            assertTrue(runCatching { s.setWorkspaceTriage(p.id, "missing.js", "Routine") }.isFailure)

            s.writeWorkspaceFile(p.id, "triage.js", "module.exports = () => Resolved({ok:true});", "Routine")
            val withTriage = s.setWorkspaceTriage(p.id, "triage.js", "Routine")
            assertEquals("triage.js", withTriage.triage)
            assertEquals("2 files · Auto", withTriage.summaryLabel())

            // Deleting active triage file disables triage with note
            assertTrue(s.removeWorkspaceFile(p.id, "triage.js", "Owner"))
            val afterDel = s.workspace(p.id)
            assertNull(afterDel.triage)
            assertTrue(afterDel.triageNote!!.contains("triage.js"))
        }
    }

    @Test
    fun workspaceSurvivesPlanUpdatesAcrossAllModesAndCleansUpOnPurge() {
        val store = JobStore(File(temp.root, "lifecycle.db")) { 5_000L }
        store.use { s ->
            val pThis = addRecurringRoutine(s, "chat-personal", "THIS_CHAT")
            val pShared = addRecurringRoutine(s, "chat-personal", "SHARED")
            val pNew = addRecurringRoutine(s, "chat-personal", "NEW_PER_RUN")

            for (p in listOf(pThis, pShared, pNew)) {
                s.setWorkspacePlaybook(p.id, "Playbook for ${p.spec.threadMode}", "Routine")
                s.writeWorkspaceFile(p.id, "helper.js", "module.exports = () => 42;", "Routine")
                s.setWorkspaceTriage(p.id, "helper.js", "Routine")
            }

            // Updating a plan uses INSERT OR REPLACE in JobStore.save — workspace MUST survive!
            val renamedRaw = JSONObject(
                """{"name":"Renamed","threadMode":"SHARED","when":{"everySeconds":3600},"ask":{"prompt":"Check status"}}""",
            )
            val prop = s.propose("chat-personal", "add", pShared.id, JobSpec.parse(renamedRaw, source = "chat-personal"), clock(6_000L))
            s.install(prop, clock(6_000L)) {}
            assertEquals("Playbook for SHARED", s.workspace(pShared.id).playbook)
            assertEquals("helper.js", s.workspace(pShared.id).triage)

            // Purging chat-personal deletes THIS_CHAT routine + workspace + queues Linux cleanup,
            // while preserving SHARED and NEW_PER_RUN workspaces.
            s.purgeChat("chat-personal")
            assertNull(s.get(pThis.id))
            assertTrue(s.workspace(pThis.id).isEmpty)
            assertTrue(s.pendingLinuxCleanups().any { it.job == pThis.id && it.folder == "routine-${pThis.id}" })

            assertEquals("Playbook for SHARED", s.workspace(pShared.id).playbook)
            assertEquals("Playbook for NEW_PER_RUN", s.workspace(pNew.id).playbook)
        }
    }

    @Test
    fun preludeCommonJsLoaderCyclesCacheInvalidationAndResolvedToken() = runBlocking {
        val store = JobStore(File(temp.root, "js.db")) { 10_000L }
        store.use { s ->
            val p = addRecurringRoutine(s, "chat-1", "NEW_PER_RUN")
            val session = JsSession({
                File("src/main/assets/prelude.js").readText() +
                    "\nconst triggerData = Object.freeze({price: 72});"
            }) { what, args ->
                if (what == "routine") s.callWorkspaceInteractive(p.id, p.spec, args, "Routine")
                else error("Unexpected op $what")
            }
            try {
                // Playbook getter/setter, file starting with "error: ", nested CommonJS + JSON, cycles, cache invalidation
                val setupOut = session.run(
                    """
                    routine.playbook = "Line 1";
                    routine.playbook += "\nLine 2";
                    print(routine.playbook);
                    routine.write("errlike.txt", "error: not actually an error");
                    print(routine.read("errlike.txt"));
                    routine.write("cfg.json", JSON.stringify({threshold: 75}));
                    routine.write("lib/calc.js", "const cfg = require('../cfg.json'); module.exports = p => p < cfg.threshold;");
                    routine.write("a.js", "exports.name = 'A'; const b = require('./b.js'); exports.peer = b.name;");
                    routine.write("b.js", "exports.name = 'B'; const a = require('./a.js'); exports.peer = a.name;");
                    routine.write("triage.js", "const under = require('./lib/calc.js'); module.exports = d => under(d.price) ? Agent({deal:d.price}) : Resolved({ok:true});");
                    print(routine.require("a.js").peer);
                    routine.write("lib/calc.js", "const cfg = require('../cfg.json'); module.exports = p => p < 70;");
                    print(routine.require("lib/calc.js")(72));
                    routine.triage = "triage.js";
                    print(routine.triage);
                    print(routine.dir);
                    """.trimIndent(),
                    5_000L,
                ) {}
                assertFalse("Unexpected JS failure: $setupOut", session.failed)
                assertEquals(
                    "Line 1\nLine 2\nerror: not actually an error\nB\nfalse\ntriage.js\n/work/routine-${p.id}",
                    setupOut,
                )

                // Error preserves filename
                val errOut = session.run(
                    """
                    routine.write("boom.js", "module.exports = () => { throw new Error('kaboom'); };");
                    routine.run("boom.js");
                    """.trimIndent(),
                    5_000L,
                ) {}
                assertTrue(session.failed)
                assertTrue("Expected filename in error: $errOut", errOut.contains("boom.js") || errOut.contains("kaboom"))
            } finally {
                session.close()
            }

            // Regression: helper returned via routine.run() produces a genuine Resolved() WeakMap token!
            val effective = s.effectiveScript(p)
            assertNotNull(effective)
            assertEquals("triage.js", effective!!.workspaceEntry)
            val effects = ScriptEffects(legacy = false)
            val triageSession = JsSession({
                File("src/main/assets/prelude.js").readText() +
                    "\nconst triggerData = Object.freeze({price: 72});"
            }) { what, args ->
                if (what == "routine") s.callWorkspaceInteractive(p.id, p.spec, args, "Routine")
                else error("Unexpected op $what")
            }
            triageSession.triage = effects
            try {
                val out = triageSession.run(effective.code, 5_000L) {}
                assertFalse("Triage failed: $out", triageSession.failed)
                assertEquals("Resolved", effects.decision)
                assertEquals("""{"ok":true}""", effects.data)
            } finally {
                triageSession.close()
            }
        }
    }

    @Test
    fun autonomousTriageResolvesZeroLlmAndAutoRecoversOnError() = runBlocking {
        val raw = JSONObject("""{"name":"Price","when":{"everySeconds":3600},"ask":{"prompt":"Investigate price"}}""")
        val jobSpec = JobSpec.parse(raw, source = "chat-1")
        val disabledNotes = mutableListOf<Pair<String, String>>()
        val agentCalls = mutableListOf<Pair<String, String?>>()
        val phases = mutableListOf<TriggerAction>()

        // 1. Zero-LLM resolution
        val runnerResolve = ScheduledRunner(
            script = { _, effects ->
                effects.returned("Resolved", """{"unchanged":true}""")
                Outcome(ResultKind.Success, "")
            },
            chat = { _, _ -> error("Model should not be called on Resolved") },
            transition = { _, action, _, _ -> phases += action },
            onWorkspaceTriageError = { _, file, msg -> disabledNotes += file to msg },
        )
        val okExec = Execution(
            spec = jobSpec,
            effectiveScript = EffectiveScript("return await routine.run('triage.js', triggerData);", triage = true, workspaceEntry = "triage.js"),
        )
        val okOutcome = runnerResolve.run(okExec, 10_000L)
        assertEquals(ResultKind.Success, okOutcome.kind)
        assertEquals(listOf(TriggerAction.Triage, TriggerAction.ScriptResolve), phases)
        assertTrue(disabledNotes.isEmpty())

        // 2. Broken workspace triage auto-disables and escalates cleanly to fallback agent
        phases.clear()
        val runnerRecover = ScheduledRunner(
            script = { _, _ -> Outcome(ResultKind.Failed, "error: triage.js: ReferenceError: oops is not defined") },
            chat = { run, prompt ->
                agentCalls += prompt to run.input
                Outcome(ResultKind.Success, "Handled by agent", "chat-1")
            },
            transition = { _, action, _, _ -> phases += action },
            onWorkspaceTriageError = { _, file, msg -> disabledNotes += file to msg },
        )
        val brokenOutcome = runnerRecover.run(okExec, 10_000L)
        assertEquals(ResultKind.Success, brokenOutcome.kind)
        assertEquals("chat-1", brokenOutcome.chat)
        assertEquals(1, disabledNotes.size)
        assertEquals("triage.js", disabledNotes.single().first)
        assertTrue(disabledNotes.single().second.contains("ReferenceError"))
        assertEquals(listOf(TriggerAction.Triage, TriggerAction.Escalate), phases)
        assertEquals("Investigate price", agentCalls.single().first)
        assertTrue(agentCalls.single().second!!.contains("triageError"))
    }

    @Test
    fun promptBlockAndSkillPromotionRespectBudgets() {
        val snap = WorkspaceSnapshot(
            job = "j1",
            playbook = "a".repeat(2_000),
            triage = "triage.js",
            files = listOf(
                RoutineFileMeta("rides.js", 842, 1, 100L, "Routine"),
                RoutineFileMeta("triage.js", 391, 1, 100L, "Routine"),
            ),
        )
        val cloud = RoutineWorkspace.renderPromptBlock(snap, listOf("lastBest"), hasExplicitJs = false, onPhone = false)
        assertTrue(cloud.contains("rides.js (842 B)"))
        assertTrue(cloud.contains("Scratch keys: lastBest"))
        assertTrue(cloud.contains("Automatic check: triage.js"))
        assertFalse(cloud.contains("truncated"))

        val local = RoutineWorkspace.renderPromptBlock(snap, listOf("lastBest"), hasExplicitJs = false, onPhone = true)
        assertTrue(local.contains("truncated; read routine.playbook"))

        val promoted = buildPromotedSkillBody(
            "Hourly ride",
            "Check Uber and Lyft hourly.",
            listOf(RoutineFile("rides.js", "module.exports = () => 1;", 24, 1, 100L, "Routine")),
        )
        assertTrue(promoted.contains("Check Uber and Lyft hourly."))
        assertTrue(promoted.contains("## rides.js"))
        assertTrue(promoted.contains("```js"))
    }

    @Test fun commonJsSeesPhaseWithoutTriggerAuthority() = runBlocking {
        val js = JsSession({ File("src/main/assets/prelude.js").readText() + "\nconst phase = 'waiting';" }) { _, _ ->
            JSONObject().put("found", true).put("text",
                "module.exports = () => [phase, routine.phase, typeof trigger].join('/')").toString()
        }
        try {
            assertEquals("waiting/waiting/undefined", js.run("print(routine.run('check.js'))", 3000) {})
        } finally { js.close() }
    }

}
