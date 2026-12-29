package dev.mandel.layer.helm

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TriggerLifecycleTest {
    private val root = Files.createTempDirectory("trigger").toFile()
    private val time = reading("2027-01-01T00:00:00Z")
    private val db = JobStore(File(root, "scheduled.db")) { time.now }
    private val spec = spec("""{"everySeconds":900}""", """"ask":{"prompt":"Check shipping"}""", source = "source")
    private val plan = db.change(db.propose("source", "add", null, spec, time), time)!!
    private val reply = Ask(newId(), "Try Tuesday", emptyList(), How.NEXT)

    @After
    fun close() {
        db.close()
        root.deleteRecursively()
    }

    private fun Claim.execution() = Execution(plan.spec, id, plan.id, plan.revision, input = input, lease = lease, reply = reply,
        activePhase = plan.activePhase, armGeneration = plan.armGeneration, triggerInput = triggerInput)

    private fun claim() = db.claim(plan.id, plan.revision, plan.next, time, true)!!.execution()

    private fun working(chat: String = "source"): Execution {
        val run = claim()
        db.transition(run, TriggerAction.Triage)
        db.transition(run, TriggerAction.Escalate)
        db.admit(run, chat)
        return run
    }

    private fun state(run: Execution) = db.trigger(run.lease!!.id)!!

    private fun reject(block: () -> Unit) = assertTrue(runCatching(block).isFailure)

    @Test fun missingDispositionFailsButInterruptedCommittedDispositionWins() {
        val run = working()
        val lease = requireNotNull(run.lease)
        val before = lease.version
        db.transition(run, TriggerAction.Update, """{"finding":"in progress"}""")
        assertSame(lease, run.lease)
        assertEquals(before + 1, lease.version)
        db.finish(run.claimId, Outcome(ResultKind.Failed, "Finished without a disposition"))
        assertEquals(TriggerState.Failed, state(run).state)
        assertEquals(1, db.get(plan.id)!!.failures)
        val next = working()
        db.transition(next, TriggerAction.Resolve, """{"outcome":"delivered"}""")
        db.finish(next.claimId, Outcome(ResultKind.Failed, "Interrupted"))
        assertEquals(TriggerState.Resolved, state(next).state)
        assertEquals("delivered", state(next).summary)
        assertEquals(0, db.get(plan.id)!!.failures)
    }

    @Test fun fallbackKeepsStructuredDeliverablesAndOwnerQuestionsReadable() {
        val result = Disposition(TriggerAction.Resolve, """{"couplets":["First verse","Second verse"],"outcome":"Two stories"}""")
        assertEquals("Two stories\n\nCouplets\nFirst verse\n\nSecond verse", result.fallback())
        val question = Disposition(TriggerAction.NeedsOwner, """{"question":"Which day?"}""")
        assertEquals("Which day?", question.fallback())
    }

    @Test
    fun executionAndVersionFenceProgressAndDisposition() {
        val run = working()
        val stale = run.copy(lease = TriggerLease(run.claimId, state(run).version))
        reject { db.transition(run.copy(revision = 9), TriggerAction.Resolve, "{}") }
        reject { db.transition(run.copy(claimId = "wrong"), TriggerAction.Resolve, "{}") }
        reject { db.transition(run, TriggerAction.Update, "1e999") }
        reject { db.transition(run, TriggerAction.Update, JSONObject.quote("x".repeat(17000))) }
        db.transition(run, TriggerAction.Update, """{"finding":"late"}""")
        reject { db.transition(stale, TriggerAction.Resolve, "{}") }
        assertEquals(TriggerState.Working, state(run).state)
        db.transition(run, TriggerAction.Resolve, """{"outcome":"booked"}""")
        db.transition(run, TriggerAction.Resolve, """{"outcome":"booked"}""")
        reject { db.transition(run, TriggerAction.Resolve, "{}") }
        assertFalse(db.valid(run))
        reject { db.transition(run, TriggerAction.NeedsOwner, "{}") }
        reject { db.transition(run, TriggerAction.Update, "{}") }
        db.finish(run.claimId, Outcome(ResultKind.Success, ""))
        assertEquals("booked", state(run).summary)
        val events = db.timeline(run.claimId)
        assertEquals(listOf("Triggered", "Triaging", "Escalated", "Chat linked", "Update", "Resolved"), events.map { it.kind })
        assertEquals((1..state(run).version).toList(), events.map { it.seq })
    }

    @Test
    fun ownerContinuesOnlyTheChosenTriggerAndCanRevokeIt() {
        val first = working()
        db.transition(first, TriggerAction.NeedsOwner, """{"question":"Which day?"}""")
        db.finish(first.claimId, Outcome(ResultKind.Success, "done"))
        val second = working()
        db.finish(second.claimId, Outcome(ResultKind.Success, "done"))
        val selected = state(first)
        assertEquals("Which day?", selected.summary)
        val next = db.continueTrigger(selected, reply)
        assertEquals(first.claimId, next.lease!!.id)
        assertNotEquals(first.claimId, next.id)
        assertEquals(next.id, db.snapshot().running[plan.id])
        assertEquals("source", next.target)
        assertTrue(next.input!!.contains("Which day?"))
        val resumed = next.execution()
        db.admit(resumed, "source")
        reject { db.closeTrigger(selected, TriggerState.Resolved) }
        val current = state(first)
        db.closeTrigger(current, TriggerState.Dismissed)
        db.closeTrigger(current, TriggerState.Dismissed)
        reject { db.closeTrigger(current, TriggerState.Resolved) }
        reject { db.transition(resumed, TriggerAction.Resolve, "{}") }
        db.finish(next.id, Outcome(ResultKind.Failed, "race"))
        assertEquals(0, db.get(plan.id)!!.failures)
        assertEquals(TriggerState.Dismissed, state(first).state)
        assertEquals(TriggerState.Unresolved, state(second).state)
        db.closeTrigger(state(second), TriggerState.Resolved)
        reject { db.continueTrigger(state(second), reply) }
        assertEquals(2, db.snapshot().triggers.size)
    }

    @Test
    fun deletionClearsAllLinksAndWatchesButPreservesHistory() {
        val resolved = working()
        db.transition(resolved, TriggerAction.Resolve, "{}")
        db.finish(resolved.claimId, Outcome(ResultKind.Success, "private", "source"))
        val active = working()
        val watch = db.watches.install("source", WatchSpec("Timer", WatchTrigger.Timer(time.now + 3000, null)), time)
        db.forget("source")
        assertNull(db.watches.get(watch.id))
        reject { db.transition(active, TriggerAction.Resolve, "{}") }
        db.finish(active.claimId, Outcome(ResultKind.Success, "private", "source"))
        assertEquals(TriggerState.Resolved, state(resolved).state)
        assertEquals(TriggerState.Unresolved, state(active).state)
        assertEquals("Chat deleted", state(active).summary)
        assertTrue(db.snapshot().triggers.all { it.chat == null })
        assertTrue(db.history(plan.id).all { it.result.chat == null && it.result.text != "private" })
        assertEquals(plan.id, db.plans().single().id)
    }

    @Test
    fun unresolvedSurvivesLogTrimAndOnlyFailuresPause() {
        repeat(34) {
            val run = working()
            db.finish(run.claimId, Outcome(ResultKind.Success, "finished"))
        }
        assertEquals(34, db.snapshot().triggers.count { it.state == TriggerState.Unresolved })
        assertEquals(30, db.history(plan.id).size)
        assertEquals(0, db.get(plan.id)!!.failures)
        repeat(3) {
            val run = claim()
            db.finish(run.claimId, Outcome(ResultKind.Failed, "Interrupted"))
            assertEquals(TriggerState.Failed, state(run).state)
        }
        assertEquals(JobState.Paused, db.get(plan.id)!!.state)
    }

    @Test
    fun closedRetentionNeverEvictsOpenWork() {
        val open = claim()
        db.finish(open.claimId, Outcome(ResultKind.Success, "No disposition"))
        val first = claim()
        fun resolve(run: Execution) {
            db.transition(run, TriggerAction.Triage)
            db.transition(run, TriggerAction.ScriptResolve, """{"status":"fine"}""")
            db.finish(run.claimId, Outcome(ResultKind.Success, "debug log"))
        }
        resolve(first)
        repeat(500) { resolve(claim()) }
        assertNull(db.trigger(first.claimId))
        assertTrue(db.timeline(first.claimId).isEmpty())
        assertEquals(TriggerState.Unresolved, state(open).state)
        assertEquals(500, db.snapshot().triggers.count { it.state.closed })
    }

    @Test
    fun staleRevisionAndProgressLimitCannotChangeDisposition() {
        val run = working()
        repeat(64) { db.transition(run, TriggerAction.Update, "{}") }
        reject { db.transition(run, TriggerAction.Update, "{}") }
        val before = state(run)
        db.change(Proposal("", "pause", plan), time)
        reject { db.transition(run, TriggerAction.Resolve, "{}") }
        assertEquals(before, state(run))
        db.finish(run.claimId, Outcome(ResultKind.Stopped, "Paused"))
        reject { db.continueTrigger(state(run), reply) }
    }

    @Test
    fun quietByDefaultExplicitNotifyAndSelfFinishInvariants() {
        // 1. Resolved without notify() stays quiet EVEN with a linked chat, and routine remains Active.
        val quietRun = working()
        db.transition(quietRun, TriggerAction.Resolve, """{"outcome":"still waiting"}""")
        val (afterQuiet, quietOut) = db.complete(quietRun.claimId, Outcome(ResultKind.Success, "Checked", chat = "source"))!!
        assertTrue(quietOut.quiet)
        assertEquals(JobState.Active, afterQuiet.state)
        assertTrue(db.history(plan.id).first().quiet)

        // 2. Resolved WITH notify() is NOT quiet, and routine remains Active when done=false.
        val alertRun = working()
        db.transition(alertRun, TriggerAction.Resolve, """{"outcome":"changed"}""")
        val (afterAlert, alertOut) = db.complete(
            alertRun.claimId,
            Outcome(ResultKind.Success, "Changed", chat = "source", notice = "Alert\nChanged"),
        )!!
        assertFalse(alertOut.quiet)
        assertEquals(JobState.Active, afterAlert.state)

        // 3. NeedsOwner is NEVER quiet (owner attention required).
        val helpRun = working()
        db.transition(helpRun, TriggerAction.NeedsOwner, """{"question":"Which account?"}""")
        val (_, helpOut) = db.complete(helpRun.claimId, Outcome(ResultKind.Success, "Need input", chat = "source"))!!
        assertFalse(helpOut.quiet)

        // 4. Conflicting done flag on duplicate resolve is rejected; done=true finishes the routine cleanly.
        val doneRun = working()
        db.transition(doneRun, TriggerAction.Resolve, """{"outcome":"complete"}""", done = true)
        // Identical duplicate with done=true is idempotent; conflicting done=false is rejected.
        db.transition(doneRun, TriggerAction.Resolve, """{"outcome":"complete"}""", done = true)
        reject { db.transition(doneRun, TriggerAction.Resolve, """{"outcome":"complete"}""", done = false) }
        val (afterDone, doneOut) = db.complete(
            doneRun.claimId,
            Outcome(ResultKind.Success, "Complete", chat = "source", notice = "Complete\nAll set"),
        )!!
        assertFalse(doneOut.quiet)
        assertEquals(JobState.Finished, afterDone.state)
        assertEquals(JobState.Finished, db.get(plan.id)!!.state)
    }

    private fun phasedRun(): Execution {
        val p = db.change(db.propose("origin", "add", null, phasedSpec(), time), time)!!
        val run = db.claim(p.id, p.revision, 0, time, true, p.armGeneration)!!.execution()
        db.transition(run, TriggerAction.Triage)
        db.transition(run, TriggerAction.Escalate)
        db.admit(run, "origin")
        return run
    }

    @Test fun liveClaimSurvivesDispositionAndHistoryPagination() {
        val run = working()
        db.transition(run, TriggerAction.Resolve, "{}")
        // A committed disposition closes the trigger before the worker finishes.
        repeat(4) {
            val other = db.change(db.propose("source", "add", null, spec, time), time)!!
            repeat(25) {
                val later = time.copy(now = time.now + 1000)
                val task = db.claim(other.id, other.revision, other.next, later, manual = true)!!
                db.finish(task.id, Outcome(ResultKind.Success, "Finished"))
            }
        }
        val list = db.snapshot()
        assertFalse(list.history.any { it.id == run.claimId })
        assertEquals(run.claimId, list.running[plan.id])
        db.finish(run.claimId, Outcome(ResultKind.Success, "Done"))
        assertTrue(db.snapshot().running.isEmpty())
    }

    @Test fun ownerStopDismissesWorkAndPreservesTheSchedule() {
        val run = working()
        assertEquals(run.claimId, db.snapshot().running[plan.id])
        assertEquals(plan, db.finish(run.claimId, Outcome(ResultKind.Stopped, "Stopped")))
        assertEquals(TriggerState.Dismissed, state(run).state)
        val list = db.snapshot()
        assertTrue(list.running.isEmpty())
        assertFalse(dashboard(list, emptyList(), emptyMap(), true, "", time.now).needsAttention)
    }

    @Test fun stopDuringTriageDismissesAndRearmsTheCurrentPhase() {
        val first = phasedRun()
        db.transition(first, TriggerAction.Resolve, "{}", requestedPhase = "check")
        val check = db.complete(first.claimId, Outcome(ResultKind.Success, ""), time)!!.first
        val run = db.claim(check.id, check.revision, 0, time, true, check.armGeneration)!!.execution()
        db.transition(run, TriggerAction.Triage)
        val next = db.complete(run.claimId, Outcome(ResultKind.Stopped, "Stopped"), time)!!.first
        assertEquals(TriggerState.Dismissed, state(run).state)
        assertEquals("check", next.activePhase)
        assertTrue(next.wakeable)
        assertNull(next.phaseTriggerId)
        assertTrue(next.armGeneration > check.armGeneration)
        assertNotNull(next.timeoutAt)
        assertFalse(next.id in db.snapshot().running)
    }

    @Test fun phasedResolutionIsDurableIdempotentAndAppliedOnce() {
        val run = phasedRun()
        reject { db.transition(run, TriggerAction.Update, "{}", requestedPhase = "check") }
        reject { db.transition(run, TriggerAction.NeedsOwner, "{}", requestedPhase = "check") }
        reject { db.transition(run, TriggerAction.Resolve, "{}", true, "check") }
        reject { db.transition(run, TriggerAction.Resolve, "{}", requestedPhase = "unknown") }
        repeat(2) { db.transition(run, TriggerAction.Resolve, "{}", requestedPhase = "check") }
        reject { db.transition(run, TriggerAction.Resolve, "{}", requestedPhase = "waiting") }
        assertEquals("waiting", db.get(run.jobId)!!.activePhase)
        JobStore(File(root, "scheduled.db")) { time.now }.use { recovered ->
            assertEquals("check", recovered.timeline(run.claimId).last().requestedPhase)
            val outcome = Outcome(ResultKind.Failed, "interrupted")
            val p = recovered.complete(run.claimId, outcome, time)!!.first
            assertEquals("check", p.activePhase)
            assertEquals(time.now + 120000, p.timeoutAt)
            assertEquals(run.revision, p.revision)
            assertNotEquals(run.armGeneration, p.armGeneration)
            assertNull(recovered.complete(run.claimId, outcome, time))
            assertEquals(2, recovered.transitions(p.id).size)
        }
    }

    @Test fun ownerContinuationUsesOriginalArmAndWakeData() {
        val run = phasedRun()
        db.transition(run, TriggerAction.NeedsOwner, "{}")
        val p = db.complete(run.claimId, Outcome(ResultKind.Success, ""), time)!!.first
        assertEquals(ArmState.AwaitingOwner, p.armState)
        assertNull(db.claim(p.id, p.revision, 0, time, true, p.armGeneration))
        val continuation = db.continueTrigger(state(run), reply).execution()
        assertEquals(run.triggerInput, continuation.triggerInput)
        assertEquals(run.armGeneration, continuation.armGeneration)
        db.transition(continuation, TriggerAction.Resolve, "{}", done = true)
        assertEquals(JobState.Finished, db.finish(continuation.claimId, Outcome(ResultKind.Success, ""))!!.state)
    }

    @Test fun ownerDismissalInvalidatesUnwindingRun() {
        val run = phasedRun()
        db.closeTrigger(state(run), TriggerState.Dismissed, time)
        reject { db.transition(run, TriggerAction.Resolve, "{}", done = true) }
        val p = db.get(run.jobId)!!
        assertTrue(p.wakeable)
        assertNull(db.claim(p.id, p.revision, 0, time, true, p.armGeneration))
        assertNull(db.finish(run.claimId, Outcome(ResultKind.Failed, "cancelled")))
        assertNotNull(db.claim(p.id, p.revision, 0, time, true, p.armGeneration))
    }


    @Test fun ordinaryResolutionRepeatsAndEditStartsAtNewInitialPhase() {
        val run = phasedRun()
        db.transition(run, TriggerAction.Resolve, "{}")
        val p = db.complete(run.claimId, Outcome(ResultKind.Success, ""), time)!!.first
        assertEquals("waiting", p.activePhase)
        assertTrue(p.armGeneration > run.armGeneration)
        assertEquals(run.revision, p.revision)
        val edited = JobSpec.parse(JSONObject(p.spec.json).put("initialPhase", "check"), source = "origin")
        assertFalse(p.spec.resetScratch(edited))
        val next = db.change(db.propose("origin", "add", p.id, edited, time), time)!!
        assertEquals("check", next.activePhase)
        assertNull(next.notification)
        assertEquals(time.now + 120000, next.next)
        assertTrue(next.armGeneration > p.armGeneration)
    }

}
