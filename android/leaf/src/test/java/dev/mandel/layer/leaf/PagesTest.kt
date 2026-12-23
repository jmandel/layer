package dev.mandel.layer.leaf

import dev.mandel.layer.leaf.core.*
import org.junit.Assert.*
import org.junit.Test

class PagesTest {
    @Test fun edgeZonesMirrorWithReadingOrder() {
        val taps = listOf(.1f,.3f,.5f,.7f,.9f)
        assertEquals(listOf(-1,0,0,0,1),taps.map { pageTurn(it,false) })
        assertEquals(listOf(1,0,0,0,-1),taps.map { pageTurn(it,true) })
    }

    @Test fun everyPhysicalPageRoundTrips() {
        for (n in listOf(1, 2, 19, 20, 1000)) for (paired in listOf(false, true)) {
            val s = Spreads(n, paired)
            assertEquals((0 until n).toList(), (0 until s.count).flatMap(s::indices))
            for (i in 0 until n) assertTrue(i in s.indices(s.group(i)))
            assertNull(s.turn(n - 1, 1))
            assertNull(s.turn(0, -1))
        }
    }

    @Test fun backwardsSelectionAndInvalidNativeOffsets() {
        val text = "Nell took the key."
        val span = selectWords(0, text, 6, 1)!!
        assertEquals("Nell took", span.quote)
        assertFalse(span.matches("Other"))
        assertNull(selectWords(0, text, -1, 3))
    }
}
