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
    private val historical = Head("old", "Shipping", "", 5, plan.id)
    private val watch = WatchView("source", "w-id", "Shipping", WatchTrigger.Poll(30), "", 5000)
    private val rows =
        JobList(
            listOf(plan, plan.copy(id = "paused", state = JobState.Paused)),
            listOf(Proposal("token", "add", plan)),
            List(2) { Record("r$it", plan.id, 1, Outcome(ResultKind.Success, ""), quiet = true) })

    @Test
    fun sectionsHandoffsAndRuns() {
        val result =
            dashboard(
                rows,
                listOf(historical, historical.copy(id = "other")),
                mapOf(
                    "a" to ScreenOwnership.Helm,
                    "b" to ScreenOwnership.OnPhone("token", 2, "app"),
                    "c" to ScreenOwnership.RecoveryRequired("t", 3, "app", ScreenOwnership.Reason.Closed)),
                true,
                "",
                0, watches = listOf(watch))
        assertEquals(listOf("b", "c"), result.handoffs)
        assertEquals(listOf(watch), result.watching)
        assertEquals(listOf(plan), result.active)
        assertEquals("paused", result.paused.single().id)
        assertTrue("The run log is only for a search", result.results.isEmpty())
        assertEquals("token", result.proposals.single().token)
    }

    private fun occurrence(id: String, state: TriggerState, job: String = plan.id, at: Long = 1000, summary: String = "", name: String = "Test") =
        Occurrence(id, job, 1, id, 0, at, state, null, 1, name, summary)

    @Test fun onlyHandoffsThatRoutinesCausedBelongHere() {
        val own = Run("chat", 0, "Working", statusAt = 0, ownership = ScreenOwnership.OnPhone("token", 2, "app"))
        val routine = own.copy(chatId = "routine-chat", rootId = "routine-chat", routineId = plan.id)
        val agent = own.copy(chatId = "agent", rootId = "routine-chat")
        val runs = listOf(own, routine, agent).associateBy { it.chatId }
        assertEquals(setOf("routine-chat", "agent"), routineHandoffs(runs).keys)
    }

    @Test fun watchesThatAreOverNeedTheOwnerAndTheRestRunOutSoonestFirst() {
        val late = watch.copy(id = "late", expiresAt = 9000)
        val failed = watch.copy(id = "failed", status = WatchStatus.Failed)
        val expired = watch.copy(id = "expired", status = WatchStatus.Expired, repeat = true, expired = true)
        val d = dashboard(JobList(), emptyList(), emptyMap(), true, "", 0, watches = listOf(late, failed, watch, expired))
        assertEquals(listOf("w-id", "late"), d.watching.map { it.id })
        assertEquals(listOf("failed", "expired"), d.watchIssues.map { it.id })
        assertTrue(d.needsAttention)
    }

    @Test fun whatRunsIsFirstThenWhatIsDueThenWhatListens() {
        val every = plan.copy(spec = spec("""{"everySeconds":3600}"""))
        val listens = every.copy(id = "listens", next = 0, spec = JobSpec.parse(org.json.JSONObject(
            """{"name":"Ship","trigger":{"notification":{"packageName":"com.example.shop"}},"ask":{"prompt":"Check"}}"""), source = "source"))
        val plans = listOf(listens, every.copy(id = "later", next = 9000), every.copy(id = "soon", next = 5000), every.copy(id = "now", next = 99_000))
        val d = dashboard(JobList(plans = plans, triggers = listOf(occurrence("t", TriggerState.Working, "now"))), emptyList(), emptyMap(), true, "", 0)
        assertEquals(listOf("now", "soon", "later", "listens"), d.active.map { it.id })
        assertTrue("A run that isn't over has no outcome yet", d.lately.isEmpty())
    }

    @Test fun aFailedOneTimeRoutineEndsOnceItsFailureIsDismissed() {
        val done = plan.copy(state = JobState.Failed, failures = 1, reason = "Timed out")
        fun show(state: TriggerState) = dashboard(JobList(plans = listOf(done), triggers = listOf(occurrence("run", state))),
            emptyList(), emptyMap(), true, "", 0)
        with(show(TriggerState.Failed)) {
            assertEquals(listOf("run"), needsOwner.map { it.id })
            assertTrue(attention.isEmpty() && ended.isEmpty())
        }
        with(show(TriggerState.Dismissed)) {
            assertFalse(needsAttention)
            assertEquals(listOf(done), ended)
        }
    }

    @Test fun endedRoutinesAreNewestFirst() {
        val done = plan.copy(state = JobState.Finished)
        val d = dashboard(JobList(plans = listOf(done.copy(id = "old"), done.copy(id = "new")), triggers = listOf(
            occurrence("b", TriggerState.Resolved, "new", 20), occurrence("a", TriggerState.Resolved, "old", 10))),
            emptyList(), emptyMap(), true, "", 0)
        assertEquals(listOf("new", "old"), d.ended.map { it.id })
    }

    @Test fun aSearchFindsRunsOfEveryRoutineEvenOneThatIsDeleted() {
        val triggers = listOf(occurrence("both", TriggerState.Resolved, at = 30, summary = "Shipping fee"),
            occurrence("output", TriggerState.Resolved, at = 20), occurrence("neither", TriggerState.Resolved, "other", at = 10))
        val feed = listOf(
            Record("both", plan.id, 29, Outcome(ResultKind.Success, "Shipping fee")),
            Record("output", plan.id, 19, Outcome(ResultKind.Success, "Shipping is late")),
            Record("gone", "deleted", 5, Outcome(ResultKind.Failed, "Shipping site down"), name = "Parcel"))
        val d = dashboard(JobList(triggers = triggers), emptyList(), emptyMap(), true, "shipping", 0, feed)
        assertEquals(listOf("both", "output", "gone"), d.results.map { it.id })
        assertEquals("deleted" to "Parcel", d.results.last().job to d.results.last().name)
        assertFalse(d.empty)
    }

    @Test fun expiredWatchIsSearchableByPurposeAndOwningChat() {
        val expired = watch.copy(status = WatchStatus.Expired, repeat = true)
        val owner = historical.copy(id = expired.chatId, title = "Orders")
        for (term in listOf("shipping", "orders", "unrelated")) {
            val result = dashboard(JobList(), listOf(owner), emptyMap(), true, term, 0, watches = listOf(expired))
            assertEquals(term == "unrelated", result.empty)
            if (!result.empty) {
                assertTrue(result.watching.isEmpty())
                assertTrue(result.watchIssues.single().renewable)
                assertEquals(owner.id, result.watchIssues.single().chatId)
            }
        }
    }

    @Test
    fun searchAlarmAndEmpty() {
        assertTrue(dashboard(JobList(), emptyList(), emptyMap(), true, "", 0).empty)
        val searched = dashboard(rows, listOf(historical), emptyMap(), true, "shipping", 0, emptyList())
        assertTrue(searched.active.isEmpty())
        val alarm = dashboard(rows, emptyList(), emptyMap(), false, "", 0)
        assertTrue(alarm.active.isEmpty())
        assertTrue(plan in alarm.attention)
    }

    @Test fun liveWorkTakesPriorityOverAlarmAndPlanIssues() {
        val trigger = Occurrence("claim", plan.id, 1, "slot", 0, 1, TriggerState.Triaging, null, 1, "Check")
        val list = JobList(plans = listOf(plan), triggers = listOf(trigger), issues = listOf(Attention(plan.id, plan.source, "Review")))
        assertEquals("claim", list.running[plan.id])
        val result = dashboard(list, emptyList(), emptyMap(), false, "", 0)
        assertEquals(listOf(plan), result.active)
        assertFalse(result.needsAttention)
    }

    @Test
    fun onlyQuestionsAndFailuresWaitForTheOwner() {
        val states = TriggerState.entries.map { occurrence(it.name, it) }
        val d = dashboard(JobList(triggers = states), emptyList(), emptyMap(), true, "", 0)
        assertTrue(d.needsAttention)
        assertEquals(listOf("NeedsOwner", "Unresolved", "Failed"), d.needsOwner.map { it.id })
        assertTrue(d.results.isEmpty())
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
        val asked = failed.copy(id = "asked", state = TriggerState.NeedsOwner)
        val d = dashboard(JobList(plans = listOf(plan, autoPaused, manualPaused), triggers = listOf(failed, asked)), emptyList(), emptyMap(), false, "", 0)
        // The routine's own row covers its failure, but not its question.
        assertEquals(listOf(asked), d.needsOwner)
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
}
