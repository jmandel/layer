package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class DeckTest {
    private val head = Head("a", "Travel", "", 0)
    private val jobs = JobList(loaded = true)
    private val base = DeckInput(listOf(head), jobs)
    private val run = RunFact("a", 100, "Reading")
    private val watch = WatchView("a", "w", "Flights", WatchTrigger.Poll(30), "", 9000)
    private val port = ExposedPort("p", "a", 8138, 9000, "Demo", "secret", 5000, "boot")
    private val plan = Plan("job", "a", spec("""{"inSeconds":90}"""), 1, JobState.Active, 3000)
    private val trigger = Occurrence("t", "job", 1, "slot", 0, 1, TriggerState.NeedsOwner, "a", 1, "Flights")

    @Test fun taskIsAResourceAndPreventsQuietWithoutReasoning() {
        val task = LinuxTask("t-1", "a", "Build", 0, 100)
        val tasks = listOf(task, task.copy(id = "t-2", state = "done"))
        val state = chatLiveStates(listOf(head), emptyList(), emptyList(), emptyList(), emptyList(), tasks = tasks).getValue("a")
        assertTrue(ChatFilter.Resources.matches(head, state))
        assertFalse(state.running)
        assertEquals(1, state.tasks)
        val result = deck(base.copy(tasks = tasks))
        assertFalse(result.quiet)
        assertEquals(listOf(task), result.units.single().tasks)
        assertTrue(deck(base.copy(tasks = tasks.drop(1))).quiet)
    }

    @Test fun loadingAndFirstRunAreDistinctFromQuiet() {
        for (input in listOf(DeckInput(), base.copy(inventory = null), base.copy(jobs = JobList()))) {
            val result = deck(input)
            assertFalse(result.ready)
            assertFalse(result.quiet)
            assertEquals("", result.title)
            assertNull(nextBoundaryMs(result, 0))
        }
        assertTrue(deck(base.copy(inventory = emptyList())).firstRun)
        assertEquals("Overview", deck(base).title)
        assertEquals(currentHour(0) + HOUR, nextBoundaryMs(deck(base), 0))
    }

    @Test fun routineClaimIsVisibleBeforeChatAdmissionAndAppearsOnlyOnce() {
        val active = Record("claim", plan.id, 10, Outcome(ResultKind.Running, ""))
        val input = base.copy(jobs = jobs.copy(plans = listOf(plan), history = listOf(active)))
        assertEquals(plan.id, deck(input).running.single().routineId)
        assertEquals(10L, deck(input).running.single().startedAt)
        val chat = run.copy(routineId = plan.id, claimId = active.id)
        val unit = deck(input.copy(runs = listOf(chat))).running.single()
        assertEquals(head.id, unit.id)
        assertEquals(plan.id, unit.routineId)
        assertEquals(active.id, unit.claimId)
    }

    @Test fun tiersUseEffectiveWidth() {
        assertEquals(DeckWidthTier.Narrow, DeckWidthTier.at(239.9f))
        assertEquals(DeckWidthTier.Medium, DeckWidthTier.at(240f))
        assertEquals(DeckWidthTier.Medium, DeckWidthTier.at(399.9f))
        assertEquals(DeckWidthTier.Wide, DeckWidthTier.at(400f))
    }

    @Test fun childrenFoldIntoRootsAndCapacityIsLocal() {
        val workers = listOf("b", "a").flatMap { root ->
            (1..5).map { WorkerFact(root, "$root$it", "worker$it", MemberState.Working, queued = it == 5) }
        }
        val children = workers.filterNot { it.queued }.map { RunFact(it.chatId, 200, "Searching", it.rootId) }
        val input = base.copy(runs = children + RunFact("b", 100, "Planning") + run, workers = workers)
        val result = deck(input)
        assertEquals("2 running", result.title)
        assertEquals(listOf("a", "b"), result.units.map { it.id })
        for (unit in result.units) {
            assertEquals(AgentPolicy.MAX_RUNNING, unit.slots)
            assertEquals(1, unit.queued)
            assertEquals(5, unit.runs.size)
        }
        val after = deck(input.copy(runs = children + run))
        assertEquals(2, after.running.size)
        assertNull(after.units.last().coordinator)
        assertEquals(4, after.units.last().slots)
        assertTrue(deck(input.copy(runs = emptyList())).units.all { it.running })
    }

    @Test fun resourceOnlyThreadsHaveNoStopAllAndIgnoreChurn() {
        fun project(p: ExposedPort, w: WatchView) = deck(base.copy(
            previews = listOf(p.previewFact()), watches = listOf(w.watchFact())))
        val live = watch.copy(chatId = "b", liveUntil = 123)
        val result = project(port, live)
        assertEquals(listOf("a", "b"), result.units.map { it.id })
        assertTrue(result.running.isEmpty())
        assertTrue(result.quiet)
        assertFalse(result.toString().contains("secret"))
        assertEquals(result, project(port.copy(activeConnections = 8, token = "rotated"),
            live.copy(lastChecked = 42, checking = true, checks = 17, liveUntil = 456)))
        assertNotEquals(result, project(port, live.copy(liveUntil = null)))
        assertNotEquals(result, project(port, live.copy(pending = 1)))
        assertEquals(5000L, nextBoundaryMs(result, 100))
        assertEquals(currentHour(5000) + HOUR, nextBoundaryMs(result, 5000))
    }

    @Test fun needsAreOrderedAndDeduplicatedByChat() {
        val input = base.copy(
            inventory = listOf(head.copy(hasPendingQuestion = true, summary = "Question · Which airport?")),
            jobs = jobs.copy(triggers = listOf(trigger), pending = listOf(Proposal("token", "add", plan))),
            watches = listOf(watch.copy(pending = 1).watchFact()),
            runs = listOf(run.copy(ownership = ScreenOwnership.OnPhone("token", 2, "app"))))
        assertEquals("Return control or retry", deck(input).needs.single().detail)
        assertEquals("Which airport?", deck(input.copy(runs = emptyList())).needs.single().title)
        val noQuestion = input.copy(runs = emptyList(), inventory = listOf(head))
        assertEquals(ActiveDest.Result("job", "t"), deck(noQuestion).needs.single().dest)
        assertEquals(NeedTarget.Routines, deck(noQuestion.copy(jobs = input.jobs.copy(triggers = emptyList()))).needs.single().target)
        val expired = watch.copy(status = WatchStatus.Expired, repeat = true)
        val pending = base.copy(watches = listOf(expired.copy(pending = 1).watchFact()),
            jobs = jobs.copy(triggers = listOf(trigger.copy(state = TriggerState.Failed))))
        assertTrue(deck(pending).needs.single().detail.contains("Update ready"))
        val result = deck(base.copy(watches = listOf(expired.watchFact())))
        assertTrue(result.units.isEmpty())
        assertTrue(result.needs.single().detail.contains("expired"))
        assertEquals(ActiveDest.Watch("a", "w"), result.needs.single().dest)
        assertEquals("Review watch", result.needs.single().action)
    }

    @Test fun aStuckRoutineAndItsFailedRunAreOneNeed() {
        val stuck = plan.copy(state = JobState.Paused, failures = 3)
        val failed = trigger.copy(state = TriggerState.Failed, chat = null)
        val need = deck(base.copy(jobs = jobs.copy(plans = listOf(stuck), triggers = listOf(failed)))).needs.single()
        assertEquals("job/job", need.key)
        assertNull(need.dest)
        assertEquals(NeedTarget.Job, need.target)
    }

    @Test fun everyHandoffIsOnTheDeckWhetherOrNotARoutineCausedIt() {
        val handoff = run.copy(ownership = ScreenOwnership.OnPhone("token", 2, "app"))
        assertEquals("chat/a", deck(base.copy(runs = listOf(handoff))).needs.single().key)
        assertEquals("chat/a", deck(base.copy(runs = listOf(handoff.copy(routineId = "job")))).needs.single().key)
    }

    @Test fun blockedAlarmsAndNotificationOnlyNeverInventTimes() {
        val notification = JobSpec.parse(JSONObject("""{"name":"Ship","trigger":{"notification":{"packageName":"com.example.shop"}},"ask":{"prompt":"Check"}}"""), source = "a")
        val list = jobs.copy(plans = listOf(plan, plan.copy(id = "listen", spec = notification, next = 7777)))
        val blocked = deck(base.copy(jobs = list, alarmAccess = false))
        assertEquals("job", blocked.needs.single().id)
        assertEquals(1, blocked.listening)
        assertTrue(blocked.wakes.isEmpty())
        val armed = deck(base.copy(jobs = list))
        assertEquals(3000L, armed.wakes.single().at)
        assertEquals(1, armed.listening)
        assertEquals(3000L, nextBoundaryMs(armed, 2999))
        assertTrue(nextBoundaryMs(armed, 3000)!! > 3000)
    }

    @Test fun phasedPlansUseOnlyArmedTimeout() {
        val phase = plan.copy(spec = phasedSpec(), activePhase = "waiting", timeoutAt = 7000, armState = ArmState.Armed)
        fun project(p: Plan) = deck(base.copy(jobs = jobs.copy(plans = listOf(p))))
        assertEquals(7000L, project(phase).wakes.single().at)
        assertEquals(1, project(phase).listening)
        assertTrue(project(phase.copy(timeoutAt = null)).wakes.isEmpty())
        assertTrue(project(phase.copy(armState = ArmState.AwaitingOwner)).wakes.isEmpty())
        assertTrue(project(phase.copy(state = JobState.Paused)).wakes.isEmpty())
    }

    @Test fun quietUsesRetainedActivityAndBusyCompactsForEitherKindOfWork() {
        val plans = List(6) { plan.copy(id = "job$it", next = 3000L + it) }
        val activity = ActivitySnapshot(turns24h = 3, hasHistory = true)
        val input = base.copy(inventory = emptyList(), activity = activity)
        assertTrue(deck(input).quiet)
        val loaded = input.copy(jobs = jobs.copy(plans = plans))
        val quiet = deck(loaded)
        assertEquals(3, quiet.activity.turns24h)
        assertEquals(6, quiet.active)
        assertEquals(4, quiet.lanes.size)
        assertTrue(deck(loaded.copy(runs = listOf(run))).busy)
        assertTrue(deck(loaded.copy(health = Health(needsModel = true))).busy)
        assertFalse(deck(input.copy(activity = ActivitySnapshot(), routines =
            RoutineActivitySnapshot(counts7d = RoutineCounts(missed = 1)))).firstRun)
    }

    @Test fun horizonClipsBothEdgesAndPreservesFailures() {
        val half = 43_200_000L
        val history = listOf(PastRun(0, true), PastRun(half / 2, false), PastRun(half, false), PastRun(-1, false))
        val result = deck(base.copy(routines = RoutineActivitySnapshot(mapOf("job" to history)),
            jobs = jobs.copy(plans = listOf(plan.copy(next = half * 2), plan.copy(id = "later", next = half * 2 + 1)))))
        assertEquals(listOf(HorizonTick(0f, true), HorizonTick(.25f, false),
            HorizonTick(.5f, false), HorizonTick(1f, false)), horizon(result, half))
        assertEquals(half + 1, nextBoundaryMs(result, half))
    }

    @Test fun boundariesRespectMinutesHoursAndWakes() {
        val start = LocalDate.of(2026, 3, 8).atStartOfDay(ZoneId.systemDefault())
        val now = start.toInstant().toEpochMilli()
        val result = deck(base.copy(runs = listOf(run.copy(startedAt = now - 61_000)),
            previews = listOf(port.previewFact())))
        assertEquals(now + 59_000, nextBoundaryMs(result, now))
        val tomorrow = start.plusDays(1).toInstant().toEpochMilli()
        val future = deck(base.copy(jobs = jobs.copy(plans = listOf(plan.copy(next = tomorrow + 86_400_000)))))
        assertEquals(now + HOUR, nextBoundaryMs(future, now))
        val wake = now + 12 * HOUR + 1000
        val soon = future.copy(wakes = listOf(Deck.Wake("job", "Wake", wake)))
        assertEquals(now + 1000, nextBoundaryMs(soon, now))
        assertEquals(wake, nextBoundaryMs(soon, wake - 1))
    }

    @Test fun chatLiveStatesAndFiltersTrackRunningResourcesAndQuestions() {
        val heads = listOf(
            Head("a", "Swarm chat", "", 1000),
            Head("b", "Server chat", "", 900),
            Head("c", "Question chat", "Question · Which airport?", 800, hasPendingQuestion = true),
            Head("d", "Quiet chat", "All done", 700),
            Head("e", "Archived", "Question · Old", 600, hasPendingQuestion = true, archivedAt = 650),
        )
        val states = chatLiveStates(
            heads = heads,
            runs = emptyList(),
            workers = listOf(
                WorkerFact("a", "a1", "fox", MemberState.Working),
                WorkerFact("a", "a2", "ivy", MemberState.Working),
            ),
            previews = listOf(PreviewFact("p1", "b", 8138, "Shamrock", 99999)),
            watches = listOf(watch.copy(chatId = "b").watchFact()),
            jobs = jobs,
        )
        assertEquals(ChatLiveState(running = true, workingAgents = 2, allocatedAgents = 2), states["a"])
        assertEquals(ChatLiveState(previewPorts = listOf(8138), watches = 1), states["b"])
        assertEquals(ChatLiveState(hasQuestion = true), states["c"])
        assertNull(states["d"])
        assertNull("an archived question no longer waits", states["e"])
        assertEquals(mapOf(ChatFilter.Resources to 2, ChatFilter.Archived to 1), chatFilterCounts(heads, states))
    }

    @Test fun deckAndHomeAgreeOnWhatNeedsTheOwnerAndWhatFailed() {
        val issue = jobs.copy(issues = listOf(Attention("i", "a", "Timed out")))
        val expired = watch.copy(status = WatchStatus.Expired, repeat = true)
        fun triggered(state: TriggerState) = base.copy(jobs = jobs.copy(triggers = listOf(trigger.copy(state = state))))
        val cases = listOf(
            base.copy(jobs = issue) to Presence.Failed,
            triggered(TriggerState.Failed) to Presence.Failed,
            triggered(TriggerState.NeedsOwner) to Presence.NeedsYou,
            triggered(TriggerState.Unresolved) to Presence.NeedsYou,
            base.copy(watches = listOf(expired.watchFact())) to Presence.NeedsYou,
            base.copy(watches = listOf(expired.watchFact()), jobs = issue) to Presence.NeedsYou,
            base.copy(inventory = listOf(head.copy(hasPendingQuestion = true, summary = "Question · Which?")), jobs = issue) to Presence.NeedsYou,
            base.copy(jobs = jobs.copy(pending = listOf(Proposal("token", "add", plan)))) to Presence.NeedsYou,
            base.copy(runs = listOf(run.copy(ownership = ScreenOwnership.OnPhone("token", 2, "app")))) to Presence.NeedsYou,
            base.copy(runs = listOf(run.copy(ownership = ScreenOwnership.OpeningOnPhone("token", "app")))) to null,
            base.copy(inventory = listOf(head.copy(hasPendingQuestion = true, summary = "Question · Old", archivedAt = 5))) to null,
        )
        for ((input, expected) in cases) {
            val need = deck(input).needs.singleOrNull()
            assertEquals(input.toString(), expected, need?.presence)
            val live = with(input) { chatLiveStates(inventory!!, runs, workers, previews, watches, jobs) }["a"]
            val home = when {
                live?.needsYou == true -> Presence.NeedsYou
                live?.failed == true -> Presence.Failed
                else -> null
            }
            assertEquals(input.toString(), expected, home)
        }
        assertEquals("Timed out", deck(base.copy(jobs = issue)).needs.single().detail)
        val broken = plan.copy(state = JobState.Paused, failures = 3)
        assertEquals(Presence.Failed, deck(base.copy(jobs = jobs.copy(plans = listOf(broken)))).needs.single().presence)
        assertEquals(Presence.NeedsYou, deck(base.copy(health = Health(needsModel = true))).needs.single().presence)
    }
}
