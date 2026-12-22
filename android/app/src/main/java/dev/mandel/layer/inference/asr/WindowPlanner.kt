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

    private data class PlannerState(
        val covered: List<AudioRange>,
        val previewEmittedForEpoch: Boolean,
        val initialStage: Int,
        val forwardCursorMs: Long,
        val alternateCounter: Int,
        val unknownDurationCursorMs: Long,
    )

    /**
     * Pure, side-effect-free preview of what [nextWindow] will return once [assumingCovered]
     * (if non-null) is marked covered. Used to overlap decoding of window N+1 with ONNX
     * recognition of window N without advancing planner cursors prematurely.
     */
    fun peekNextWindow(assumingCovered: AudioRange? = null): PlannedWindow? = synchronized(lock) {
        val hypotheticalCovered = if (assumingCovered != null && !assumingCovered.isEmpty) {
            TranscriptionWire.normalizeRanges(covered + assumingCovered, totalMs)
        } else {
            covered
        }
        val state = PlannerState(
            covered = hypotheticalCovered,
            previewEmittedForEpoch = previewEmittedForEpoch,
            initialStage = initialStage,
            forwardCursorMs = forwardCursorMs,
            alternateCounter = alternateCounter,
            unknownDurationCursorMs = unknownDurationCursorMs,
        )
        computeNextWindowLocked(state).first
    }

    /**
     * Returns the next window to decode & transcribe, or `null` when all audio is covered.
     */
    fun nextWindow(): PlannedWindow? = synchronized(lock) {
        val state = PlannerState(
            covered = covered,
            previewEmittedForEpoch = previewEmittedForEpoch,
            initialStage = initialStage,
            forwardCursorMs = forwardCursorMs,
            alternateCounter = alternateCounter,
            unknownDurationCursorMs = unknownDurationCursorMs,
        )
        val (planned, nextState) = computeNextWindowLocked(state)
        previewEmittedForEpoch = nextState.previewEmittedForEpoch
        initialStage = nextState.initialStage
        forwardCursorMs = nextState.forwardCursorMs
        alternateCounter = nextState.alternateCounter
        unknownDurationCursorMs = nextState.unknownDurationCursorMs
        planned
    }

    private fun computeNextWindowLocked(state: PlannerState): Pair<PlannedWindow?, PlannerState> {
        val total = totalMs
        if (total == null) {
            return nextWindowUnknownDurationLocked(state)
        }
        if (total <= 0L) return null to state

        if (priority == TranscriptionPriority.BACKGROUND) {
            val range = earliestUncoveredWindowLocked(state.covered, 0L, total) ?: return null to state
            return PlannedWindow(range = range, isPreview = false, epoch = epoch) to state
        }

        var previewEmitted = state.previewEmittedForEpoch
        var stageCursor = state.initialStage
        var fwdCursor = state.forwardCursorMs
        var altCounter = state.alternateCounter

        // P0 provisional preview around playhead A: [A - 1s, A + 5s].
        // Skip when anchorMs == 0L so starting from 0:00 lands durable [0, 30s] directly without
        // decoding and recognizing the first 5 seconds twice.
        if (!previewEmitted) {
            previewEmitted = true
            if (anchorMs > 0L) {
                val pStart = (anchorMs - previewBeforeMs).coerceAtLeast(0L)
                val pEnd = (anchorMs + previewAfterMs).coerceAtMost(total)
                if (pEnd > pStart && !isFullyCoveredLocked(state.covered, pStart, pEnd)) {
                    return PlannedWindow(
                        range = AudioRange(pStart, pEnd),
                        isPreview = true,
                        epoch = epoch,
                    ) to state.copy(previewEmittedForEpoch = previewEmitted)
                }
            }
        }

        // Initial radiating burst: P1 [A, A+30s], P2 [A+30s, A+60s], P3 [A-30s, A], P4 [A+60s, A+90s]
        while (stageCursor < 4) {
            val stage = stageCursor++
            val (candStart, candEnd) = when (stage) {
                0 -> anchorMs to (anchorMs + windowSizeMs)
                1 -> (anchorMs + windowSizeMs) to (anchorMs + 2 * windowSizeMs)
                2 -> (anchorMs - windowSizeMs) to anchorMs
                else -> (anchorMs + 2 * windowSizeMs) to (anchorMs + 3 * windowSizeMs)
            }
            val clampedStart = candStart.coerceIn(0L, total)
            val clampedEnd = candEnd.coerceIn(0L, total)
            if (clampedEnd > clampedStart) {
                val uncovered = firstUncoveredInBoundsLocked(state.covered, clampedStart, clampedEnd)
                if (uncovered != null) {
                    if (stage == 3) {
                        fwdCursor = maxOf(fwdCursor, clampedEnd)
                    }
                    return PlannedWindow(range = uncovered, isPreview = false, epoch = epoch) to state.copy(
                        previewEmittedForEpoch = previewEmitted,
                        initialStage = stageCursor,
                        forwardCursorMs = fwdCursor,
                    )
                }
            }
            if (stage == 3) {
                fwdCursor = maxOf(fwdCursor, (anchorMs + 3 * windowSizeMs).coerceAtMost(total))
            }
        }

        // Steady state: 2 forward windows for every 1 earliest-uncovered window from 0.
        val wantForward = (altCounter % 3) != 2
        altCounter += 1

        if (wantForward) {
            val fwd = earliestUncoveredWindowLocked(state.covered, fwdCursor, total)
            if (fwd != null) {
                fwdCursor = fwd.endMs
                return PlannedWindow(range = fwd, isPreview = false, epoch = epoch) to state.copy(
                    previewEmittedForEpoch = previewEmitted,
                    initialStage = stageCursor,
                    forwardCursorMs = fwdCursor,
                    alternateCounter = altCounter,
                )
            }
        }

        val earliest = earliestUncoveredWindowLocked(state.covered, 0L, total)
        if (earliest != null) {
            return PlannedWindow(range = earliest, isPreview = false, epoch = epoch) to state.copy(
                previewEmittedForEpoch = previewEmitted,
                initialStage = stageCursor,
                forwardCursorMs = fwdCursor,
                alternateCounter = altCounter,
            )
        }
        return null to state.copy(
            previewEmittedForEpoch = previewEmitted,
            initialStage = stageCursor,
            forwardCursorMs = fwdCursor,
            alternateCounter = altCounter,
        )
    }

    private fun nextWindowUnknownDurationLocked(state: PlannerState): Pair<PlannedWindow, PlannerState> {
        var cursor = state.unknownDurationCursorMs
        for (r in state.covered) {
            if (r.endMs <= cursor) continue
            if (r.startMs <= cursor) {
                cursor = r.endMs
            } else {
                val end = minOf(r.startMs, cursor + windowSizeMs)
                return PlannedWindow(AudioRange(cursor, end), isPreview = false, epoch = epoch) to
                    state.copy(unknownDurationCursorMs = end)
            }
        }
        val start = cursor
        val end = start + windowSizeMs
        return PlannedWindow(AudioRange(start, end), isPreview = false, epoch = epoch) to
            state.copy(unknownDurationCursorMs = end)
    }

    private fun isFullyCoveredLocked(ranges: List<AudioRange>, startMs: Long, endMs: Long): Boolean {
        for (r in ranges) {
            if (r.startMs <= startMs && r.endMs >= endMs) return true
            if (r.startMs > startMs) return false
        }
        return false
    }

    private fun firstUncoveredInBoundsLocked(
        ranges: List<AudioRange>,
        boundStart: Long,
        boundEnd: Long,
    ): AudioRange? {
        var cursor = boundStart
        for (r in ranges) {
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

    private fun earliestUncoveredWindowLocked(
        ranges: List<AudioRange>,
        fromMs: Long,
        total: Long,
    ): AudioRange? {
        var cursor = fromMs.coerceIn(0L, total)
        if (cursor >= total) return null
        for (r in ranges) {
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
        const val FAST_CTC_WINDOW_MS = 60_000L
        const val DEFAULT_PREVIEW_BEFORE_MS = 1_000L
        const val DEFAULT_PREVIEW_AFTER_MS = 5_000L
    }
}
