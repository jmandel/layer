package dev.mandel.layer.helm

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ActivityPresentationTest {
    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2027-03-12T16:30:00Z").toEpochMilli()
    private val watch = LiveWatchView("root", "token", "Find arrivals", "Reader", null, Shape.PHONE,
        600_000, WatchState.Armed, on = LiveTriggers(everySeconds = 20), code = "return false")
    private val timer = Plan("timer", "root", waitSpec("root").copy(until = now + 3600000),
        1, JobState.Active, now + 300000)
    private val event = timer.copy(id = "event", next = 0, spec = timer.spec.copy(kind = JobKind.NOTIFICATION_WAIT))

    private fun group(vararg states: MemberState) = GroupSummary(members = states.mapIndexed { i, state ->
        AgentMember("root", "id$i", "root", "agent$i", AgentKind.SWARM, "read", state, 1, null, true)
    })

    private fun segments(
        live: LiveWatchView? = null, board: GroupSummary = GroupSummary(), waits: List<Plan> = emptyList(),
    ) = activitySegments(live, board, waits, now, true, zone)

    @Test fun destinationsStayInOrderAcrossAllCombinations() {
        for (live in listOf(null, watch, watch.copy(state = WatchState.Ready))) {
            for (board in listOf(group(), group(MemberState.Working), group(MemberState.Stopped))) {
                for (waits in listOf(emptyList(), listOf(event), listOf(timer, event))) {
                    val expected = listOfNotNull(
                        ActivityKind.Watch.takeIf { live != null },
                        ActivityKind.Board.takeIf { board.members.isNotEmpty() },
                        ActivityKind.Waits.takeIf { waits.isNotEmpty() },
                    )
                    assertEquals(expected, segments(live, board, waits).map { it.kind })
                }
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
        assertEquals("Board · 2 agents", history.full)
        assertEquals("Board", history.compact)
        assertTrue(history.description.contains("1 killed"))
    }

    @Test fun watchStatePriorityAndActions() {
        val starting = watch.copy(state = WatchState.Installing)
        assertEquals("Starting…", starting.watchSegment().full)
        assertFalse(starting.canCheck)
        assertTrue(watch.canCheck)
        assertEquals("Watching every 20s", watch.watchSegment().full)
        assertEquals(watch.deadline, watch.watchSegment().deadline)
        assertFalse(watch.copy(display = 1).canPreview)
        val screen = watch.copy(on = LiveTriggers(screen = true))
        assertEquals("Watching Reader", screen.watchSegment().full)
        assertFalse(screen.canPreview)
        val checking = screen.copy(display = 1, checking = true)
        assertTrue(checking.canPreview)
        assertFalse(checking.canCheck)
        assertEquals("Checking…", checking.watchSegment().full)
        assertNull(checking.watchSegment().deadline)
        val ready = checking.copy(state = WatchState.Ready)
        assertTrue(ready.canPreview)
        for (view in listOf(ready, ready.copy(expired = true))) {
            assertTrue(view.watchSegment().ready)
            assertEquals("Update ready", view.watchSegment().full)
            assertEquals("Ready", view.watchSegment().compact)
            assertNull(view.watchSegment().deadline)
            assertFalse(view.canCheck)
            assertEquals(!view.expired, view.canPreview)
        }
        val filter = NotificationFilter("org.reader", null, null, "News", null, emptyList(), true, true)
        val notifications = watch.copy(on = LiveTriggers(notification = filter)).watchSegment()
        assertEquals("Watching notifications", notifications.full)
        assertTrue(notifications.description.contains("org.reader"))
    }

    @Test fun countdownRoundsUpAndStopsAtZero() {
        assertEquals("10:00", countdownText(remainingSeconds(600000, 0)))
        assertEquals("9:38", countdownText(remainingSeconds(600000, 22999)))
        assertEquals("1:00", countdownText(remainingSeconds(600000, 540000)))
        assertEquals("0:01", countdownText(remainingSeconds(600000, 599999)))
        assertEquals("0:00", countdownText(remainingSeconds(600000, 600001)))
    }

    @Test fun waitsAreScopedAndExpireAtTheDeadline() {
        for (state in JobState.entries) {
            val plan = timer.copy(state = state)
            val visible = state in listOf(JobState.Active, JobState.Ready, JobState.Admitting)
            assertEquals(visible, plan.visibleWait("root", plan.deadline - 1))
            assertFalse(plan.visibleWait("root", plan.deadline))
            if (visible && state != JobState.Active) assertEquals("Waiting for chat", waitLabel(plan, now))
        }
        assertFalse(timer.visibleWait("child", now))
        assertFalse(timer.copy(spec = timer.spec.copy(waitHop = 0)).visibleWait("root", now))
        assertFalse(event.visibleWait("root", event.deadline))
    }

    @Test fun waitTimesRespectClockPreferenceAndUseEarliestKnownCheck() {
        val locale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("Waiting until 4:35 PM", waitLabel(timer, now, false, zone))
            assertEquals("Waiting until 16:35", waitLabel(timer, now, true, zone))
            assertEquals("Waiting for notification", waitLabel(event, now, true, zone))
            val http = timer.copy(spec = timer.spec.copy(kind = JobKind.WATCH, everySeconds = 60))
            assertEquals("Check every 60 sec", waitLabel(http, now, true, zone))
            assertEquals("2 waits", segments(waits = listOf(event, event.copy(id = "other"))).single().full)
            val later = timer.copy(id = "later", next = timer.next + 60000)
            assertEquals("3 waits · Next 16:35", segments(waits = listOf(later, event, timer)).single().full)
        } finally {
            Locale.setDefault(locale)
        }
    }

    @Test fun compressionPreservesEssentialInformationUntilOnlyIconsFit() {
        val board = group(MemberState.Working, MemberState.Waiting)
        val items = segments(watch, board, listOf(event, timer))
        assertEquals(listOf("", "2 active", "2 waits"), items.map { it.label(3) { true } })
        assertEquals(listOf("", "2", "2"), items.map { it.label(3) { text -> text.length <= 1 } })
        for (item in items) {
            assertEquals(item.full, item.label(1) { true })
            assertEquals(item.full, item.label(2) { true })
            assertEquals(item.compact, item.label(2) { text -> text != item.full })
            assertNull(item.label(3) { false })
            assertTrue(item.description.isNotBlank())
        }
    }
}
