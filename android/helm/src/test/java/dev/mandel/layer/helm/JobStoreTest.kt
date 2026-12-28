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
        assertTrue(jobs.list.value.plans.isEmpty())
        assertTrue(jobs.list.value.history.isEmpty())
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

    @Test fun checkInSuccessorStaysOutsideRoutineHistory() {
        val p = db.replaceWait("origin", waitSpec("origin"), t) {}.second
        val task = claim(p, t.now, manual = true)!!
        db.admit(Execution(p.spec,task.id,p.id,p.revision,fence = task.fence),p.source)
        val (old, next) = db.replaceWait("origin", waitSpec("origin", 2), t) {}
        assertNull(old)
        db.finish(task.id, Outcome(ResultKind.Success, "done", "origin"))
        reopen()
        assertEquals(next, db.plans().single { it.active })
        assertTrue(db.snapshot().history.isEmpty())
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
        assertTrue(db.snapshot().plans.isEmpty())
        assertEquals(ResultKind.Success,db.snapshot().history.single().result.kind)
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

    @Test
    fun interruptedUpgradeBackfillsDuplicateAndDamagedLegacyRowsOnce() {
        db.close()
        file.delete()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { d ->
            d.execSQL(
                """CREATE TABLE jobs(id TEXT PRIMARY KEY, source TEXT, spec TEXT, revision INTEGER, state TEXT,
                due INTEGER, elapsed INTEGER, boot INTEGER, consumed INTEGER, failures INTEGER, zone TEXT,kind TEXT NOT NULL DEFAULT 'ROUTINE')""")
            val old = """{"name":"old","when":{"inSeconds":120},"lateSeconds":300,"ask":{"chatId":"origin","prompt":"go","off":["WEB"]}}"""
            fun insert(id: String, raw: String) =
                d.execSQL(
                    """INSERT INTO jobs(id,source,spec,revision,state,due,elapsed,boot,consumed,failures,zone)
                VALUES(?,'origin',?,4,'Active',${t.now+120000},900,7,8,2,'UTC')""",
                    arrayOf(id, raw))
            insert("review", old)
            insert("broken", "{")
            for (id in listOf("first", "second")) insert(id, JSONObject(old).put("waitHop", 3).toString())
            insert("routine", old.replace("\"chatId\":\"origin\",", ""))
        }
        db = JobStore(file) { t.now }
        repeat(2) {
            assertNull(db.get("broken"))
            assertNull(db.get("first"))
            assertEquals(JobState.Paused, db.get("review")!!.state)
            val p = db.get("second")!!
            assertEquals("second", p.spec.chain)
            assertEquals(t.now + 420000, p.deadline)
            assertEquals(900L, p.elapsed)
            assertEquals(3, p.spec.waitHop)
            assertEquals(4, p.revision)
            assertEquals(8L, db.get("routine")!!.consumed)
            reopen()
        }
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use {
            assertEquals(7, it.version)
            assertEquals(1L, it.count("select count(*) from quarantine"))
        }
    }

    @Test
    fun pauseAllFencesStaleCompletionWithoutTouchingTimers() {
        val p = arm(interval)
        val task = claim(p)!!
        val timer = db.replaceWait("origin", waitSpec("origin"), t) {}.second
        assertEquals(listOf(p.id), db.pauseAll().map { it.id })
        assertNull(db.finish(task.id, Outcome(ResultKind.Failed, "stale")))
        assertEquals(0, db.get(p.id)!!.failures)
        assertEquals(timer, db.get(timer.id))
    }

    @Test
    fun hundredFalsyQuickJsTicksCommitNoRunsAndErrorsRollBack() = runBlocking {
        val args =
            JSONObject()
                .put("prompt", "ready")
                .put("until", t.now + 86400000)
                .put("everySeconds", 60)
                .put("check", "scratch.put('count',(scratch.get('count') || 0)+1); return false")
        val spec = JobSpec.wait("origin", args, ModelChoice(), emptySet(), 1, t.now, null, "watch")
        val proposal = db.proposeWait("origin", "watch", spec, t)
        var p = db.replaceWait("origin", spec, t, proposal) {}.second
        repeat(100) {
            val response =
                WatchProbe.evaluate(
                    JSONObject()
                        .put("scratch", db.scratchInput(p))
                        .put("check", spec.check)
                        .put("now", p.next)
                        .put("sample", JSONObject.NULL))
            val at = p.next
            db.tick(p, response, at)
            assertNull(claim(p))
            p = db.get(p.id)!!
            assertEquals(at + 60000, p.next)
            assertTrue(db.abandoned().isEmpty())
        }
        assertEquals("100", db.scratchInput(p).getString("count"))
        val bad = JSONObject("""{"triggered":true,"value":"NaN","changes":[{"key":"count","json":"101"}]}""")
        assertTrue(runCatching { db.tick(p, bad, p.next) }.isFailure)
        assertEquals("100", db.scratchInput(p).getString("count"))
        for (factor in listOf(2, 4)) {
            val at = p.next
            db.tick(p, null, at)
            p = db.get(p.id)!!
            assertEquals(at + factor * 60000, p.next)
        }
        db.tick(p, null, p.next)
        assertNull(db.get(p.id))
    }

    @Test
    fun staleApprovalAndFailureCannotReplaceALiveTimer() {
        val first = db.replaceWait("origin", waitSpec("origin"), t) {}.second
        val spec =
            JobSpec.wait(
                "origin",
                JSONObject().put("prompt", "go").put("until", t.now + 100000).put("check", "return true").put("everySeconds", 60),
                ModelChoice(),
                emptySet(),
                1,
                t.now,
                null,
                "watch")
        val request = db.proposeWait("origin", "watch", spec, t)
        assertTrue(runCatching { db.replaceWait("origin", spec, t, request) { error("denied") } }.isFailure)
        reopen()
        assertEquals(first, db.get(first.id))
        assertEquals(request.token, db.snapshot().pending.single().token)
        val replacement = db.replaceWait("origin", waitSpec("origin"), t) {}.second
        assertTrue(runCatching { db.replaceWait("origin", spec, t, request) {} }.isFailure)
        assertEquals(replacement, db.plans().single())
    }

    @Test
    fun expiryIsExclusiveAndSuccessorsWaitForParentCompletion() {
        var now = t.now
        db.close()
        db = JobStore(file) { now }
        val p = db.replaceWait("origin", waitSpec("origin"), t) {}.second
        val task = claim(p)!!
        val run = Execution(p.spec, task.id, p.id, p.revision, fence = task.fence, deadline = p.deadline)
        now = p.deadline
        assertTrue(runCatching { db.admit(run, p.source) }.isFailure)
        assertTrue(db.expire(db.get(p.id)!!, now))
        for (result in listOf(ResultKind.Failed, ResultKind.Stopped, ResultKind.Success)) {
            val parent = db.replaceWait("origin", waitSpec("origin"), t) {}.second
            val active = claim(parent)!!
            val resumed = Execution(parent.spec, active.id, parent.id, parent.revision, fence = active.fence)
            db.admit(resumed, parent.source)
            val successor = db.replaceWait("origin", waitSpec("origin", 2), t, parent = resumed) {}.second
            assertNull(claim(successor))
            assertTrue(runCatching { db.replaceWait("origin", waitSpec("origin", 2), t, parent = resumed) {} }.isFailure)
            db.finish(active.id, Outcome(result, "ended"))
            assertEquals(result == ResultKind.Success, claim(successor) != null)
        }
    }

    @Test
    fun repeatedOpenQuarantinesBrokenV1RowsAndRefusesFutureVersions() {
        val p = arm()
        val survivor = arm(interval)
        db.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { d ->
            d.execSQL("update jobs set spec='invalid' where id=?", arrayOf(p.id))
        }
        repeat(2) {
            JobStore(file).use { store ->
                assertEquals(listOf(survivor), store.plans())
                assertEquals(p.id, store.snapshot().issues.single().id)
            }
        }
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { it.version = 8 }
        assertTrue(runCatching { JobStore(file) }.isFailure)
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use {
            assertEquals(8, it.version)
            assertEquals(1L, it.count("select count(*) from jobs"))
            it.version = 7
        }
        db = JobStore(file)
    }

    @Test
    fun failedRoutineInstallKeepsTheAlarmAndApprovalToken() {
        val old = arm()
        val request = pending(interval, old.id)
        assertTrue(
            runCatching {
                    db.install(request, t) { candidate ->
                        assertEquals(old.revision + 1, candidate.revision)
                        assertEquals(old, db.get(old.id))
                        assertTrue(db.snapshot().pending.isEmpty())
                        error("scheduler unavailable")
                    }
                }
                .isFailure)
        reopen()
        assertEquals(old, db.get(old.id))
        val retry = db.snapshot().pending.single()
        assertEquals(request.token, retry.token)
        val next = db.install(retry, t) {}
        assertEquals(old.revision + 1, next.revision)
        assertNull(claim(old))
        assertNotNull(claim(next))
    }

    @Test
    fun resolveModelChoiceMatchesIdsLabelsAliasesAndRejectsAmbiguity() {
        val models = listOf(
            ModelChoice(),
            ModelChoice("GPT-6.3-Astra", "openai", "gpt-6.3-astra"),
            ModelChoice("Claude Opus 4.7", "anthropic", "claude-opus-4-7"),
            ModelChoice("Claude Sonnet 4.7", "anthropic", "claude-sonnet-4-7"),
            ModelChoice("Gemma 4 · On this phone", ModelChoice.ON_PHONE, "gemma-4"),
        )
        assertEquals(models[1], resolveModelChoice(models, "gpt-6.3-astra"))
        assertEquals(models[2], resolveModelChoice(models, "claude opus 4.7"))
        assertEquals(models[0], resolveModelChoice(models, "auto"))
        assertEquals(models[4], resolveModelChoice(models, "on-device"))
        assertEquals(models[1], resolveModelChoice(models, "astra"))
        assertTrue(runCatching { resolveModelChoice(models, "claude") }.isFailure)
        assertTrue(runCatching { resolveModelChoice(models, "nonexistent") }.isFailure)
        assertTrue(runCatching { resolveModelChoice(models, "  ") }.isFailure)
    }

    @Test
    fun crossChatRoutineManagementRespectsMemoryToggle() {
        val app = RuntimeEnvironment.getApplication()
        val jobs = JobAlarms(app)
        val addArgs = JSONObject().put(
            "spec",
            JSONObject()
                .put("name", "Morning brief")
                .put("threadMode", "NEW_CHAT")
                .put("when", JSONObject().put("everySeconds", 3600))
                .put("ask", JSONObject().put("prompt", "Summarize")),
        )
        val created = JSONObject(jobs.bridge("chat-a", "add", addArgs, emptySet(), ModelChoice(), null, false))
        val id = created.getString("id")
        assertEquals("Active", created.getString("state"))
        assertTrue(created.getBoolean("recurring"))
        assertEquals(ConversationMode.NEW_CHAT, jobs.list.value.plans.single { it.id == id }.spec.threadMode)

        val edit = JSONObject(addArgs.toString())
        edit.getJSONObject("spec").put("id", id).remove("threadMode")
        val changed = JSONObject(jobs.bridge("chat-a", "add", edit, emptySet(), ModelChoice(), null, false))
        assertEquals("NEW_CHAT", changed.getString("threadMode"))

        // Another chat with Memory ON can list, inspect, and pause/resume chat-a's routine directly.
        val listedWithMemory = org.json.JSONArray(jobs.bridge("chat-b", "list", JSONObject(), emptySet(), ModelChoice(), null, false))
        assertEquals(1, listedWithMemory.length())
        assertEquals(id, listedWithMemory.getJSONObject(0).getString("id"))
        val fetched = JSONObject(jobs.bridge("chat-b", "get", JSONObject().put("id", id), emptySet(), ModelChoice(), null, false))
        assertEquals("Morning brief", fetched.getString("name"))
        val paused = JSONObject(jobs.bridge("chat-b", "pause", JSONObject().put("id", id), emptySet(), ModelChoice(), null, false))
        assertEquals("Paused", paused.getString("state"))
        val resumed = JSONObject(jobs.bridge("chat-b", "resume", JSONObject().put("id", id), emptySet(), ModelChoice(), null, false))
        assertEquals("Active", resumed.getString("state"))

        // Another chat with Memory OFF cannot see or modify chat-a's routine.
        val noMem = setOf(Tools.Group.MEMORY)
        val listedWithoutMemory = org.json.JSONArray(jobs.bridge("chat-b", "list", JSONObject(), noMem, ModelChoice(), null, false))
        assertEquals(0, listedWithoutMemory.length())
        assertTrue(runCatching { jobs.bridge("chat-b", "get", JSONObject().put("id", id), noMem, ModelChoice(), null, false) }.isFailure)
        assertTrue(runCatching { jobs.bridge("chat-b", "pause", JSONObject().put("id", id), noMem, ModelChoice(), null, false) }.isFailure)
    }

    @Test fun versionSixPreservesOriginsWorkspacesAndHistoricalLinks() {
        val agent = spec(interval, """"ask":{"prompt":"Check"}""")
        val p = db.change(db.propose("origin", "add", null, agent, t), t)!!
        db.setWorkspacePlaybook(p.id, "Review orders", "Owner")
        val task = claim(p, manual = true)!!
        val run = Execution(p.spec, task.id, p.id, p.revision, lease = task.lease)
        db.transition(run, TriggerAction.Triage)
        db.transition(run, TriggerAction.Escalate)
        db.admit(run, p.source)
        db.transition(run, TriggerAction.NeedsOwner, """{"question":"Which order?"}""")
        db.finish(task.id, Outcome(ResultKind.Success, "Which order?"))
        val saved = db.get(p.id)!!
        val pending = db.propose("origin", "add", null, agent, t)
        val fresh = db.change(db.propose("origin", "add", null,
            spec(interval, """"threadMode":"NEW_CHAT","ask":{"prompt":"Other"}"""), t), t)!!
        val script = arm(interval)
        db.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { sql ->
            sql.execSQL("ALTER TABLE jobs ADD COLUMN sharedChat TEXT")
            sql.execSQL("UPDATE jobs SET sharedChat='previous',spec=replace(spec,'THIS_CHAT','SHARED') WHERE id=?", arrayOf(p.id))
            sql.execSQL("UPDATE jobs SET spec=replace(spec,'NEW_CHAT','NEW_PER_RUN') WHERE id=?", arrayOf(fresh.id))
            sql.execSQL("UPDATE jobs SET spec=? WHERE id=?", arrayOf(JSONObject(script.spec.json).put("threadMode", "SHARED").toString(), script.id))
            sql.execSQL("UPDATE proposals SET spec=replace(spec,'THIS_CHAT','SHARED')")
            sql.execSQL("UPDATE triggers SET chat='previous' WHERE id=?", arrayOf(task.id))
            sql.execSQL("UPDATE runs SET chat='previous' WHERE id=?", arrayOf(task.id))
            sql.version = 6
        }
        db = JobStore(file)
        repeat(2) {
            assertEquals(saved, db.get(p.id))
            assertEquals("origin", db.pendingProposal(pending.plan.id)!!.plan.spec.chatId)
            assertEquals(fresh, db.get(fresh.id))
            assertEquals(script, db.get(script.id))
            assertEquals("Review orders", db.workspace(p.id).playbook)
            assertEquals("previous", db.history(p.id).single().result.chat)
            val old = db.trigger(task.id)!!
            assertEquals("Which order?", old.summary)
            assertEquals("previous", old.chat)
            assertTrue(old.state.attention)
            assertFalse(saved.canContinue(old))
            reopen()
        }
    }

    @Test fun missingOriginPausesImmediatelyAndSurvivesRestart() {
        val agent = spec(interval, """"ask":{"prompt":"Check"}""")
        val p = db.change(db.propose("origin", "add", null, agent, t), t)!!
        val task = claim(p, manual = true)!!
        db.finish(task.id, Outcome(ResultKind.Failed, "Linked chat deleted", originMissing = true))
        reopen()
        val paused = db.get(p.id)!!
        assertEquals(JobState.Paused, paused.state)
        assertEquals("Linked chat deleted", paused.reason)
        assertFalse(paused.wakeable)
        assertNull(paused.chatDestination())
    }

    @Test
    fun versionOneUpgradesWithoutInventingTriggerHistory() {
        val p = arm(interval)
        val old = claim(p)!!
        db.finish(old.id, Outcome(ResultKind.Success, "old output"))
        val saved = db.get(p.id)!!
        val records = db.history(p.id)
        db.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("DROP TABLE trigger_events")
            it.execSQL("DROP TABLE triggers")
            it.version = 1
        }
        db = JobStore(file)
        assertEquals(saved, db.get(p.id))
        assertEquals(records, db.history(p.id))
        assertTrue(db.snapshot().triggers.isEmpty())
        val next = claim(saved)!!
        reopen()
        assertEquals(next.id, db.snapshot().triggers.single().id)
        assertEquals("Triggered", db.timeline(next.id).single().kind)
    }

    @Test
    fun newScriptsCannotRequestLegacyPromptAuthority() {
        val jobs = JobAlarms(RuntimeEnvironment.getApplication())
        val raw = JSONObject("""{"name":"Watch","when":{"everySeconds":900},"js":{"code":"return Resolved(null)"}}""")
        fun add() = JSONObject(jobs.bridge("chat", "add", JSONObject().put("spec", raw), emptySet(), ModelChoice(), null, false))
        val firstId = add().getString("id")
        val newScript = jobs.list.value.plans.single { it.id == firstId }
        assertTrue(newScript.spec.triage)
        assertEquals(newScript.spec, JobSpec.parse(JSONObject(newScript.spec.json)))
        jobs.bridge("chat", "remove", JSONObject().put("id", firstId), emptySet(), ModelChoice(), null, false)
        raw.put("triage", false)
        assertTrue(runCatching { add() }.isFailure)
        raw.remove("triage")
        raw.put("agent", JSONObject().put("prompt", "Only check shipping"))
        val secondId = add().getString("id")
        assertEquals("Only check shipping", jobs.list.value.plans.single { it.id == secondId }.spec.prompt)
    }

    @Test
    fun thisChatRoutineEnforcesOriginBoundaryDeletionAndPurge() {
        val raw = JSONObject("""{"name":"Ride","threadMode":"THIS_CHAT","when":{"everySeconds":3600},"ask":{"prompt":"Check fares"}}""")
        val spec = JobSpec.parse(raw, source = "chat-a")
        val plan = db.change(db.propose("chat-a", "add", null, spec, t), t)!!
        assertEquals(ConversationMode.THIS_CHAT, plan.spec.threadMode)
        assertEquals("chat-a", plan.spec.chatId)
        reopen()
        val reloaded = db.get(plan.id)!!
        assertEquals("chat-a", reloaded.spec.chatId)

        // Cross-chat edit, runNow, and resume are blocked even with allowAnySource = true.
        val otherEdit = JobSpec.parse(raw, source = "chat-b")
        assertTrue(runCatching { db.propose("chat-b", "add", plan.id, otherEdit, t, allowAnySource = true) }.isFailure)
        assertTrue(runCatching { db.propose("chat-b", "runNow", plan.id, null, t, allowAnySource = true) }.isFailure)
        val paused = db.change(db.propose("chat-a", "pause", plan.id, null, t), t)!!
        assertTrue(runCatching { db.propose("chat-b", "resume", paused.id, null, t, allowAnySource = true) }.isFailure)
        val resumed = db.change(db.propose("chat-a", "resume", paused.id, null, t), t)!!

        // Editing a NEW_CHAT routine into THIS_CHAT from another chat is also blocked.
        val freshSpec = JobSpec.parse(JSONObject("""{"name":"Fresh","threadMode":"NEW_CHAT","when":{"everySeconds":3600},"ask":{"prompt":"Check"}}"""))
        val freshPlan = db.change(db.propose("chat-a", "add", null, freshSpec, t), t)!!
        assertTrue(runCatching { db.propose("chat-b", "add", freshPlan.id, otherEdit, t, allowAnySource = true) }.isFailure)

        // Ordinary deletion pauses the THIS_CHAT routine with "Linked chat deleted", clears epoch,
        // returns the pre-increment revision for exact-alarm disarming, and blocks resume/revocation overwrite.
        val forgotten = db.forget("chat-a")
        assertEquals(listOf(resumed.id), forgotten.routines.map { it.id })
        assertEquals(resumed.revision, forgotten.routines.single().revision)
        val afterForget = db.get(resumed.id)!!
        assertEquals(JobState.Paused, afterForget.state)
        assertEquals(resumed.revision + 1, afterForget.revision)
        assertEquals("Linked chat deleted", afterForget.reason)
        assertNull(afterForget.epoch)
        db.revoke(afterForget)
        assertEquals("Linked chat deleted", db.get(resumed.id)!!.reason)
        assertTrue(db.snapshot().issues.any { it.id == resumed.id && it.reason == "Linked chat deleted" })
        assertTrue(runCatching { db.change(Proposal("", "resume", afterForget), t) }.isFailure)
        // Independent NEW_CHAT routine created from chat-a stays active.
        assertEquals(JobState.Active, db.get(freshPlan.id)!!.state)

        // Neutral skip / preemption closes the trigger as Dismissed, preserves failure count, and keeps pending batches.
        val notifSpec = JobSpec.parse(
            JSONObject("""{"name":"Ship","threadMode":"THIS_CHAT","trigger":{"notification":{"packageName":"com.shop"}},"ask":{"prompt":"Check"}}"""),
            source = "chat-n",
        )
        val notifPlan = db.change(db.propose("chat-n", "add", null, notifSpec, t).let { it.copy(plan = it.plan.copy(epoch = 7L)) }, t)!!
        val run1 = db.claim(notifPlan.id, notifPlan.revision, notifPlan.next, t, manual = true)!!
        val events = org.json.JSONArray().put(
            JSONObject()
                .put("eventId", "ev-1")
                .put("kind", "MATCH")
                .put("id", notifPlan.subscription)
                .put("packageName", "com.shop")
                .put("epoch", 7L)
                .put("observedAt", System.currentTimeMillis())
                .put("notificationKey", "k1")
                .put("contentHash", "h1")
                .put("title", "Shipped")
                .put("text", "Arriving"))
        db.receive(events, mutableListOf())
        assertNull(db.nextBatch())
        val (afterNeutral, _) = db.complete(run1.id, Outcome(ResultKind.Stopped, "Skipped because linked chat was busy", neutral = true))!!
        assertEquals(0, afterNeutral.failures)
        assertEquals(TriggerState.Dismissed, db.trigger(run1.id)!!.state)
        assertNotNull(db.nextBatch())

        // Permanent purge removes the bound THIS_CHAT routine and its triggers/runs completely.
        val second = db.change(db.propose("chat-c", "add", null, JobSpec.parse(raw, source = "chat-c"), t), t)!!
        val c = claim(second)!!
        val purged = db.purgeChat("chat-c")
        assertEquals(listOf(second.id), purged.routines.map { it.id })
        assertTrue(c.id in purged.triggers)
        assertNull(db.get(second.id))
        assertNull(db.trigger(c.id))
        assertTrue(db.history(second.id).isEmpty())
    }

    @Test
    fun pendingAddProposalsCanBeUpdatedListedAndCancelledById() {
        val initial = db.propose("chat-1", "add", null, spec(delay), t)
        assertEquals(initial.plan.id, db.pendingProposal(initial.plan.id)?.plan?.id)
        assertEquals(1, db.pendingProposals().size)

        // Updating a pending add proposal by id replaces its spec and token in place.
        val updatedSpec = JobSpec.parse(
            JSONObject("""{"name":"Corrected","when":$delay,"ask":{"prompt":"Say today"}}"""),
            source = "chat-1",
        )
        val updated = db.propose("chat-1", "add", initial.plan.id, updatedSpec, t)
        assertEquals(initial.plan.id, updated.plan.id)
        assertNotEquals(initial.token, updated.token)
        assertEquals(1, db.pendingProposals().size)
        assertEquals("Corrected", db.pendingProposal(initial.plan.id)?.plan?.spec?.name)

        // Another chat without allowAnySource cannot cancel it, while the owning chat can.
        assertNull(db.cancelPendingAdd(initial.plan.id, "other-chat", allowAnySource = false))
        val cancelled = db.cancelPendingAdd(initial.plan.id, "chat-1", allowAnySource = false)
        assertEquals(updated.token, cancelled?.token)
        assertNull(db.pendingProposal(initial.plan.id))
        assertTrue(db.pendingProposals().isEmpty())
    }

    private fun phased() = db.change(db.propose("origin", "add", null, phasedSpec(), t), t)!!

    @Test fun shortTimeoutBudgetSurvivesReentryAlternationAndRestart() {
        for (alternate in listOf(false, true)) {
            val raw = JSONObject(phasedSpec().json)
            raw.getJSONObject("phases").getJSONObject("check").put("afterSeconds", 30)
            var p = db.change(db.propose("origin", "add", null, JobSpec.parse(raw, source = "origin"), t), t)!!
            for (offset in listOf(30L, 60L, 930L, 960L, 1830L)) {
                reopen()
                assertEquals(p, db.get(p.id))
                assertEquals(t.now + offset * 1000, p.timeoutAt)
                assertEquals(p.next, p.alarmDue)
                assertEquals(t.elapsed + offset * 1000, p.elapsed)
                val now = t.copy(now = p.next, elapsed = p.elapsed)
                assertNull(db.claim(p.id, p.revision, p.next, now.copy(now = p.next - 1), armGeneration = p.armGeneration))
                val c = db.claim(p.id, p.revision, p.next, now, armGeneration = p.armGeneration)!!
                val run = Execution(p.spec, c.id, p.id, p.revision, lease = c.lease,
                    activePhase = p.activePhase, armGeneration = p.armGeneration)
                db.transition(run, TriggerAction.Triage)
                val phase = if (!alternate) null else if (p.activePhase == "check") "waiting" else "check"
                db.transition(run, TriggerAction.ScriptResolve, "{}", requestedPhase = phase)
                p = db.complete(c.id, Outcome(ResultKind.Success, ""), now)!!.first
            }
        }
    }

    @Test fun versionFivePreservesArmedPhaseAndStartsWithEmptyBudget() {
        val p = phased()
        db.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use {
            assertEquals(7, it.version)
            it.execSQL("ALTER TABLE jobs DROP COLUMN previousShortWake")
            it.execSQL("ALTER TABLE jobs DROP COLUMN lastShortWake")
            it.version = 5
        }
        db = JobStore(file)
        assertEquals(p, db.get(p.id))
        checkVersionSeven()
    }

    private fun checkVersionSeven() {
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { assertEquals(7, it.version) }
    }

    @Test fun conditionalTimeoutResumesOnceOrLeavesAttentionOnAdmissionFailure() = runBlocking {
        for (key in listOf("http", "notification")) for (gone in listOf(false, true)) {
            val condition = if (key == "http") JSONObject("""{"url":"https://example.org","everySeconds":60,"check":"return false"}""")
                else JSONObject().put("app", "org.example.app")
            val args = JSONObject().put(key, condition).put("until", t.now + 90000).put("prompt", "Check progress")
            val spec = JobSpec.wait("origin", args, ModelChoice(), emptySet(), 1, t.now)
            val proposal = db.proposeWait("origin", spec.waitAction, spec, t)
            val p = db.replaceWait("origin", spec, t, proposal, epoch = 1L) {}.second
            if (key == "http") db.tick(p, null, p.deadline)
            val issues = db.snapshot().issues.size
            val task = claim(p, p.deadline)!!
            assertNull(claim(p, p.deadline))
            assertFalse(db.get(p.id)!!.pendingWake)
            assertEquals("timeout", JSONObject(task.input!!).getString("kind"))
            val run = Execution(spec, task.id, p.id, p.revision, slot = task.slot, input = task.input, fence = task.fence)
            val runner = ScheduledRunner({ _, _ -> error("script") }, { execution, message ->
                assertEquals("origin", execution.targetChatId)
                assertTrue("timed out" in message && "Check progress" in message)
                if (gone) Outcome(ResultKind.Stopped, "Chat gone") else {
                    db.admit(execution, "origin")
                    Outcome(ResultKind.Success, "")
                }
            })
            db.finish(task.id, runner.run(run, 3000))
            assertEquals(issues + (if (gone) 1 else 0), db.snapshot().issues.size)
            assertNull(claim(p, p.deadline))
        }
    }

    @Test fun phasedInstallReservesOnceAndRejectsStaleApprovals() {
        val request = db.propose("origin", "add", null, phasedSpec(), t)
        var reserved = 0L
        assertTrue(runCatching { db.install(request, t) { reserved = it.armGeneration; error("offline") } }.isFailure)
        val p = db.install(request, t) { assertEquals(reserved + 1, it.armGeneration) }
        val pause = db.propose("origin", "pause", p.id, null, t)
        val claim = db.claim(p.id, p.revision, 0, t, true, p.armGeneration)!!
        assertEquals("manual", JSONObject(claim.input!!).getString("kind"))
        val next = db.complete(claim.id, Outcome(ResultKind.Failed, "failed"), t)!!.first
        reopen()
        assertEquals(next, db.get(p.id))
        assertTrue(runCatching { db.change(db.pendingProposal(p.id)!!, t) }.isFailure)
        assertTrue(runCatching { db.change(pause, t) }.isFailure)
        assertNull(db.claim(p.id, p.revision, next.next, t.copy(now = next.next), armGeneration = p.armGeneration))
        assertEquals(p.revision, next.revision)
    }

    @Test fun phaseFailurePreemptionPauseResumeEditAndClockChanges() {
        var p = phased()
        val first = p
        val shifted = p.adjusted(t.copy(now = t.now + 10000))
        assertEquals(p.next + 10000, shifted.timeoutAt)
        assertEquals(p.elapsed, shifted.elapsed)
        assertEquals(t.elapsed + 30000, p.adjusted(t.copy(boot = 9)).elapsed)
        for (i in listOf(1, 0, 2, 3)) {
            val c = db.claim(p.id, p.revision, 0, t, true, p.armGeneration)!!
            val result = if (i == 0) Outcome(ResultKind.Stopped, "preempted", neutral = true) else Outcome(ResultKind.Failed, "error")
            p = db.complete(c.id, result, t)!!.first
            assertEquals(if (i == 0) 1 else i, p.failures)
        }
        assertEquals(JobState.Paused, p.state)
        assertNull(p.timeoutAt)
        p = db.change(Proposal("", "resume", p), t.copy(now = t.now + 1000))!!
        assertEquals(first.next + 1000, p.next)
        assertEquals(first.revision, p.revision)
        assertEquals(0, p.failures)
        val c = db.claim(p.id, p.revision, 0, t, true, p.armGeneration)!!
        db.pauseAll()
        assertNull(db.complete(c.id, Outcome(ResultKind.Success, ""), t))
        val next = db.change(db.propose("origin", "add", p.id, phasedSpec(), t), t)!!
        assertEquals(p.revision + 1, next.revision)
        assertTrue(next.armGeneration > p.armGeneration)
    }

    @Test fun missedPhasesRearmOnceAndHistoryIsBounded() {
        var p = phased()
        repeat(52) {
            val now = t.copy(now = p.next + 1000000)
            assertNull(db.claim(p.id, p.revision, p.next, now, armGeneration = p.armGeneration))
            p = db.get(p.id)!!
            assertEquals(now.now + 30000, p.next)
        }
        val history = db.transitions(p.id)
        assertEquals(50, history.size)
        assertEquals(p.armGeneration, history.first().generation)
        assertTrue(history.all { it.cause == "missed" })
        db.change(Proposal("", "remove", p), t)
        db.clearOrphanHistory(p.id)
        assertTrue(db.transitions(p.id).isEmpty())
    }

    @Test fun versionFourKeepsReceiptsProposalsAndRunningClaims() {
        val p = arm(interval)
        val task = claim(p)!!
        val run = Execution(p.spec, task.id, p.id, p.revision, lease = task.lease)
        db.transition(run, TriggerAction.Triage)
        db.transition(run, TriggerAction.ScriptResolve, "{}", done = true)
        val proposal = pending()
        db.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { sql ->
            sql.execSQL("DROP INDEX run_arm")
            for (table in listOf("jobs", "runs", "triggers", "inbox", "seen")) sql.execSQL("ALTER TABLE $table DROP COLUMN armGeneration")
            for (column in listOf("activePhase", "timeoutAt", "armState", "phaseEpochs", "phaseTriggerId", "previousShortWake", "lastShortWake"))
                sql.execSQL("ALTER TABLE jobs DROP COLUMN $column")
            for (table in listOf("runs", "triggers")) sql.execSQL("ALTER TABLE $table DROP COLUMN phase")
            sql.execSQL("ALTER TABLE proposals DROP COLUMN expectedGeneration")
            sql.execSQL("ALTER TABLE trigger_events DROP COLUMN requestedPhase")
            sql.execSQL("DROP TABLE phase_transitions")
            sql.execSQL("DROP TABLE alarm_registrations")
            sql.version = 4
        }
        db = JobStore(file)
        checkVersionSeven()
        assertEquals(proposal.token, db.pendingProposals().single().token)
        assertEquals(0L, db.get(p.id)!!.armGeneration)
        assertTrue(db.timeline(task.id).last().finishRoutine)
        assertEquals(JobState.Finished, db.finish(task.id, Outcome(ResultKind.Failed, "interrupted"))!!.state)
        reopen()
        assertTrue(db.transitions(p.id).isEmpty())
    }


    @Test fun timerPhaseBridgeArmsAndFencesRealPendingIntentAcrossResume() {
        val app = RuntimeEnvironment.getApplication()
        val jobs = JobAlarms(app)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val raw = JSONObject("""{"name":"Test","initialPhase":"start","phases":{"start":{"afterSeconds":60}},
            "ask":{"prompt":"Go"}}""")
        val added = JSONObject(jobs.bridge("origin", "add", JSONObject().put("spec", raw), emptySet(), ModelChoice(), null, false))
        assertEquals("start", added.getString("phase"))
        assertEquals(60, added.getJSONObject("nextWakeup").getInt("afterSeconds"))
        val p = jobs.list.value.plans.single()
        assertEquals(ConversationMode.THIS_CHAT, p.spec.threadMode)
        assertEquals(p.alarmUri, shadowOf(alarms.scheduledAlarms.single().operation).savedIntent.data.toString())
        jobs.approve(Proposal("", "pause", p))
        assertTrue(alarms.scheduledAlarms.isEmpty())
        jobs.approve(Proposal("", "resume", jobs.list.value.plans.single()))
        val resumed = jobs.list.value.plans.single()
        assertEquals(p.revision, resumed.revision)
        assertNotEquals(p.armGeneration, resumed.armGeneration)
        assertFalse(jobs.fire(p.id, p.revision, resumed.next, "stale", p.armGeneration))
        assertFalse(jobs.fire(p.id, p.revision, resumed.next, "early", resumed.armGeneration))
        jobs.reconcile()
        assertEquals(1, alarms.scheduledAlarms.size)
        val detail = JSONObject(jobs.bridge("origin", "get", JSONObject().put("id", p.id), emptySet(), ModelChoice(), null, false))
        assertEquals(3, detail.getJSONArray("transitions").length())
        jobs.approve(Proposal("", "remove", jobs.list.value.plans.single()))
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun corruptActivePhaseQuarantinesOnlyThatRoutine() {
        val p = phased()
        val other = arm(interval)
        db.close()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("UPDATE jobs SET activePhase='bogus' WHERE id=?", arrayOf(p.id))
        }
        db = JobStore(file)
        assertEquals(listOf(other), db.plans())
        assertEquals(p.id, db.snapshot().issues.single().id)
        assertEquals(listOf(p.alarmUri), db.retiredAlarms())
    }

}
