package dev.mandel.layer.helm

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

    @Test fun browserLabelsAndHandoffPriority() {
        val tab = BrowserTabSummary("a", "root", "https://example.org/path", "Title", loading = false)
        val second = tab.copy(id = "b", url = "")
        fun segment(vararg tabs: BrowserTabSummary, selected: Boolean = false, idle: Boolean = false) =
            activitySegments(emptyList(), group(), browserTabs = tabs.toList(), browserSelected = selected, idle = idle).single()
        val single = segment(tab)
        assertEquals(ActivityKind.Browser, single.kind)
        assertEquals("Browser · example.org", single.full)
        for (idle in listOf(false, true)) {
            assertEquals("A page left open isn't work", Presence.Idle, segment(tab, idle = idle).presence)
            assertEquals(Presence.Running, segment(tab, second.copy(loading = true), idle = idle).presence)
        }
        val www = segment(tab.copy(url = "https://www.example.org/"))
        assertEquals("Browser · example.org", www.full)
        assertEquals("example.org", www.compact)
        assertEquals("Browser · Title", segment(second).full)
        assertEquals("Browser · 2 tabs", segment(tab, second).full)
        for (request in listOf(second.copy(handoffReason = "Sign in"), second.copy(ownerControl = true))) {
            val waiting = segment(tab, request, idle = true)
            assertEquals(Presence.NeedsYou, waiting.presence)
            assertEquals("Browser · Needs you", waiting.full)
            assertEquals(request.handoffReason, waiting.detail)
        }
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
        assertEquals(Presence.Idle, show(plan, true).single().presence)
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
        assertEquals(Wait(now, now + 20_000), live.wait)
        assertNull(watch.copy(on = WatchTrigger.Timer(now + 300000, null)).wait)
    }

    @Test fun boardCountsIncludeWaitingAndPreserveHistory() {
        val mixed = group(MemberState.Working, MemberState.Waiting, MemberState.Working, MemberState.Killed)
        val active = segments(board = mixed).single()
        assertEquals("2 working · 1 waiting", active.full)
        assertEquals(Presence.Running, active.presence)
        assertEquals("1 waiting", segments(board = group(MemberState.Waiting, MemberState.Stopped)).single().full)
        val history = segments(board = group(MemberState.Killed, MemberState.Stopped)).single()
        assertEquals(Presence.Idle, history.presence)
        assertEquals("2 agents · Board", history.full)
        assertTrue(history.description.contains("1 killed"))
    }

    @Test fun finishedDirectAgentsKeepTheirCountEvenWithAnIdleThreadAndMessageHistory() {
        for (state in listOf(MemberState.Killed, MemberState.Stopped)) {
            val direct = group(state).members.single().copy(kind = AgentKind.DIRECT)
            val group = GroupSummary(members = listOf(direct), lastSeq = 2)
            val segment = activitySegments(emptyList(), group, idle = true).single()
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
            assertEquals(normal.last().copy(selected = true), selected.last())
            assertEquals(if (state.active) Presence.Running else Presence.Idle, selected.last().presence)
        }
        val empty = activitySegments(listOf(watch), group(), now, true, zone, boardSelected = true)
        assertEquals(ActivityKind.Board, empty.last().kind)
        assertTrue(empty.last().selected)
    }

    @Test fun onePillForTasksAndPreviews() {
        val task = LinuxTask("t-1", "chat", "Build", 0, 9999999)
        fun label(vararg ports: Int) = activitySegments(emptyList(), group(), 720000,
            previewPorts = ports.toList(), tasks = listOf(task)).single().full
        assertEquals("Build · 12m", label())
        assertEquals("2 tasks", label(8137))
        val done = activitySegments(emptyList(), group(), tasks = listOf(task.copy(state = "done")), tasksSelected = true).single()
        assertTrue(done.selected)
        assertEquals("Build · done", done.full)
    }

    @Test fun selectedContextRemainsAvailableAfterTheRuntimeEnds() {
        val live = activitySegments(emptyList(), group(), previewPorts = listOf(8137), screenLive = true)
        assertEquals(listOf("Screen live", "Live :8137"), live.map { it.full })
        assertTrue(live.none { it.selected })
        val ended = activitySegments(emptyList(), group(), screenSelected = true).single()
        assertEquals("Screen ended", ended.full)
        assertTrue(ended.selected)
        val expired = activitySegments(emptyList(), group(), tasksSelected = true).single()
        assertEquals(ActivityKind.Tasks, expired.kind)
        assertTrue(expired.selected)
    }

    @Test fun watchModesAndActions() {
        assertTrue(watch.canCheck && watch.canAccelerate)
        assertFalse(watch.copy(checking = true).canCheck)
        val coast = watch.watchSegment()
        assertEquals("Find arrivals · ~15m", coast.full)
        assertEquals(Presence.Armed, coast.presence)
        val live = watch.copy(liveUntil = now + 60_000)
        assertFalse(live.canAccelerate)
        assertEquals("Find arrivals · every 20s", live.watchSegment().full)
        assertTrue("Live" in live.watchSegment().description)
        assertEquals("2 watches", segments(listOf(watch, live)).single().full)
        assertEquals(Presence.NeedsYou, watch.copy(pending = 1).watchSegment().presence)
        assertTrue(watch.copy(repeat = true, status = WatchStatus.Expired).renewable)
        val screen = watch.copy(on = WatchTrigger.Screen, display = 7)
        assertTrue(screen.canPreview)
        assertFalse(screen.copy(expired = true).canPreview)
        val timer = watch.copy(on = WatchTrigger.Timer(now + 300000, null))
        assertFalse(timer.canCheck)
        assertEquals("Check back at 16:35", segments(listOf(timer)).single().full)
    }

    @Test fun activityPillsTrimTheWidestBeforeOverflowing() {
        fun fit(available: Float, vararg widths: Float) = fitActivityPills(available, widths.toList(), 6f, 48f, 96f)
        assertEquals(emptyList<Float>(), fit(360f))
        assertEquals("One takes what there is", listOf(100f), fit(100f, 140f))
        assertEquals("Nothing is trimmed when all fit", listOf(200f, 110f), fit(380f, 200f, 110f))
        assertEquals("Only the widest gives way", listOf(118f, 100f, 98f), fit(328f, 130f, 100f, 98f))
        assertEquals("The widest share evenly", listOf(115f, 115f, 86f), fit(328f, 140f, 120f, 86f))
        assertEquals("All stay down to the floor", listOf(96f, 96f, 96f), fit(300f, 140f, 120f, 110f))
        assertEquals("Then the last goes", listOf(122f, 117f), fit(299f, 140f, 117f, 110f))
        assertEquals("A pill under the floor keeps its width", listOf(96f, 96f, 60f), fit(264f, 140f, 120f, 60f))
        assertEquals("At least one stays", listOf(126f), fit(180f, 140f, 110f, 110f))
    }
}
