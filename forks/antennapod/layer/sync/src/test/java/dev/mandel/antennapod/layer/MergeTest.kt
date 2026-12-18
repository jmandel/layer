package dev.mandel.antennapod.layer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MergeTest {
    private val defaults: Fields = mapOf("pos" to 0L, "played" to false, "playedAt" to 0L)

    @Test fun localChangeGoesToLayer() {
        val o = Merge.fields(mapOf("pos" to 5000L), base = mapOf("pos" to 1000L), remote = mapOf("pos" to 1000L), defaults, first = false)
        assertEquals(mapOf("pos" to 5000L), o.toLayer)
        assertEquals(emptyMap<String, Any>(), o.toLocal)
        assertEquals(mapOf("pos" to 5000L), o.result)
    }

    @Test fun remoteChangeComesToApp() {
        val o = Merge.fields(mapOf("pos" to 1000L), base = mapOf("pos" to 1000L), remote = mapOf("pos" to 9000L, "played" to true), defaults, first = false)
        assertEquals(emptyMap<String, Any>(), o.toLayer)
        assertEquals(mapOf("pos" to 9000L, "played" to true), o.toLocal)
    }

    @Test fun appliedRemoteChangeDoesNotEcho() {
        val o1 = Merge.fields(mapOf("pos" to 1000L), base = mapOf("pos" to 1000L), remote = mapOf("pos" to 9000L), defaults, first = false)
        // The app applied it; the next pass sees local == base == remote.
        val o2 = Merge.fields(mapOf("pos" to 9000L), base = o1.result, remote = mapOf("pos" to 9000L), defaults, first = false)
        assertTrue(o2.toLayer.isEmpty() && o2.toLocal.isEmpty())
    }

    @Test fun fieldsMergeIndependently() {
        // App marked played, layer has a newer position from the other phone.
        val o = Merge.fields(mapOf("pos" to 1000L, "played" to true), base = mapOf("pos" to 1000L), remote = mapOf("pos" to 7000L), defaults, first = false)
        assertEquals(mapOf("played" to true), o.toLayer)
        assertEquals(mapOf("pos" to 7000L), o.toLocal)
    }

    @Test fun untouchedEpisodeWritesNothing() {
        val o = Merge.fields(mapOf("pos" to 0L, "played" to false), base = null, remote = null, defaults, first = true)
        assertTrue(o.toLayer.isEmpty() && o.result.isEmpty())
    }

    @Test fun firstSyncPrefersLayerWhereItHasAValue() {
        val o = Merge.fields(mapOf("pos" to 1000L, "played" to true), base = null, remote = mapOf("pos" to 5000L), defaults, first = true)
        assertEquals(mapOf("pos" to 5000L), o.toLocal)
        assertEquals(mapOf("played" to true), o.toLayer)
    }

    @Test fun missingRemoteRecordKeepsAppValues() {
        // A reset layer must not wipe positions.
        val o = Merge.fields(mapOf("pos" to 1000L), base = mapOf("pos" to 1000L), remote = null, defaults, first = false)
        assertEquals(mapOf("pos" to 1000L), o.toLayer)
        assertTrue(o.toLocal.isEmpty())
    }

    @Test fun keepLocalWinsWhilePlaying() {
        val o = Merge.fields(mapOf("pos" to 1000L), base = mapOf("pos" to 1000L), remote = mapOf("pos" to 9000L), defaults, first = false, keepLocal = setOf("pos"))
        assertTrue(o.toLocal.isEmpty())
        assertEquals(mapOf("pos" to 1000L), o.toLayer)
    }

    @Test fun presence() {
        assertTrue(Merge.present(local = true, base = false, remote = false, first = false)) // subscribed here
        assertFalse(Merge.present(local = false, base = true, remote = true, first = false)) // unsubscribed here
        assertTrue(Merge.present(local = false, base = false, remote = true, first = false)) // subscribed elsewhere
        assertFalse(Merge.present(local = true, base = true, remote = false, first = false)) // unsubscribed elsewhere
        assertTrue(Merge.present(local = false, base = false, remote = true, first = true))
        assertTrue(Merge.present(local = true, base = false, remote = false, first = true))
    }

    @Test fun sortKeysAlwaysFitBetween() {
        val rnd = Random(7)
        val keys = mutableListOf(SortKeys.between(null, null))
        repeat(3000) {
            val i = rnd.nextInt(keys.size + 1)
            val lo = keys.getOrNull(i - 1)
            val hi = keys.getOrNull(i)
            val k = SortKeys.between(lo, hi)
            if (lo != null) assertTrue("$lo < $k", lo < k)
            if (hi != null) assertTrue("$k < $hi", k < hi)
            assertFalse(k.endsWith("0"))
            keys.add(i, k)
        }
        assertEquals(keys, keys.sorted())
    }

    @Test fun spreadIsShortAndOrdered() {
        val ks = SortKeys.spread(null, null, 500)
        assertEquals(ks, ks.sorted())
        assertEquals(500, ks.toSet().size)
        assertTrue(ks.maxOf { it.length } <= 3)
    }

    @Test fun moveRewritesOneKey() {
        val base = mapOf("a" to "1", "b" to "2", "c" to "3", "d" to "4")
        val k = ListOrder.keys(listOf("a", "c", "d", "b"), base.keys, base, base, first = false)
        assertEquals(listOf("a", "c", "d", "b"), ListOrder.order(k))
        assertEquals(1, k.count { (id, key) -> base[id] != key })
    }

    @Test fun remoteOrderStandsWhenAppDidNotReorder() {
        val base = mapOf("a" to "1", "b" to "2", "c" to "3")
        val remote = mapOf("a" to "4", "b" to "2", "c" to "3") // a moved to the end elsewhere
        val k = ListOrder.keys(listOf("a", "b", "c"), base.keys, remote, base, first = false)
        assertEquals(listOf("b", "c", "a"), ListOrder.order(k))
        assertEquals(remote, k)
    }

    @Test fun newLocalItemsFollowTheirPredecessor() {
        val base = mapOf("a" to "1", "b" to "2")
        val remote = mapOf("a" to "1", "b" to "2", "r" to "3") // r added elsewhere
        val k = ListOrder.keys(listOf("a", "x", "y", "b"), setOf("a", "b", "r", "x", "y"), remote, base, first = false)
        assertEquals(listOf("a", "x", "y", "b", "r"), ListOrder.order(k))
    }

    @Test fun firstSyncKeepsLayerOrderAndPlacesLocalItemsAfterTheirPredecessor() {
        val remote = mapOf("a" to "1", "b" to "2")
        val k = ListOrder.keys(listOf("b", "a", "z"), setOf("a", "b", "z"), remote, emptyMap(), first = true)
        assertEquals(listOf("a", "z", "b"), ListOrder.order(k))
        assertEquals("1", k["a"])
        assertEquals("2", k["b"])
    }

    @Test fun longestIncreasing() {
        val xs = listOf("5", "1", "2", "9", "3", "0")
        val idx = ListOrder.longestIncreasing(xs)
        assertEquals(3, idx.size)
        assertEquals(idx.map { xs[it] }, idx.map { xs[it] }.sorted())
        assertEquals(idx, idx.sorted())
    }

    @Test
    fun bothChangedNewerPlayWins() {
        // This phone paused at 3:43 earlier; another phone played on to 5:00 later.
        val local = mapOf("pos" to 223_000L, "playedAt" to 100L)
        val base = mapOf("pos" to 222_000L, "playedAt" to 50L)
        val remote = mapOf("pos" to 300_000L, "playedAt" to 200L)
        val o = Merge.fields(local, base, remote, defaults, first = false, remoteNewer = true)
        assertEquals(300_000L, o.toLocal["pos"])
        assertTrue(o.toLayer.isEmpty())
        // And when this phone's play is the newer one, it stays.
        val o2 = Merge.fields(local, base, remote, defaults, first = false, remoteNewer = false)
        assertEquals(223_000L, o2.toLayer["pos"])
    }

    private val min = 60_000L

    @Test fun durationWithinToleranceAppliesPosition() {
        val o = Merge.episode(mapOf("pos" to 1000L), 80 * min, mapOf("pos" to 1000L),
            mapOf("pos" to 9000L, "dur" to 80 * min + 30_000L), defaults, first = false)
        assertEquals(mapOf("pos" to 9000L), o.toLocal)
        assertTrue(o.toLayer.isEmpty())
        assertFalse(o.held)
        assertFalse("dur" in o.result)
    }

    @Test fun durationMismatchKeepsLocalAndDoesNotWrite() {
        val o = Merge.episode(mapOf("pos" to 1000L), 80 * min, mapOf("pos" to 1000L),
            mapOf("pos" to 9000L, "dur" to 84 * min), defaults, first = false)
        assertTrue(o.toLocal.isEmpty())
        assertTrue(o.toLayer.isEmpty())
        assertTrue(o.held)
        // the next pass is stable: nothing to apply, nothing to write
        val o2 = Merge.episode(mapOf("pos" to 1000L), 80 * min, o.result,
            mapOf("pos" to 9000L, "dur" to 84 * min), defaults, first = false)
        assertTrue(o2.toLocal.isEmpty() && o2.toLayer.isEmpty())
    }

    @Test fun durationMismatchOnFirstSyncDoesNotWrite() {
        val o = Merge.episode(mapOf("pos" to 1000L), 80 * min, null,
            mapOf("pos" to 9000L, "dur" to 84 * min), defaults, first = true)
        assertTrue(o.toLocal.isEmpty())
        assertTrue(o.toLayer.isEmpty())
    }

    @Test fun durationMismatchStillTakesPlayedMarks() {
        val o = Merge.episode(mapOf("pos" to 1000L), 80 * min, mapOf("pos" to 1000L),
            mapOf("pos" to 9000L, "played" to true, "dur" to 84 * min), defaults, first = false)
        assertEquals(mapOf("played" to true), o.toLocal)
    }

    @Test fun localListeningIsWrittenWithItsDuration() {
        val o = Merge.episode(mapOf("pos" to 5000L), 80 * min, mapOf("pos" to 1000L),
            mapOf("pos" to 1000L, "dur" to 84 * min), defaults, first = false)
        assertEquals(mapOf("pos" to 5000L, "dur" to 80 * min), o.toLayer)
        // also when the remote position is from a different-length file
        val o2 = Merge.episode(mapOf("pos" to 5000L), 80 * min, mapOf("pos" to 1000L),
            mapOf("pos" to 9000L, "dur" to 84 * min), defaults, first = false)
        assertEquals(mapOf("pos" to 5000L, "dur" to 80 * min), o2.toLayer)
        assertTrue(o2.toLocal.isEmpty())
    }

    @Test fun recordsWithoutDurationApply() {
        val o = Merge.episode(mapOf("pos" to 1000L), 80 * min, mapOf("pos" to 1000L),
            mapOf("pos" to 9000L), defaults, first = false)
        assertEquals(mapOf("pos" to 9000L), o.toLocal)
        val unknownLocal = Merge.episode(mapOf("pos" to 1000L), 0L, mapOf("pos" to 1000L),
            mapOf("pos" to 9000L, "dur" to 84 * min), defaults, first = false)
        assertEquals(mapOf("pos" to 9000L), unknownLocal.toLocal)
    }

    @Test fun unknownLocalDurationIsWrittenAsZero() {
        val o = Merge.episode(mapOf("pos" to 5000L), 0L, mapOf("pos" to 1000L),
            mapOf("pos" to 1000L, "dur" to 84 * min), defaults, first = false)
        assertEquals(mapOf("pos" to 5000L, "dur" to 0L), o.toLayer)
    }

    @Test fun durationIsNotAppliedLocallyOrKeptInBase() {
        val o = Merge.episode(mapOf("pos" to 1000L), 80 * min, mapOf("pos" to 1000L, "dur" to 1L),
            mapOf("pos" to 1000L, "dur" to 80 * min), defaults, first = false)
        assertTrue(o.toLocal.isEmpty() && o.toLayer.isEmpty())
        assertFalse("dur" in o.result)
    }
}
