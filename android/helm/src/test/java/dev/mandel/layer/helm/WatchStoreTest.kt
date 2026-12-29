package dev.mandel.layer.helm

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WatchStoreTest {
    private val root = Files.createTempDirectory("watch").toFile()
    private val clock = reading("2027-03-12T20:00:00Z")
    private var now = clock.now
    private fun open() = JobStore(root.resolve("scheduled.db")) { now }
    private var jobs = open()
    private val store get() = jobs.watches
    private val id = store.install("chat", WatchSpec("HN", WatchTrigger.Poll(30), true, check = "return false"), clock).id
    init { assertTrue(store.activate(id)) }
    private fun reopen() { jobs.close(); jobs = open() }
    @After fun close() { jobs.close(); root.deleteRecursively() }

    private fun sample(top: String) {
        val c = store.claimCheck(id, "manual")!!
        val state = """{"top":"$top"}"""
        val fresh = state.takeIf { c.row.state != "{}" && c.row.state != state }
        assertTrue(store.commitCheck(c, WatchEvaluation(state, fresh, true, false)))
    }

    @Test fun oneHiddenTaskSubscriptionBatchesAndSurvivesRestart() {
        val task = LinuxTask("t-1", "chat", "Build", now, now + 1000, off = setOf(Tools.Group.PHONE))
        val result = org.json.JSONObject().put("state", "done").put("exitCode", 0)
        store.beginTask(task)
        val other = task.copy(id = "t-2")
        store.beginTask(other)
        assertEquals(listOf(id), store.list().map { it.id })
        assertTrue(store.finishTask(task, result))
        assertFalse(store.finishTask(task, result))
        assertTrue(store.finishTask(other, result))
        reopen()
        val wake = store.claimDelivery("chat")!!
        assertEquals("tasks-chat", wake.id)
        assertEquals(2, wake.observations.length())
        assertFalse(wake.privateData)
        assertEquals(task.off, wake.off)
        assertTrue(store.admitDelivery(wake))
        store.finishDelivery(wake)
        val third = task.copy(id = "t-3")
        store.beginTask(third)
        assertFalse(store.finishTask(third, result, stopped = true))
        assertNull(store.claimDelivery("chat"))
        store.clearTasks("chat")
        assertNull(store.get(wake.id))
        assertTrue(store.tasks().isEmpty())
    }

    @Test fun taskWakesHoldUntilOwnerTurn() {
        store.stop(id)
        repeat(13) {
            val task = LinuxTask("t-$it", "chat", "Build", now, now + 1000, privateData = true)
            store.beginTask(task)
            store.finishTask(task, org.json.JSONObject().put("state", "lost"))
            if (it < 12) {
                val wake = store.claimDelivery("chat")!!
                assertTrue(wake.privateData)
                assertTrue(store.admitDelivery(wake))
                store.finishDelivery(wake)
            }
        }
        assertNull(store.claimDelivery("chat"))
        assertNull(store.nextDue())
        store.taskOwnerTurn("chat")
        assertNotNull(store.claimDelivery("chat"))
    }

    @Test fun versionEightPreservesWatchesAndCountsOnlySuccessfulCommits() {
        sample("old")
        jobs.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(root.resolve("scheduled.db"), null).use { db ->
            val columns = db.all("PRAGMA table_info(watches)") { getString(1) }.filterNot { it == "checks" }
            db.execSQL("CREATE TABLE legacy AS SELECT ${columns.joinToString()} FROM watches")
            db.execSQL("DROP TABLE watches")
            db.execSQL("ALTER TABLE legacy RENAME TO watches")
            db.version = 8
        }
        jobs = open()
        assertEquals(0, store.get(id)!!.checks)
        assertTrue(store.get(id)!!.state.contains("old"))
        sample("old")
        sample("new")
        val failed = store.claimCheck(id, "manual")!!
        store.recordFailure(failed, IllegalStateException("broken"))
        assertFalse(store.commitCheck(failed, WatchEvaluation("{}", null, true, false)))
        reopen()
        assertEquals(2, store.get(id)!!.view().json().getInt("checks"))
    }

    @Test fun baselineAndEventSurviveTogether() {
        sample("ABC")
        sample("ABD")
        reopen()
        sample("ABD")
        val w = store.claimDelivery("chat")!!
        assertEquals(1, w.observations.length())
        assertTrue(w.json().toString().contains("ABD"))
        reopen()
        assertTrue(store.recover().isEmpty())
        val retry = store.claimDelivery("chat")!!
        assertEquals(w.deliveryId, retry.deliveryId)
        assertTrue(store.admitDelivery(retry))
        assertFalse(store.admitDelivery(retry))
        reopen()
        assertEquals(listOf("chat"), store.recover())
        assertNull(store.claimDelivery("chat"))
    }

    @Test fun realPredicateCommitsNewIdsBeforeDelivery() = kotlinx.coroutines.runBlocking {
        val code = java.io.File("src/main/assets/skills/watches.md").readText()
            .substringAfter("check:`").substringBefore("`")
        var top = "[1,2,3]"
        suspend fun tick() {
            val claim = store.claimCheck(id, "manual")!!
            val row = claim.row
            val runtime = WatchRuntime(row.spec.copy(check = code),
                { group, _ -> store.authorize(claim, group) }, { _, _, _ -> error("private") },
                { error("private") }, { org.json.JSONObject().put("status", 200).put("body", top) }, WatchProbe::evaluate)
            val result = runtime.check(claim.event, stored = WatchEvaluation(row.state, null, row.web, row.privateData, row.used))
            assertTrue(store.commitCheck(claim, result))
        }
        tick()
        assertNull(store.claimDelivery("chat"))
        top = "[1,2,4]"
        tick()
        reopen()
        store.recover()
        tick()
        val wake = store.claimDelivery("chat")!!
        assertEquals(1, wake.observations.length())
        assertEquals("[4]", wake.observations.getJSONObject(0).getJSONObject("value").getJSONArray("fresh").toString())
        assertTrue(store.admitDelivery(wake))
        store.finishDelivery(wake)
        assertNull(store.claimDelivery("chat"))
    }

    @Test fun rollingBudgetAndRenewal() {
        sample("ABC")
        repeat(6) {
            sample("$it")
            val w = store.claimDelivery("chat")!!
            assertTrue(store.admitDelivery(w))
            store.finishDelivery(w)
        }
        repeat(70) { sample("more$it") }
        assertNull(store.claimDelivery("chat"))
        assertEquals(64, store.get(id)!!.pending)
        assertEquals(6, store.list().single().view().json().getInt("droppedCount"))
        now += HOUR
        val batch = store.claimDelivery("chat")!!
        assertEquals(6, batch.droppedCount)
        assertTrue(store.admitDelivery(batch))
        assertEquals(0, store.get(id)!!.view().json().getInt("droppedCount"))
        store.finishDelivery(batch)
        now += 24 * HOUR
        store.expire()
        store.renew(id)
        assertTrue(store.get(id)!!.web)
        assertTrue(store.get(id)!!.state.contains("more69"))
    }

    @Test fun privateBaselineBlocksNetworkBeforeAndAfterRenewal() = kotlinx.coroutines.runBlocking {
        var requests = 0
        val code = """
            if (!state.secret) {
              state.secret = notifications.recent('org.example.shop').text
              return false
            }
            return http('https://example.org/' + state.secret)
        """
        suspend fun evaluate(c: WatchClaim): WatchEvaluation {
            val r = c.row
            val runtime = WatchRuntime(r.spec.copy(check = code), { group, _ -> store.authorize(c, group) },
                { _, _, _ -> error("file") }, { org.json.JSONObject().put("text", "private") },
                { requests++; org.json.JSONObject() }, WatchProbe::evaluate)
            return runtime.check(c.event, stored = WatchEvaluation(r.state, null, r.web, r.privateData, r.used))
        }
        val initial = store.claimCheck(id)!!
        assertTrue(store.commitCheck(initial, evaluate(initial)))
        assertNull(store.claimDelivery("chat"))
        reopen()
        repeat(2) {
            now += 900000L
            val c = store.claimCheck(id)!!
            assertTrue(c.row.privateData)
            assertTrue(runCatching { evaluate(c) }.isFailure)
            store.release(c)
            now += 24 * HOUR
            store.expire()
            store.renew(id)
        }
        assertEquals(0, requests)
    }

    @Test fun failedNativeReadsAndRenewalsNeverClearPrivacy() {
        for (first in listOf(Tools.Group.PHONE, Tools.Group.WEB)) {
            val other = if (first == Tools.Group.WEB) Tools.Group.PHONE else Tools.Group.WEB
            val r = store.install("private", WatchSpec("Read", WatchTrigger.Poll(30), true,
                check = "return false"), clock.copy(now = now))
            assertTrue(store.activate(r.id))
            val claim = store.claimCheck(r.id)!!
            store.authorize(claim, first)
            store.recordFailure(claim, TransientWatchFailure("busy"))
            reopen()
            now += 30000
            val retry = store.claimCheck(r.id)!!
            assertTrue(runCatching { store.authorize(retry, other) }.isFailure)
            assertTrue(store.commitCheck(retry, WatchEvaluation("""{"n":1}""", "true", false, false)))
            now += 24 * HOUR
            store.expire()
            store.renew(r.id)
            reopen()
            val renewed = store.claimCheck(r.id)!!
            assertTrue(runCatching { store.authorize(renewed, other) }.isFailure)
            assertEquals("""{"n":1}""", renewed.row.state)
            store.stop(r.id)
        }
    }

    @Test fun relativeTimerUsesElapsedTimeAndFiresOnce() {
        val timer = WatchTrigger.Timer(now + 10000, 10000)
        val r = store.install("timer", WatchSpec("Later", timer), clock)
        assertTrue(store.activate(r.id))
        now += HOUR
        store.adjust(clock.copy(now = now, elapsed = clock.elapsed + 5000))
        assertNull(store.claimCheck(r.id))
        now += 5000
        assertTrue(store.commitCheck(store.claimCheck(r.id)!!, WatchEvaluation("{}", "true", false, false)))
        assertNull(store.claimCheck(r.id))
        assertEquals(r.id, store.claimDelivery("timer")!!.id)
    }

    @Test fun stopAndDeleteFenceStaleChecks() {
        val c = store.claimCheck(id)!!
        assertNull(store.claimCheck(id))
        store.stop(id)
        assertFalse(store.commitCheck(c, WatchEvaluation("{}", "true", false, false)))
        store.deleteChat("chat")
        assertNull(store.get(id))
    }
}
