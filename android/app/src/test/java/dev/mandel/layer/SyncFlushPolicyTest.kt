package dev.mandel.layer

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncFlushPolicyTest {

    @Test
    fun urgentCollectionsFlushImmediatelyWhileLazyCollectionsDefer() {
        assertEquals(FlushUrgency.URGENT, SyncFlushPolicy.forWrite("totp.account"))
        assertEquals(FlushUrgency.URGENT, SyncFlushPolicy.forWrite("pass.item"))
        assertEquals(FlushUrgency.URGENT, SyncFlushPolicy.forWrite("antennapod.ep.feed123"))
        assertEquals(FlushUrgency.URGENT, SyncFlushPolicy.forWrite("antennapod.feed"))

        assertEquals(FlushUrgency.LAZY, SyncFlushPolicy.forWrite("pods.usage"))
        assertEquals(FlushUrgency.LAZY, SyncFlushPolicy.forWrite("_meta.coll"))

        // Explicit hint overrides defaults in both directions
        assertEquals(FlushUrgency.LAZY, SyncFlushPolicy.forWrite("antennapod.feed", "lazy"))
        assertEquals(FlushUrgency.URGENT, SyncFlushPolicy.forWrite("pods.usage", "urgent"))
    }

    @Test
    fun querySuffixParsingStripsSyncHintCleanly() {
        assertEquals("pods.usage/dev1" to "lazy", SyncFlushPolicy.stripSyncQuery("pods.usage/dev1?sync=lazy"))
        assertEquals("antennapod.ep.f1/ep1" to "urgent", SyncFlushPolicy.stripSyncQuery("antennapod.ep.f1/ep1?foo=1&sync=urgent"))
        assertEquals("totp.account/1" to null, SyncFlushPolicy.stripSyncQuery("totp.account/1"))
        assertEquals(null to null, SyncFlushPolicy.stripSyncQuery(null))
    }

    @Test
    fun batchUrgencyIsUrgentIfAnyCollectionIsUrgent() {
        assertEquals(FlushUrgency.LAZY, SyncFlushPolicy.forBatch(listOf("pods.usage", "_meta.coll")))
        assertEquals(FlushUrgency.URGENT, SyncFlushPolicy.forBatch(listOf("pods.usage", "antennapod.ep.f1")))
        assertEquals(FlushUrgency.LAZY, SyncFlushPolicy.forBatch(listOf("antennapod.feed"), syncHint = "lazy"))
    }

    @Test
    fun changeFlushCoordinatorSkipsImmediateSyncForLazyWrites() {
        var urgentPushCount = 0
        var urgentFallbackCount = 0
        var lazyEnqueueCount = 0
        var lazyCancelCount = 0

        val coord = ChangeFlushCoordinator(
            scheduleUrgentPush = { urgentPushCount++ },
            enqueueUrgentFallback = { urgentFallbackCount++ },
            enqueueLazyFlush = { lazyEnqueueCount++ },
            cancelLazyFlush = { lazyCancelCount++ },
        )

        // LAZY write: lands locally, schedules gentle deferred flush, ZERO immediate syncNow()!
        coord.onChange(FlushUrgency.LAZY)
        assertEquals(0, urgentPushCount)
        assertEquals(0, urgentFallbackCount)
        assertEquals(1, lazyEnqueueCount)

        // URGENT write: triggers immediate 3s push + 60s fallback
        coord.onChange(FlushUrgency.URGENT)
        assertEquals(1, urgentPushCount)
        assertEquals(1, urgentFallbackCount)
        assertEquals(1, lazyEnqueueCount)

        // Once sync succeeds, pending lazy work is cancelled
        coord.onSyncSucceeded()
        assertEquals(1, lazyCancelCount)
    }
}
