package dev.mandel.layer.helm

import android.app.AlarmManager
import android.app.NotificationManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
class JobStoreTest {
    private val root = Files.createTempDirectory("jobs").toFile()
    private val file = File(root, "schedule.db")
    private var db = JobStore(file)
    private val t = reading("2027-03-12T20:00:00Z")
    private val delay = """{"inSeconds":90}"""
    private val interval = """{"everySeconds":900}"""
    private fun pending(time: String = delay, id: String? = null) = db.propose("origin", "add", id, spec(time), t)
    private fun arm(time: String = delay) = db.change(pending(time), t)!!
    private fun claim(p: Plan, at: Long = p.next, manual: Boolean = false) =
        db.claim(p.id, p.revision, p.next, t.copy(now = at), manual)
    private fun reopen() { db.close(); db = JobStore(file) }

    @After fun done() { db.close(); root.deleteRecursively() }

    @Test fun waitBridgeRequiresAccessAndKeepsOneRealAlarmOutsideForegroundWork() {
        val app = RuntimeEnvironment.getApplication()
        val jobs = JobAlarms(app)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val args = JSONObject().put("seconds", 120).put("prompt", "check")
        fun call(action: String, run: JobSpec? = null) =
            JSONObject(jobs.bridge("origin", action, args, emptySet(), ModelChoice(), run, false))
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val denial = runCatching { call("wait") }.exceptionOrNull()
        assertTrue(denial?.message.orEmpty().contains("Alarms & reminders"))
        assertTrue(jobs.list.value.plans.isEmpty())
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val first = call("wait")
        val p = jobs.list.value.plans.single()
        assertEquals(p.id, first.getString("id"))
        assertEquals("Waiting", first.getString("state"))
        assertEquals(localTime(p.next), first.getString("next"))
        assertEquals(1, first.getInt("hop"))
        assertEquals(5, first.getInt("maxHops"))
        assertEquals(2, call("wait", p.spec).getInt("hop"))
        assertEquals(1, alarms.scheduledAlarms.size)
        assertTrue(jobs.foreground.value.isEmpty())
        assertFalse(jobs.fire(p.id, p.revision, p.next, "stale"))
        assertTrue(call("cancelWait").getBoolean("cancelled"))
        assertFalse(call("cancelWait").getBoolean("cancelled"))
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertTrue(jobs.list.value.plans.isEmpty())
    }

