package dev.mandel.layer.pods.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeAndKeysTest {

    @Test
    fun keysMatchAntennaPodSha256PrefixFormat() {
        val feedId = Keys.feed("https://feeds.npr.org/510318/podcast.xml")
        assertEquals(16, feedId.length)
        assertTrue(feedId.all { it in '0'..'9' || it in 'a'..'f' })

        // GUID preferred over media URL
        val epByGuid = Keys.episode("guid-123", "https://example.com/a.mp3")
        val epByGuidDiffUrl = Keys.episode("guid-123", "https://example.com/b.mp3")
        assertEquals(epByGuid, epByGuidDiffUrl)

        // Blank GUID falls back to media URL
        val epByUrl = Keys.episode("   ", "https://example.com/a.mp3")
        assertEquals(Keys.episode(null, "https://example.com/a.mp3"), epByUrl)
    }

    @Test
    fun durationDeltaHandoffAdjustsWithin5To60Seconds() {
        // 20 s difference -> back up by 20 s so listener never misses audio
        assertEquals(80_000L, Merge.adjustPositionForDurationDelta(100_000L, 1_820_000L, 1_800_000L))
        // Clamped at 0
        assertEquals(0L, Merge.adjustPositionForDurationDelta(10_000L, 1_830_000L, 1_800_000L))
        // < 5 s difference -> no adjustment
        assertEquals(100_000L, Merge.adjustPositionForDurationDelta(100_000L, 1_803_000L, 1_800_000L))
        // > 60 s difference -> no adjustment
        assertEquals(100_000L, Merge.adjustPositionForDurationDelta(100_000L, 1_900_000L, 1_800_000L))
    }

    @Test
    fun sortKeysAndListOrderPreserveMinimalDiffs() {
        val initial = SortKeys.spread(null, null, 4)
        assertEquals(4, initial.size)
        for (i in 0 until 3) assertTrue(initial[i] < initial[i + 1])

        val baseKeys = mapOf("a" to initial[0], "b" to initial[1], "c" to initial[2], "d" to initial[3])
        // Move "d" to front -> a, b, c keep their exact sort keys!
        val updated = ListOrder.keys(
            localOrder = listOf("d", "a", "b", "c"),
            members = setOf("a", "b", "c", "d"),
            keys = baseKeys,
            baseKeys = baseKeys,
            first = false,
        )
        assertEquals(listOf("d", "a", "b", "c"), ListOrder.order(updated))
        assertEquals(baseKeys["a"], updated["a"])
        assertEquals(baseKeys["b"], updated["b"])
        assertEquals(baseKeys["c"], updated["c"])
    }

    @Test
    fun postSyncRefreshTriggerIncludesNewlyImportedAndUnfetchedFeedsWithoutDuplicates() {
        val triggered = mutableSetOf<String>()
        // First pass after Layer grant: 2 newly subscribed + 1 already-shell unfetched feed
        val firstBatch = PodsLayerSync.selectFeedsForPostSyncRefresh(
            newlySubscribedIds = listOf("f1", "f2"),
            unfetchedActiveFeedIds = listOf("f2", "f3"),
            alreadyTriggeredIds = triggered,
        )
        assertEquals(listOf("f1", "f2", "f3"), firstBatch)

        // Repeated sync pass seconds later while RSS is still fetching: does NOT spam-retrigger f1..f3
        val secondBatch = PodsLayerSync.selectFeedsForPostSyncRefresh(
            newlySubscribedIds = emptyList(),
            unfetchedActiveFeedIds = listOf("f1", "f2", "f3"),
            alreadyTriggeredIds = triggered,
        )
        assertEquals(emptyList<String>(), secondBatch)

        // Brand-new feed subscribed on another device later: immediately triggers
        val thirdBatch = PodsLayerSync.selectFeedsForPostSyncRefresh(
            newlySubscribedIds = listOf("f4"),
            unfetchedActiveFeedIds = listOf("f3", "f4"),
            alreadyTriggeredIds = triggered,
        )
        assertEquals(listOf("f4"), thirdBatch)
    }

    @Test
    fun loadedEpisodePositionIsProtectedFromSyncOverwriteEvenWhenPaused() {
        val loadedMediaId = Keys.queueId("feed1", "ep1")
        val keepLoaded = PodsLayerSync.keepLocalFieldsForEpisode(loadedMediaId, "feed1", "ep1")
        val keepOther = PodsLayerSync.keepLocalFieldsForEpisode(loadedMediaId, "feed1", "ep2")

        assertEquals(setOf("pos"), keepLoaded)
        assertEquals(emptySet<String>(), keepOther)

        // Even when remote has a slightly newer playedAt right after local Pause, loaded episode keeps local position!
        val outcome = Merge.fields(
            local = mapOf("pos" to 420_000L, "played" to false, "playedAt" to 1_000L),
            base = mapOf("pos" to 400_000L, "played" to false, "playedAt" to 900L),
            remote = mapOf("pos" to 380_000L, "played" to false, "playedAt" to 1_100L),
            defaults = mapOf("pos" to 0L, "played" to false, "playedAt" to 0L),
            first = false,
            keepLocal = keepLoaded,
            remoteNewer = true,
        )
        assertEquals(420_000L, outcome.result["pos"])
        assertTrue(!outcome.toLocal.containsKey("pos"))
    }
}
