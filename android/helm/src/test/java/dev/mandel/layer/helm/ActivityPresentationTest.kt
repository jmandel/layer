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
        val tab = BrowserTabSummary("a", "root", "https://example.org/path", "Title")
        val second = tab.copy(id = "b", url = "")
        fun segment(vararg tabs: BrowserTabSummary, selected: Boolean = false) =
            activitySegments(emptyList(), group(), browserTabs = tabs.toList(), browserSelected = selected).single()
        val single = segment(tab)
        assertEquals(ActivityKind.Browser, single.kind)
        assertEquals("Browser · example.org", single.full)
        assertEquals("Browser", single.compact)
        assertFalse(single.ready)
        assertEquals("Browser · Title", segment(second).full)
        val multiple = segment(tab, second)
        assertEquals("2 tabs · Browser", multiple.full)
        assertEquals("2 tabs", multiple.compact)
        for (request in listOf(second.copy(handoffReason = "Sign in"), second.copy(ownerControl = true))) {
            val ready = segment(tab, request)
            assertTrue(ready.ready)
            assertEquals("Browser · Needs you", ready.full)
            assertEquals("Browser", ready.compact)
        }
        val ended = segment(selected = true)
        assertTrue(ended.selected)
        assertFalse(ended.ready)
        assertEquals("Browser ended", ended.full)
        assertEquals("Browser", ended.compact)
        assertTrue(segments().isEmpty())
    }

    @Test fun planUsesTheFirstOpenStepAndHidesOnCompletion() {
        val plan = Checklist(listOf(Checklist.Step("Find"), Checklist.Step("Book", true)))
        fun show(c: Checklist, idle: Boolean) = activitySegments(emptyList(), group(), checklist = c, idle = idle)
        val segment = show(plan, false).single()
        assertEquals("1/2 · Find", segment.full)
        assertEquals("1/2", segment.label { it.length <= 3 })
        assertNull(segment.label { false })
        assertFalse(segment.historical)
        assertTrue(show(plan, true).single().historical)
        assertTrue(show(Checklist(plan.steps.map { it.copy(done = true) }), true).isEmpty())
    }

    @Test fun allSevenCombinationsFallBackToTheWidestFittingLabelOrIcon() {
        val plan = Checklist(listOf(Checklist.Step("Find a free slot")))
        val tested = listOf(ActivityKind.Plan, ActivityKind.Watch, ActivityKind.Board)
        for (mask in 1..7) {
            val expected = tested.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            val items = activitySegments(
                if (ActivityKind.Watch in expected) listOf(watch) else emptyList(),
                if (ActivityKind.Board in expected) group(MemberState.Working) else group(),
                checklist = plan.takeIf { ActivityKind.Plan in expected })
            assertEquals(expected, items.map { it.kind })
            for (width in listOf(220, 360)) {
                // 16dp gutters, 8dp button padding, 16dp icon, optional 16dp breathing room and 6dp gap.
                val available = (width - 32) / items.size - 8 - 16 - 16 - 6
                for (item in items) {
                    val room = if (item.kind == ActivityKind.Board) available + 16 else available
                    val label = item.label { it.length * 7 <= room }
                    val expectedLabel = when {
                        width == 360 && items.size == 1 -> item.full
                        item.kind == ActivityKind.Board -> if (width == 220 && items.size == 3) "1" else "1 working"
                        width == 220 && items.size == 3 -> null
                        item.kind == ActivityKind.Plan -> "0/1"
                        else -> "○ ~15m"
                    }
                    assertEquals("$width dp, $expected", expectedLabel, label)
                    assertNull(item.label { false })
                }
            }
        }
    }

    @Test fun destinationsStayInOrderAcrossAllCombinations() {
        for (watches in listOf(emptyList(), listOf(watch), listOf(watch, watch.copy(id = "b")))) {
            for (board in listOf(group(), group(MemberState.Working), group(MemberState.Stopped))) {
                assertEquals(listOfNotNull(ActivityKind.Watch.takeIf { watches.isNotEmpty() },
                    ActivityKind.Board.takeIf { board.members.isNotEmpty() }), segments(watches, board).map { it.kind })
            }
        }
    }

    @Test fun boardCountsIncludeWaitingAndPreserveHistory() {
        val mixed = group(MemberState.Working, MemberState.Waiting, MemberState.Working, MemberState.Killed)
        val active = segments(board = mixed).single()
        assertEquals("2 working · 1 waiting", active.full)
        assertEquals("3 active", active.compact)
        assertFalse(active.historical)
        assertEquals("1 waiting", segments(board = group(MemberState.Waiting, MemberState.Stopped)).single().compact)
        val history = segments(board = group(MemberState.Killed, MemberState.Stopped)).single()
        assertTrue(history.historical)
        assertEquals("2 agents · Board", history.full)
        assertEquals("2 agents", history.compact)
        assertTrue(history.description.contains("1 killed"))
    }

    @Test fun finishedDirectAgentsKeepTheirCountEvenWithAnIdleThreadAndMessageHistory() {
        for (state in listOf(MemberState.Killed, MemberState.Stopped)) {
            val direct = group(state).members.single().copy(kind = AgentKind.DIRECT)
            val group = GroupSummary(members = listOf(direct), lastSeq = 2)
            val segment = activitySegments(emptyList(), group, idle = true).single()
            assertEquals(ActivityKind.Board, segment.kind)
            assertTrue(segment.historical)
            assertEquals("1 agent", segment.full)
            assertEquals("1 agent", segment.compact)
            assertEquals("1", segment.label { it.length == 1 })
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
            assertTrue(selected.first().ready)
            assertEquals(normal.last().copy(selected = true), selected.last())
            assertEquals(!state.active, selected.last().historical)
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
        assertEquals("○ Find arrivals · ~15m", coast.full)
        assertEquals("○ ~15m", coast.label { it.length < 10 })
        assertNull(coast.label { false })
        val live = watch.copy(liveUntil = now + 60_000)
        assertFalse(live.canAccelerate)
        assertEquals("● Find arrivals · every 20s", live.watchSegment().full)
        assertTrue("Live" in live.watchSegment().description)
        assertEquals("2 watches", segments(listOf(watch, live)).single().full)
        assertTrue(watch.copy(pending = 1).watchSegment().ready)
        assertTrue(watch.copy(repeat = true, status = WatchStatus.Expired).renewable)
        val screen = watch.copy(on = WatchTrigger.Screen, display = 7)
        assertTrue(screen.canPreview)
        assertFalse(screen.copy(expired = true).canPreview)
        val timer = watch.copy(on = WatchTrigger.Timer(now + 300000, null))
        assertFalse(timer.canCheck)
        assertEquals("Check back at 16:35", segments(listOf(timer)).single().full)
    }
}
