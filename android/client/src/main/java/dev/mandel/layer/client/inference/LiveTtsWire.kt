package dev.mandel.layer.client.inference

import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.json.JSONObject

object LiveTtsWire {
    const val KEY_TASK = "task"
    const val TASK_LIVE_TTS = "live_tts"
    const val MAX_TEXT_CHARS = 4_000
    const val TYPE_READY = "live_tts_ready"
    const val TYPE_COMPLETED = "live_tts_completed"
    const val TYPE_FAILED = "live_tts_failed"
    const val TYPE_CANCELLED = "live_tts_cancelled"

    data class WireRequest(
        val text: String,
        val modelId: String? = null,
        val speakerId: Int = 3,
        val speed: Float = 1.25f,
        val numSteps: Int = 6,
        val language: String = "en",
        val warmUp: Boolean = false,
        val protocolVersion: Int = InferenceWire.TTS_PROTOCOL_VERSION,
        val privacy: Privacy = Privacy.LOCAL_ONLY,
        val fdIndex: Int = 0,
        val sampleRateHz: Int = 16_000,
        val voice: LiveTtsVoice = LiveTtsVoice.BUILT_IN,
        val savedVoiceId: String? = null,
        val referencePcm16kFd: ParcelFileDescriptor? = null,
    ) {
        init {
            require(savedVoiceId == null || voice == LiveTtsVoice.SAVED_CLONE)
            require(privacy == Privacy.LOCAL_ONLY) { "Speech synthesis runs strictly on device." }
            require(fdIndex == 0 && sampleRateHz == 16_000)
            require(text.length <= MAX_TEXT_CHARS && (warmUp || text.isNotBlank()))
            require(speakerId in 0..9)
            require(speed in 0.5f..2.0f)
            require(numSteps in 1..20)
        }
    }

    fun isLiveTtsRequest(bundle: Bundle): Boolean {
        bundle.getString(KEY_TASK)?.let { return it == TASK_LIVE_TTS }
        val json = bundle.getString(InferenceWire.KEY_JSON) ?: return false
        if (json.length > TranscriptionWire.MAX_METADATA_BYTES || TASK_LIVE_TTS !in json) return false
        return runCatching { JSONObject(json).optString(KEY_TASK) == TASK_LIVE_TTS }.getOrDefault(false)
    }

    fun encodeRequest(req: LiveTtsRequest): Pair<Bundle, Array<ParcelFileDescriptor>> {
        val wire = WireRequest(req.text, req.modelId, req.speakerId, req.speed, req.numSteps, req.language, req.warmUp,
            voice = req.voice, savedVoiceId = req.savedVoiceId, referencePcm16kFd = req.referencePcm16kFd)
        require((req.voice == LiveTtsVoice.REFERENCE) == (req.referencePcm16kFd != null))
        return Bundle().apply {
            putString(KEY_TASK, TASK_LIVE_TTS)
            putString(InferenceWire.KEY_JSON, encodeRequestJson(wire))
        } to listOfNotNull(req.pcm16kFd, req.referencePcm16kFd).toTypedArray()
    }

    fun decodeRequest(bundle: Bundle, fds: Array<out ParcelFileDescriptor?>?): Pair<WireRequest, ParcelFileDescriptor> {
        val json = requireNotNull(bundle.getString(InferenceWire.KEY_JSON))
        val req = decodeRequestJson(json)
        val count = if (req.voice == LiveTtsVoice.REFERENCE) 2 else 1
        require(fds != null && fds.size == count) { "Expected $count PCM descriptors." }
        val reference = if (count == 2) requireNotNull(fds[1]) else null
        return req.copy(referencePcm16kFd = reference) to requireNotNull(fds[0])
    }

