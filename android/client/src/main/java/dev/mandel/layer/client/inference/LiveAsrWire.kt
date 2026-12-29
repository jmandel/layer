package dev.mandel.layer.client.inference

import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.json.JSONObject

object LiveAsrWire {
    const val KEY_TASK = "task"
    const val TASK_LIVE_ASR = "live_asr"

    const val TYPE_READY = "live_asr_ready"
    const val TYPE_SPEECH_START = "live_asr_speech_start"
    const val TYPE_PARTIAL = "live_asr_partial"
    const val TYPE_SPECULATIVE = "live_asr_speculative"
    const val TYPE_FINAL = "live_asr_final"
    const val TYPE_SPEECH_END = "live_asr_speech_end"
    const val TYPE_FAILED = "live_asr_failed"
    const val TYPE_CANCELLED = "live_asr_cancelled"
    // Transport-only marker. A normal EOF closes the Flow without a synthetic public event.
    const val TYPE_EOF = "live_asr_eof"

    data class WireRequest(
        val protocolVersion: Int = InferenceWire.TRANSCRIPTION_PROTOCOL_VERSION,
        val privacy: Privacy = Privacy.LOCAL_ONLY,
        val fdIndex: Int = 0,
        val sampleRateHz: Int = 16_000,
        val modelId: String? = null,
        val language: String = "en",
        val vadThreshold: Float = 0.5f,
        val partialIntervalMs: Long = 1_000L,
        val speculativeSilenceMs: Long = 200L,
        val commitSilenceMs: Long = 500L,
        val extendedSilenceMs: Long = 800L,
        val fastCommitSilenceMs: Long = 300L,
        val maxUtteranceMs: Long = 20_000L,
    ) {
        init {
            require(privacy == Privacy.LOCAL_ONLY) { "Live ASR runs strictly on device." }
            require(fdIndex == 0 && sampleRateHz == 16_000) { "Expected one 16 kHz PCM stream." }
            require(vadThreshold in 0f..1f)
            require(partialIntervalMs > 0 && speculativeSilenceMs >= 0)
            require(fastCommitSilenceMs >= 0 && commitSilenceMs >= 0 && extendedSilenceMs >= 0)
            require(maxUtteranceMs > 0)
        }
    }

    fun isLiveAsrRequest(bundle: Bundle): Boolean {
        bundle.getString(KEY_TASK)?.let { return it == TASK_LIVE_ASR }
        val json = bundle.getString(InferenceWire.KEY_JSON) ?: return false
        if (json.length > TranscriptionWire.MAX_METADATA_BYTES || TASK_LIVE_ASR !in json) return false
        return runCatching { JSONObject(json).optString(KEY_TASK) == TASK_LIVE_ASR }.getOrDefault(false)
    }

    fun encodeRequest(req: LiveAsrRequest): Pair<Bundle, Array<ParcelFileDescriptor>> {
        val wire = WireRequest(
            sampleRateHz = req.sampleRateHz,
            modelId = req.modelId,
            language = req.language,
            vadThreshold = req.vadThreshold,
            partialIntervalMs = req.partialIntervalMs,
            speculativeSilenceMs = req.speculativeSilenceMs,
            commitSilenceMs = req.commitSilenceMs,
            extendedSilenceMs = req.extendedSilenceMs,
            fastCommitSilenceMs = req.fastCommitSilenceMs,
            maxUtteranceMs = req.maxUtteranceMs,
        )
        return Bundle().apply {
            putString(KEY_TASK, TASK_LIVE_ASR)
            putString(InferenceWire.KEY_JSON, encodeRequestJson(wire))
        } to arrayOf(req.pcm16kFd)
    }

    fun decodeRequest(bundle: Bundle, fds: Array<ParcelFileDescriptor>?): Pair<WireRequest, ParcelFileDescriptor> {
        val json = requireNotNull(bundle.getString(InferenceWire.KEY_JSON)) { "Missing live ASR payload." }
        val fd = requireNotNull(fds?.singleOrNull()) { "Live ASR requires exactly one PCM file descriptor." }
        return decodeRequestJson(json) to fd
    }

    fun encodeRequestJson(req: WireRequest): String {
        val json = JSONObject()
            .put("v", req.protocolVersion)
            .put(KEY_TASK, TASK_LIVE_ASR)
            .put("privacy", req.privacy.wire)
            .put("fd", req.fdIndex)
            .put("sampleRateHz", req.sampleRateHz)
            .put("modelId", req.modelId ?: JSONObject.NULL)
            .put("language", req.language)
            .put("vadThreshold", req.vadThreshold)
            .put("partialIntervalMs", req.partialIntervalMs)
            .put("speculativeSilenceMs", req.speculativeSilenceMs)
            .put("commitSilenceMs", req.commitSilenceMs)
            .put("extendedSilenceMs", req.extendedSilenceMs)
            .put("fastCommitSilenceMs", req.fastCommitSilenceMs)
            .put("maxUtteranceMs", req.maxUtteranceMs)
            .toString()
        require(json.toByteArray().size <= TranscriptionWire.MAX_METADATA_BYTES)
        return json
    }

