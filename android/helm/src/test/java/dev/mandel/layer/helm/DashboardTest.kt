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
}
