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
) : LiveVoiceBridge(
    factory, Request.Builder().url(url).header("Authorization", "Bearer $token").build(),
    config.model.ifBlank { "gpt-live-1.2" }, config.voice.ifBlank { "marin" },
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
        applyOptions(config.optionsJson, session) { key, value ->
            key == "speech_eagerness" && value is String && value in setOf("low", "medium", "high")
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
            "session.input_transcript.delta", "session.input_audio_transcription.delta",
            "session.output_transcript.delta", "session.output_audio_transcription.delta" ->
                caption(o, type.startsWith("session.output"))
            "session.closed" -> finish()
            "error", "session.error" -> {
                val error = o.optJSONObject("error")
                val clientId = o.firstText("client_event_id").ifBlank { error?.firstText("client_event_id").orEmpty() }
                logWarn("gpt_live $type (ready=$ready) error.code=${error?.firstText("code")} " +
                    "error.param=${error?.firstText("param")} client_event_id=$clientId")
                if (!ready) fail()
            }
        }
    }

    // Full duplex: audio and caption arrival order alone say nothing about a handoff.
    private val captionEnds = mutableMapOf<String, Long>()

    private fun caption(o: JSONObject, output: Boolean) {
        val text = o.firstText("delta", "transcript", "text")
        if (text.isEmpty()) return
        val speaker = if (output) "AGENT" else "REMOTE"
        val other = if (output) "REMOTE" else "AGENT"
        val start = o.optLong("start_ms", -1)
        fun close(who: String) {
            transcript(who, "", final = true)
            captionEnds.remove(who)
        }
        captionEnds[other]?.let { if (start - it >= 350L) close(other) }
        captionEnds[speaker]?.let { if (start - it >= 1_000L) close(speaker) }
        transcript(speaker, text)
        val end = o.optLong("end_ms", -1)
        if (end >= 0 && end >= start) captionEnds[speaker] = maxOf(end, captionEnds[speaker] ?: 0)
        else captionEnds.remove(speaker)
    }

    private fun delegation(o: JSONObject) {
        val d = o.optJSONObject("delegation") ?: o
        val id = d.firstText("delegation_id", "id").ifBlank { o.firstText("delegation_id", "id") }
        val target = d.firstText("target").ifBlank { o.firstText("target") }
        if (id.isBlank() || target.isNotBlank() && target != "client") return
        val summary = d.firstText("prompt", "query", "summary")
            .ifBlank { o.firstText("prompt", "query", "summary") }
        val args = if (summary.isBlank()) JSONObject() else json("prompt" to summary)
        emit(LiveVoiceEvent.DelegationRequested(id, "ask_helm", summary, args.toString()))
    }

    // Keep whitespace so consecutive appends reconstruct the exact text. Only split
    // inside a word when it cannot fit by itself, always between Unicode code points.
    private fun append(type: String, text: String, delegationId: String? = null) {
        var start = 0
        do {
            var end = start
            var boundary = start
            var bytes = 0
            while (end < text.length) {
                val cp = text.codePointAt(end)
                bytes += when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                if (bytes > 1_200) break
                end += Character.charCount(cp)
                if (Character.isWhitespace(cp)) boundary = end
            }
            if (end < text.length && boundary > start && !text[end].isWhitespace()) end = boundary
            send(event(type).put("content", text.substring(start, end))
                .put("delegation_id", delegationId ?: JSONObject.NULL))
            start = end
        } while (start < text.length)
    }

    override fun control(o: JSONObject) {
        when (o.optString("type")) {
            "note", "resolve" -> {
                val resolve = o.getString("type") == "resolve"
                val text = o.getString(if (resolve) "result" else "text")
                val silent = o.optString("urgency") == "SILENT"
                val type = when {
                    silent -> "thinking.append"
                    resolve -> "commentary.append"
                    else -> "instructions.append"
                }
                append(type, text, if (resolve) o.getString("requestId") else null)
            }
            "phase" -> {
                val phase = o.getString("phase")
                if (muted != (phase == "HOLD")) {
                    muted = phase == "HOLD"
                    send(event(if (muted) "input_audio.mute" else "input_audio.unmute"))
                }
                append("instructions.append", "Call phase: $phase")
            }
        }
    }

    override fun beforeClose() = send(event("close"))
}
