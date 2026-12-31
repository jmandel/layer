package dev.mandel.layer.scroll.sync

import dev.mandel.layer.scroll.*
import dev.mandel.layer.scroll.db.Bookmark
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.PostCodec
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScrollLayerSyncTest {
    private val db = InMemoryScrollStore()
    private val repo = ScrollRepository(db).apply { hydrate() }
    private val layer = FakeLayerGateway()
    private val sync = ScrollLayerSync(repo, layer)
    private fun key(i: Int) = sampleBskyPost(i).postKey
    private fun legacy(i: Int) {
        layer.records.getOrPut(OLD_SAVED) { mutableMapOf() }[SavedMerge.id(key(i))] =
            JSONObject().put("postKey", key(i)).put("network","bsky").put("savedAtMs", i * 100L)
                .put("json", PostCodec.encode(sampleBskyPost(i)))
    }
    private fun remote(i: Int, remove: Boolean = false) {
        val row = Bookmark(key(i), sampleBskyPost(i).takeUnless { remove }, 1234, 5, false)
        layer.set(SAVED, SavedMerge.id(row.key), SavedMerge.encode(row))
    }

    @Test fun offlineSavePushedBeforePull() = runBlocking {
        remote(1)
        repo.archive.save(key(2), sampleBskyPost(2), 200)
        layer.failSets = true
        sync.pullFromLayer()
        assertEquals(1, db.pending().size)
        layer.ops.clear()
        layer.failSets = false
        sync.pullFromLayer()
        assertEquals("set:$SAVED", layer.ops.first())
        assertEquals(setOf(key(1),key(2)), repo.savedKeys.value)
        assertTrue(db.pending().isEmpty())
    }

    @Test fun explicitRemoteRemovalWinsButAbsenceNeverPrunes() = runBlocking {
        remote(1)
        remote(2)
        sync.pullFromLayer()
        layer.records.clear()
        remote(2, true)
        repo.archive.save(key(3), sampleBskyPost(3), 456)
        sync.pullFromLayer()
        assertEquals(setOf(key(1), key(3)), repo.savedKeys.value)
    }

    @Test fun failedUnsaveSurvivesRestart() = runBlocking {
        legacy(1)
        sync.pullFromLayer()
        repo.archive.save(key(1), null, 999)
        layer.failSets = true
        sync.pullFromLayer()
        assertNull(db.pending().single().post)
        layer.failSets = false
        val restarted = ScrollRepository(db).apply { hydrate() }
        ScrollLayerSync(restarted, layer).pullFromLayer()
        assertTrue(restarted.savedKeys.value.isEmpty())
        assertTrue(db.pending().isEmpty())
    }

    @Test fun lateAckCannotClearNewerIntentEvenAtSameTime() {
        val old = repo.archive.save(key(1), sampleBskyPost(1), 42)!!
        repo.archive.save(key(1), null, 42)
        repo.archive.acknowledge(old)
        assertNull(db.pending().single().post)
    }

    @Test fun pagedLegacyAndNative550() = runBlocking {
        (1..550).forEach(::legacy)
        sync.pullFromLayer()
        assertEquals(550, repo.savedKeys.value.size)
        assertEquals(550, layer.records[SAVED]?.size)
        assertTrue(layer.ops.count { it == "read:$OLD_SAVED" } > 1)
        assertTrue(layer.ops.count { it == "read:$SAVED" } > 1)
        assertTrue(db.pending().isEmpty())
        assertEquals(LayerSyncMode.CONNECTED, sync.mode.value)
    }

    @Test fun mixedArchiveAndLateSecondImporter() = runBlocking {
        (1..3).forEach(::legacy)
        remote(2)
        remote(3,true)
        repo.archive.save(key(4), sampleBskyPost(4), 100)
        sync.pullFromLayer()
        val stale = SavedMerge.decode(SavedMerge.id(key(3)), layer.records[OLD_SAVED]!![SavedMerge.id(key(3))]!!, true)
        layer.set(SAVED, SavedMerge.id(key(3)), SavedMerge.encode(stale))
        val fresh = ScrollRepository(InMemoryScrollStore()).apply { hydrate() }
        ScrollLayerSync(fresh,layer).pullFromLayer()
        assertEquals(setOf(key(1),key(2),key(4)),fresh.savedKeys.value)
        assertEquals(1234L,fresh.archive.find(key(2))!!.at)
        assertEquals(100L,fresh.archive.find(key(1))!!.at)
        assertFalse(layer.ops.any { it.startsWith("set:reed") })
    }

    @Test fun interruptedPageRetriesWithoutPruning() = runBlocking {
        (1..50).forEach(::legacy)
        layer.failPage = OLD_SAVED
        sync.pullFromLayer()
        assertTrue(sync.status.value.unresolved > 0)
        layer.failPage = null
        sync.pullFromLayer()
        assertEquals(50,repo.savedKeys.value.size)
    }

    @Test fun malformedNativeBlocksLegacyFallback() = runBlocking {
        legacy(1)
        remote(1)
        layer.records[SAVED]!!.values.single().put("decision","bad")
        sync.pullFromLayer()
        assertTrue(sync.status.value.unresolved > 0)
        assertTrue(repo.savedKeys.value.isEmpty())
    }

    @Test fun legacyAccessIndependentFromNativeSync() = runBlocking {
        layer.denied = true
        sync.pullFromLayer()
        assertEquals(LayerSyncMode.CONNECTED,sync.mode.value)
        assertEquals(setOf(OLD_SAVED,OLD_POSITION),sync.status.value.needsAccess)
        sync.requestImport()
        assertTrue(layer.ops.contains("request:$OLD_SAVED"))
        layer.available = false
        sync.pullFromLayer()
        assertEquals(LayerSyncMode.STANDALONE,sync.mode.value)
    }

    @Test fun maximumPositionRetriedAfterOfflineAndNeverRegresses() = runBlocking {
        layer.records[OLD_POSITION] = mutableMapOf("caught_up" to JSONObject().put("caughtUpMs", 500))
        layer.failSets = true
        sync.pullFromLayer()
        assertEquals(500L,repo.caughtUpMs.value)
        layer.failSets = false
        sync.pullFromLayer()
        val remote = layer.records[POSITION]!!["caught_up"]!!
        assertEquals(500L,remote.getLong("caughtUpMs"))
        remote.put("caughtUpMs", 200).put("device_second", 700)
        sync.pullFromLayer()
        repo.setCaughtUpMs(350)
        assertEquals(700L,repo.caughtUpMs.value)
    }

    @Test fun oversizedNativeSaveDoesNotStarveOtherPages() = runBlocking {
        val huge = sampleBskyPost(1).copy(text = "z".repeat(300_000))
        repo.archive.save(huge.postKey, huge, 1)
        for (i in 2..90) repo.archive.save(key(i), sampleBskyPost(i), i.toLong())
        sync.pullFromLayer()
        assertEquals(89, layer.records[SAVED]?.size)
        assertEquals(huge, db.pending().single().post)
        assertTrue(sync.status.value.unresolved > 0)
        assertTrue(layer.ops.none { it.startsWith("set:reed.") })
    }

    @Test fun positionFieldMaximumSurvivesOutOfOrderScalar() = runBlocking {
        layer.records[POSITION] = mutableMapOf("caught_up" to JSONObject()
            .put("caughtUpMs", 20L).put("device_first", 850L).put("device_second", 10L))
        repo.setCaughtUpMs(12)
        sync.pullFromLayer()
        assertEquals(850L, repo.caughtUpMs.value)
        assertFalse("No redundant write", layer.ops.contains("set:$POSITION"))
    }
}
