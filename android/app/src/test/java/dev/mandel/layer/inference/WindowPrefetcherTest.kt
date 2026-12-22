package dev.mandel.layer.inference.asr

import dev.mandel.layer.client.inference.AudioRange
import dev.mandel.layer.client.inference.TranscriptionPriority
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class WindowPrefetcherTest {

    private fun fakeDecoded(range: AudioRange, totalMs: Long): DecodedAudioWindow =
        DecodedAudioWindow(
            requestedRange = range,
            actualStartMs = range.startMs,
            actualEndMs = range.endMs,
            samples16k = FloatArray(16) { range.startMs.toFloat() },
            reachedEof = range.endMs >= totalMs,
        )

    @Test
    fun overlapsDecodeWithRecognitionAndCoversFullEpisodeExactlyOnce() = runBlocking(Dispatchers.Default) {
        val totalMs = 150_000L
        val planner = WindowPlanner(
            totalDurationMs = totalMs,
            initialAnchorMs = 0L,
            priority = TranscriptionPriority.INTERACTIVE,
        )
        val decodedRanges = CopyOnWriteArrayList<AudioRange>()
        val inFlightDecodes = AtomicInteger(0)
        val maxConcurrentDecodes = AtomicInteger(0)
        val decode2Started = CompletableDeferred<Unit>()
        val allowDecode2Finish = CompletableDeferred<Unit>()

        val prefetcher = WindowPrefetcher(
            scope = this,
            decodeDispatcher = Dispatchers.IO,
            decodeFn = { range, _ ->
                val active = inFlightDecodes.incrementAndGet()
                maxConcurrentDecodes.accumulateAndGet(active, ::maxOf)
                try {
                    decodedRanges += range
                    if (range == AudioRange(30_000L, 60_000L)) {
                        decode2Started.complete(Unit)
                        // Spin-wait briefly for recognition of window 1 to verify true overlap.
                        while (!allowDecode2Finish.isCompleted) {
                            Thread.sleep(5L)
                        }
                    }
                    fakeDecoded(range, totalMs)
                } finally {
                    inFlightDecodes.decrementAndGet()
                }
            },
        )

        val finalized = ArrayList<AudioRange>()
        try {
            while (true) {
                val planned = planner.nextWindow() ?: break
                val decoded = prefetcher.obtain(planned) { false }
                val effective = AudioRange(decoded.actualStartMs, decoded.actualEndMs)

                if (!decoded.reachedEof) {
                    val next = planner.peekNextWindow(assumingCovered = if (planned.isPreview) null else effective)
                    if (next != null) {
                        prefetcher.prefetch(next) { planner.currentEpoch != next.epoch }
                    }
                }

                // While "recognizing" window 1 [0, 30s], confirm window 2 [30s, 60s] is already decoding!
                if (effective == AudioRange(0L, 30_000L)) {
                    withTimeout(2_000L) { decode2Started.await() }
                    allowDecode2Finish.complete(Unit)
                }

                assertFalse(planned.isPreview)
                finalized += effective
                planner.markCovered(effective)
            }
        } finally {
            prefetcher.discard()
        }

        assertEquals("Decoder must remain strictly single-owner", 1, maxConcurrentDecodes.get())
        assertTrue(planner.isComplete())
        assertEquals(totalMs, planner.completedMs)
        // Every 30s window decoded and finalized exactly once (no skips, no duplicates).
        assertEquals(
            listOf(
                AudioRange(0L, 30_000L),
                AudioRange(30_000L, 60_000L),
                AudioRange(60_000L, 90_000L),
                AudioRange(90_000L, 120_000L),
                AudioRange(120_000L, 150_000L),
            ),
            decodedRanges.toList(),
        )
        assertEquals(decodedRanges.toList(), finalized)
    }

    @Test
    fun reprioritizeMidRecognitionDiscardsStalePrefetchAndPreservesSingleOwner() = runBlocking(Dispatchers.Default) {
        val totalMs = 300_000L
        val planner = WindowPlanner(
            totalDurationMs = totalMs,
            initialAnchorMs = 0L,
            priority = TranscriptionPriority.INTERACTIVE,
        )
        val inFlightDecodes = AtomicInteger(0)
        val maxConcurrentDecodes = AtomicInteger(0)
        val stalePrefetchStarted = CompletableDeferred<Unit>()
        val stalePrefetchCancelled = CompletableDeferred<Unit>()

        val prefetcher = WindowPrefetcher(
            scope = this,
            decodeDispatcher = Dispatchers.IO,
            decodeFn = { range, isCancelled ->
                val active = inFlightDecodes.incrementAndGet()
                maxConcurrentDecodes.accumulateAndGet(active, ::maxOf)
                try {
                    if (range == AudioRange(30_000L, 60_000L) && planner.currentEpoch == 1L) {
                        stalePrefetchStarted.complete(Unit)
                        while (!isCancelled()) {
                            Thread.sleep(5L)
                        }
                        stalePrefetchCancelled.complete(Unit)
                        throw CancellationException("Reprioritized")
                    }
                    fakeDecoded(range, totalMs)
                } finally {
                    inFlightDecodes.decrementAndGet()
                }
            },
        )

        try {
            // Window 1: [0, 30s]
            val w1 = planner.nextWindow()!!
            val d1 = prefetcher.obtain(w1) { false }
            val nextCand = planner.peekNextWindow(assumingCovered = w1.range)!!
            assertEquals(AudioRange(30_000L, 60_000L), nextCand.range)
            prefetcher.prefetch(nextCand) { planner.currentEpoch != nextCand.epoch }

            // Wait until stale prefetch is actively decoding, then reprioritize to 3:00 (180s).
            withTimeout(2_000L) { stalePrefetchStarted.await() }
            val newEpoch = planner.reprioritize(180_000L)
            assertTrue(newEpoch > w1.epoch)

            // Finish recognizing window 1 and mark it covered.
            planner.markCovered(AudioRange(d1.actualStartMs, d1.actualEndMs))

            // Next window must be P0 preview around 180s from the new epoch.
            val w2 = planner.nextWindow()!!
            assertTrue(w2.isPreview)
            assertEquals(newEpoch, w2.epoch)
            assertEquals(AudioRange(179_000L, 185_000L), w2.range)

            val d2 = prefetcher.obtain(w2) { false }
            assertEquals(AudioRange(179_000L, 185_000L), d2.requestedRange)
            assertTrue("Stale prefetch must have exited cleanly before decoding new window", stalePrefetchCancelled.isCompleted)
        } finally {
            prefetcher.discard()
        }

        assertEquals("Decoder must never run two windows concurrently", 1, maxConcurrentDecodes.get())
        assertEquals(0, inFlightDecodes.get())
    }

    @Test
    fun backgroundModePrefetchesSequentiallyWithoutDuplicates() = runBlocking(Dispatchers.Default) {
        val totalMs = 95_000L
        val planner = WindowPlanner(
            totalDurationMs = totalMs,
            initialAnchorMs = 0L,
            existingRanges = listOf(AudioRange(30_000L, 60_000L)),
            priority = TranscriptionPriority.BACKGROUND,
        )
        val decodedRanges = CopyOnWriteArrayList<AudioRange>()
        val prefetcher = WindowPrefetcher(
            scope = this,
            decodeDispatcher = Dispatchers.IO,
            decodeFn = { range, _ ->
                decodedRanges += range
                fakeDecoded(range, totalMs)
            },
        )

        try {
            while (true) {
                val planned = planner.nextWindow() ?: break
                val decoded = prefetcher.obtain(planned) { false }
                val effective = AudioRange(decoded.actualStartMs, decoded.actualEndMs)
                if (!decoded.reachedEof) {
                    val next = planner.peekNextWindow(assumingCovered = effective)
                    if (next != null) {
                        prefetcher.prefetch(next) { false }
                    }
                }
                delay(5L)
                planner.markCovered(effective)
            }
        } finally {
            prefetcher.discard()
        }

        assertTrue(planner.isComplete())
        assertEquals(
            listOf(
                AudioRange(0L, 30_000L),
                AudioRange(60_000L, 90_000L),
                AudioRange(90_000L, 95_000L),
            ),
            decodedRanges.toList(),
        )
    }

    @Test
    fun discardWaitsForInFlightDecodeToExitBeforeReturning() = runBlocking(Dispatchers.Default) {
        val started = CompletableDeferred<Unit>()
        val exited = AtomicInteger(0)
        val prefetcher = WindowPrefetcher(
            scope = this,
            decodeDispatcher = Dispatchers.IO,
            decodeFn = { _, isCancelled ->
                started.complete(Unit)
                while (!isCancelled()) {
                    Thread.sleep(5L)
                }
                exited.set(1)
                throw CancellationException("Discarded")
            },
        )
        prefetcher.prefetch(
            candidate = PlannedWindow(AudioRange(0L, 30_000L), isPreview = false, epoch = 1L),
            isCancelled = { false },
        )
        withTimeout(2_000L) { started.await() }
        prefetcher.discard()
        assertEquals("discard() must not return until decoder exits", 1, exited.get())
    }
}
