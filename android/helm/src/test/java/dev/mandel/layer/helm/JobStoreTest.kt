package dev.mandel.layer.helm

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
