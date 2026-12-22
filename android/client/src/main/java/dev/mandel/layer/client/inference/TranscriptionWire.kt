package dev.mandel.layer.client.inference

import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject

/**
 * Protocol v2 Bundle/JSON codec for shared on-device transcription (`task = "transcribe"`).
 *
 * Dispatched on `ILayerInference.submit()` BEFORE generation `decodeRequest()` and
 * `materializeParts()` so multi-hour podcast files stream directly from their seekable
 * read-only `ParcelFileDescriptor` without in-memory byte reads.
 */
object TranscriptionWire {
    const val KEY_TASK = "task"
    const val TASK_TRANSCRIBE = "transcribe"

    const val TYPE_QUEUED = "asr_queued"
    const val TYPE_STARTED = "asr_started"
    const val TYPE_SEGMENTS = "asr_segments"
    const val TYPE_PROGRESS = "asr_progress"
    const val TYPE_THERMAL = "asr_thermal"
    const val TYPE_COMPLETED = "asr_completed"
    const val TYPE_FAILED = "asr_failed"
    const val TYPE_CANCELLED = "asr_cancelled"

    const val MAX_EXISTING_RANGES = 256
    const val MAX_METADATA_BYTES = 64 * 1024
    const val MAX_CALLBACK_PAYLOAD_BYTES = 48 * 1024

    /**
     * Decoded metadata for a transcription submission (independent of Android `ParcelFileDescriptor`
     * so pure JVM unit tests can exercise validation and round-tripping).
     */
    data class WireRequest(
        val protocolVersion: Int,
        val privacy: Privacy,
        val fdIndex: Int,
        val mime: String,
        val durationMs: Long?,
        val priorityAnchorMs: Long,
        val language: String,
        val existingRanges: List<AudioRange>,
        val priority: TranscriptionPriority,
        val modelId: String?,
        val expectedRevision: String?,
    )

    fun isTranscribeRequest(bundle: Bundle): Boolean {
        val explicitTask = bundle.getString(KEY_TASK)
        if (explicitTask != null) {
            return explicitTask == TASK_TRANSCRIBE
        }
        return isTranscribeRequestJson(bundle.getString(InferenceWire.KEY_JSON))
    }

    fun isTranscribeRequestJson(json: String?): Boolean {
        if (json.isNullOrBlank()) return false
        if (json.length > MAX_METADATA_BYTES) return false
        if (!json.contains(TASK_TRANSCRIBE)) return false
        return runCatching {
            JSONObject(json).optString("task") == TASK_TRANSCRIBE
        }.getOrDefault(false)
    }

    /**
     * Sorts, drops empty intervals, and merges overlapping or adjacent `[startMs, endMs)` ranges.
     */
    fun normalizeRanges(ranges: List<AudioRange>, clampEndMs: Long? = null): List<AudioRange> {
        if (ranges.isEmpty()) return emptyList()
        val clipped = ranges.mapNotNull { r ->
            val s = r.startMs.coerceAtLeast(0L)
            val e = if (clampEndMs != null && clampEndMs >= 0L) r.endMs.coerceAtMost(clampEndMs) else r.endMs
            if (e > s) AudioRange(s, e) else null
        }.sortedWith(compareBy<AudioRange> { it.startMs }.thenBy { it.endMs })

        if (clipped.isEmpty()) return emptyList()
        val merged = ArrayList<AudioRange>(clipped.size)
        var curStart = clipped[0].startMs
        var curEnd = clipped[0].endMs
        for (i in 1 until clipped.size) {
            val next = clipped[i]
            if (next.startMs <= curEnd) {
                if (next.endMs > curEnd) curEnd = next.endMs
            } else {
                merged += AudioRange(curStart, curEnd)
                curStart = next.startMs
                curEnd = next.endMs
            }
        }
        merged += AudioRange(curStart, curEnd)
        return merged
    }

