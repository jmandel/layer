package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class DashboardTest {
    @Test
    fun migrateTab() {
        assertEquals(HomeTab.ROUTINES, restoredTab("SCHEDULED"))
        assertEquals(HomeTab.SKILLS, restoredTab("SKILLS"))
    }

    private val plan = Plan("routine", "source", spec("""{"inSeconds":90}"""), 1, JobState.Active, 3000)
    private val archive = Head("old", "Shipping", "", 5, plan.id)
    private val waiting = plan.copy(id = "wait", spec = waitSpec("source"))
    private val rows =
        JobList(
            listOf(plan, waiting, plan.copy(id = "paused", state = JobState.Paused)),
            listOf(Proposal("token", "watch", waiting)),
            List(2) { Record("r$it", plan.id, 1, Outcome(ResultKind.Success, ""), quiet = true) })

    @Test
    fun sectionsHandoffsAndArchive() {
        val result =
            dashboard(
                rows,
                listOf(archive, archive.copy(id = "other", promotedAt = 1)),
                mapOf(
                    "a" to ScreenOwnership.Helm,
                    "b" to ScreenOwnership.OnPhone("token", 2, "app"),
                    "c" to ScreenOwnership.RecoveryRequired("t", 3, "app", ScreenOwnership.Reason.Closed)),
                true,
                "",
                0)
        assertEquals(listOf("b", "c"), result.handoffs)
        assertEquals(listOf(archive), result.archive)
        assertEquals(listOf(waiting), result.waits)
        assertEquals(listOf(plan), result.active)
        assertEquals("paused", result.paused.single().id)
        assertEquals(2, result.runs.single().size)
        assertEquals("token", result.proposals.single().token)
    }

    @Test
    fun searchAlarmAndEmpty() {
        assertTrue(dashboard(JobList(), emptyList(), emptyMap(), true, "", 0).empty)
        val searched = dashboard(rows, listOf(archive), emptyMap(), true, "shipping", 0, emptyList())
        assertEquals(listOf(archive), searched.archive)
        assertTrue(searched.active.isEmpty())
        val alarm = dashboard(rows, emptyList(), emptyMap(), false, "", 0)
        assertTrue(alarm.active.isEmpty())
        assertTrue(plan in alarm.attention)
    }

    @Test
    fun outcomesAreGroupedByRoutineAndLocalDay() {
        fun occurrence(id: String, state: TriggerState, job: String = "routine", day: Long = 0) =
            Occurrence(id, job, 1, id, 0, day * 86400000, state, null, 1, "Shipping")
        val items =
            listOf(
                occurrence("a", TriggerState.NeedsOwner),
                occurrence("b", TriggerState.Failed),
                occurrence("c", TriggerState.Unresolved),
                occurrence("d", TriggerState.Working),
                occurrence("e", TriggerState.Waiting),
                occurrence("f", TriggerState.Resolved),
                occurrence("g", TriggerState.Resolved, "other"),
                occurrence("h", TriggerState.Resolved),
                occurrence("i", TriggerState.Resolved, day = 2))
        val d = dashboard(JobList(triggers = items), emptyList(), emptyMap(), true, "", 0)
        assertTrue(d.needsAttention)
        assertEquals(listOf("a", "b", "c"), d.needsOwner.map { it.id })
        assertEquals(listOf("d", "e"), d.open.map { it.id })
        assertEquals(listOf(2, 1, 1), d.recent.map { it.size })
    }

    @Test
    fun oneFailureKeepsActiveRoutineAndShowsOneTrigger() {
        val p = plan.copy(failures = 1)
        val failed = Occurrence("run", p.id, p.revision, "slot", 0, 1000, TriggerState.Failed, null, 1, p.spec.name)
        val d = dashboard(JobList(plans = listOf(p), triggers = listOf(failed)), emptyList(), emptyMap(), true, "", 0)
        assertEquals(listOf(failed), d.needsOwner)
        assertTrue(d.attention.isEmpty())
        assertEquals(listOf(p), d.active)
    }

    @Test
    fun twoFailuresKeepRoutineActiveAndDismissedClearsAttention() {
        val p = plan.copy(failures = 2)
        val dismissed = Occurrence("run", p.id, p.revision, "slot", 0, 1000, TriggerState.Dismissed, null, 2, p.spec.name)
        val d = dashboard(JobList(plans = listOf(p), triggers = listOf(dismissed)), emptyList(), emptyMap(), true, "", 0)
        assertFalse(d.needsAttention)
        assertEquals(listOf(p), d.active)
    }

    @Test
    fun autoPausedAndBlockedPlansStayInAttention() {
        val autoPaused = plan.copy(id = "paused3", state = JobState.Paused, failures = 3)
        val manualPaused = plan.copy(id = "paused1", state = JobState.Paused, failures = 1)
        val failed = Occurrence("run", plan.id, plan.revision, "slot", 0, 1000, TriggerState.Failed, null, 1, plan.spec.name)
        val d = dashboard(JobList(plans = listOf(plan, autoPaused, manualPaused), triggers = listOf(failed)), emptyList(), emptyMap(), false, "", 0)
        assertEquals(listOf(failed), d.needsOwner)
        assertEquals(setOf(plan.id, autoPaused.id), d.attention.map { it.id }.toSet())
        assertEquals(listOf(manualPaused), d.paused)
    }

    @Test
    fun finishedOneTimeFailureIsNotActive() {
        val done = plan.copy(state = JobState.Finished, failures = 1)
        val failed = Occurrence("run", done.id, done.revision, "slot", 0, 1000, TriggerState.Failed, null, 1, done.spec.name)
        val d = dashboard(JobList(plans = listOf(done), triggers = listOf(failed)), emptyList(), emptyMap(), true, "", 0)
        assertEquals(listOf(failed), d.needsOwner)
        assertTrue(d.attention.isEmpty())
        assertTrue(d.active.isEmpty())
    }

    @Test
    fun planStatusPreservesNextScheduleAndNotificationCadence() {
        val interval = plan.copy(spec = spec("""{"everySeconds":3600}"""), failures = 1, next = 3_600_000L)
        val failedRec = Record("r1", interval.id, 1000, Outcome(ResultKind.Failed, "timeout"))
        val stoppedRec = Record("r2", interval.id, 2000, Outcome(ResultKind.Stopped, "Interrupted"))
        assertTrue(planStatus(interval, failedRec, null, false).startsWith("Last run failed · Next ~"))
        assertTrue(planStatus(interval, stoppedRec, null, false).startsWith("Previous run failed · Next ~"))
        val notifSpec = JobSpec.parse(
            org.json.JSONObject("""{"name":"Ship","trigger":{"notification":{"packageName":"com.example.shop"}},"ask":{"prompt":"Check"}}"""),
        )
        val notifPlan = plan.copy(spec = notifSpec, failures = 1, next = 0, matches = 4)
        val notifStatus = planStatus(notifPlan, failedRec, null, false)
        assertTrue(notifStatus.startsWith("Last run failed · Recurring · on com.example.shop notification · 4 matches"))
        assertFalse(notifStatus.contains("Next"))
    }
}
