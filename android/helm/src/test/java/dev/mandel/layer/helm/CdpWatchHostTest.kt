package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.BrowserAccess
import dev.mandel.layer.helm.web.BrowserOwner
import dev.mandel.layer.helm.web.CdpMatchEvent
import dev.mandel.layer.helm.web.CdpSubscription
import dev.mandel.layer.helm.web.CdpWatchEnd
import dev.mandel.layer.helm.web.CdpWatchSource
import dev.mandel.layer.helm.web.json
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CdpWatchHostTest {
    private class FakeTab : CdpWatchSource {
        var initial = emptyList<CdpMatchEvent>()
        var missed = false
        var refuses = false
        lateinit var onMatch: (CdpMatchEvent) -> Unit
        lateinit var onEnded: (CdpWatchEnd) -> Unit
        val unsubscribed = mutableListOf<String>()
        val unpinned = mutableListOf<String>()

        override suspend fun hasOpenRawCdp(owner: BrowserOwner, tabId: String) = true
        override suspend fun tabLabel(tabId: String) = "example.org"
        override suspend fun subscribeCdp(
            owner: BrowserOwner, tabId: String, watchId: String, since: Long, methods: List<String>, match: String?,
            onMatch: (CdpMatchEvent) -> Unit, onEnded: (CdpWatchEnd) -> Unit,
        ): CdpSubscription {
            check(!refuses)
            this.onMatch = onMatch
            this.onEnded = onEnded
            return CdpSubscription(initial, missed) {}
        }
        override fun unsubscribeCdp(tabId: String, watchId: String) { unsubscribed += watchId }
        override fun unpinWatch(tabId: String, watchId: String) { unpinned += watchId }
    }

    private class Setup(val db: WatchStore, scope: CoroutineScope, private val clock: ClockReading, private val time: LongArray) {
        var now
            get() = time[0]
            set(value) { time[0] = value }
        val tab = FakeTab()
        val notices = mutableListOf<String>()
        var judge: (org.json.JSONObject) -> String? = { it.getJSONObject("cdp").toString() }
        val host = CdpWatchHost(scope, { tab }, { db }, { sample(it) }, {}, { _, message -> notices += message }, { now })

        private suspend fun sample(id: String): Boolean {
            val claim = db.claimCheck(id, "cdp") ?: return false
            return db.commitCheck(claim, WatchEvaluation("{}", judge(claim.event), true, false))
        }

        fun install(seconds: Int = 300, check: String? = null) = db.install("chat",
            WatchSpec("Export", WatchTrigger.Cdp("t1"), check = check, timeoutSeconds = seconds), clock.copy(now = now))

        suspend fun arm(row: WatchRecord) = host.arm(row, BrowserOwner("chat", "chat", BrowserAccess.PERSISTENT))

        suspend fun watching(seconds: Int = 300, check: String? = null): String {
            val row = install(seconds, check)
            arm(row)
            assertTrue(db.activate(row.id))
            host.activated(row.id)
            return row.id
        }

        suspend fun until(what: String, done: () -> Boolean) = try {
            withTimeout(10_000) { while (!done()) delay(5) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Never $what", e)
        }
    }

    /** One thread runs the test and the host, as SQLite and the order of events need no more. */
    private fun test(block: suspend Setup.() -> Unit) = runBlocking {
        val root = Files.createTempDirectory("cdp").toFile()
        val clock = reading("2027-03-12T20:00:00Z")
        val time = longArrayOf(clock.now)
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
        try {
            JobStore(root.resolve("scheduled.db")) { time[0] }.use { jobs ->
                try {
                    Setup(jobs.watches, scope, clock, time).block()
                } finally {
                    scope.coroutineContext.job.cancelAndJoin()
                }
            }
        } finally { root.deleteRecursively() }
        Unit
    }

    private fun event(seq: Long, id: String = "r$seq") = CdpMatchEvent(seq, "Network.loadingFinished", json("requestId" to id))

    @Test fun aMatchWakesAndKeepsTheTabForTheTurn() = test {
        val id = watching()
        tab.onMatch(event(7))
        tab.onMatch(event(8))
        until("matched") { tab.unsubscribed.isNotEmpty() }
        val wake = db.claimDelivery("chat")!!
        assertEquals("match", wake.reason)
        assertEquals("t1", wake.watchedTabId)
        assertEquals("Only the first", 1, wake.observations.length())
        val value = wake.observations.getJSONObject(0).getJSONObject("value")
        assertEquals(7L, value.getLong("seq"))
        assertEquals("r7", value.getString("requestId"))
        host.sync()
        assertTrue("The turn can use it", tab.unpinned.isEmpty())
        host.release(id)
        assertEquals(listOf(id), tab.unpinned)
    }

    @Test fun whatWasBufferedWaitsForTheProgramToEnd() = test {
        tab.initial = listOf(event(3))
        tab.missed = true
        val row = install()
        assertTrue("Told of the gap", arm(row))
        delay(50)
        assertEquals(WatchStatus.Installing, db.get(row.id)!!.status)
        assertNull(db.claimDelivery("chat"))
        assertTrue(db.activate(row.id))
        host.activated(row.id)
        until("matched") { (db.get(row.id)?.pending ?: 0) > 0 }
        assertEquals("match", db.claimDelivery("chat")!!.reason)
    }

    @Test fun aCheckPassesOverEventsUntilOneFits() = test {
        judge = { event -> "true".takeIf { event.getJSONObject("cdp").getJSONObject("params").getString("requestId") == "r2" } }
        val id = watching(check = "return event.cdp.params.requestId === 'r2'")
        tab.onMatch(event(1))
        until("checked") { db.get(id)!!.checks == 1 }
        assertTrue(db.get(id)!!.active)
        tab.onMatch(event(2))
        until("matched") { db.get(id)!!.status == WatchStatus.Completed }
        assertEquals("match", db.claimDelivery("chat")!!.reason)
    }

    @Test fun theOwnersTabEndsItQuietly() = test {
        for (end in listOf(CdpWatchEnd.OwnerControl, CdpWatchEnd.Closed)) {
            notices.clear()
            val id = watching()
            tab.onEnded(end)
            until("stopped") { notices.isNotEmpty() }
            assertNotEquals(true, db.get(id)?.active)
            assertNull("$end", db.claimDelivery("chat"))
            assertEquals(end == CdpWatchEnd.Closed, "closed" in notices.single())
            host.sync()
            assertTrue(id in tab.unpinned)
        }
    }

    @Test fun aLostPageWakesUnlessAMatchCameFirst() = test {
        watching()
        tab.onEnded(CdpWatchEnd.Unavailable)
        until("ended") { db.pendingChats().isNotEmpty() }
        val lost = db.claimDelivery("chat")!!
        assertEquals("unavailable", lost.reason)
        assertTrue(db.admitDelivery(lost))
        db.finishDelivery(lost)

        watching()
        tab.onMatch(event(1))
        tab.onEnded(CdpWatchEnd.Unavailable)
        until("matched") { db.pendingChats().isNotEmpty() }
        assertEquals("match", db.claimDelivery("chat")!!.reason)
        assertTrue(notices.isEmpty())
    }

    @Test fun theDeadlineWakesWithoutAMatch() = test {
        val id = watching(seconds = 1)
        now += 1_000
        until("timed out") { db.pendingChats().isNotEmpty() }
        assertEquals("timeout", db.claimDelivery("chat")!!.reason)
        assertFalse(db.get(id)!!.active)
    }

    @Test fun stoppedAndRefusedWatchesLetGoOfTheTab() = test {
        val id = watching()
        db.stop(id)
        host.sync()
        assertEquals(listOf(id), tab.unpinned)
        assertNull(db.claimDelivery("chat"))
        tab.refuses = true
        val row = install()
        assertTrue(runCatching { arm(row) }.isFailure)
        assertEquals(listOf(id, row.id), tab.unpinned)
    }
}
