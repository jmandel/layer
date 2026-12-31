package dev.mandel.layer.pods.model

import org.junit.Assert.assertEquals
import org.junit.Test

class QueueOrderTest {
    private val abcd = listOf("a", "b", "c", "d")
    private fun reorder(cur: List<String>, vararg ids: String) = QueueOrder.reorder(cur, ids.toList()) { it }
    private fun restore(cur: List<String>, vararg removed: Pair<Int, String>) =
        QueueOrder.restoreAt(cur, removed.map { (i, v) -> IndexedValue(i, v) }) { it }

    @Test fun moveShiftsTheRowsBetween() {
        assertEquals(listOf("b", "c", "a", "d"), QueueOrder.move(abcd, 0, 2))
        assertEquals(listOf("d", "a", "b", "c"), QueueOrder.move(abcd, 3, 0))
        assertEquals(abcd, QueueOrder.move(abcd, 1, 1))
        assertEquals(abcd, QueueOrder.move(abcd, 0, 4))
        assertEquals(abcd, QueueOrder.move(abcd, -1, 0))
    }

    @Test fun reorderKeepsItemsTheDragDidNotKnowAbout() {
        assertEquals(listOf("d", "c", "b", "a"), reorder(abcd, "d", "c", "b", "a"))
        // "d" was queued during the drag; "x" was removed during it; "a" is repeated.
        assertEquals(listOf("c", "a", "b", "d"), reorder(abcd, "c", "x", "a", "b", "a"))
        assertEquals(emptyList<String>(), reorder(emptyList(), "a"))
    }

    @Test fun undoPutsSeveralItemsBackWhereTheyWere() {
        assertEquals(abcd, restore(listOf("b"), 3 to "d", 0 to "a", 2 to "c"))
        assertEquals(abcd, restore(emptyList(), 0 to "a", 1 to "b", 2 to "c", 3 to "d"))
    }

    @Test fun undoAfterTheQueueChangedNeverDuplicatesOrOverruns() {
        assertEquals(listOf("b", "a"), restore(listOf("b", "a"), 0 to "a"))
        assertEquals(listOf("x", "d"), restore(listOf("x"), 3 to "d"))
    }

    @Test fun dragTakesASlotOncePastTheNeighboursMidpoint() {
        val h = listOf(100, 100, 100, 100)
        assertEquals(1, QueueOrder.dragTarget(h, 1, 0f))
        assertEquals(1, QueueOrder.dragTarget(h, 1, 50f))
        assertEquals(2, QueueOrder.dragTarget(h, 1, 51f))
        assertEquals(3, QueueOrder.dragTarget(h, 1, 5_000f))
        assertEquals(1, QueueOrder.dragTarget(h, 1, -50f))
        assertEquals(0, QueueOrder.dragTarget(h, 1, -51f))
        assertEquals(0, QueueOrder.dragTarget(h, 3, -251f))
        assertEquals(-1, QueueOrder.dragTarget(h, -1, 80f))
    }

    @Test fun slotOffsetIsTheHeightOfTheRowsPassed() {
        val h = listOf(10, 20, 40, 80)
        assertEquals(60, QueueOrder.slotOffset(h, 0, 2))
        assertEquals(-60, QueueOrder.slotOffset(h, 3, 1))
        assertEquals(0, QueueOrder.slotOffset(h, 2, 2))
    }
}
