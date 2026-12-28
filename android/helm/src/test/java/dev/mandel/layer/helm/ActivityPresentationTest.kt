package dev.mandel.layer.helm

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
        assertEquals("Board · 2 agents", history.full)
        assertEquals("Board", history.compact)
        assertTrue(history.description.contains("1 killed"))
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
        assertEquals(segments(listOf(watch)), activitySegments(listOf(watch), group(), now, true, zone, boardSelected = true))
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
