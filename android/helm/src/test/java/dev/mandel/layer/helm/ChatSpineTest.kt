package dev.mandel.layer.helm

import dev.mandel.layer.helm.Entry.Kind
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ChatSpineTest {
    private val zone = ZoneId.of("UTC")
    private val noon = Instant.parse("2026-12-28T12:00:00Z").toEpochMilli()
    private fun entry(kind: Kind, day: Int = 0) = Entry(parent = null, kind = kind, at = noon + day * 86_400_000L)
    private fun index(vararg entries: Entry) = ChatSpine(entries.toList(), false, zone)
    private fun tool(state: ToolRun.State) = entry(Kind.TOOL).copy(tool = ToolRun("id", "js", "{}", state = state))

    private fun history(count: Int, error: Int = -1) = ChatSpine(buildList {
        repeat(count) { i ->
            add(entry(Kind.OWNER))
            add(entry(if (i == error) Kind.PROBLEM else Kind.SAY))
        }
    }, false, zone)

    @Test fun emptyAndPreambleHaveNoSyntheticTurns() {
        val empty = index(entry(Kind.THINKING), entry(Kind.COMPACTION))
        assertTrue(empty.turns.isEmpty())
        assertTrue(empty.labels(400f).isEmpty())
        assertTrue(empty.buckets(400f).isEmpty())
        val one = index(entry(Kind.MESSAGE), entry(Kind.OWNER))
        assertEquals(1, one.turns.single().start)
        assertEquals(0, one.turnAt(0))
        assertEquals(0f, one.buckets(0f).single().y, 0f)
    }

    @Test fun groupsOwnerBurstsAndMapsTrailingListItems() {
        val map = index(entry(Kind.OWNER), entry(Kind.OWNER), entry(Kind.MESSAGE), entry(Kind.SAY),
            entry(Kind.OWNER), entry(Kind.THINKING), entry(Kind.OWNER))
        assertEquals(listOf(0, 4, 6), map.turns.map { it.start })
        assertEquals(listOf(0, 0, 0, 0, 1, 1, 2, 2), (0..7).map(map::turnAt))
    }

    @Test fun workersNavigateMessages() {
        val path = listOf(entry(Kind.OWNER), entry(Kind.MESSAGE), entry(Kind.MESSAGE), entry(Kind.SAY), entry(Kind.MESSAGE))
        assertEquals(listOf(1, 2, 4), ChatSpine(path, true, zone).turns.map { it.start })
    }

    @Test fun compactionsAdvanceEraAtNextStopAndFailuresCountOnce() {
        val map = index(entry(Kind.OWNER), tool(ToolRun.State.FAILED), tool(ToolRun.State.STOPPED),
            entry(Kind.TOOL), entry(Kind.PROBLEM), entry(Kind.COMPACTION), entry(Kind.COMPACTION),
            entry(Kind.OWNER), entry(Kind.SAY), entry(Kind.OWNER), entry(Kind.COMPACTION))
        assertEquals(4, map.eras)
        assertEquals(listOf(1, 3, 3), map.turns.map { it.era })
        assertEquals(listOf(0, 1), map.magnets)
        assertEquals(3, map.turns.first().tools)
        assertEquals(2, map.turns.first().errors)
        assertEquals(0, map.turns.last().errors)
        assertEquals(0, map.turnAt(6))
    }

    @Test fun readoutUsesRoutineModelOnlyForTriggersAndHonorsClock() {
        val owner = entry(Kind.OWNER).copy(model = "ordinary model")
        val map = index(owner, entry(Kind.SAY), entry(Kind.COMPACTION), owner,
            owner.copy(model = "Inbox", routineRunId = "trigger"), tool(ToolRun.State.FAILED))
        assertNull(map.masthead(0, false, noon).routine)
        assertEquals(SpineReadout("2 / 2", "Today · 12:00", "Era 2 of 2", "1 tool", "1 error", "Inbox"),
            map.masthead(1, true, noon))
        assertEquals("Yesterday · " + formatClockTime(noon, zone, false), map.masthead(1, false, noon + 86_400_000L).time)
    }

    @Test fun denseBucketsKeepAllKindsAndPeakToolCount() {
        val path = buildList {
            repeat(40) { i ->
                if (i == 3) add(entry(Kind.COMPACTION))
                add(entry(Kind.OWNER).copy(routineRunId = if (i == 2) "id" else null))
                if (i == 1) add(entry(Kind.PROBLEM))
                repeat(if (i == 4) 8 else 1) { add(entry(Kind.TOOL)) }
            }
        }
        val map = ChatSpine(path, false, zone)
        val bins = map.buckets(9f)
        assertEquals(4, bins.size)
        assertTrue(bins.first().run { routine && error && era && tools == 8 })
        assertEquals(9f, bins.last().y, 0f)
        assertEquals(40, map.buckets(120f).size)
    }

    @Test fun eraDisplacesNearbyDayButKeepsTwentyDpGap() {
        val map = index(entry(Kind.OWNER), entry(Kind.COMPACTION), entry(Kind.OWNER, 1),
            entry(Kind.SAY), entry(Kind.OWNER, 2), entry(Kind.SAY), entry(Kind.OWNER, 3))
        val labels = map.labels(30f)
        assertEquals(listOf(10f, 30f), labels.map { it.y })
        assertEquals("Era 2", labels.first().text)
        assertFalse(labels.last().era)
    }

    @Test fun railAndGearLanesMirrorAcrossTheViewport() {
        for (inset in listOf(6f, 54f, 118f)) {
            assertEquals(inset, spineX(360f, inset, leftEdge = true), 0f)
            assertEquals(360f - inset, spineX(360f, inset, leftEdge = false), 0f)
        }
    }

    @Test fun inwardPullShiftsIdenticallyFromEitherEdge() {
        for (leftEdge in listOf(true, false)) {
            val down = if (leftEdge) 24f else 40f
            fun pull(dx: Float) = spinePull(down, down + if (leftEdge) dx else -dx, 2f, leftEdge)
            assertEquals(-10f, pull(-20f), 0f)
            assertEquals(SpineGear.FULL, SpineGear.FULL.shift(pull(108f)))
            assertEquals(SpineGear.X4, SpineGear.FULL.shift(pull(110f)))
            assertEquals(SpineGear.FINE, SpineGear.X4.shift(pull(238f)))
        }
    }

    @Test fun hysteresisAndDirectShifts() {
        val full = SpineGear.FULL
        val mid = SpineGear.X4
        val fine = SpineGear.FINE
        assertEquals(full, full.shift(54f))
        assertEquals(mid, full.shift(55f))
        assertEquals(mid, mid.shift(42f))
        assertEquals(full, mid.shift(41f))
        assertEquals(mid, mid.shift(118f))
        assertEquals(fine, mid.shift(119f))
        assertEquals(fine, fine.shift(106f))
        assertEquals(mid, fine.shift(105f))
        assertEquals(full, fine.shift(0f))
        assertEquals(fine, full.shift(160f))
        for (step in listOf(.25f, 2f, 50f)) {
            assertTrue(mid.travel(step) >= step * 4)
            assertTrue(fine.travel(step) >= mid.travel(step))
        }
    }

    @Test fun grabIsRelativeAndShiftsResetAnchorsWithoutJumping() {
        val drag = SpineDrag(history(401), 200, 400f, 17f)
        drag.move(17f, 0f, 0f)
        assertEquals(200, drag.turn)
        drag.move(37f, 0f, 0f)
        assertEquals(220, drag.turn)
        drag.move(55f, 60f, 0f)
        assertEquals(220, drag.turn)
        drag.move(61f, 60f, 0f)
        assertEquals(221, drag.turn)
        drag.move(90f, 130f, 0f)
        assertEquals(221, drag.turn)
        drag.move(72f, 130f, 0f)
        assertEquals(220, drag.turn)
        drag.move(5f, 0f, 0f)
        assertEquals(220, drag.turn)
        drag.move(-500f, 0f, 0f)
        assertEquals(0, drag.turn)
        drag.move(500f, 0f, 0f)
        assertEquals(400, drag.turn)
    }

    @Test fun fullReturnsToNotchWhileFineCanSelectAdjacentTurn() {
        val drag = SpineDrag(history(401), 100, 400f, 200f)
        drag.move(225f, 0f, 100f)
        drag.move(201f, 0f, 100f)
        assertEquals(100, drag.turn)
        drag.move(201f, 130f, 0f)
        drag.move(183f, 130f, 0f)
        assertEquals(99, drag.turn)
    }

    @Test fun magnetsCatchSlowMotionBreakAtTenAndIgnoreFastSweeps() {
        val drag = SpineDrag(history(401, 150), 100, 400f, 50f)
        drag.move(93f, 0f, 100f)
        assertFalse(drag.locked)
        drag.move(94f, 0f, 100f)
        assertTrue(drag.locked)
        assertEquals(150, drag.turn)
        drag.move(103f, 0f, 100f)
        assertEquals(150, drag.turn)
        drag.move(104f, 0f, 100f)
        assertFalse(drag.locked)
        assertEquals(154, drag.turn)
        drag.move(105f, 0f, 100f)
        assertFalse(drag.locked)
        assertEquals(155, drag.turn)
        drag.move(110f, 0f, 100f)
        drag.move(97f, 0f, 801f)
        assertFalse(drag.locked)
        assertEquals(147, drag.turn)
        drag.move(97f, 60f, 0f)
        drag.move(103f, 60f, 0f)
        assertEquals(148, drag.turn)
    }

    @Test fun compactionsAreMagneticAndShiftsReleaseTheLock() {
        val map = index(entry(Kind.OWNER), entry(Kind.SAY), entry(Kind.OWNER), entry(Kind.COMPACTION),
            entry(Kind.OWNER), entry(Kind.SAY), entry(Kind.OWNER))
        val drag = SpineDrag(map, 0, 60f, 10f)
        drag.move(44f, 0f, 100f)
        assertTrue(drag.locked)
        assertEquals(2, drag.turn)
        drag.move(45f, 55f, 100f)
        assertFalse(drag.locked)
        assertEquals(2, drag.turn)
    }

    @Test fun edgeAdvancePersistsThroughNextPointerEvent() {
        val drag = SpineDrag(history(401), 398, 400f, 380f)
        assertEquals(0, drag.edge(380f, 400f))
        drag.move(380f, 60f, 0f)
        assertEquals(1, drag.edge(380f, 400f))
        assertEquals(-1, drag.edge(39f, 400f))
        assertEquals(0, drag.edge(40f, 400f))
        repeat(4) { drag.advance(1, 380f) }
        drag.move(380f, 60f, 0f)
        assertEquals(400, drag.turn)
        drag.move(374f, 60f, 0f)
        assertEquals(399, drag.turn)
    }
}
