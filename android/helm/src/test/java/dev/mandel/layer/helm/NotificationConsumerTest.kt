package dev.mandel.layer.helm

import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NotificationConsumerTest {
    val root = Files.createTempDirectory("delivery").toFile()
    val file = root.resolve("db")
    private var t = reading("2027-03-12T20:00:00Z")
    private var db = JobStore(file) { t.now }

    private fun advance(ms: Long) {
        t = t.copy(now = t.now + ms)
    }

    private fun arm(): Plan {
        val spec =
            JobSpec.parse(
                JSONObject("""{"name":"Ship","trigger":{"notification":{"packageName":"org.example.shop"}},"ask":{"prompt":"status"}}"""), source = "chat")
        val r = db.propose("chat", "add", null, spec, t)
        return db.change(r.copy(plan = r.plan.copy(epoch = 1)), t)!!
    }

    private fun event(p: Plan, key: String = newId(), hash: String = newId()) =
        JSONObject()
            .put("kind", "MATCH")
            .put("eventId", newId())
            .put("id", p.subscription)
            .put("epoch", 1)
            .put("packageName", "org.example.shop")
            .put("observedAt", t.now)
            .put("notificationKey", key)
            .put("contentHash", hash)

    private val stops = mutableListOf<String>()

    private fun send(vararg events: JSONObject) = db.receive(JSONArray(events.toList()), stops)

    private fun claim(p: Plan) = db.claim(p.id, p.revision, 0, t)

    private fun runBatch(p: Plan, key: String = newId()): Claim? {
        send(event(p, key))
        advance(15000)
        return claim(p)
    }

    @After
    fun close() {
        db.close()
        root.deleteRecursively()
    }

    @Test
    fun rollbackAndLostAck() {
        val p = arm()
        val e = event(p)
        assertTrue(runCatching { send(e, JSONObject()) }.isFailure)
        assertNull(db.nextBatch())
        val ids = send(e)
        db.close()
        db = JobStore(file) { t.now }
        assertEquals(ids, send(e))
        send(JSONObject(e.toString()).put("eventId", newId()))
        assertEquals(1, db.get(p.id)!!.matches)
        advance(14999)
        assertNull(claim(p))
        advance(1)
        val first = claim(p)!!
        assertEquals(first.id, db.snapshot().triggers.single().id)
        assertEquals(first.input, db.timeline(first.id).single().data)
        repeat(11) { send(event(p)) }
        advance(16000)
        assertNull(claim(p))
        db.finish(first.id, Outcome(ResultKind.Success, ""))
        val data = JSONObject(claim(p)!!.input!!)
        assertEquals(11, data.getInt("count"))
        assertEquals(3, data.getInt("omitted"))
    }

    @Test
    fun newestObservationWinsAndDeletedJobsIgnoreRedelivery() {
        val p = arm()
        val old = event(p, "a")
        advance(100)
        send(event(p, "a", "new"), old)
        advance(15000)
        val data = JSONObject(claim(p)!!.input!!)
        assertEquals("new", data.getJSONArray("events").getJSONObject(0).getString("contentHash"))
        db.change(Proposal("", "remove", p), t)
        send(event(p))
        assertNull(db.nextBatch())
    }

    @Test fun stopPreservesNewNotificationsButEndDropsThem() {
        val p = arm()
        val run = runBatch(p)!!
        send(event(p))
        db.finish(run.id, Outcome(ResultKind.Stopped, "Stopped"))
        assertEquals(p.id, db.nextBatch()!!.first)
        db.change(Proposal("", "end", p), t)
        assertFalse(db.hasBatch(p))
        assertNull(db.nextBatch())
    }

    @Test
    fun revocationDuringRunDropsPendingAndFencesCompletion() {
        val p = arm()
        val run = runBatch(p)!!
        send(event(p), event(p).put("kind", "REVOKED").put("epoch", 2))
        assertEquals(listOf(p.id), stops)
        assertNull(db.nextBatch())
        assertNull(db.finish(run.id, Outcome(ResultKind.Success, "")))
        assertEquals("Review access", db.get(p.id)?.reason)
    }

    @Test
    fun thirdRapidRepeatPausesBeforeStarting() {
        val p = arm()
        repeat(2) { db.finish(runBatch(p, "same")!!.id, Outcome(ResultKind.Success, "")) }
        assertNull(runBatch(p, "same"))
        assertEquals(JobState.Paused, db.get(p.id)?.state)
    }

    @Test
    fun rollingLimitsAndFailures() {
        repeat(3) {
            val p = arm()
            repeat(6) { db.finish(runBatch(p)!!.id, Outcome(ResultKind.Success, "")) }
            assertNull(runBatch(p))
            assertEquals(1, db.get(p.id)?.suppressed)
        }
        val p = arm()
        repeat(2) { db.finish(runBatch(p)!!.id, Outcome(ResultKind.Failed, "")) }
        assertNull(runBatch(p))
        advance(HOUR)
        db.finish(runBatch(p)!!.id, Outcome(ResultKind.Failed, ""))
        assertEquals(JobState.Paused, db.get(p.id)?.state)
    }

    @Test
    fun jobServicesNeverLaunchForegroundWork() {
        for (name in listOf("DispatchService", "IntervalService")) {
            val code = java.io.File("src/main/java/dev/mandel/layer/helm/$name.kt").readText()
            assertFalse(code.contains("RunService.start") || code.contains("startForeground"))
        }
    }

    @Test
    fun staleGenerationRetriesAndEmptyReplacementIsDurable() {
        val p = arm()
        val sent = mutableListOf<Long>()
        val sizes = mutableListOf<Int>()
        val consumer =
            NotificationConsumer(db, { stops.add(it) }, { JSONObject("""{"system":"ON","grant":"ALLOWED","epoch":1}""") }) {
                generation,
                subscriptions ->
                assertEquals(generation, db.generationValue())
                sent.add(generation)
                sizes.add(subscriptions.length())
                if (sent.size == 1) JSONObject("""{"error":"STALE","generation":90}""") else JSONObject("""{"ok":true,"blocked":[]}""")
            }
        consumer.repair()
        db.change(Proposal("", "pause", p), t)
        consumer.sync()
        assertEquals(listOf(1L, 91L, 92L), sent)
        assertEquals(listOf(1, 1, 0), sizes)
        db.close()
        db = JobStore(file) { t.now }
        assertEquals(92L, db.generationValue())
    }

    @Test
    fun staleBatchAndEpochFence() {
        val p = arm()
        send(event(p))
        advance(HOUR)
        assertNull(claim(p))
        val consumer =
            NotificationConsumer(db, { stops.add(it) }, { JSONObject("""{"system":"ON","grant":"ALLOWED","epoch":3}""") }) { _, _ ->
                error("Unexpected activation")
            }
        assertTrue(runCatching { consumer.verify(p) }.isFailure)
        assertNull(db.get(p.id)?.epoch)
        assertEquals(listOf(p.id), stops)
    }

    @Test
    fun pauseAllUndoOnlyRestoresPreviouslyEnabledRoutines() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val jobs = JobAlarms(app)
        fun add(): Plan {
            val raw = JSONObject("""{"name":"test","when":{"everySeconds":900},"js":{"code":"print(42)"}}""")
            val response = JSONObject(jobs.bridge("owner", "add", JSONObject().put("spec", raw), emptySet(), ModelChoice(), TurnAuthority.Interactive))
            assertEquals("Active", response.getString("state"))
            return jobs.list.value.plans.single { it.id == response.getString("id") }
        }
        val a = add()
        val b = add()
        jobs.approve(Proposal("", "pause", b))
        jobs.pauseAll()
        val undo = jobs.undo.value!!
        assertTrue(jobs.list.value.plans.none { it.active })
        jobs.restore(undo)
        assertEquals(a.id, jobs.list.value.plans.single { it.active }.id)
        jobs.restore(undo)
        assertEquals(1, jobs.list.value.plans.count { it.active })
        val restored = jobs.list.value.plans.single { it.active }
        jobs.approve(Proposal("", "remove", restored))
        jobs.restore(jobs.undo.value!!)
        assertEquals(restored.spec, jobs.list.value.plans.single { it.active }.spec)
    }

    @Test
    fun indexedRunFeedKeepsItsPlaceAcrossInserts() {
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { sql ->
            sql.execSQL(
                """WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM ids WHERE n<30000)
                INSERT INTO runs(id,job,slot,at,kind,output,name)
                SELECT printf('%05d',n),n/30,n,n/5,'Success','','Routine '||n FROM ids""")
            val first = db.feed("", 60)
            assertEquals("30000", first.first().id)
            sql.execSQL("INSERT INTO runs(id,job,slot,at,kind,output,name) VALUES('new','new','one',99999,'Success','','New')")
            val next = db.feed("", 60, first.last())
            assertEquals("29940", next.first().id)
            assertEquals("00099", db.feed("Routine 99", 500).last().id)
        }
    }

    private fun competing(): Plan {
        val proposal = db.propose("chat", "add", null, phasedSpec("chat"), t)
        return db.change(proposal.copy(plan = proposal.plan.copy(phaseEpochs = mapOf("org.example.shop" to 1L))), t)!!
    }

    @Test fun committedBoundaryNotificationWinsConcurrentTimeout() {
        val p = competing()
        assertTrue(p.armGeneration > Int.MAX_VALUE)
        assertEquals("${p.id}/${p.armGeneration}", p.subscription)
        advance(30000)
        send(event(p))
        assertEquals(t.now, db.nextBatch()!!.second)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val barrier = java.util.concurrent.CyclicBarrier(2)
        val winner = try {
            listOf(WakeKind.Timeout, WakeKind.Notification).map { kind ->
                pool.submit<Claim?> {
                    barrier.await()
                    db.claim(p.id, p.revision, p.next, t, armGeneration = p.armGeneration, wake = kind)
                }
            }.mapNotNull { it.get() }.single()
        } finally { pool.shutdownNow() }
        assertEquals("notification", JSONObject(winner.input!!).getString("kind"))
        assertEquals(1, db.abandoned().size)
        assertEquals(1, db.snapshot().triggers.size)
        assertEquals(ArmState.Claimed, db.get(p.id)!!.armState)
        assertNull(db.nextBatch())
        val next = db.complete(winner.id, Outcome(ResultKind.Failed, "error"), t)!!.first
        send(event(p))
        assertNull(db.nextBatch())
        assertNotEquals(p.subscription, next.subscription)
        send(event(next))
        assertNotNull(db.nextBatch())
    }

    @Test fun lateObservationCannotSupersedeTimeout() {
        val p = competing()
        advance(30001)
        send(event(p))
        assertNull(db.nextBatch())
        val c = db.claim(p.id, p.revision, p.next, t, armGeneration = p.armGeneration)!!
        val data = JSONObject(c.input!!)
        assertEquals("timeout", data.getString("kind"))
        assertEquals(p.timeoutAt, data.getLong("due"))
        assertEquals("waiting", data.getString("phase"))
        assertEquals(listOf(p.alarmUri), db.retiredAlarms())
    }

    @Test fun candidateReplacesCurrentSubscriptionAndClaimRemovesIt() {
        val p = competing()
        val snapshots = mutableListOf<JSONArray>()
        val consumer = NotificationConsumer(db, {}, { error("unexpected") }) { _, subscriptions ->
            snapshots += subscriptions
            JSONObject().put("ok", true).put("blocked", JSONArray())
        }
        consumer.sync()
        consumer.sync(p.copy(armGeneration = p.armGeneration + 1))
        assertEquals(listOf(1, 1), snapshots.map { it.length() })
        assertFalse(snapshots.first().getJSONObject(0).has("expiresAt"))
        assertNotNull(db.claim(p.id, p.revision, 0, t, true, p.armGeneration))
        consumer.sync()
        assertEquals(0, snapshots.last().length())
    }


    @Test fun watchesShareRoutineRegistrationAndRecoverAfterLostAck() {
        val p = arm()
        fun install(): WatchRecord {
            val spec = WatchSpec("Shop", WatchTrigger.Notification(p.notification!!), repeat = true)
            val row = db.watches.install("chat", spec, t, epoch = 1)
            db.watches.activate(row.id)
            return row
        }
        val first = install()
        val second = install()
        val snapshots = mutableListOf<List<String>>()
        var granted = true
        fun consumer() = NotificationConsumer(db, {}, {
            JSONObject().put("epoch", 1).put("system", "ON").put("grant", if (granted) "ALLOWED" else "DENIED")
        }) { _, subs ->
            snapshots += List(subs.length()) { subs.getJSONObject(it).getString("id") }
            JSONObject().put("ok", true).put("blocked", JSONArray())
        }
        val c = consumer()
        c.sync()
        assertEquals(setOf(p.subscription, first.subscription, second.subscription), snapshots.last().toSet())
        val one = event(p).put("id", first.subscription)
        val two = event(p).put("id", second.subscription)
        send(one, two, event(p))
        db.close()
        db = JobStore(file) { t.now }
        consumer().repair()
        send(one, two)
        for (row in listOf(first, second)) {
            val claim = db.watches.claimCheck(row.id)!!
            assertTrue(db.watches.commitCheck(claim, WatchEvaluation("{}", "true", false, true)))
            assertNull(db.watches.claimCheck(row.id))
        }
        assertEquals(1, db.get(p.id)!!.matches)
        repeat(61) { install() }
        assertTrue(runCatching { consumer().watchEpoch("org.example.shop") }.isFailure)
        send(event(p).put("kind", "REVOKED").put("epoch", 2))
        assertNull(db.watches.claimDelivery("chat"))
        assertTrue(db.watches.list().isEmpty())
        granted = false
        assertTrue(runCatching { consumer().watchEpoch("org.example.shop") }.exceptionOrNull()?.message.orEmpty().contains("MATCH"))
    }

    @Test fun generationAndGrantBothFenceRevocation() {
        val p = competing()
        val paused = db.change(Proposal("", "pause", p), t)!!
        val current = db.change(Proposal("", "resume", paused), t)!!
        val consumer = NotificationConsumer(db, { stops.add(it) },
            { JSONObject("""{"system":"ON","grant":"ALLOWED","epoch":2}""") }) { _, _ -> error("unexpected") }
        assertTrue(runCatching { consumer.verify(p) }.isFailure)
        assertEquals(current, db.get(p.id))
        assertTrue(stops.isEmpty())
        assertTrue(runCatching { consumer.verify(current) }.isFailure)
        assertEquals(listOf(p.id), stops)
        val revoked = db.get(p.id)!!
        assertEquals("Review access", revoked.reason)
        assertEquals(ArmState.Inactive, revoked.armState)
        assertNotEquals(current.armGeneration, revoked.armGeneration)
    }

    @Test fun watchEpochRequestsMatchGrantInLayerWhenMissing() {
        var requested: Pair<String, String>? = null
        val consumer = NotificationConsumer(
            db = db,
            stop = {},
            statusOf = { JSONObject("""{"system":"ON","grant":"NONE","epoch":0}""") },
            requestOf = { pkg, reason ->
                requested = pkg to reason
                JSONObject("""{"system":"ON","grant":"PENDING","epoch":0}""")
            },
            replace = { _, _ -> JSONObject().put("ok", true) },
        )
        val err = runCatching { consumer.watchEpoch("com.instacart.client", "Instacart shopper updates") }.exceptionOrNull()
        assertEquals("com.instacart.client" to "Instacart shopper updates", requested)
        assertTrue(err?.message.orEmpty().contains("Requested MATCH notification access"))
    }

    @Test fun syncAddsDrainGraceAndPreservesQueuedEventsOnStale() {
        val filter = NotificationFilter.parse(JSONObject("""{"packageName":"org.example.shop"}"""))
        val end = t.now + HOUR
        val watch = db.watches.install("shop", WatchSpec("Shop", WatchTrigger.Notification(filter), repeat = true, until = end), t, epoch = 4)
        assertTrue(db.watches.activate(watch.id))
        var sentExpires = 0L
        var returnStale = false
        val consumer = NotificationConsumer(
            db = db,
            stop = {},
            statusOf = { JSONObject("""{"system":"ON","grant":"ALLOWED","epoch":4}""") },
            replace = { _, subs ->
                sentExpires = subs.getJSONObject(0).getLong("expiresAt")
                val blocked = JSONArray()
                if (returnStale) blocked.put(JSONObject().put("id", watch.subscription).put("error", "STALE"))
                JSONObject().put("ok", true).put("blocked", blocked)
            },
        )
        consumer.sync()
        assertEquals(end + WATCH_DRAIN_GRACE, sentExpires)

        // Queue a pre-deadline notification, then simulate Layer returning STALE during repair
        db.watches.enqueueInput(org.json.JSONObject().put("id", watch.subscription).put("epoch", 4).put("packageName", "org.example.shop")
            .put("observedAt", end - 1).put("notificationKey", "k").put("contentHash", "h").put("eventId", "e1"))
        returnStale = true
        consumer.repair()
        assertNotNull("STALE must not destroy queued inputs", db.watches.claimCheck(watch.id, "notification"))
    }

    @Test fun gapAndOverflowWakeAgentsInsteadOfPinningDeliveryAttentionBanner() {
        val p = arm()
        val filter = NotificationFilter.parse(JSONObject("""{"packageName":"org.example.shop"}"""))
        val watch = db.watches.install("shop-chat", WatchSpec("Shop updates", WatchTrigger.Notification(filter), repeat = true), t, epoch = 1)
        assertTrue(db.watches.activate(watch.id))

        val gap = JSONObject()
            .put("kind", "GAP")
            .put("eventId", newId())
            .put("epoch", 1)
            .put("packageName", "org.example.shop")
            .put("observedAt", t.now)
            .put("disconnectedMs", 90_000L)
        send(gap)

        assertTrue("GAP must not create static delivery banner", db.snapshot().issues.isEmpty())
        val wake = db.watches.claimDelivery("shop-chat")
        assertNotNull("Active watch should wake on GAP", wake)
        assertEquals("notification_reconnected", wake!!.reason)
        assertTrue(wake.context().contains("only notify the owner"))

        val claimedPlan = claim(p)
        assertNotNull("Active notification plan should wake immediately on GAP", claimedPlan)
        assertTrue(claimedPlan!!.input!!.contains("\"kind\":\"GAP\""))
    }
}
