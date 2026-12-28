package dev.mandel.layer.helm

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WatchManagerTest {
    @Test fun batteryAndLeaseTransfer() {
        for (plugged in listOf(false, true)) for (interactive in listOf(false, true))
            assertEquals(plugged || interactive, LiveLease.eligible(plugged, interactive))
        var lease = LiveLease.acquire(null, "a", "chat", 0, false)!!
        assertEquals(900000L, lease.untilElapsed)
        assertSame(lease, LiveLease.acquire(lease, "b", "other", 100, false))
        for (minute in listOf(10, 20, 30, 40, 50, 59))
            lease = LiveLease.acquire(lease, "a", "chat", minute * 60000L, false)!!
        assertEquals(HOUR, lease.untilElapsed)
        assertNull(LiveLease.acquire(lease, "a", "chat", HOUR, false))
        val next = LiveLease.acquire(lease, "a", "chat", HOUR, true)!!
        assertEquals("b", LiveLease.acquire(next, "b", "other", HOUR + 1, true)!!.watchId)
    }

    @Test fun provisionalRollbackAndCompetingDrivers() {
        val root = Files.createTempDirectory("drivers").toFile()
        val clock = reading("2027-03-12T20:00:00Z")
        var now = clock.now
        try {
            JobStore(root.resolve("scheduled.db")) { now }.use { jobs ->
                val db = jobs.watches
                val spec = WatchSpec("Poll", WatchTrigger.Poll(15), true, check = "return true")
                val candidate = WatchEvaluation("{}", "true", false, false)
                val staged = db.install("chat", spec, clock)
                assertTrue(db.commitCheck(db.claimCheck(staged.id, "start")!!, candidate))
                assertFalse(db.get(staged.id)!!.visible)
                assertNull(db.claimDelivery("chat"))
                db.stop(staged.id)
                assertNull(db.get(staged.id))
                val id = db.install("chat", spec, clock).id
                assertTrue(db.activate(id))
                val coast = db.claimCheck(id)!!
                assertNull(db.claimCheck(id, fast = true))
                assertTrue(db.commitCheck(coast, candidate.copy(observation = null)))
                assertEquals(now + 900000L, db.nextDue())
                assertNull(db.claimCheck(id))
                now += 15000
                for (delay in listOf(30000L, 120000L)) {
                    db.recordFailure(db.claimCheck(id, fast = true)!!, TransientWatchFailure("busy"))
                    assertNull(db.claimCheck(id, "manual"))
                    assertEquals(now + delay, db.nextDue())
                    now += delay
                }
                db.recordFailure(db.claimCheck(id)!!, TransientWatchFailure("secret"))
                val wake = db.claimDelivery("chat")!!
                assertEquals("error", wake.reason)
                assertFalse("secret" in wake.context())
                assertNull(db.claimCheck(id))
            }
        } finally { root.deleteRecursively() }
    }
}