    @Test fun runNowConsumesTheAlarmAndChatDeletionStopsBothFiredAndPendingWaits() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val jobs = JobAlarms(app)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        fun schedule() {
            val args = JSONObject().put("seconds", 120).put("prompt", "check")
            jobs.bridge("origin", "wait", args, emptySet(), ModelChoice(), null, false)
        }
        schedule()
        val plan = jobs.list.value.plans.single()
        jobs.approve(Proposal("", "runNow", plan))
        val task = jobs.foreground.value.values.single()
        assertEquals(plan.id, task.plan.id)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        schedule()
        jobs.chatDeleted("origin")
        launch { jobs.execute(task) }.join()
        assertTrue(jobs.foreground.value.isEmpty())
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(JobState.Finished, jobs.list.value.plans.single().state)
        assertEquals(ResultKind.Stopped, jobs.list.value.history.single().result.kind)
    }

    @Config(application = HelmApp::class)
    @Test fun completedCheckInPostsAChatNotification() {
        val app = RuntimeEnvironment.getApplication()
        val p = db.replaceWait("origin", waitSpec("origin"), t) {}.second
        RunService.report(app, p, Outcome(ResultKind.Success, "done", p.source))
        val notice = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(p.id, 3)
        assertEquals("done", notice.channelId)
        assertEquals(p.source, shadowOf(notice.contentIntent).savedIntent.getStringExtra("chat"))
    }

    @Test fun pendingWaitIsDurableReplaceableAndScopedToOneChat() {
        val normal = arm()
        val other = db.replaceWait("other", waitSpec("other"), t) {}.second
        val (none, first) = db.replaceWait("origin", waitSpec("origin"), t) {}
        assertNull(none)
        assertTrue(first.active)
        assertEquals(t.now + 120000, first.next)
        assertTrue(db.snapshot().pending.isEmpty())
        reopen()
        assertEquals(first, db.get(first.id))
        val (old, next) = db.replaceWait("origin", waitSpec("origin", 2), t) {}
        assertEquals(first, old)
        assertNull(claim(first))
        assertNull(db.cancelWait("origin", first.id))
        assertEquals(setOf(normal, other, next), db.plans().toSet())
        assertEquals(next, db.cancelWait("origin"))
        assertNull(db.cancelWait("origin"))
        assertNull(claim(next))
        assertEquals(setOf(normal, other), db.plans().toSet())
    }

    @Test fun failedAlarmRegistrationKeepsThePreviousWait() {
        val first = db.replaceWait("origin", waitSpec("origin"), t) {}.second
        val failure = runCatching { db.replaceWait("origin", waitSpec("origin"), t) { error("no alarm access") } }
        assertEquals("no alarm access", failure.exceptionOrNull()?.message)
        reopen()
        assertEquals(first, db.plans().single())
        assertNotNull(claim(first))
    }

    @Test fun runningCheckInKeepsItsHistoryWhenItWaitsAgain() {
        val p = db.replaceWait("origin", waitSpec("origin"), t) {}.second
        val task = claim(p, t.now, manual = true)!!
        val (old, next) = db.replaceWait("origin", waitSpec("origin", 2), t) {}
        assertNull(old)
        db.finish(task.id, Outcome(ResultKind.Success, "done", "origin"))
        reopen()
        assertEquals(next, db.plans().single { it.active })
        assertEquals(p.id, db.snapshot().history.single().job)
        assertNull(claim(p))
        assertNotNull(claim(next))
    }

    @Test fun ordinaryProposalsCannotForgeWaitHopsOrResumeASecondWait() {
        val wait = waitSpec("origin")
        assertTrue(runCatching { db.propose("origin", "add", null, wait, t) }.isFailure)
        assertTrue(runCatching { db.replaceWait("other", wait, t) {} }.isFailure)
        val first = db.replaceWait("origin", wait, t) {}.second
        val paused = db.change(Proposal("", "pause", first), t)!!
        val next = db.replaceWait("origin", wait, t) {}.second
        assertTrue(runCatching { db.change(Proposal("", "resume", paused), t) }.isFailure)
        assertEquals(next, db.plans().single { it.active })
    }

    @Test fun persistsProposalsButOnlyTheApprovedRevisionRuns() {
        val first = pending()
        reopen()
        assertTrue(db.plans().isEmpty())
        val p = db.change(db.snapshot().pending.single(), t)!!
        assertTrue(runCatching { db.change(first, t) }.isFailure)
        val stale = pending(interval, p.id)
        val edit = pending(interval, p.id)
        assertTrue(runCatching { db.change(stale, t) }.isFailure)
        assertEquals(p, db.get(p.id))
        val updated = db.change(edit, t)!!
        assertNull(claim(p))
        assertNotNull(claim(updated))
    }

    @Test fun duplicateRaceAndCrashDoNotReplay() {
        val p = arm()
        val pool = Executors.newFixedThreadPool(4)
        val go = CountDownLatch(1)
        try {
            val attempts = List(8) { pool.submit<Claim?> { go.await(); claim(p) } }
            go.countDown()
            val task = attempts.mapNotNull { it.get() }.single()
            reopen()
            assertEquals(task.id, db.abandoned().single().id)
            assertNull(claim(p))
            db.finish(task.id, Outcome(ResultKind.Failed, "interrupted"))
            assertEquals(JobState.Finished, db.get(p.id)!!.state)
            assertNull(claim(p, manual = true))
        } finally { pool.shutdownNow() }
    }

    @Test fun earlyAndExpiredDeliveries() {
        val p = arm()
        assertNull(claim(p, p.next - 1))
        assertTrue(db.snapshot().history.isEmpty())
        assertNull(claim(p, p.next + 60_000))
        assertEquals(ResultKind.Missed, db.snapshot().history.single().result.kind)
        val q = arm()
        assertNotNull(claim(q, q.next + 59_999))
    }

    @Test fun singleFlightEvenForManualRunsAndLatePeriodicWork() {
        val p = arm(interval)
        val task = claim(p, p.next + 60_000)!!
        val q = db.get(p.id)!!
        assertNull(claim(q, manual = true))
        assertNull(claim(q))
        assertEquals(1, db.abandoned().size)
        db.finish(task.id, Outcome(ResultKind.Success, "ok"))
        assertNotNull(claim(db.get(p.id)!!))
    }

    @Test fun threeFailuresPauseAndStopIsNeutral() {
        var p = arm(interval)
        fun finish(kind: ResultKind) {
            val task = claim(p)!!
            p = db.finish(task.id, Outcome(kind, kind.name))!!
            assertNull(db.finish(task.id, Outcome(ResultKind.Failed, "again")))
        }
        finish(ResultKind.Failed)
        finish(ResultKind.Stopped)
        assertEquals(1, p.failures)
        finish(ResultKind.Success)
        assertEquals(0, p.failures)
        repeat(3) { finish(ResultKind.Failed) }
        assertEquals(JobState.Paused, p.state)
        assertNull(claim(p))
        p = db.change(Proposal("", "resume", p), t.copy(now = p.next))!!
        assertEquals(0, p.failures)
        repeat(35) { finish(ResultKind.Success) }
        assertEquals(30, db.snapshot().history.size)
    }

    @Test fun oneShotRunNowConsumesAndDeleteIsFinal() {
        val p = arm()
        val task = claim(p, t.now, true)!!
        assertNull(claim(p))
        db.change(Proposal("", "remove", p), t)
        assertNull(db.finish(task.id, Outcome(ResultKind.Success, "ok")))
        assertEquals(JobList(), db.snapshot())
    }

    @Test fun editAndTravelNeverRepeatAConsumedLocalDay() {
        val p = arm("""{"daily":"14:30"}""")
        val task = claim(p)!!
        db.finish(task.id, Outcome(ResultKind.Success, "done"))
        val now = t.copy(now = p.next + 1000)
        val replacement = db.propose("origin", "add", p.id, spec("""{"daily":"16:00"}"""), now)
        val edited = db.change(db.snapshot().pending.single { it.token == replacement.token }, now)!!
        assertEquals(t.date(p.next).plusDays(1), t.date(edited.next))
        val west = now.copy(zone = java.time.ZoneId.of("America/Los_Angeles"))
        assertEquals(t.date(p.next).plusDays(1), west.date(db.adjust(edited.id, west)!!.next))
    }

    @Test fun delayDoesNotShiftEveryFutureInterval() {
        val p = arm(interval)
        val task = claim(p, p.next + 2_000)!!
        val next = db.finish(task.id, Outcome(ResultKind.Success, "done"))!!
        assertEquals(p.next + 900_000, next.next)
        assertNotNull(claim(next))
    }

    @Test fun multipleMissedWallTimesCollapseIntoTheLatest() {
        val p = arm("""{"daily":"14:30"}""")
        val monday = reading("2027-03-15T19:30:12Z")
        val latest = db.adjust(p.id, monday)!!
        assertEquals(monday.now - 12_000, latest.next)
        assertNotNull(db.claim(p.id, latest.revision, latest.next, monday))
        assertEquals(monday.date(monday.now).plusDays(1), monday.date(db.get(p.id)!!.next))
    }
}
