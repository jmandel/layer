package dev.mandel.layer.client.inference

import android.os.Bundle
import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.LiveVoiceEvent.*
import org.json.JSONArray
import org.json.JSONObject

object LiveVoiceWire {
    const val KEY_TASK = "task"
    const val TASK_LIVE_VOICE = "live_voice"

    data class WireRequest(
        val providerKind: String,
        val model: String = "",
        val voice: String = "",
        val instructions: String = "",
        val optionsJson: String = "{}",
    ) {
        init {
            require(providerKind == "gpt_live" || providerKind == "gemini_live")
        }
    }

    fun isLiveVoiceRequest(bundle: Bundle): Boolean {
        bundle.getString(KEY_TASK)?.let { return it == TASK_LIVE_VOICE }
        val json = bundle.getString(InferenceWire.KEY_JSON) ?: return false
        if (json.length > TranscriptionWire.MAX_METADATA_BYTES || TASK_LIVE_VOICE !in json) return false
        return runCatching { JSONObject(json).optString(KEY_TASK) == TASK_LIVE_VOICE }.getOrDefault(false)
    }

    fun encodeRequest(req: LiveVoiceRequest): Pair<Bundle, Array<ParcelFileDescriptor>> {
        val wire = WireRequest(req.providerKind, req.model, req.voice, req.instructions, req.optionsJson)
        return Bundle().apply {
            putString(KEY_TASK, TASK_LIVE_VOICE)
            putString(InferenceWire.KEY_JSON, encodeRequestJson(wire))
        } to req.fds()
    }

    fun decodeRequest(bundle: Bundle, fds: Array<ParcelFileDescriptor>?): LiveVoiceRequest {
        require(fds != null && fds.size == 3) { "Expected remote, agent and control pipes." }
        val req = decodeRequestJson(requireNotNull(bundle.getString(InferenceWire.KEY_JSON)))
        return LiveVoiceRequest(
            req.providerKind, req.model, req.voice, req.instructions, req.optionsJson, fds[0], fds[1], fds[2],
        )
    }

    fun encodeRequestJson(req: WireRequest): String = JSONObject()
        .put(KEY_TASK, TASK_LIVE_VOICE)
        .put("providerKind", req.providerKind)
        .put("model", req.model)
        .put("voice", req.voice)
        .put("instructions", req.instructions)
        .put("optionsJson", req.optionsJson)
        .toString().also { require(it.toByteArray().size <= TranscriptionWire.MAX_METADATA_BYTES) }

    fun decodeRequestJson(json: String): WireRequest {
        require(json.toByteArray().size <= TranscriptionWire.MAX_METADATA_BYTES)
        val o = JSONObject(json)
        require(o.getString(KEY_TASK) == TASK_LIVE_VOICE)
        return WireRequest(
            o.getString("providerKind"), o.optString("model"), o.optString("voice"),
            o.optString("instructions"), o.optString("optionsJson", "{}"),
        )
    }

    fun encodeEvent(event: LiveVoiceEvent): Bundle {
        val (type, payload) = encodeEventPayload(event)
        return Bundle().apply {
            putString(InferenceWire.KEY_TYPE, type)
            putString(InferenceWire.KEY_JSON, payload)
        }
    }

    fun decodeEvent(bundle: Bundle): LiveVoiceEvent? =
        decodeEventPayload(bundle.getString(InferenceWire.KEY_TYPE), bundle.getString(InferenceWire.KEY_JSON))

    fun encodeEventPayload(ev: LiveVoiceEvent): Pair<String, String> {
        val o = JSONObject()
        val type = when (ev) {
            is Ready -> {
                o.put("sessionId", ev.sessionId).put("model", ev.model).put("voice", ev.voice)
                "ready"
            }
            SpeechStarted -> "speech_started"
            is TranscriptDelta -> {
                o.put("utteranceId", ev.utteranceId).put("rev", ev.rev).put("speaker", ev.speaker)
                    .put("text", ev.text).put("status", ev.status).put("atMs", ev.atMs)
                "transcript_delta"
            }
            is DelegationRequested -> {
                o.put("requestId", ev.requestId).put("kind", ev.kind).put("summary", ev.summary).put("argsJson", ev.argsJson)
                "delegation_requested"
            }
            is ToolCancelled -> {
                o.put("requestIds", JSONArray(ev.requestIds))
                "tool_cancelled"
            }
            is ResumptionToken -> {
                o.put("token", ev.token)
                "resumption_token"
            }
            is Reconnecting -> {
                o.put("reason", ev.reason)
                "reconnecting"
            }
            is Failed -> {
                o.put("code", ev.error.code.wire).put("message", ev.error.message)
                "failed"
            }
            is Closed -> {
                o.put("reason", ev.reason)
                "closed"
            }
        }
        return "live_voice_$type" to o.toString()
    }

    fun decodeEventPayload(type: String?, payload: String?): LiveVoiceEvent? {
        val o by lazy { JSONObject(payload ?: "{}") }
        return when (type) {
            "live_voice_ready" -> Ready(o.getString("sessionId"), o.getString("model"), o.getString("voice"))
            "live_voice_speech_started" -> SpeechStarted
            "live_voice_transcript_delta" -> TranscriptDelta(
                o.getString("utteranceId"), o.getInt("rev"), o.getString("speaker"),
                o.getString("text"), o.getString("status"), o.getLong("atMs"),
            )
            "live_voice_delegation_requested" -> DelegationRequested(
                o.getString("requestId"), o.getString("kind"), o.getString("summary"), o.getString("argsJson"),
            )
            "live_voice_tool_cancelled" -> ToolCancelled(o.getJSONArray("requestIds").let { ids ->
                List(ids.length()) { ids.getString(it) }
            })
            "live_voice_resumption_token" -> ResumptionToken(o.getString("token"))
            "live_voice_reconnecting" -> Reconnecting(o.getString("reason"))
            "live_voice_failed", InferenceWire.TYPE_FAILED ->
                Failed(InferenceError(InferenceErrorCode.fromWire(o.optString("code")), o.optString("message")))
            "live_voice_closed" -> Closed(o.getString("reason"))
            InferenceWire.TYPE_CANCELLED -> Closed("cancelled")
            else -> null
        }
    }

    // Each command includes its line terminator for direct writes to the control pipe.
    fun encodeNote(text: String, urgency: String) =
        JSONObject().put("type", "note").put("text", text).put("urgency", urgency).toString() + "\n"

    fun encodeResolve(requestId: String, name: String, result: String, urgency: String) =
        JSONObject().put("type", "resolve").put("requestId", requestId).put("name", name)
            .put("result", result).put("urgency", urgency).toString() + "\n"

    fun encodePhase(phase: String) = JSONObject().put("type", "phase").put("phase", phase).toString() + "\n"

    fun encodeClose(reason: String) = JSONObject().put("type", "close").put("reason", reason).toString() + "\n"
}
