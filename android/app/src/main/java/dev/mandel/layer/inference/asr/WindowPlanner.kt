package dev.mandel.layer.inference.asr

import dev.mandel.layer.client.inference.AudioRange
import dev.mandel.layer.client.inference.TranscriptionPriority
import dev.mandel.layer.client.inference.TranscriptionWire

data class PlannedWindow(
    val range: AudioRange,
    val isPreview: Boolean,
    val epoch: Long,
)

/**
 * Playhead-first radiating window planner for on-device podcast transcription.
 *
 * Interactive schedule (Astra §1.4):
 * - `P0` provisional preview `[A - 1s, A + 5s]` (does NOT advance durable coverage; skipped if already covered)
 * - `P1` `[A, A + 30s]`
 * - `P2` `[A + 30s, A + 60s]`
 * - `P3` `[A - 30s, A]`
 * - `P4` `[A + 60s, A + 90s]`
 * - Thereafter alternates 2 forward windows from `A` for every 1 earliest-uncovered window from `0`.
 *
 * Background schedule:
 * - Skips preview and walks uncovered intervals sequentially from `0` to maximize sequential decode reuse.
 *
 * Supports live [reprioritize] while retaining all finalized coverage and exact union [completedMs].
 */
class WindowPlanner(
    totalDurationMs: Long?,
    initialAnchorMs: Long = 0L,
    existingRanges: List<AudioRange> = emptyList(),
    private val priority: TranscriptionPriority = TranscriptionPriority.INTERACTIVE,
    private val windowSizeMs: Long = DEFAULT_WINDOW_MS,
    private val previewBeforeMs: Long = DEFAULT_PREVIEW_BEFORE_MS,
    private val previewAfterMs: Long = DEFAULT_PREVIEW_AFTER_MS,
) {
    init {
        require(windowSizeMs > 0L) { "windowSizeMs must be > 0" }
    }

    private val lock = Any()
    private var totalMs: Long? = totalDurationMs?.takeIf { it > 0L }
    private var covered: List<AudioRange> = TranscriptionWire.normalizeRanges(existingRanges, totalMs)
    private var anchorMs: Long = clampAnchor(initialAnchorMs, totalMs)
    private var epoch: Long = 1L

    private var previewEmittedForEpoch: Boolean = (priority != TranscriptionPriority.INTERACTIVE)
    private var initialStage: Int = 0
    private var forwardCursorMs: Long = anchorMs
    private var alternateCounter: Int = 0
    private var unknownDurationCursorMs: Long = 0L

    val currentEpoch: Long
        get() = synchronized(lock) { epoch }

    val knownTotalMs: Long?
        get() = synchronized(lock) { totalMs }

    val completedMs: Long
        get() = synchronized(lock) { covered.sumOf { it.durationMs } }

    fun coveredRanges(): List<AudioRange> = synchronized(lock) { covered.toList() }

    fun isComplete(): Boolean = synchronized(lock) {
        val total = totalMs ?: return@synchronized false
        covered.size == 1 && covered[0].startMs == 0L && covered[0].endMs >= total
    }

    fun setKnownDuration(durationMs: Long) = synchronized(lock) {
        if (durationMs <= 0L) return@synchronized
        totalMs = durationMs
        covered = TranscriptionWire.normalizeRanges(covered, durationMs)
        anchorMs = clampAnchor(anchorMs, durationMs)
    }

    /**
     * Moves scheduling priority to [newAnchorMs] without discarding any already-finalized coverage.
     */
    fun reprioritize(newAnchorMs: Long): Long = synchronized(lock) {
        anchorMs = clampAnchor(newAnchorMs, totalMs)
        epoch += 1L
        previewEmittedForEpoch = (priority != TranscriptionPriority.INTERACTIVE)
        initialStage = 0
        forwardCursorMs = anchorMs
        alternateCounter = 0
        epoch
    }

    /**
     * Records [range] as atomically finalized and returns updated exact union [completedMs].
     */
    fun markCovered(range: AudioRange): Long = synchronized(lock) {
        if (range.isEmpty) return@synchronized covered.sumOf { it.durationMs }
        covered = TranscriptionWire.normalizeRanges(covered + range, totalMs)
        covered.sumOf { it.durationMs }
    }

    /**
     * Returns the next window to decode & transcribe, or `null` when all audio is covered.
     */
    fun nextWindow(): PlannedWindow? = synchronized(lock) {
        val total = totalMs
        if (total == null) {
            return@synchronized nextWindowUnknownDurationLocked()
        }
        if (total <= 0L) return@synchronized null

        if (priority == TranscriptionPriority.BACKGROUND) {
            val range = earliestUncoveredWindowLocked(0L, total) ?: return@synchronized null
            return@synchronized PlannedWindow(range = range, isPreview = false, epoch = epoch)
        }

        // P0 provisional preview around playhead A: [A - 1s, A + 5s]
        if (!previewEmittedForEpoch) {
            previewEmittedForEpoch = true
            val pStart = (anchorMs - previewBeforeMs).coerceAtLeast(0L)
            val pEnd = (anchorMs + previewAfterMs).coerceAtMost(total)
            if (pEnd > pStart && !isFullyCoveredLocked(pStart, pEnd)) {
                return@synchronized PlannedWindow(
                    range = AudioRange(pStart, pEnd),
                    isPreview = true,
                    epoch = epoch,
                )
            }
        }

        // Initial radiating burst: P1 [A, A+30s], P2 [A+30s, A+60s], P3 [A-30s, A], P4 [A+60s, A+90s]
        while (initialStage < 4) {
            val stage = initialStage++
            val (candStart, candEnd) = when (stage) {
                0 -> anchorMs to (anchorMs + windowSizeMs)
                1 -> (anchorMs + windowSizeMs) to (anchorMs + 2 * windowSizeMs)
                2 -> (anchorMs - windowSizeMs) to anchorMs
                else -> (anchorMs + 2 * windowSizeMs) to (anchorMs + 3 * windowSizeMs)
            }
            val clampedStart = candStart.coerceIn(0L, total)
            val clampedEnd = candEnd.coerceIn(0L, total)
            if (clampedEnd > clampedStart) {
                val uncovered = firstUncoveredInBoundsLocked(clampedStart, clampedEnd)
                if (uncovered != null) {
                    if (stage == 3) {
                        forwardCursorMs = maxOf(forwardCursorMs, clampedEnd)
                    }
                    return@synchronized PlannedWindow(range = uncovered, isPreview = false, epoch = epoch)
                }
            }
            if (stage == 3) {
                forwardCursorMs = maxOf(forwardCursorMs, (anchorMs + 3 * windowSizeMs).coerceAtMost(total))
            }
        }

        // Steady state: 2 forward windows for every 1 earliest-uncovered window from 0.
        val wantForward = (alternateCounter % 3) != 2
        alternateCounter += 1

        if (wantForward) {
            val fwd = earliestUncoveredWindowLocked(forwardCursorMs, total)
            if (fwd != null) {
                forwardCursorMs = fwd.endMs
                return@synchronized PlannedWindow(range = fwd, isPreview = false, epoch = epoch)
            }
        }

        val earliest = earliestUncoveredWindowLocked(0L, total)
        if (earliest != null) {
            return@synchronized PlannedWindow(range = earliest, isPreview = false, epoch = epoch)
        }
        null
    }

    private fun nextWindowUnknownDurationLocked(): PlannedWindow {
        var cursor = unknownDurationCursorMs
        for (r in covered) {
            if (r.endMs <= cursor) continue
            if (r.startMs <= cursor) {
                cursor = r.endMs
            } else {
                val end = minOf(r.startMs, cursor + windowSizeMs)
                unknownDurationCursorMs = end
                return PlannedWindow(AudioRange(cursor, end), isPreview = false, epoch = epoch)
            }
        }
        val start = cursor
        val end = start + windowSizeMs
        unknownDurationCursorMs = end
        return PlannedWindow(AudioRange(start, end), isPreview = false, epoch = epoch)
    }

    private fun isFullyCoveredLocked(startMs: Long, endMs: Long): Boolean {
        for (r in covered) {
            if (r.startMs <= startMs && r.endMs >= endMs) return true
            if (r.startMs > startMs) return false
        }
        return false
    }

    private fun firstUncoveredInBoundsLocked(boundStart: Long, boundEnd: Long): AudioRange? {
        var cursor = boundStart
        for (r in covered) {
            if (r.endMs <= cursor) continue
            if (r.startMs >= boundEnd) break
            if (r.startMs > cursor) {
                val segEnd = minOf(r.startMs, boundEnd, cursor + windowSizeMs)
                if (segEnd > cursor) return AudioRange(cursor, segEnd)
            }
            cursor = maxOf(cursor, r.endMs)
            if (cursor >= boundEnd) return null
        }
        if (cursor < boundEnd) {
            val segEnd = minOf(boundEnd, cursor + windowSizeMs)
            if (segEnd > cursor) return AudioRange(cursor, segEnd)
        }
        return null
    }

    private fun earliestUncoveredWindowLocked(fromMs: Long, total: Long): AudioRange? {
        var cursor = fromMs.coerceIn(0L, total)
        if (cursor >= total) return null
        for (r in covered) {
            if (r.endMs <= cursor) continue
            if (r.startMs > cursor) {
                val end = minOf(r.startMs, total, cursor + windowSizeMs)
                if (end > cursor) return AudioRange(cursor, end)
            }
            cursor = maxOf(cursor, r.endMs)
            if (cursor >= total) return null
        }
        if (cursor < total) {
            val end = minOf(total, cursor + windowSizeMs)
            if (end > cursor) return AudioRange(cursor, end)
        }
        return null
    }

    private fun clampAnchor(anchor: Long, total: Long?): Long {
        val nonNeg = anchor.coerceAtLeast(0L)
        return if (total != null && total > 0L) nonNeg.coerceAtMost(total) else nonNeg
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 30_000L
        const val DEFAULT_PREVIEW_BEFORE_MS = 1_000L
        const val DEFAULT_PREVIEW_AFTER_MS = 5_000L
    }
}