    fun encodeRequestJson(req: WireRequest): String = JSONObject()
        .put("v", req.protocolVersion)
        .put(KEY_TASK, TASK_LIVE_TTS)
        .put("privacy", req.privacy.wire)
        .put("fd", req.fdIndex)
        .put("sampleRateHz", req.sampleRateHz)
        .put("text", req.text)
        .put("modelId", req.modelId ?: JSONObject.NULL)
        .put("speakerId", req.speakerId)
        .put("speed", req.speed.toDouble())
        .put("numSteps", req.numSteps)
        .put("language", req.language)
        .put("warmUp", req.warmUp)
        .put("voice", req.voice.wire)
        .put("savedVoiceId", req.savedVoiceId)
        .toString().also { require(it.toByteArray().size <= TranscriptionWire.MAX_METADATA_BYTES) }

    fun decodeRequestJson(json: String): WireRequest {
        require(json.toByteArray().size <= TranscriptionWire.MAX_METADATA_BYTES)
        val root = JSONObject(json)
        require(root.getString(KEY_TASK) == TASK_LIVE_TTS)
        require(root.optString("privacy") == Privacy.LOCAL_ONLY.wire)
        return WireRequest(
            voice = if (!root.has("voice")) LiveTtsVoice.BUILT_IN else
                requireNotNull(LiveTtsVoice.entries.find { it.wire == root.opt("voice") }) { "Unknown speech voice." },
            savedVoiceId = if (root.isNull("savedVoiceId")) null else root.getString("savedVoiceId"),
            text = root.get("text") as String,
            modelId = if (root.isNull("modelId")) null else root.getString("modelId"),
            speakerId = root.getInt("speakerId"),
            speed = root.getDouble("speed").toFloat(),
            numSteps = root.getInt("numSteps"),
            language = root.getString("language"),
            warmUp = root.getBoolean("warmUp"),
            protocolVersion = root.getInt("v"),
            fdIndex = root.getInt("fd"),
            sampleRateHz = root.getInt("sampleRateHz"),
        )
    }

    fun encodeEvent(ev: LiveTtsEvent): Bundle {
        val (type, payload) = encodeEventPayload(ev)
        return Bundle().apply {
            putString(InferenceWire.KEY_TYPE, type)
            if (payload != null) putString(InferenceWire.KEY_JSON, payload)
        }
    }

    fun encodeEventPayload(ev: LiveTtsEvent): Pair<String, String?> = when (ev) {
        is LiveTtsEvent.Ready -> TYPE_READY to JSONObject()
            .put("modelId", ev.modelId).put("modelLabel", ev.modelLabel).put("sampleRateHz", ev.sampleRateHz).toString()
        is LiveTtsEvent.Completed -> TYPE_COMPLETED to JSONObject()
            .put("samples", ev.samples).put("synthMs", ev.synthMs).toString()
        is LiveTtsEvent.Failed -> TYPE_FAILED to JSONObject()
            .put("code", ev.error.code.wire).put("message", ev.error.message).toString()
        LiveTtsEvent.Cancelled -> TYPE_CANCELLED to null
    }

    fun decodeEvent(bundle: Bundle): LiveTtsEvent? =
        decodeEventPayload(bundle.getString(InferenceWire.KEY_TYPE), bundle.getString(InferenceWire.KEY_JSON))

    fun decodeEventPayload(type: String?, payload: String?): LiveTtsEvent? {
        val o by lazy { JSONObject(payload ?: "{}") }
        return when (type) {
            TYPE_READY -> LiveTtsEvent.Ready(o.getString("modelId"), o.getString("modelLabel"), o.getInt("sampleRateHz"))
            TYPE_COMPLETED -> LiveTtsEvent.Completed(o.getLong("samples"), o.getLong("synthMs"))
            TYPE_FAILED, InferenceWire.TYPE_FAILED -> LiveTtsEvent.Failed(
                InferenceError(InferenceErrorCode.fromWire(o.optString("code")), o.optString("message")),
            )
            TYPE_CANCELLED, InferenceWire.TYPE_CANCELLED -> LiveTtsEvent.Cancelled
            else -> null
        }
    }
}