    fun encodeRequest(req: TranscriptionRequest): Pair<Bundle, Array<ParcelFileDescriptor>> {
        val json = encodeRequestJson(
            WireRequest(
                protocolVersion = InferenceWire.TRANSCRIPTION_PROTOCOL_VERSION,
                privacy = Privacy.LOCAL_ONLY,
                fdIndex = 0,
                mime = req.mime,
                durationMs = req.durationMs,
                priorityAnchorMs = req.priorityAnchorMs.coerceAtLeast(0L),
                language = req.language.ifBlank { "en" },
                existingRanges = normalizeRanges(req.existingRanges, req.durationMs),
                priority = req.priority,
                modelId = req.modelId?.takeIf { it.isNotBlank() },
                expectedRevision = req.expectedRevision?.takeIf { it.isNotBlank() },
            ),
        )
        val bundle = Bundle().apply {
            putString(KEY_TASK, TASK_TRANSCRIBE)
            putString(InferenceWire.KEY_JSON, json)
        }
        return bundle to arrayOf(req.audio)
    }

    fun encodeRequestJson(req: WireRequest): String {
        val normalized = normalizeRanges(req.existingRanges, req.durationMs)
        require(normalized.size <= MAX_EXISTING_RANGES) {
            "Too many existing ranges (${normalized.size} > $MAX_EXISTING_RANGES)."
        }
        val rangesArr = JSONArray().apply {
            for (r in normalized) {
                put(JSONArray().put(r.startMs).put(r.endMs))
            }
        }
        val root = JSONObject()
            .put("v", req.protocolVersion)
            .put("task", TASK_TRANSCRIBE)
            .put("privacy", req.privacy.wire)
            .put("fd", req.fdIndex)
            .put("mime", req.mime)
            .put("durationMs", req.durationMs ?: JSONObject.NULL)
            .put("anchorMs", req.priorityAnchorMs.coerceAtLeast(0L))
            .put("language", req.language.ifBlank { "en" })
            .put("priority", req.priority.wire)
            .put("modelId", req.modelId ?: JSONObject.NULL)
            .put("revision", req.expectedRevision ?: JSONObject.NULL)
            .put("ranges", rangesArr)

        val encoded = root.toString()
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_METADATA_BYTES) {
            "Transcription request metadata exceeds $MAX_METADATA_BYTES bytes."
        }
        return encoded
    }

    fun decodeRequest(bundle: Bundle, fds: Array<ParcelFileDescriptor>?): Pair<WireRequest, ParcelFileDescriptor> {
        val json = bundle.getString(InferenceWire.KEY_JSON)
            ?: throw IllegalArgumentException("Missing transcription request payload.")
        val wire = decodeRequestJson(json)
        val fd = fds?.takeIf { it.size == 1 }?.getOrNull(wire.fdIndex)
            ?: throw IllegalArgumentException("Transcription requires exactly one audio file descriptor.")
        return wire to fd
    }

    fun decodeRequestJson(json: String): WireRequest {
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_METADATA_BYTES) {
            "Transcription request metadata exceeds $MAX_METADATA_BYTES bytes."
        }
        val root = JSONObject(json)
        require(root.optString("task") == TASK_TRANSCRIBE) { "Not a transcription request." }

        val privacyRaw = root.optString("privacy", Privacy.LOCAL_ONLY.wire)
        require(privacyRaw == Privacy.LOCAL_ONLY.wire) {
            "Transcription is strictly local_only; privacy='$privacyRaw' is not permitted."
        }

        val durationMs = if (root.isNull("durationMs")) null else root.optLong("durationMs", -1L).takeIf { it >= 0L }
        val anchorMs = root.optLong("anchorMs", 0L).coerceAtLeast(0L)
        val fdIndex = root.optInt("fd", 0)
        require(fdIndex == 0) { "Invalid audio file descriptor index." }

        val rangesArr = root.optJSONArray("ranges") ?: JSONArray()
        require(rangesArr.length() <= MAX_EXISTING_RANGES) {
            "Too many existing ranges (${rangesArr.length()} > $MAX_EXISTING_RANGES)."
        }
        val rawRanges = ArrayList<AudioRange>(rangesArr.length())
        for (i in 0 until rangesArr.length()) {
            val pair = rangesArr.optJSONArray(i)
                ?: throw IllegalArgumentException("Malformed range entry at index $i.")
            require(pair.length() >= 2) { "Range entry at index $i must have [startMs, endMs]." }
            val start = pair.getLong(0)
            val end = pair.getLong(1)
            require(start >= 0L && end >= start) { "Invalid range [$start, $end)." }
            if (end > start) rawRanges += AudioRange(start, end)
        }
        val normalized = normalizeRanges(rawRanges, durationMs)
        require(normalized.size <= MAX_EXISTING_RANGES) {
            "Too many existing ranges (${normalized.size} > $MAX_EXISTING_RANGES)."
        }

        val mime = root.optString("mime").ifBlank { "audio/mpeg" }
        val language = root.optString("language").ifBlank { "en" }
        val modelId = if (root.isNull("modelId")) null else root.optString("modelId").takeIf { it.isNotBlank() }
        val revision = if (root.isNull("revision")) null else root.optString("revision").takeIf { it.isNotBlank() }

        return WireRequest(
            protocolVersion = root.optInt("v", InferenceWire.TRANSCRIPTION_PROTOCOL_VERSION),
            privacy = Privacy.LOCAL_ONLY,
            fdIndex = fdIndex,
            mime = mime,
            durationMs = durationMs,
            priorityAnchorMs = anchorMs,
            language = language,
            existingRanges = normalized,
            priority = TranscriptionPriority.fromWire(root.optString("priority")),
            modelId = modelId,
            expectedRevision = revision,
        )
    }

    fun encodeEvent(ev: TranscriptionEvent): Bundle {
        val (type, payload) = encodeEventPayload(ev)
        return Bundle().apply {
            putString(InferenceWire.KEY_TYPE, type)
            if (payload != null) putString(InferenceWire.KEY_JSON, payload)
        }
    }

    fun encodeEventPayload(ev: TranscriptionEvent): Pair<String, String?> = when (ev) {
        is TranscriptionEvent.Queued -> TYPE_QUEUED to JSONObject()
            .put("ahead", ev.ahead)
            .toString()

        is TranscriptionEvent.Started -> TYPE_STARTED to JSONObject()
            .put("modelId", ev.modelId)
            .put("revision", ev.revision)
            .put("durationMs", ev.durationMs ?: JSONObject.NULL)
            .toString()

        is TranscriptionEvent.Segments -> {
            val segs = JSONArray().apply {
                for (s in ev.segments) {
                    put(
                        JSONObject()
                            .put("s", s.startMs)
                            .put("e", s.endMs)
                            .put("t", s.text),
                    )
                }
            }
            TYPE_SEGMENTS to JSONObject()
                .put("startMs", ev.range.startMs)
                .put("endMs", ev.range.endMs)
                .put("preview", ev.isPreview)
                .put("segments", segs)
                .toString()
        }

        is TranscriptionEvent.Progress -> TYPE_PROGRESS to JSONObject()
            .put("completedMs", ev.completedMs)
            .put("totalMs", ev.totalMs ?: JSONObject.NULL)
            .put("thermal", ev.thermal.wire)
            .toString()

        is TranscriptionEvent.ThermalChanged -> TYPE_THERMAL to JSONObject()
            .put("thermal", ev.thermal.wire)
            .toString()

        is TranscriptionEvent.Completed -> TYPE_COMPLETED to JSONObject()
            .put("totalMs", ev.totalMs)
            .toString()

        is TranscriptionEvent.Failed -> TYPE_FAILED to JSONObject()
            .put("code", ev.error.code.wire)
            .put("message", ev.error.message)
            .put("resumable", ev.resumable)
            .toString()

        TranscriptionEvent.Cancelled -> TYPE_CANCELLED to null
    }

    fun decodeEvent(bundle: Bundle): TranscriptionEvent? =
        decodeEventPayload(bundle.getString(InferenceWire.KEY_TYPE), bundle.getString(InferenceWire.KEY_JSON))

    fun decodeEventPayload(type: String?, payload: String?): TranscriptionEvent? {
        if (type == null) return null
        return when (type) {
            TYPE_QUEUED -> {
                val o = JSONObject(payload ?: "{}")
                TranscriptionEvent.Queued(o.optInt("ahead", 0))
            }

            TYPE_STARTED -> {
                val o = JSONObject(payload ?: "{}")
                TranscriptionEvent.Started(
                    modelId = o.optString("modelId"),
                    revision = o.optString("revision", "r1"),
                    durationMs = if (o.isNull("durationMs")) null else o.optLong("durationMs"),
                )
            }

            TYPE_SEGMENTS -> {
                val o = JSONObject(payload ?: "{}")
                val startMs = o.optLong("startMs", 0L).coerceAtLeast(0L)
                val endMs = o.optLong("endMs", startMs).coerceAtLeast(startMs)
                val preview = o.optBoolean("preview", false)
                val arr = o.optJSONArray("segments") ?: JSONArray()
                val segments = ArrayList<TranscriptSegment>(arr.length())
                for (i in 0 until arr.length()) {
                    val so = arr.getJSONObject(i)
                    val s = so.optLong("s", startMs).coerceAtLeast(0L)
                    val e = so.optLong("e", s).coerceAtLeast(s)
                    segments += TranscriptSegment(startMs = s, endMs = e, text = so.optString("t"))
                }
                TranscriptionEvent.Segments(
                    range = AudioRange(startMs, endMs),
                    segments = segments,
                    isPreview = preview,
                )
            }

            TYPE_PROGRESS -> {
                val o = JSONObject(payload ?: "{}")
                TranscriptionEvent.Progress(
                    completedMs = o.optLong("completedMs", 0L).coerceAtLeast(0L),
                    totalMs = if (o.isNull("totalMs")) null else o.optLong("totalMs").coerceAtLeast(0L),
                    thermal = TranscriptionThermalState.fromWire(o.optString("thermal")),
                )
            }

            TYPE_THERMAL -> {
                val o = JSONObject(payload ?: "{}")
                TranscriptionEvent.ThermalChanged(
                    thermal = TranscriptionThermalState.fromWire(o.optString("thermal")),
                )
            }

            TYPE_COMPLETED -> {
                val o = JSONObject(payload ?: "{}")
                TranscriptionEvent.Completed(totalMs = o.optLong("totalMs", 0L).coerceAtLeast(0L))
            }

            TYPE_FAILED -> {
                val o = JSONObject(payload ?: "{}")
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        code = InferenceErrorCode.fromWire(o.optString("code")),
                        message = o.optString("message", "Transcription failed"),
                    ),
                    resumable = o.optBoolean("resumable", true),
                )
            }

            TYPE_CANCELLED -> TranscriptionEvent.Cancelled

            // Backward/fallback compatibility if service emits generic failure before dispatch
            InferenceWire.TYPE_FAILED -> {
                val o = JSONObject(payload ?: "{}")
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        code = InferenceErrorCode.fromWire(o.optString("code")),
                        message = o.optString("message", "Transcription failed"),
                    ),
                    resumable = false,
                )
            }

            InferenceWire.TYPE_CANCELLED -> TranscriptionEvent.Cancelled

            else -> null
        }
    }

    /**
     * Splits an oversized [TranscriptionEvent.Segments] payload into smaller independently-owned
     * sub-range events so no single Binder callback exceeds [maxBytes] (default 48 KiB).
     */
    fun splitOversizedSegments(
        event: TranscriptionEvent.Segments,
        maxBytes: Int = MAX_CALLBACK_PAYLOAD_BYTES,
    ): List<TranscriptionEvent.Segments> {
        val (_, encoded) = encodeEventPayload(event)
        if ((encoded?.toByteArray(Charsets.UTF_8)?.size ?: 0) <= maxBytes || event.segments.size <= 1) {
            return listOf(event)
        }
        val out = ArrayList<TranscriptionEvent.Segments>()
        val batch = ArrayList<TranscriptSegment>()
        var rangeStart = event.range.startMs
        var approxBytes = 96

        for (i in event.segments.indices) {
            val seg = event.segments[i]
            val segBytes = seg.text.toByteArray(Charsets.UTF_8).size + 48
            if (batch.isNotEmpty() && approxBytes + segBytes > maxBytes) {
                val splitEnd = batch.last().endMs.coerceIn(rangeStart, event.range.endMs)
                out += TranscriptionEvent.Segments(
                    range = AudioRange(rangeStart, splitEnd),
                    segments = batch.toList(),
                    isPreview = event.isPreview,
                )
                batch.clear()
                rangeStart = splitEnd
                approxBytes = 96
            }
            batch += seg
            approxBytes += segBytes
        }
        if (batch.isNotEmpty()) {
            out += TranscriptionEvent.Segments(
                range = AudioRange(rangeStart, event.range.endMs.coerceAtLeast(rangeStart)),
                segments = batch.toList(),
                isPreview = event.isPreview,
            )
        }
        return out
    }
}
