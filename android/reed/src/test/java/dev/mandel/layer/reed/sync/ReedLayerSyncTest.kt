package dev.mandel.layer.reed.sync

import dev.mandel.layer.reed.FakeLayerGateway
import dev.mandel.layer.reed.InMemoryReedStore
import dev.mandel.layer.reed.db.ReedRepository
import dev.mandel.layer.reed.sampleBskyPost
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReedLayerSyncTest {

    @Test
    fun r1UnsyncedLocalBookmarkSurvivesNextSyncWhenLayerAlreadyHasOthers() = runBlocking {
        val store = InMemoryReedStore()
        val repo = ReedRepository(store).apply { hydrate() }
        val gateway = FakeLayerGateway()
        val sync = ReedLayerSync(repo, gateway)

        val remoteExisting = sampleBskyPost(1, sortAtMs = 1_000L)
        val localOffline = sampleBskyPost(2, sortAtMs = 2_000L)
        gateway.putSavedRecord(remoteExisting, savedAtMs = 1_000L)

        // User saves localOffline while Layer push fails.
        gateway.failSets = true
        val nowSaved = repo.toggleSaved(localOffline, nowMs = 2_000L)
        assertTrue(nowSaved)
        sync.pushSaved(localOffline, saved = true, nowMs = 2_000L)
        assertEquals(1, repo.pendingSavedPushes().size)

        // Layer recovers on next start: pullFromLayer must push localOffline BEFORE pulling!
        gateway.failSets = false
        gateway.ops.clear()
        sync.pullFromLayer()

        val setIdx = gateway.ops.indexOfFirst { it.startsWith("set:reed.saved/") }
        val listIdx = gateway.ops.indexOfFirst { it == "listAllPaged:reed.saved" }
        assertTrue("Expected pending save push before pull; ops=${gateway.ops}", setIdx in 0 until listIdx)
        assertEquals(setOf(remoteExisting.postKey, localOffline.postKey), repo.savedKeys.value)
        assertTrue(repo.pendingSavedPushes().isEmpty())
        assertEquals(LayerSyncMode.CONNECTED, sync.mode.value)
    }

    @Test
    fun r1SyncRemoteSavedNeverWipesUnsyncedLocalSave() {
        val store = InMemoryReedStore()
        val repo = ReedRepository(store).apply { hydrate() }

        val confirmedRemote = sampleBskyPost(1, sortAtMs = 1_000L)
        val unsyncedLocal = sampleBskyPost(2, sortAtMs = 2_000L)
        val deletedOnOtherDevice = sampleBskyPost(3, sortAtMs = 3_000L)

        // Initial confirmed sync has confirmedRemote + deletedOnOtherDevice.
        repo.syncRemoteSaved(listOf(confirmedRemote to 1_000L, deletedOnOtherDevice to 3_000L))
        assertEquals(setOf(confirmedRemote.postKey, deletedOnOtherDevice.postKey), repo.savedKeys.value)

        // User saves unsyncedLocal offline (never pushed to Layer).
        repo.toggleSaved(unsyncedLocal, nowMs = 4_000L)

        // Remote snapshot drops deletedOnOtherDevice and does not yet know about unsyncedLocal.
        repo.syncRemoteSaved(listOf(confirmedRemote to 1_000L))

        assertTrue("Unsynced local bookmark must NOT be deleted", unsyncedLocal.postKey in repo.savedKeys.value)
        assertTrue("Still-present remote bookmark must remain", confirmedRemote.postKey in repo.savedKeys.value)
        assertFalse(
            "Previously confirmed bookmark removed remotely MUST be deleted locally",
            deletedOnOtherDevice.postKey in repo.savedKeys.value,
        )
    }

    @Test
    fun r1FailedLocalDeleteNeverRevivesOnNextSync() = runBlocking {
        val store = InMemoryReedStore()
        val repo = ReedRepository(store).apply { hydrate() }
        val gateway = FakeLayerGateway()
        val sync = ReedLayerSync(repo, gateway)

        val postA = sampleBskyPost(1, sortAtMs = 1_000L)
        val postB = sampleBskyPost(2, sortAtMs = 2_000L)
        gateway.putSavedRecord(postA, savedAtMs = 1_000L)
        gateway.putSavedRecord(postB, savedAtMs = 2_000L)

        sync.pullFromLayer()
        assertEquals(setOf(postA.postKey, postB.postKey), repo.savedKeys.value)

        // User deletes postA while Layer delete fails.
        gateway.failDeletes = true
        val nowSaved = repo.toggleSaved(postA, nowMs = 5_000L)
        assertFalse(nowSaved)
        sync.pushSaved(postA, saved = false, nowMs = 5_000L)
        assertFalse(postA.postKey in repo.savedKeys.value)
        assertEquals(1, repo.pendingSavedDeletes().size)

        // Even if syncRemoteSaved ran directly with stale remote snapshot containing postA, it must NOT revive postA!
        repo.syncRemoteSaved(listOf(postA to 1_000L, postB to 2_000L))
        assertFalse("Pending local delete must never be revived", postA.postKey in repo.savedKeys.value)

        // Layer recovers: pullFromLayer pushes delete BEFORE pulling, clearing pending delete and removing from Layer.
        gateway.failDeletes = false
        gateway.ops.clear()
        sync.pullFromLayer()

        val delIdx = gateway.ops.indexOfFirst { it.startsWith("delete:reed.saved/") }
        val listIdx = gateway.ops.indexOfFirst { it == "listAllPaged:reed.saved" }
        assertTrue("Expected pending delete before pull; ops=${gateway.ops}", delIdx in 0 until listIdx)
        assertEquals(setOf(postB.postKey), repo.savedKeys.value)
        assertTrue(repo.pendingSavedDeletes().isEmpty())
        assertEquals(1, gateway.records["reed.saved"]?.size)
    }

    @Test
    fun r1LateMarkSyncedDoesNotClobberSubsequentUnsave() {
        val store = InMemoryReedStore()
        val repo = ReedRepository(store).apply { hydrate() }
        val post = sampleBskyPost(10, sortAtMs = 10_000L)

        assertTrue(repo.toggleSaved(post, nowMs = 100L))
        assertFalse(repo.toggleSaved(post, nowMs = 200L))

        // Late completion from the t=100 save push must not revive or clear the t=200 pending delete.
        repo.markSavedSynced(post.postKey, savedAtMs = 100L)
        assertFalse(post.postKey in repo.savedKeys.value)
        assertEquals(1, repo.pendingSavedDeletes().size)
        assertEquals(200L, repo.pendingSavedDeletes().single().deletedAtMs)
    }

    @Test
    fun r5PullFromLayerUsesPagedListingFor500PlusBookmarks() = runBlocking {
        val store = InMemoryReedStore()
        val repo = ReedRepository(store).apply { hydrate() }
        val gateway = FakeLayerGateway().apply {
            failLegacyListForSaved = true
        }
        val sync = ReedLayerSync(repo, gateway)

        val total = 550
        for (i in 1..total) {
            gateway.putSavedRecord(sampleBskyPost(i, sortAtMs = i * 1_000L), savedAtMs = i * 1_000L)
        }

        sync.pullFromLayer()

        assertEquals(LayerSyncMode.CONNECTED, sync.mode.value)
        assertEquals(total, repo.saved.value.size)
        assertTrue("Expected listAllPaged for reed.saved", "listAllPaged:reed.saved" in gateway.ops)
        assertFalse("Must not use single-shot list for reed.saved", "list:reed.saved" in gateway.ops)
    }
}
