package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.*
import dev.mandel.layer.helm.web.BrowserTabSummary
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ActivityPresentationTest {
    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2027-03-12T16:30:00Z").toEpochMilli()
    private val watch = WatchView("root", "w", "Find arrivals", WatchTrigger.Poll(20), "return false", now + HOUR)

    private fun group(vararg states: MemberState) = GroupSummary(members = states.mapIndexed { i, state ->
        AgentMember("root", "id$i", "root", "agent$i", AgentKind.SWARM, "read", state, 1, null, true)
    })

    private fun segments(watches: List<WatchView> = emptyList(), board: GroupSummary = GroupSummary()) =
        activitySegments(watches, board, now, true, zone)

    @Test fun consentCardsOwnPendingCallsAndOnlyConnectedCallsCanBeHeld() {
        val pending = CallSummary("pending", "root", "123", "123", "Clinic", "Book", emptyList(),
            DriverConfig.Script(), CallState.AWAITING_OWNER, DriverState.IDLE, CallPhase.HUMAN, AudioControl(), 1, null, null, 600)
        assertNull(listOf(pending).dockCall(pending.id))
        val ended = pending.copy(id = "old", state = CallState.ENDED, connectedAt = 2)
        assertNull(listOf(ended).dockCall(null))
        assertNull(listOf(ended.copy(connectedAt = null)).dockCall(ended.id))
        assertEquals(ended, listOf(pending, ended).dockCall(ended.id))
        for (state in listOf(CallState.PREPARING, CallState.DIALING, CallState.RINGING, CallState.ACTIVE, CallState.DRAINING)) {
            val dialing = pending.copy(id = "live", state = state)
            val live = dialing.copy(connectedAt = 2)
            assertEquals(live, listOf(pending, ended, live).dockCall(ended.id))
            val segment = callSegment(live, false, 1)
            assertEquals(Presence.Running, segment.presence)
            assertEquals(segment.description, callSegment(live, false, 2).description)
            if (state == CallState.ACTIVE) assertEquals("Clinic · 00:01", segment.full)
            assertEquals("Clinic · " + when (state) {
                CallState.DIALING -> "Dialing…"
                CallState.RINGING -> "Ringing…"
                CallState.DRAINING -> "Ending…"
                else -> "Connecting…"
            }, callSegment(dialing, false, 1).full)
        }
        fun dock(selected: Boolean, held: ActivityKind?) = activitySegments(emptyList(), group(),
            call = callSegment(ended, selected, 0), held = held)
        assertTrue(dock(true, null).isEmpty())
        assertTrue(dock(true, ActivityKind.Board).isEmpty())
        assertTrue(dock(false, ActivityKind.Call).isEmpty())
        assertEquals("Clinic · Ended", dock(true, ActivityKind.Call).single().full)
    }

    @Test fun browserUsesTheRunOfItsOwnWorker() {
        val tab = BrowserTabSummary("a", "worker", loading = false, usedAt = now)
        fun show(vararg runs: Run) = activitySegments(emptyList(), group(), browserTabs = listOf(tab),
            runs = runs.associateBy { it.chatId })
        val worker = Run("worker", now, "Reading", statusAt = 0)
        assertEquals(Presence.Idle, show().single().presence)
        assertEquals(Presence.Idle, show(worker.copy(chatId = "root")).single().presence)
        assertEquals(Presence.Idle, show(worker.copy(startedAt = now + 1)).single().presence)
        assertEquals(Presence.Running, show(worker).single().presence)
    }

    @Test fun browserLabelsAndHandoffPriority() {
        val tab = BrowserTabSummary("a", "root", "https://example.org/path", "Title", loading = false)
        val second = tab.copy(id = "b", url = "")
        fun segment(vararg tabs: BrowserTabSummary, selected: Boolean = false, idle: Boolean = false) =
            activitySegments(emptyList(), group(), browserTabs = tabs.toList(), browserSelected = selected, idle = idle,
                runs = if (idle) emptyMap() else mapOf("root" to Run("root", 1, "Reading", statusAt = 0)),
                held = if (selected) ActivityKind.Browser else null).single()
        val single = segment(tab)
        assertEquals(ActivityKind.Browser, single.kind)
        assertEquals("Browser · example.org", single.full)
        for (idle in listOf(false, true)) {
            val open = activitySegments(emptyList(), group(), browserTabs = listOf(tab), idle = idle).single()
            assertEquals("Within reach for as long as there's a tab", "Browser · example.org", open.full)
            assertEquals(Presence.Idle, open.presence)
            assertFalse(open.urgent || open.selected)
            assertEquals(Presence.Running, segment(tab, second.copy(loading = true), idle = idle).presence)
        }
        val www = segment(tab.copy(url = "https://www.example.org/"))
        assertEquals("Browser · example.org", www.full)
        assertEquals("Browser · Title", segment(second).full)
        assertEquals("Browser · 2 tabs", segment(tab, second).full)
        for (request in listOf(second.copy(handoffReason = "Sign in"), second.copy(ownerControl = true))) {
            val waiting = segment(tab, request, idle = true)
            assertEquals(Presence.NeedsYou, waiting.presence)
            assertEquals("Browser · Needs you", waiting.full)
            assertEquals(request.handoffReason, waiting.detail)
        }
        assertEquals("Only looking", Presence.Idle, segment(tab.copy(ownerControl = true, onLoan = true), idle = true).presence)
        assertEquals("Asleep", Presence.Idle, segment(tab.copy(asleep = true), idle = true).presence)
        assertEquals("What moves comes first", ActivityKind.Browser, activitySegments(listOf(watch), group(MemberState.Working), now,
            browserTabs = listOf(tab), idle = true).last().kind)
        val ended = segment(selected = true)
        assertTrue(ended.selected)
        assertEquals(Presence.Idle, ended.presence)
        assertEquals("Browser ended", ended.full)
        assertTrue(segments().isEmpty())
    }

    @Test fun planUsesTheFirstOpenStepAndHidesOnCompletion() {
        val plan = Checklist(listOf(Checklist.Step("Find"), Checklist.Step("Book", true)))
        fun show(c: Checklist, idle: Boolean) = activitySegments(emptyList(), group(), checklist = c, idle = idle)
        val segment = show(plan, false).single()
        assertEquals("1/2 · Find", segment.full)
        assertEquals(Presence.Armed, segment.presence)
        assertTrue(show(plan, true).isEmpty())
        assertTrue(show(Checklist(plan.steps.map { it.copy(done = true) }), true).isEmpty())
    }

    /** Everything at once; then the first is taken away again and again, and the next takes its place. */
    @Test fun whatMattersMostComesFirst() {
        fun call(presence: Presence) = ActivitySegment(ActivityKind.Call, "Call", "Call", presence)
        val tab = BrowserTabSummary("a", "root", "https://example.org", "Title", loading = true)
        val all = activitySegments(
            listOf(watch), group(MemberState.Working), now, true, zone,
            checklist = Checklist(listOf(Checklist.Step("Find"))), tasks = listOf(LinuxTask("t-1", "chat", "Build", 0, 9999999)),
            screenLive = true, browserTabs = listOf(tab), call = call(Presence.Running),
            notice = WatchNotice("The page went away.", WatchNotice.Kind.Ended),
        )
        assertEquals(listOf(ActivityKind.Call, ActivityKind.Alert, ActivityKind.Browser, ActivityKind.Screen, ActivityKind.Board,
            ActivityKind.Tasks, ActivityKind.Watch, ActivityKind.Plan), all.map { it.kind })
        assertEquals(Presence.Failed, all[1].presence)

        fun first(call: ActivitySegment? = null, notice: WatchNotice? = null, pending: Int = 0, tabs: List<BrowserTabSummary> = listOf(tab)) =
            activitySegments(listOf(watch.copy(pending = pending)), group(MemberState.Working), now, browserTabs = tabs, call = call, notice = notice).first()
        val failed = WatchNotice("It broke.", WatchNotice.Kind.Interrupted)
        assertEquals("A call to approve comes before a failure", ActivityKind.Call, first(call(Presence.NeedsYou), failed).kind)
        assertEquals("A call that's over doesn't", ActivityKind.Alert, first(call(Presence.Idle), failed).kind)
        assertEquals("A failure comes before what waits", ActivityKind.Alert, first(notice = failed, pending = 1).kind)
        assertEquals("What waits comes before what moves", ActivityKind.Watch, first(pending = 1).kind)
        assertEquals(ActivityKind.Browser, first().kind)
        assertEquals(ActivityKind.Board, first(tabs = emptyList()).kind)
        assertEquals("History comes after a watch", ActivityKind.Watch, segments(listOf(watch), group(MemberState.Stopped)).first().kind)
        val screen = activitySegments(emptyList(), group(MemberState.Working), browserTabs = listOf(tab), screenLive = true, screenNeedsYou = true)
        assertEquals("Screen · Needs you", screen.first().full)
    }

    @Test fun noticesSayWhetherSomethingWentWrong() {
        for (kind in WatchNotice.Kind.entries) {
            val segment = WatchNotice("Why.", kind).segment()
            assertEquals(if (kind == WatchNotice.Kind.Held) Presence.NeedsYou else Presence.Failed, segment.presence)
            assertEquals("Why.", segment.detail)
            assertEquals(kind.label, segment.full)
        }
    }

    @Test fun theWaitRunsOutAsTheNextCheckComes() {
        assertEquals(1f, Wait(0, 100).left(0), 0f)
        assertEquals(.25f, Wait(0, 100).left(75), .001f)
        assertEquals(0f, Wait(0, 100).left(500), 0f)
        assertEquals(1f, Wait(0, 100).left(-50), 0f)
        assertEquals(0f, Wait(5, 5).left(5), 0f)
        val live = watch.copy(liveUntil = now + 60_000, lastChecked = now)
        assertEquals(Wait(now, now + 20_000), live.waitAt(now))
        assertNull(watch.copy(on = WatchTrigger.Timer(now + 300000, null)).waitAt(now))
    }

    private val notifications = watch.copy(on = WatchTrigger.Notification(
        NotificationFilter("com.example", null, null, null, null, emptyList(), true, true)))
    // now is a Friday at 4:30 PM.
    private fun at(time: String) = Instant.parse("2027-03-${time}:00Z").toEpochMilli()

    private fun inEnglish(block: () -> Unit) {
        val prior = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try { block() } finally { Locale.setDefault(prior) }
    }

    @Test fun windowTimesNameTheDayOnlyWhenItDiffers() = inEnglish {
        fun time(text: String, is24Hour: Boolean = false, beside: Long = now) = windowTime(at(text), now, is24Hour, zone, beside)
        assertEquals("6:00 PM", time("12T18:00"))
        assertEquals("18:00", time("12T18:00", is24Hour = true))
        assertEquals("tomorrow 8:00 AM", time("13T08:00"))
        assertEquals("tomorrow 08:00", time("13T08:00", is24Hour = true))
        assertEquals("yesterday 8:00 AM", time("11T08:00"))
        assertEquals("Mon 8:00 AM", time("15T08:00"))
        assertEquals("Mar 19 8:00 AM", time("19T08:00"))
        assertEquals("2:00 PM", time("13T14:00", beside = at("13T08:00")))
        assertEquals("The day is the owner's", "tomorrow 1:00 AM",
            windowTime(at("12T16:00"), at("12T14:00"), false, ZoneId.of("Asia/Tokyo")))
    }

    @Test fun aWatchThatHasYetToStartSaysWhen() = inEnglish {
        val dormant = watch.copy(from = at("13T08:00"), until = at("13T14:00"), liveUntil = now + HOUR, lastChecked = now)
        val segment = dormant.watchSegment(now, zone = zone)
        assertEquals("Starts tomorrow 8:00 AM · until 2:00 PM", segment.full)
        assertEquals("Starts tomorrow 8:00 AM", dormant.copy(until = null).watchSegment(now, zone = zone).full)
        assertEquals(Presence.Armed, segment.presence)
        assertTrue("Scheduled" in segment.description)
        assertNull(segment.wait)
        assertNull(activitySegments(listOf(dormant, dormant.copy(id = "x")), group(), now, zone = zone).single().wait)
        assertFalse(dormant.canCheckAt(now) || dormant.copy(liveUntil = null).canAccelerateAt(now))
        val ready = dormant.copy(pending = 1).watchSegment(now, zone = zone)
        assertEquals("Update ready", ready.full)
        assertEquals(Presence.NeedsYou, ready.presence)
        assertEquals(Presence.Failed, dormant.copy(status = WatchStatus.Failed).watchSegment(now, zone = zone).presence)

        val opens = at("13T08:00")
        val open = dormant.copy(liveUntil = opens + HOUR, lastChecked = opens)
        assertEquals("Find arrivals · every 20s", open.watchSegment(opens, zone = zone).full)
        assertEquals(Wait(opens, opens + 20_000), open.watchSegment(opens, zone = zone).wait)
        assertTrue(open.canCheckAt(opens) && open.copy(liveUntil = null).canAccelerateAt(opens))
    }

    @Test fun theStatusLineLeadsWithWhatIsUrgentThenTheWindow() = inEnglish {
        fun line(watch: WatchView, is24Hour: Boolean = false) = watch.watchStatusLine(now, is24Hour, zone)
        val later = notifications.copy(from = at("12T18:00"), until = at("12T20:00"))
        assertEquals("Starts 6:00 PM · until 8:00 PM", line(later))
        assertEquals("Starts 18:00 · until 20:00", line(later, is24Hour = true))
        assertEquals("Starts 6:00 PM · until tomorrow 2:00 AM", line(later.copy(until = at("13T02:00"))))
        assertEquals("Starts tomorrow 8:00 AM · until 2:00 PM", line(later.copy(from = at("13T08:00"), until = at("13T14:00"))))
        assertEquals("Starts Mon 8:00 AM · Notifications", line(later.copy(from = at("15T08:00"), until = null)))

        assertEquals("Notifications", line(notifications))
        assertEquals("Notifications · until 8:00 PM", line(later.copy(from = at("12T08:00"))))
        assertEquals("Notifications · until tomorrow 2:00 PM", line(notifications.copy(until = at("13T14:00"))))
        assertEquals("About every 15 min · until 8:00 PM", line(watch.copy(until = at("12T20:00"))))
        assertEquals("Every 20s · until 8:00 PM", line(watch.copy(until = at("12T20:00"), liveUntil = now + HOUR)))
        assertEquals("Check back at 6:00 PM", line(watch.copy(on = WatchTrigger.Timer(at("12T18:00"), null))))
        assertEquals("Check back tomorrow 8:00 AM", line(watch.copy(on = WatchTrigger.Timer(at("13T08:00"), null))))

        val ready = notifications.copy(until = at("12T20:00"), pending = 1)
        assertEquals("Update ready · until 8:00 PM", line(ready))
        assertEquals("Its window no longer matters", "Update ready", line(ready.copy(status = WatchStatus.Completed)))
        assertEquals("Failed", line(later.copy(status = WatchStatus.Failed)))
        assertEquals("Expired · Renew", line(watch.copy(status = WatchStatus.Expired, repeat = true)))
        assertEquals("Expired", line(watch.copy(status = WatchStatus.Expired, repeat = true, until = now)))
    }

    @Test fun stoppingAFinishedWatchOnlyCancelsItsUpdate() {
        val ready = watch.copy(pending = 1)
        assertEquals("Stop watching", watch.stopLabel)
        assertEquals("Cancel pending update", ready.stopLabel)
        assertEquals("Stop watching", ready.copy(repeat = true).stopLabel)
        assertEquals("Cancel pending update", ready.copy(repeat = true, status = WatchStatus.Expired).stopLabel)
    }

    @Test fun aChatWithAWatchYetToStartSaysWhen() = inEnglish {
        fun summary(watch: WatchView) = chatPresence(Head("root", "Trip", "", now), null, null, JobList(), listOf(watch),
            now = now, zone = zone)
        val dormant = notifications.copy(from = at("13T08:00"), until = at("13T14:00"))
        assertEquals(ChatPresence(Presence.Armed, "Starts tomorrow 8:00 AM · until 2:00 PM"), summary(dormant))
        assertEquals(ChatPresence(Presence.Armed, "Watching Find arrivals"), summary(dormant.copy(from = now)))
    }

    @Test fun watchFactsKeepTheWindow() {
        val bounded = notifications.copy(from = now - HOUR, until = now, repeat = true, status = WatchStatus.Expired)
        val fact = bounded.watchFact().view
        assertEquals(now - HOUR, fact.from)
        assertEquals(now, fact.until)
        assertFalse("One with an end isn't renewed", bounded.renewable || fact.renewable)
        assertTrue(bounded.copy(until = null).watchFact().view.renewable)
    }

    @Test fun boardCountsIncludeWaitingAndPreserveHistory() {
        val mixed = group(MemberState.Working, MemberState.Waiting, MemberState.Working, MemberState.Killed)
        val active = segments(board = mixed).single()
        assertEquals("2 working · 1 waiting", active.full)
        assertEquals(Presence.Running, active.presence)
        val waiting = group(MemberState.Waiting, MemberState.Stopped)
        assertTrue(segments(board = waiting).isEmpty())
        val queued = activitySegments(emptyList(), waiting, queued = setOf("id1")).single()
        assertEquals(Presence.Running, queued.presence)
        assertEquals("1 queued · 1 waiting", queued.full)
        val history = activitySegments(emptyList(), group(MemberState.Killed, MemberState.Stopped),
            boardSelected = true, held = ActivityKind.Board).single()
        assertEquals(Presence.Idle, history.presence)
        assertEquals("2 agents · Board", history.full)
        assertTrue(history.description.contains("1 killed"))
    }

    @Test fun finishedDirectAgentsKeepTheirCountEvenWithAnIdleThreadAndMessageHistory() {
        for (state in listOf(MemberState.Killed, MemberState.Stopped)) {
            val direct = group(state).members.single().copy(kind = AgentKind.DIRECT)
            val group = GroupSummary(members = listOf(direct), lastSeq = 2)
            assertTrue(activitySegments(emptyList(), group, idle = true, boardSelected = true).isEmpty())
            val segment = activitySegments(emptyList(), group, idle = true, boardSelected = true, held = ActivityKind.Board).single()
            assertEquals(ActivityKind.Board, segment.kind)
            assertEquals(Presence.Idle, segment.presence)
            assertEquals("1 agent", segment.full)
        }
    }

    @Test fun boardSelectionIsIndependentOfActivityAndLeavesWatchUntouched() {
        val ready = watch.copy(pending = 1)
        for (state in MemberState.entries) {
            val board = group(state)
            val normal = segments(listOf(ready), board)
            val selected = activitySegments(listOf(ready), board, now, true, zone, boardSelected = true)
            assertFalse(normal.any { it.selected })
            assertEquals(normal.first(), selected.first())
            assertEquals(Presence.NeedsYou, selected.first().presence)
            if (state == MemberState.Working) {
                assertEquals(normal.last().copy(selected = true), selected.last())
                assertEquals(Presence.Running, selected.last().presence)
            } else assertEquals(listOf(normal.first()), selected)
        }
        val empty = activitySegments(listOf(watch), group(), now, true, zone, boardSelected = true, held = ActivityKind.Board)
        assertEquals(ActivityKind.Board, empty.last().kind)
        assertTrue(empty.last().selected)
    }

    @Test fun onePillForTasksAndPreviews() {
        val task = LinuxTask("t-1", "chat", "Build", 0, 9999999)
        fun label(vararg ports: Int) = activitySegments(emptyList(), group(), 720000,
            previewPorts = ports.toList(), tasks = listOf(task)).single().full
        assertEquals("Build · 12m", label())
        assertEquals("2 tasks", label(8137))
        val finished = listOf(task.copy(state = "done"))
        assertTrue(activitySegments(emptyList(), group(), tasks = finished, tasksSelected = true).isEmpty())
        val preview = activitySegments(emptyList(), group(), tasks = finished, previewPorts = listOf(8137)).single()
        assertEquals(Presence.Armed, preview.presence)
        assertEquals("Live", preview.spoken)
        val running = activitySegments(emptyList(), group(), tasks = listOf(task), previewPorts = listOf(8137)).single()
        assertEquals(Presence.Running, running.presence)
        assertEquals("Running", running.spoken)
        val done = activitySegments(emptyList(), group(), tasks = finished, tasksSelected = true, held = ActivityKind.Tasks).single()
        assertTrue(done.selected)
        assertEquals("Build · done", done.full)
    }

    @Test fun selectedContextRemainsAvailableAfterTheRuntimeEnds() {
        val live = activitySegments(emptyList(), group(), previewPorts = listOf(8137), screenLive = true)
        assertEquals(listOf("Screen live", "Live :8137"), live.map { it.full })
        assertTrue(live.none { it.selected })
        assertTrue(activitySegments(emptyList(), group(), screenSelected = true).isEmpty())
        val ended = activitySegments(emptyList(), group(), screenSelected = true, held = ActivityKind.Screen).single()
        assertEquals("Last screen", ended.full)
        assertEquals(Presence.Idle, ended.presence)
        assertTrue(ended.selected)
        val expired = activitySegments(emptyList(), group(), tasksSelected = true, held = ActivityKind.Tasks).single()
        assertEquals(ActivityKind.Tasks, expired.kind)
        assertTrue(expired.selected)
    }

    @Test fun anOpenWatchOrPlanIsSelectedInTheDockAndStaysOnceItIsOver() {
        fun show(watches: List<WatchView> = emptyList(), plan: Checklist? = null, held: ActivityKind? = null, watching: Boolean = false, planning: Boolean = false) =
            activitySegments(watches, group(), now, true, zone, checklist = plan, held = held, watchesSelected = watching, planSelected = planning)
        for (watches in listOf(listOf(watch), listOf(watch, watch.copy(id = "other")))) {
            assertFalse(show(watches).single().selected)
            assertTrue(show(watches, watching = true).single().selected)
        }
        val plan = Checklist(listOf(Checklist.Step("Find")))
        assertFalse(show(plan = plan).single().selected)
        assertTrue(show(plan = plan, planning = true).single().selected)
        assertTrue(show(watching = true, planning = true).isEmpty())
        assertEquals("Watch ended", show(held = ActivityKind.Watch, watching = true).single().full)
        val done = Checklist(listOf(Checklist.Step("Find", true)))
        assertEquals("Plan · Done", show(plan = done, held = ActivityKind.Plan, planning = true).single().full)
        assertEquals("Plan cleared", show(held = ActivityKind.Plan, planning = true).single().full)
    }

    @Test fun watchModesAndActions() {
        assertTrue(watch.canCheck && watch.canAccelerateAt(now))
        assertFalse(watch.copy(checking = true).canCheck)
        val coast = watch.watchSegment()
        assertEquals("Find arrivals · ~15m", coast.full)
        assertEquals(Presence.Armed, coast.presence)
        val live = watch.copy(liveUntil = now + 60_000)
        assertFalse(live.canAccelerateAt(now))
        assertEquals("Find arrivals · every 20s", live.watchSegment().full)
        assertTrue("Live" in live.watchSegment().description)
        assertEquals("2 watches", segments(listOf(watch, live)).single().full)
        assertEquals(Presence.NeedsYou, watch.copy(pending = 1).watchSegment().presence)
        assertTrue(watch.copy(repeat = true, status = WatchStatus.Expired).renewable)
        val screen = watch.copy(on = WatchTrigger.Screen(), display = 7)
        assertTrue(screen.canPreview)
        assertFalse(screen.copy(expired = true).canPreview)
        val timer = watch.copy(on = WatchTrigger.Timer(now + 300000, null))
        assertFalse(timer.canCheck)
        assertEquals("Check back at 16:35", segments(listOf(timer)).single().full)
    }

    @Test fun browserWatchCountsDownToItsDeadline() {
        val browser = watch.copy(on = WatchTrigger.Cdp("t1", tabLabel = "example.org"), expiresAt = now + 300_000)
        assertEquals("Watching example.org · 5 min left", segments(listOf(browser)).single().full)
        assertEquals("Watching example.org · 2 min left", segments(listOf(browser.copy(expiresAt = now + 61_000))).single().full)
        for (left in listOf(59_999L, 0L, -5_000L))
            assertEquals("<1 min left", browser.copy(expiresAt = now + left).timeLeft(now))
        assertEquals("Watching tab · 5 min left", segments(listOf(browser.copy(on = WatchTrigger.Cdp("t1")))).single().full)
        assertFalse("There's nothing to look at in between", browser.canCheck || browser.canAccelerateAt(now) || browser.canPreview)
    }

    @Test fun theToggleNamesTheMostUrgentOfWhatItHides() {
        val tab = BrowserTabSummary("a", "root", "https://example.org", loading = true)
        fun hidden(tab: BrowserTabSummary, notice: WatchNotice? = null) = activitySegments(listOf(watch), group(MemberState.Working), now, true, zone,
            browserTabs = listOf(tab), call = ActivitySegment(ActivityKind.Call, "Call", "Call", Presence.Running), notice = notice).drop(1)
        assertEquals("3 more", trayDescription(hidden(tab)))
        assertEquals("3 more, Browser needs you", trayDescription(hidden(tab.copy(handoffReason = "Sign in"))))
        val stopped = hidden(tab.copy(handoffReason = "Sign in"), WatchNotice("It failed.", WatchNotice.Kind.Ended))
        assertEquals("4 more, Watch stopped", trayDescription(stopped))
        assertEquals("What's urgent comes first", listOf(true, true, false, false), stopped.map { it.urgent })
    }

    private val call = CallSummary("c", "root", "123", "123", "Cedar Dental", "Book", emptyList(), DriverConfig.Script(),
        CallState.ENDED, DriverState.CLOSED, CallPhase.HUMAN, AudioControl(), now, now + 4 * 60_000, "Done", 600, now + 5_000, "dial")

    @Test fun callsLeaveAReceiptOnceTheyWereAnsweredAndAreOver() {
        fun receipts(vararg calls: CallSummary) = threadReceipts(calls.toList(), GroupSummary(), emptySet())
        assertEquals(mapOf("dial" to listOf(ThreadReceipt("Call · Cedar Dental · 3m", "c"))), receipts(call))
        assertTrue(receipts(call.copy(state = CallState.ACTIVE, endedAt = null), call.copy(connectedAt = null), call.copy(originEntryId = null)).isEmpty())
        assertEquals("Too short to tell", "Call · Cedar Dental", receipts(call.copy(endedAt = now + 10)).getValue("dial").single().text)
        val again = call.copy(id = "again", startedAt = now + HOUR, endedAt = now + HOUR + 30_000)
        assertEquals("In the order they were made", listOf("c", "again"), receipts(again, call).getValue("dial").map { it.callId })
    }

    @Test fun eachSpawningStepHasOneReceiptThatNeverGoes() {
        fun of(vararg members: Pair<MemberState, String?>, queued: Set<String> = emptySet()) = threadReceipts(emptyList(),
            GroupSummary(members = members.mapIndexed { i, (state, origin) ->
                AgentMember("root", "id$i", "root", "a$i", AgentKind.SWARM, "read", state, 1, null, true, origin)
            }), queued).mapValues { (_, lines) -> lines.single().text }
        val working = MemberState.Working
        val waiting = MemberState.Waiting
        assertEquals(mapOf("x" to "2 agents", "y" to "1 agent"), of(working to "x", waiting to "x", working to "y", working to null))
        assertEquals("Another step's agents don't count", mapOf("x" to "2 agents · 1 waiting", "y" to "1 agent"),
            of(MemberState.Stopped to "x", waiting to "x", working to "y"))
        assertEquals(mapOf("x" to "2 agents"), of(waiting to "x", waiting to "x", queued = setOf("id0")))
        assertEquals(mapOf("x" to "2 agents"), of(MemberState.Killed to "x", MemberState.Killed to "x"))
    }

    @Test fun aStepCanLeaveBothKindsOfReceipt() {
        val member = AgentMember("root", "id", "root", "a", AgentKind.SWARM, "read", MemberState.Stopped, 1, null, true, "dial")
        assertEquals(listOf(null, "c"), threadReceipts(listOf(call), GroupSummary(members = listOf(member)), emptySet()).getValue("dial").map { it.callId })
    }

    @Test fun filesKeepsOngoingAndAnsweredCallsNewestFirst() {
        val live = call.copy(id = "live", state = CallState.ACTIVE, startedAt = now + HOUR, endedAt = null, connectedAt = null)
        val calls = listOf(call, live, call.copy(id = "denied", connectedAt = null), call.copy(id = "asked", state = CallState.AWAITING_OWNER, connectedAt = null))
        assertEquals(listOf("live", "c"), calls.kept().map { it.id })
    }

    @Test fun tabsInUseAreNotClosedFromFiles() {
        val tab = BrowserTabSummary("a", "worker", loading = false, usedAt = now)
        val run = Run("worker", now, "Reading", statusAt = 0)
        assertTrue(listOf(tab).closable(emptyMap()))
        assertTrue("Left from an earlier run", listOf(tab).closable(mapOf("worker" to run.copy(startedAt = now + 1))))
        assertFalse(listOf(tab, tab.copy(id = "b", chatId = "root")).closable(mapOf("worker" to run)))
        assertFalse(listOf(tab.copy(handoffReason = "Sign in")).closable(emptyMap()))
        assertFalse(listOf(tab.copy(ownerControl = true)).closable(emptyMap()))
        assertFalse(emptyList<BrowserTabSummary>().closable(emptyMap()))
    }
}
