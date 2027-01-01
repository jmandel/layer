package dev.mandel.layer.helm

import java.nio.file.Files
import org.json.JSONObject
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

    private fun install(chat: String, spec: WatchSpec, epoch: Long? = null): WatchRecord {
        val r = store.install(chat, spec, clock.copy(now = now), epoch = epoch)
        assertTrue(store.activate(r.id))
        return store.get(r.id)!!
    }
    private fun cdp(chat: String, check: String? = null) =
        install(chat, WatchSpec("Export", WatchTrigger.Cdp("t1"), check = check, timeoutSeconds = 300))
    private fun match(n: Long) = n to JSONObject().put("seq", n).put("method", "Network.loadingFinished")

    @Test fun browserMatchBeforeTheDeadlineWinsOverIt() {
        val r = cdp("tab")
        assertEquals(now + 300_000, r.expiresAt)
        assertEquals(r.expiresAt, r.alarmAt)
        assertTrue(store.enqueueCdp(r.id, listOf(match(5)), r.expiresAt - 1))
        now = r.expiresAt + 1_000
        store.expire()
        assertTrue("It still has to be judged", store.get(r.id)!!.active)
        val claim = store.claimCheck(r.id, "cdp")!!
        assertEquals("cdp", claim.event.getString("kind"))
        assertEquals(5L, claim.event.getJSONObject("cdp").getLong("seq"))
        assertTrue(store.commitCheck(claim, WatchEvaluation("{}", claim.event.getJSONObject("cdp").toString(), true, false)))
        store.expire()
        val wake = store.claimDelivery("tab")!!
        assertEquals("match", wake.reason)
        assertEquals(1, wake.observations.length())
        assertEquals("t1", wake.watchedTabId)
        assertFalse("Web stays on for the woken turn", wake.privateData)
        assertEquals(setOf(Tools.Group.WEB), wake.used)
        assertTrue(store.admitDelivery(wake))
        store.finishDelivery(wake)
        assertNull(store.claimDelivery("tab"))
    }

    @Test fun deadlineWakesOnceAndShutsOutWhatComesAfter() {
        val r = cdp("tab")
        now = r.expiresAt
        assertTrue(store.enqueueCdp(r.id, listOf(match(1)), now))
        assertNull(store.claimCheck(r.id, "cdp"))
        repeat(2) { store.expire() }
        val wake = store.claimDelivery("tab")!!
        assertEquals("timeout", wake.reason)
        assertEquals(1, wake.observations.length())
        assertTrue(store.admitDelivery(wake))
        store.finishDelivery(wake)
        store.expire()
        assertNull(store.claimDelivery("tab"))
        assertNull(store.get(r.id))
    }

    @Test fun aCheckUnderWayAtTheDeadlineIsHeardOut() {
        for (found in listOf("true", null)) {
            val chat = "late-$found"
            val r = install(chat, WatchSpec("Ready", WatchTrigger.Poll(15), check = "return false", timeoutSeconds = 60))
            val claim = store.claimCheck(r.id)!!
            now = r.expiresAt + 5_000
            store.expire()
            assertNull(store.claimDelivery(chat))
            assertTrue(store.commitCheck(claim, WatchEvaluation("{}", found, false, false)))
            val wake = store.claimDelivery(chat)!!
            assertEquals(if (found == null) "timeout" else "match", wake.reason)
            assertEquals(1, wake.observations.length())
        }
    }

    @Test fun everyQueuedEventIsJudgedBeforeTheTimeout() {
        val r = cdp("tab", "return false")
        assertTrue(store.enqueueCdp(r.id, listOf(match(1), match(2), match(2)), now))
        now = r.expiresAt + 1
        for (n in listOf(1L, 2L)) {
            assertNull(store.claimDelivery("tab"))
            val claim = store.claimCheck(r.id, "cdp")!!
            assertEquals(n, claim.event.getJSONObject("cdp").getLong("seq"))
            assertTrue(store.commitCheck(claim, WatchEvaluation("{}", null, true, false)))
        }
        assertNull(store.claimCheck(r.id, "cdp"))
        assertEquals("timeout", store.claimDelivery("tab")!!.reason)
    }

    @Test fun notificationsFollowTheSameDeadline() {
        val filter = NotificationFilter.parse(JSONObject("""{"packageName":"org.example.shop"}"""))
        for (early in listOf(true, false)) {
            val chat = "mail-$early"
            val r = install(chat, WatchSpec("Delivery", WatchTrigger.Notification(filter), timeoutSeconds = 60), epoch = 3)
            store.enqueueInput(JSONObject().put("id", r.subscription).put("epoch", 3).put("packageName", "org.example.shop")
                .put("observedAt", if (early) r.expiresAt - 1 else r.expiresAt).put("notificationKey", "k")
                .put("contentHash", "h").put("eventId", "e"))
            now = r.expiresAt + 10
            store.expire()
            if (early) {
                val claim = store.claimCheck(r.id, "notification")!!
                assertTrue(store.commitCheck(claim, WatchEvaluation("{}", "true", false, true)))
            }
            val wake = store.claimDelivery(chat)!!
            assertEquals(if (early) "match" else "timeout", wake.reason)
            assertTrue(wake.privateData)
            assertNull(wake.watchedTabId)
        }
    }

    @Test fun restartEndsBrowserWatchesWithWhatIsKnown() {
        cdp("nothing")
        val plain = cdp("plain")
        val checked = cdp("checked", "return false")
        for (r in listOf(plain, checked)) assertTrue(store.enqueueCdp(r.id, listOf(match(4)), now))
        reopen()
        assertTrue(store.recover().isEmpty())
        assertEquals("unavailable", store.claimDelivery("nothing")!!.reason)
        assertEquals("Nobody judged it", "unavailable", store.claimDelivery("checked")!!.reason)
        val wake = store.claimDelivery("plain")!!
        assertEquals("match", wake.reason)
        assertEquals(4L, wake.observations.getJSONObject(0).getJSONObject("value").getLong("seq"))
        assertTrue("Others go on", store.get(id)!!.active)
    }

    @Test fun browserWatchEndsOnceAndRollsBackWithItsProgram() {
        val r = cdp("tab", "return false")
        assertFalse("Too many", store.enqueueCdp(r.id, List(1_001) { match(it + 1L) }, now))
        assertTrue(store.conclude(r.id, "error", watchError("Too many")))
        assertFalse(store.conclude(r.id, "unavailable"))
        assertEquals(WatchStatus.Failed, store.get(r.id)!!.status)
        assertEquals("error", store.claimDelivery("tab")!!.reason)

        val staged = store.install("staged", WatchSpec("Export", WatchTrigger.Cdp("t1"), timeoutSeconds = 300), clock.copy(now = now))
        assertTrue(store.enqueueCdp(staged.id, listOf(match(1)), now))
        assertNull("Its program isn't over", store.claimCheck(staged.id, "cdp"))
        store.stop(staged.id)
        assertNull(store.get(staged.id))
    }

    @Test fun stopAndDeleteFenceStaleChecks() {
        val c = store.claimCheck(id)!!
        assertNull(store.claimCheck(id))
        store.stop(id)
        assertFalse(store.commitCheck(c, WatchEvaluation("{}", "true", false, false)))
        store.deleteChat("chat")
        assertNull(store.get(id))
    }

    @Test fun notificationWindowEnforcesHalfOpenBoundsWithoutPoisoningSeen() {
        val filter = NotificationFilter.parse(JSONObject("""{"packageName":"org.example.shop"}"""))
        val start = now + 2 * HOUR
        val end = now + 6 * HOUR
        val r = install("shop", WatchSpec("Shopper", WatchTrigger.Notification(filter), repeat = true, from = start, until = end), epoch = 5)
        assertEquals(end, r.expiresAt)
        assertNull("Quiet repeating window needs no exact alarm", r.alarmAt)
        assertEquals("scheduled", r.view().json(now).getString("status"))
        assertEquals(start, r.view().json(now).getLong("from"))
        assertEquals(end, r.view().json(now).getLong("until"))

        fun post(at: Long, eventId: String) = store.enqueueInput(JSONObject()
            .put("id", r.subscription).put("epoch", 5).put("packageName", "org.example.shop")
            .put("observedAt", at).put("notificationKey", "same-key").put("contentHash", "same-hash").put("eventId", eventId))

        // Event at from - 1 is ignored AND does not enter seen
        now = start - 1
        post(start - 1, "e-early")
        assertNull(store.claimCheck(r.id, "notification"))

        // Identical notification at from is accepted
        now = start
        assertEquals("watching", r.view().json(now).getString("status"))
        post(start, "e-start")
        val c1 = store.claimCheck(r.id, "notification")!!
        assertTrue(store.commitCheck(c1, WatchEvaluation("{}", """{"msg":"started"}""", false, true)))

        // Event at until - 1 accepted; event at until rejected
        now = end - 1
        store.enqueueInput(JSONObject().put("id", r.subscription).put("epoch", 5).put("packageName", "org.example.shop")
            .put("observedAt", end - 1).put("notificationKey", "k2").put("contentHash", "h2").put("eventId", "e-last"))
        now = end
        store.enqueueInput(JSONObject().put("id", r.subscription).put("epoch", 5).put("packageName", "org.example.shop")
            .put("observedAt", end).put("notificationKey", "k3").put("contentHash", "h3").put("eventId", "e-after"))

        // Pre-deadline input still judged before ending
        store.expire()
        assertTrue(store.get(r.id)!!.active)
        val c2 = store.claimCheck(r.id, "notification")!!
        assertTrue(store.commitCheck(c2, WatchEvaluation("{}", """{"msg":"last"}""", false, true)))
        assertNull(store.claimCheck(r.id, "notification"))

        // Now expired quietly: not renewable, still visible while pending delivery, WatchFact preserves until
        val finished = store.get(r.id)!!
        assertEquals(WatchStatus.Expired, finished.status)
        assertFalse(finished.renewable)
        assertFalse(finished.view().renewable)
        assertFalse(finished.view().watchFact().view.renewable)
        assertTrue("Stays visible until pending wake delivers", finished.visible)
        store.renew(r.id)
        assertEquals("Bounded watch cannot be renewed", WatchStatus.Expired, store.get(r.id)!!.status)

        val wake = store.claimDelivery("shop")!!
        assertEquals("match", wake.reason)
        assertEquals(2, wake.observations.length())
        assertTrue(store.admitDelivery(wake))
        store.finishDelivery(wake)
        store.expire()
        assertNull("Purged quietly once pending delivered", store.get(r.id))
        assertNull(store.claimDelivery("shop"))
    }

    @Test fun dormantPollBlocksAllChecksAndTransitionsAlarmsCleanly() {
        val start = now + 2 * HOUR
        val end = now + 5 * HOUR
        val r = install("poll", WatchSpec("Flights", WatchTrigger.Poll(30), repeat = false, check = "return false", from = start, until = end))
        assertEquals(start, r.nextDue)
        assertEquals(end, r.expiresAt)
        assertEquals("Start alarm armed while dormant", start, r.alarmAt)

        // All check paths blocked before from
        now = start - 1
        assertNull(store.claimCheck(r.id, "timer"))
        assertNull(store.claimCheck(r.id, "manual"))
        assertNull(store.claimCheck(r.id, "timer", fast = true))
        assertNull(store.claimCheck(r.id, "start"))

        // At from, check succeeds and alarm switches to one-shot until deadline
        now = start
        val claim = store.claimCheck(r.id, "timer")!!
        assertTrue(store.commitCheck(claim, WatchEvaluation("{}", null, true, false)))
        val afterFirst = store.get(r.id)!!
        assertEquals("One-shot deadline alarm armed after start", end, afterFirst.alarmAt)

        // At until with no match, one-shot produces exactly one timeout wake and purges
        now = end
        repeat(2) { store.expire() }
        val wake = store.claimDelivery("poll")!!
        assertEquals("timeout", wake.reason)
        assertEquals(1, wake.observations.length())
        assertTrue(store.admitDelivery(wake))
        store.finishDelivery(wake)
        store.expire()
        assertNull(store.get(r.id))
    }

    @Test fun fromOnlyRepeatingWatchDefaultsTo24HoursAfterFromAndRemainsRenewable() {
        val filter = NotificationFilter.parse(JSONObject("""{"packageName":"org.example.shop"}"""))
        val start = now + 3 * HOUR
        val r = install("open", WatchSpec("Alerts", WatchTrigger.Notification(filter), repeat = true, from = start), epoch = 2)
        assertEquals(start + 24 * HOUR, r.expiresAt)
        now = start + 24 * HOUR
        store.expire()
        val expired = store.get(r.id)!!
        assertEquals(WatchStatus.Expired, expired.status)
        assertTrue(expired.renewable)
        assertTrue(expired.visible)
        store.renew(r.id)
        assertEquals(WatchStatus.Watching, store.get(r.id)!!.status)
    }

    @Test fun boundedRepeatingWatchWithNoMatchesEndsQuietlyAndPurges() {
        val filter = NotificationFilter.parse(JSONObject("""{"packageName":"org.example.shop"}"""))
        val r = install("quiet", WatchSpec("Quiet", WatchTrigger.Notification(filter), repeat = true, until = now + HOUR), epoch = 1)
        now += HOUR
        store.expire()
        assertNull("Purged immediately when nothing pending", store.get(r.id))
        assertNull("No timeout wake for repeating bounded watch", store.claimDelivery("quiet"))
    }
}
