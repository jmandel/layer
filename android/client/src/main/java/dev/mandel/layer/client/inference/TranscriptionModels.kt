package dev.mandel.layer.client.inference

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.Flow

/**
 * Half-open raw-media interval `[startMs, endMs)` in milliseconds.
 */
data class AudioRange(
    val startMs: Long,
    val endMs: Long,
) {
    init {
        require(startMs >= 0L) { "startMs must be >= 0" }
        require(endMs >= startMs) { "endMs must be >= startMs" }
    }

    val durationMs: Long
        get() = endMs - startMs

    val isEmpty: Boolean
        get() = endMs <= startMs
}

enum class TranscriptionPriority(val wire: String) {
    INTERACTIVE("interactive"),
    BACKGROUND("background"),
    ;

    companion object {
        fun fromWire(w: String?): TranscriptionPriority =
            entries.firstOrNull { it.wire == w } ?: INTERACTIVE
    }
}

/**
 * Local-only audio transcription request backed by a read-only seekable [ParcelFileDescriptor].
 * All time coordinates are raw media milliseconds.
 */
data class TranscriptionRequest(
    val audio: ParcelFileDescriptor,
    val mime: String,
    val durationMs: Long? = null,
    val priorityAnchorMs: Long = 0L,
    val language: String = "en",
    val existingRanges: List<AudioRange> = emptyList(),
    val priority: TranscriptionPriority = TranscriptionPriority.INTERACTIVE,
    val modelId: String? = null,
    val expectedRevision: String? = null,
)

data class TranscriptSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

enum class TranscriptionThermalState(val wire: String) {
    NORMAL("normal"),
    REDUCED("reduced"),
    PAUSED("paused"),
    CRITICAL("critical"),
    ;

    companion object {
        fun fromWire(w: String?): TranscriptionThermalState =
            entries.firstOrNull { it.wire == w } ?: NORMAL
    }
}

/**
 * Streaming events emitted by [TranscriptionSession.events].
 *
 * - [Segments] with `isPreview = false` atomically finalizes its entire [AudioRange] (even when
 *   [segments] is empty for silence). Chunks may arrive out of chronological order; segments within
 *   a chunk are sorted by start time.
 * - [Segments] with `isPreview = true` is provisional text around the playhead and never advances
 *   durable coverage.
 * - Exactly one terminal event ([Completed], [Failed], or [Cancelled]) is delivered per session.
 */
sealed interface TranscriptionEvent {
    data class Queued(val ahead: Int) : TranscriptionEvent

    data class Started(
        val modelId: String,
        val revision: String,
        val durationMs: Long?,
    ) : TranscriptionEvent

    data class Segments(
        val range: AudioRange,
        val segments: List<TranscriptSegment>,
        val isPreview: Boolean = false,
    ) : TranscriptionEvent

    data class Progress(
        val completedMs: Long,
        val totalMs: Long?,
        val thermal: TranscriptionThermalState = TranscriptionThermalState.NORMAL,
    ) : TranscriptionEvent

    data class ThermalChanged(
        val thermal: TranscriptionThermalState,
    ) : TranscriptionEvent

    data class Completed(
        val totalMs: Long,
    ) : TranscriptionEvent

    data class Failed(
        val error: InferenceError,
        val resumable: Boolean,
    ) : TranscriptionEvent

    data object Cancelled : TranscriptionEvent
}

/**
 * Single-consumer handle for an active or pending on-device transcription session.
 */
interface TranscriptionSession : AutoCloseable {
    val events: Flow<TranscriptionEvent>

    /** Moves playhead-first scheduling focus to [anchorMs] (raw media ms) without restarting. */
    suspend fun reprioritize(anchorMs: Long)

    /** Cancels transcription immediately and releases any remaining local resources. */
    fun cancel()

    override fun close() = cancel()
}
