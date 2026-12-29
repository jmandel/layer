package dev.mandel.layer.inference.live

import dev.mandel.layer.client.inference.LiveVoiceEvent
import dev.mandel.layer.client.inference.LiveVoiceWire.WireRequest
import okhttp3.Request
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.Base64
import java.util.UUID

internal class GptLiveBridge(
    private val config: WireRequest,
    token: String,
    url: String = "wss://api.openai.com/v1/live/sessions",
    factory: WebSocket.Factory = voiceClient,
    emit: (LiveVoiceEvent) -> Unit,
) : LiveVoiceBridge(
    factory, Request.Builder().url(url).header("Authorization", "Bearer $token").build(),
    config.model.ifBlank { "gpt-live-1.2" }, config.voice.ifBlank { "marin" }, emit,
) {
    private val upsample = PcmLiveResampler(16_000, 24_000)
    private var muted = false

    private fun event(type: String) = json("type" to "session.$type", "event_id" to UUID.randomUUID().toString())

    override fun setup(): JSONObject {
        val session = json(
            "model" to model,
            "instructions" to config.instructions,
            "audio" to json(
                "format" to json("type" to "audio/pcm", "rate" to 24_000),
                "output" to json("voice" to voice),
            ),
            "delegation" to json("type" to "client"),
        )
        val options = runCatching { JSONObject(config.optionsJson) }.getOrNull()
        for (key in listOf("turn_detection", "input_audio_transcription", "output_audio_transcription",
            "temperature", "max_output_tokens", "reasoning", "language", "metadata")) {
            options?.opt(key)?.let { session.put(key, it) }
        }
        return event("start").put("session", session)
    }

    override fun audio(pcm: ByteArray): JSONObject =
        event("input_audio.append").put("audio", Base64.getEncoder().encodeToString(upsample.convert(pcm)))

    override fun message(o: JSONObject) {
        when (val type = o.optString("type")) {
            "session.started" -> started(o.optJSONObject("session")?.optString("id").orEmpty()
                .ifBlank { o.firstText("session_id", "id") })
            "session.output_audio.delta" -> play(o.firstText("delta", "audio"))
            "session.delegation.created", "delegation.created" -> delegation(o)
            "input_audio_buffer.speech_started", "session.input_audio.speech_started" -> {
                clearOutput()
                transcript("AGENT", "", final = true)
                emit(LiveVoiceEvent.SpeechStarted)
            }
            "session.closed" -> finish()
            "error", "session.error" -> {
                logWarn("gpt_live error: ${o.opt("error")}")
                fail()
            }
            else -> if (type.startsWith("session.input_audio_transcription.") ||
                type.startsWith("session.output_audio_transcription.") ||
                type.startsWith("conversation.item.") || type.startsWith("response.audio_transcript.")) {
                val item = o.optJSONObject("item") ?: o
                val final = type.substringAfterLast('.') in listOf("done", "completed", "created")
                val text = o.firstText("delta", "transcript", "text")
                    .ifEmpty { item.firstText("transcript", "text") }
                    .ifEmpty { item.optJSONArray("content").objects().joinToString("") { it.firstText("transcript", "text") } }
                val agent = type.startsWith("session.output") || type.startsWith("response.") ||
                    type.contains("output_audio") || item.optString("role") == "assistant"
                transcript(if (agent) "AGENT" else "REMOTE", text, final,
                    o.firstText("item_id", "utterance_id", "response_id").ifBlank { item.optString("id") })
            }
        }
    }

    private fun delegation(o: JSONObject) {
        val d = o.optJSONObject("delegation") ?: o
        val id = d.firstText("delegation_id", "id").ifBlank { o.firstText("delegation_id", "id") }
        val args = d.optJSONObject("arguments") ?: runCatching { JSONObject(d.getString("arguments")) }.getOrNull()
        val summary = d.firstText("prompt", "query", "summary")
            .ifBlank { args?.firstText("prompt", "query", "summary").orEmpty() }
            .ifBlank { d.optString("arguments") }
        emit(LiveVoiceEvent.DelegationRequested(id, "ask_helm", summary, (args ?: json("prompt" to summary)).toString()))
    }

    override fun control(o: JSONObject) {
        when (o.optString("type")) {
            "note", "resolve" -> {
                val resolve = o.getString("type") == "resolve"
                val text = o.getString(if (resolve) "result" else "text")
                val silent = !resolve && o.optString("urgency") == "SILENT"
                val command = event(if (silent) "thinking.append" else "commentary.append")
                    .put("text", text).put("content", text)
                if (resolve) command.put("delegation_id", o.getString("requestId"))
                send(command)
            }
            "phase" -> {
                val phase = o.getString("phase")
                if (muted != (phase == "HOLD")) {
                    muted = phase == "HOLD"
                    send(event(if (muted) "input_audio.mute" else "input_audio.unmute"))
                }
                send(event("instructions.append").put("text", "Call phase: $phase").put("content", "Call phase: $phase"))
            }
        }
    }

    override fun beforeClose() = send(event("close"))
}