    fun decodeRequestJson(json: String): WireRequest {
        require(json.toByteArray().size <= TranscriptionWire.MAX_METADATA_BYTES)
        val root = JSONObject(json)
        require(root.optString(KEY_TASK) == TASK_LIVE_ASR)
        require(root.optString("privacy", Privacy.LOCAL_ONLY.wire) == Privacy.LOCAL_ONLY.wire)
        val defaults = WireRequest()
        return WireRequest(
            protocolVersion = root.optInt("v", defaults.protocolVersion),
            fdIndex = root.optInt("fd", 0),
            sampleRateHz = root.optInt("sampleRateHz", defaults.sampleRateHz),
            modelId = if (root.isNull("modelId")) null else root.getString("modelId").takeIf { it.isNotBlank() },
            language = root.optString("language").ifBlank { "en" },
            vadThreshold = root.optDouble("vadThreshold", defaults.vadThreshold.toDouble()).toFloat(),
            partialIntervalMs = root.optLong("partialIntervalMs", defaults.partialIntervalMs),
            speculativeSilenceMs = root.optLong("speculativeSilenceMs", defaults.speculativeSilenceMs),
            commitSilenceMs = root.optLong("commitSilenceMs", defaults.commitSilenceMs),
            extendedSilenceMs = root.optLong("extendedSilenceMs", defaults.extendedSilenceMs),
            fastCommitSilenceMs = root.optLong("fastCommitSilenceMs", defaults.fastCommitSilenceMs),
            maxUtteranceMs = root.optLong("maxUtteranceMs", defaults.maxUtteranceMs),
        )
    }

    fun encodeEvent(ev: LiveAsrEvent): Bundle {
        val (type, payload) = encodeEventPayload(ev)
        return Bundle().apply {
            putString(InferenceWire.KEY_TYPE, type)
            if (payload != null) putString(InferenceWire.KEY_JSON, payload)
        }
    }

    fun encodeEventPayload(ev: LiveAsrEvent): Pair<String, String?> = when (ev) {
        is LiveAsrEvent.Ready -> TYPE_READY to JSONObject()
            .put("modelId", ev.modelId)
            .put("modelLabel", ev.modelLabel)
            .toString()
        is LiveAsrEvent.SpeechStart -> TYPE_SPEECH_START to JSONObject()
            .put("utteranceId", ev.utteranceId)
            .put("atMs", ev.atMs)
            .toString()
        is LiveAsrEvent.Partial -> TYPE_PARTIAL to JSONObject()
            .put("utteranceId", ev.utteranceId)
            .put("rev", ev.rev)
            .put("text", ev.text)
            .put("atMs", ev.atMs)
            .toString()
        is LiveAsrEvent.Speculative -> TYPE_SPECULATIVE to JSONObject()
            .put("utteranceId", ev.utteranceId)
            .put("rev", ev.rev)
            .put("text", ev.text)
            .put("atMs", ev.atMs)
            .toString()
        is LiveAsrEvent.Final -> TYPE_FINAL to JSONObject()
            .put("utteranceId", ev.utteranceId)
            .put("rev", ev.rev)
            .put("text", ev.text)
            .put("startMs", ev.startMs)
            .put("endMs", ev.endMs)
            .put("decodeMs", ev.decodeMs)
            .toString()
        is LiveAsrEvent.SpeechEnd -> TYPE_SPEECH_END to JSONObject()
            .put("utteranceId", ev.utteranceId)
            .put("atMs", ev.atMs)
            .toString()
        is LiveAsrEvent.Failed -> TYPE_FAILED to JSONObject()
            .put("code", ev.error.code.wire)
            .put("message", ev.error.message)
            .toString()
        LiveAsrEvent.Cancelled -> TYPE_CANCELLED to null
    }

    fun decodeEvent(bundle: Bundle): LiveAsrEvent? =
        decodeEventPayload(bundle.getString(InferenceWire.KEY_TYPE), bundle.getString(InferenceWire.KEY_JSON))

    fun decodeEventPayload(type: String?, payload: String?): LiveAsrEvent? {
        val o by lazy { JSONObject(payload ?: "{}") }
        return when (type) {
            TYPE_READY -> LiveAsrEvent.Ready(
                modelId = o.getString("modelId"),
                modelLabel = o.getString("modelLabel"),
            )
            TYPE_SPEECH_START -> LiveAsrEvent.SpeechStart(
                utteranceId = o.getLong("utteranceId"),
                atMs = o.getLong("atMs"),
            )
            TYPE_PARTIAL -> LiveAsrEvent.Partial(
                utteranceId = o.getLong("utteranceId"),
                rev = o.getInt("rev"),
                text = o.getString("text"),
                atMs = o.getLong("atMs"),
            )
            TYPE_SPECULATIVE -> LiveAsrEvent.Speculative(
                utteranceId = o.getLong("utteranceId"),
                rev = o.getInt("rev"),
                text = o.getString("text"),
                atMs = o.getLong("atMs"),
            )
            TYPE_FINAL -> LiveAsrEvent.Final(
                utteranceId = o.getLong("utteranceId"),
                rev = o.getInt("rev"),
                text = o.getString("text"),
                startMs = o.getLong("startMs"),
                endMs = o.getLong("endMs"),
                decodeMs = o.getLong("decodeMs"),
            )
            TYPE_SPEECH_END -> LiveAsrEvent.SpeechEnd(
                utteranceId = o.getLong("utteranceId"),
                atMs = o.getLong("atMs"),
            )
            TYPE_FAILED, InferenceWire.TYPE_FAILED -> LiveAsrEvent.Failed(
                InferenceError(InferenceErrorCode.fromWire(o.optString("code")), o.optString("message", "Live ASR failed.")),
            )
            TYPE_CANCELLED, InferenceWire.TYPE_CANCELLED -> LiveAsrEvent.Cancelled
            else -> null
        }
    }
}
