package dev.mandel.layer.pods.download

import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadWaitReason
import dev.mandel.layer.pods.model.DownloadQueueItem
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.DownloadsActivityState
import dev.mandel.layer.pods.model.Episode
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class DownloadQueueTrackerTest {

    private fun sampleItem(
        epId: String,
        state: DownloadState = DownloadState.QUEUED,
        origin: DownloadOrigin = DownloadOrigin.MANUAL,
        progress: Float = 0f,
        bytesDownloaded: Long = 0L,
        totalBytes: Long = 20_000_000L,
        error: String? = null,
    ) = DownloadQueueItem(
        feedId = "f1",
        episodeId = epId,
        mediaId = "f1.$epId",
        episodeTitle = "Episode $epId",
        feedTitle = "Reading Rainbow",
        imageUrl = "https://example.com/art.jpg",
        state = state,
        origin = origin,
        progress = progress,
        bytesDownloaded = bytesDownloaded,
        totalBytes = totalBytes,
        error = error,
    )

    private class StubCall(private val req: Request) : Call {
        val cancelled = AtomicBoolean(false)
        override fun request(): Request = req
        override fun execute(): Response = error("unused")
        override fun enqueue(responseCallback: Callback) = error("unused")
        override fun cancel() { cancelled.set(true) }
        override fun isExecuted(): Boolean = false
        override fun isCanceled(): Boolean = cancelled.get()
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = StubCall(req)
    }

    @Test
    fun batchMathComputesOverallFractionAndRemainingBytesAccurately() {
        val state = DownloadsActivityState(
            active = listOf(
                sampleItem(
                    epId = "e3",
                    state = DownloadState.DOWNLOADING,
                    progress = 0.5f,
                    bytesDownloaded = 10_000_000L,
                    totalBytes = 20_000_000L,
                ),
            ),
            queued = listOf(
                sampleItem(epId = "e4", state = DownloadState.QUEUED, totalBytes = 30_000_000L),
                sampleItem(epId = "e5", state = DownloadState.QUEUED, totalBytes = 15_000_000L),
            ),
            failed = emptyList(),
            completedInBatch = 2,
        )

        assertEquals(3, state.activeAndQueuedCount)
        assertEquals(5, state.batchTotal)
        assertTrue(state.hasActivity)
        // (2 completed + 0.5 active) / 5 total = 0.5f
        assertEquals(0.5f, state.overallFraction, 0.0001f)
        // (20M - 10M) + 30M + 15M = 55M
        assertEquals(55_000_000L, state.remainingBytesEstimate)

        // Fallback to progress * totalBytes when bytesDownloaded == 0
        val progressOnly = DownloadsActivityState(
            active = listOf(
                sampleItem(
                    epId = "e6",
                    state = DownloadState.DOWNLOADING,
                    progress = 0.25f,
                    bytesDownloaded = 0L,
                    totalBytes = 40_000_000L,
                ),
            ),
        )
        assertEquals(30_000_000L, progressOnly.remainingBytesEstimate)
    }

    @Test
    fun trackerTracksLiveBatchCompletionAndResetsCompletedInBatchWhenQueueDrains() {
        val tracker = DownloadQueueTracker()
        assertFalse(tracker.state.value.hasActivity)
        assertEquals(0f, tracker.state.value.overallFraction, 0.0001f)

        tracker.onEnqueued(listOf(sampleItem("e1"), sampleItem("e2"), sampleItem("e3")))
        assertEquals(3, tracker.state.value.queued.size)
        assertEquals(3, tracker.state.value.batchTotal)
        assertEquals(0, tracker.state.value.completedInBatch)

        // e1 starts downloading with live byte progress
        tracker.onPatch(
            EpisodeDownloadPatch(
                feedId = "f1",
                episodeId = "e1",
                state = DownloadState.DOWNLOADING,
                progress = 0.5f,
                origin = DownloadOrigin.MANUAL,
                bytesDownloaded = 12_000_000L,
                totalBytes = 24_000_000L,
            ),
        )
        val mid1 = tracker.state.value
        assertEquals(1, mid1.active.size)
        assertEquals(2, mid1.queued.size)
        assertEquals(12_000_000L, mid1.active.first().bytesDownloaded)
        assertEquals(24_000_000L, mid1.active.first().totalBytes)
        assertEquals(0.5f / 3f, mid1.overallFraction, 0.001f)

        // e1 completes -> completedInBatch = 1, batchTotal still 3
        tracker.onPatch(
            EpisodeDownloadPatch(
                feedId = "f1",
                episodeId = "e1",
                state = DownloadState.DOWNLOADED,
                progress = 1f,
                localPath = "/tmp/e1.audio",
                origin = DownloadOrigin.MANUAL,
                fileSizeBytes = 24_000_000L,
            ),
        )
        assertEquals(1, tracker.state.value.completedInBatch)
        assertEquals(2, tracker.state.value.activeAndQueuedCount)
        assertEquals(3, tracker.state.value.batchTotal)
        assertEquals(1f / 3f, tracker.state.value.overallFraction, 0.001f)

        // e2 fails -> moves to failed, batch still running (e3 queued)
        tracker.onPatch(
            EpisodeDownloadPatch(
                feedId = "f1",
                episodeId = "e2",
                state = DownloadState.FAILED,
                progress = 0f,
                origin = DownloadOrigin.MANUAL,
                error = "HTTP 503",
            ),
        )
        assertEquals(1, tracker.state.value.failed.size)
        assertEquals("HTTP 503", tracker.state.value.failed.first().error)
        assertEquals(1, tracker.state.value.completedInBatch)

        // Pinning an already-downloaded unrelated episode must NOT bump completedInBatch
        tracker.onPatch(
            EpisodeDownloadPatch(
                feedId = "f1",
                episodeId = "already_done",
                state = DownloadState.DOWNLOADED,
                progress = 1f,
                origin = DownloadOrigin.MANUAL,
            ),
        )
        assertEquals(1, tracker.state.value.completedInBatch)

        // e3 completes -> activeAndQueuedCount becomes 0 -> completedInBatch MUST reset to 0!
        tracker.onPatch(
            EpisodeDownloadPatch(
                feedId = "f1",
                episodeId = "e3",
                state = DownloadState.DOWNLOADED,
                progress = 1f,
                origin = DownloadOrigin.MANUAL,
            ),
        )
        val afterDrain = tracker.state.value
        assertEquals(0, afterDrain.activeAndQueuedCount)
        assertEquals(0, afterDrain.completedInBatch)
        assertEquals(0, afterDrain.batchTotal)
        assertEquals(1, afterDrain.failed.size)
        assertTrue(afterDrain.hasActivity)
    }

    @Test
    fun cancelAllActiveAndQueuedClearsQueueResetsBatchAndPreservesFailed() {
        val tracker = DownloadQueueTracker()
        tracker.onEnqueued(listOf(sampleItem("e1"), sampleItem("e2"), sampleItem("e3")))
        tracker.onPatch(
            EpisodeDownloadPatch("f1", "e1", DownloadState.DOWNLOADING, 0.4f, origin = DownloadOrigin.MANUAL),
        )
        tracker.onPatch(
            EpisodeDownloadPatch("f1", "e3", DownloadState.FAILED, 0f, origin = DownloadOrigin.MANUAL, error = "Timeout"),
        )

        val cancelled = tracker.cancelAllActiveAndQueued()
        assertEquals(setOf("f1" to "e1", "f1" to "e2"), cancelled.toSet())

        val after = tracker.state.value
        assertTrue(after.active.isEmpty())
        assertTrue(after.queued.isEmpty())
        assertEquals(0, after.completedInBatch)
        assertEquals(1, after.failed.size)
        assertEquals("e3", after.failed.first().episodeId)
    }

    @Test
    fun retryAllFailedAndDismissAllFailedOperateImmediately() {
        val tracker = DownloadQueueTracker()
        tracker.onPatch(
            EpisodeDownloadPatch("f1", "e1", DownloadState.FAILED, 0f, origin = DownloadOrigin.MANUAL, error = "HTTP 404"),
            resolveMeta = { _, id -> sampleItem(id, state = DownloadState.FAILED) },
        )
        tracker.onPatch(
            EpisodeDownloadPatch("f1", "e2", DownloadState.FAILED, 0f, origin = DownloadOrigin.MANUAL, error = "No internet"),
            resolveMeta = { _, id -> sampleItem(id, state = DownloadState.FAILED) },
        )
        assertEquals(2, tracker.state.value.failed.size)

        // Retry all failed -> moves both to queued with cleared error
        val retried = tracker.retryAllFailed()
        assertEquals(listOf("f1" to "e1", "f1" to "e2"), retried)
        assertTrue(tracker.state.value.failed.isEmpty())
        assertEquals(2, tracker.state.value.queued.size)
        assertTrue(tracker.state.value.queued.all { it.error == null && it.origin == DownloadOrigin.MANUAL })

        // Fail both again, dismiss one, then dismiss all remaining
        tracker.onPatch(EpisodeDownloadPatch("f1", "e1", DownloadState.FAILED, 0f, error = "Err 1"))
        tracker.onPatch(EpisodeDownloadPatch("f1", "e2", DownloadState.FAILED, 0f, error = "Err 2"))
        assertTrue(tracker.dismissFailed("f1", "e1"))
        assertEquals(1, tracker.state.value.failed.size)
        assertEquals("e2", tracker.state.value.failed.first().episodeId)

        val dismissed = tracker.dismissAllFailed()
        assertEquals(listOf("f1" to "e2"), dismissed)
        assertFalse(tracker.state.value.hasActivity)
        assertTrue(tracker.state.value.failed.isEmpty())
    }

    @Test
    fun hydrateFromDbLoadsOnlyNonTerminalStatesAndEnrichesOptimisticPlaceholders() {
        val tracker = DownloadQueueTracker()
        // Simulate optimistic enqueue before metadata was cached
        tracker.onEnqueued(
            listOf(
                DownloadQueueItem(
                    feedId = "f1",
                    episodeId = "e1",
                    mediaId = "f1.e1",
                    episodeTitle = "",
                    feedTitle = "",
                    imageUrl = "",
                    state = DownloadState.QUEUED,
                    origin = DownloadOrigin.MANUAL,
                    progress = 0f,
                ),
            ),
        )

        val dbRows = listOf(
            Episode(
                id = "e1",
                feedId = "f1",
                mediaUrl = "https://cdn.example.com/1.mp3",
                title = "Tightrope",
                showTitle = "Reading Rainbow",
                durationMs = 1_800_000L,
                fileSizeBytes = 28_000_000L,
                downloadState = DownloadState.QUEUED,
                downloadOrigin = DownloadOrigin.MANUAL,
            ),
            Episode(
                id = "e2",
                feedId = "f1",
                mediaUrl = "https://cdn.example.com/2.mp3",
                title = "Gila Monsters",
                showTitle = "Reading Rainbow",
                durationMs = 1_800_000L,
                downloadState = DownloadState.FAILED,
                downloadOrigin = DownloadOrigin.MANUAL,
            ),
            Episode(
                id = "e3",
                feedId = "f1",
                mediaUrl = "https://cdn.example.com/3.mp3",
                title = "Already Done",
                downloadState = DownloadState.DOWNLOADED,
                downloadOrigin = DownloadOrigin.MANUAL,
            ),
        )

        tracker.hydrateFromDb(
            episodes = dbRows,
            feedTitleLookup = { "Reading Rainbow" },
            feedImageLookup = { "https://example.com/rr.jpg" },
        )

        val st = tracker.state.value
        assertEquals(1, st.queued.size)
        assertEquals("Tightrope", st.queued.first().episodeTitle)
        assertEquals("Reading Rainbow", st.queued.first().feedTitle)
        assertEquals("https://example.com/rr.jpg", st.queued.first().imageUrl)
        assertEquals(28_000_000L, st.queued.first().totalBytes)
        assertEquals(1, st.failed.size)
        assertEquals("Gila Monsters", st.failed.first().episodeTitle)
        assertNull(st.active.firstOrNull())
    }

    @Test
    fun cancelRegistryBeginCancelAllAbortsAllActiveCallsAndTracksReEnqueueWatermark() {
        val registry = DownloadCancelRegistry()
        val req = Request.Builder().url("https://cdn.example.com/ep.mp3").build()
        val c1 = StubCall(req)
        val c2 = StubCall(req)

        assertTrue(registry.registerCall("f1.e1", c1))
        assertTrue(registry.registerCall("f1.e2", c2))

        val (watermark, activeIds) = registry.beginCancelAll()
        assertEquals(setOf("f1.e1", "f1.e2"), activeIds)
        assertTrue(c1.cancelled.get())
        assertTrue(c2.cancelled.get())
        assertTrue(registry.isCancelled("f1.e1"))
        assertTrue(registry.isCancelled("f1.e2"))
        assertFalse(registry.wasReEnqueuedAfter("f1.e1", watermark))

        // Re-enqueue e1 after cancelAll -> protected by watermark
        registry.clearCancelled("f1.e1")
        assertFalse(registry.isCancelled("f1.e1"))
        assertTrue(registry.wasReEnqueuedAfter("f1.e1", watermark))
        assertFalse(registry.wasReEnqueuedAfter("f1.e2", watermark))
    }

    @Test fun waitReasonFollowsConnectivityOriginAndActivity() {
        val tracker = DownloadQueueTracker()
        tracker.updateNetwork(false, false)
        assertEquals(DownloadWaitReason.NONE, tracker.state.value.waitReason)
        tracker.onEnqueued(listOf(sampleItem("x", origin = DownloadOrigin.AUTO)))
        assertEquals(DownloadWaitReason.OFFLINE, tracker.state.value.waitReason)
        tracker.updateNetwork(true, false)
        assertEquals(DownloadWaitReason.NEEDS_WIFI, tracker.state.value.waitReason)
        tracker.onEnqueued(listOf(sampleItem("y")))
        assertEquals(DownloadWaitReason.NONE, tracker.state.value.waitReason)
        tracker.updateNetwork(false, false)
        tracker.onPatch(EpisodeDownloadPatch("f1", "y", DownloadState.DOWNLOADING, .3f))
        assertEquals(DownloadWaitReason.NONE, tracker.state.value.waitReason)
        tracker.onPatch(EpisodeDownloadPatch("f1", "y", DownloadState.FAILED, 0f))
        tracker.retryItem("f1", "y")
        assertEquals(DownloadWaitReason.OFFLINE, tracker.state.value.waitReason)
        assertEquals(2, tracker.state.value.queuedCount)
    }
}
