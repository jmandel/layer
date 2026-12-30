package dev.mandel.layer.inference.live

import dev.mandel.layer.client.inference.LiveVoiceEvent
import dev.mandel.layer.client.inference.LiveVoiceWire.WireRequest
import okhttp3.Request
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.Base64

private const val ENDPOINT = "wss://generativelanguage.googleapis.com/ws/" +
    "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

private fun normalizedModel(model: String) =
    "models/" + model.ifBlank { "gemini-4-live" }.removePrefix("models/")

private val rateParameter = Regex(";\\s*rate\\s*=\\s*(\\d{1,6})\\s*(?:;|$)", RegexOption.IGNORE_CASE)

/** Gemini documents 24 kHz output, so that is what a MIME type without a rate means. */
internal fun pcmRate(mimeType: String): Int =
    rateParameter.find(mimeType)?.groupValues?.get(1)?.toInt() ?: PROVIDER_RATE

internal class GeminiLiveBridge(
    private val config: WireRequest,
    apiKey: String,
    url: String = ENDPOINT,
    factory: WebSocket.Factory = voiceClient,
) : LiveVoiceBridge(
    factory, Request.Builder().url(url).build().let { base ->
        base.newBuilder().url(base.url.newBuilder().setQueryParameter("key", apiKey).build()).build()
    },
    normalizedModel(config.model), config.voice.ifBlank { "Aoede" },
) {
    private var handle: String? = null

    // Interleaving text with an outstanding tool response can stall Gemini's audio turns.
    private val pendingToolCalls = linkedMapOf<String, String>()
    private val deferredControls = ArrayDeque<JSONObject>()

    private fun flushControls() {
        if (pendingToolCalls.isNotEmpty() || hasTurnAudio) return
        while (deferredControls.isNotEmpty()) control(deferredControls.removeFirst())
    }

    private fun tool(name: String, description: String, parameter: String) = json(
        "name" to name,
        "description" to description,
        "behavior" to "NON_BLOCKING",
        "parameters" to json(
            "type" to "OBJECT",
            "properties" to json(parameter to json("type" to "STRING")),
            "required" to array(parameter),
        ),
    )

    override fun setup() = json("setup" to json(
        "model" to model,
        "generationConfig" to json(
            "responseModalities" to array("AUDIO"),
            "speechConfig" to json("voiceConfig" to json("prebuiltVoiceConfig" to json("voiceName" to voice))),
        ),
        "systemInstruction" to json("parts" to array(json("text" to config.instructions))),
        "tools" to array(json("functionDeclarations" to array(
            tool("ask_helm", "Ask the supervisor for help or information.", "prompt"),
            tool("send_dtmf", "Send keypad digits to the caller.", "digits"),
            tool("end_call", "End the phone call and explain why.", "reason"),
        ))),
        "inputAudioTranscription" to JSONObject(),
        "outputAudioTranscription" to JSONObject(),
        "contextWindowCompression" to json("slidingWindow" to JSONObject()),
        "sessionResumption" to JSONObject().put("handle", handle),
    ).also { setup ->
        applyOptions(config.optionsJson, setup) { key, value ->
            when (key) {
                "generationConfig", "generationConfig.thinkingConfig",
                "realtimeInputConfig", "realtimeInputConfig.automaticActivityDetection" -> value is JSONObject
                "generationConfig.thinkingConfig.thinkingLevel" ->
                    value is String && value in setOf("MINIMAL", "LOW", "MEDIUM", "HIGH")
                "realtimeInputConfig.automaticActivityDetection.startOfSpeechSensitivity" ->
                    value == "START_SENSITIVITY_HIGH" || value == "START_SENSITIVITY_LOW"
                "realtimeInputConfig.automaticActivityDetection.endOfSpeechSensitivity" ->
                    value == "END_SENSITIVITY_HIGH" || value == "END_SENSITIVITY_LOW"
                "realtimeInputConfig.automaticActivityDetection.prefixPaddingMs",
                "realtimeInputConfig.automaticActivityDetection.silenceDurationMs" -> value is Int && value >= 0
                else -> false
            }
        }
    })

    override fun audio(pcm: ByteArray) = json("realtimeInput" to json("audio" to json(
        "mimeType" to "audio/pcm;rate=16000",
        "data" to Base64.getEncoder().encodeToString(pcm),
    )))

    override fun onInputEof() = send(json("realtimeInput" to json("audioStreamEnd" to true)))

    override fun keepAlive() = send(audio(ByteArray(1280)))

    override fun message(o: JSONObject) {
        if (o.has("error")) {
            logWarn("gemini error: ${o.opt("error")}")
            return fail()
        }
        if (o.has("setupComplete")) {
            // Replay older controls before started() drains those queued during reconnect.
            flushControls()
            started(o.optJSONObject("setupComplete")?.optString("sessionId").orEmpty())
        }
        o.optJSONObject("serverContent")?.let { content ->
            if (content.optBoolean("interrupted")) {
                bargeIn()
                flushControls()
            }
            val inText = content.optJSONObject("inputTranscription")?.optString("text").orEmpty()
            val outText = content.optJSONObject("outputTranscription")?.optString("text").orEmpty()
            var playedAudio = false
            for (part in content.optJSONObject("modelTurn")?.optJSONArray("parts").objects()) {
                val data = part.optJSONObject("inlineData") ?: continue
                val mime = data.optString("mimeType")
                if (mime.startsWith("audio/pcm")) {
                    play(data.getString("data"), pcmRate(mime))
                    playedAudio = true
                }
            }
            if (inText.isNotEmpty()) {
                transcript("AGENT", "", final = true)
                transcript("REMOTE", inText)
            }
            if (playedAudio || outText.isNotEmpty()) {
                transcript("REMOTE", "", final = true)
            }
            if (outText.isNotEmpty()) {
                transcript("AGENT", outText)
            }
            if (hasTurnAudio && (content.optBoolean("generationComplete") || content.optBoolean("turnComplete"))) {
                turnEnd()
                flushControls()
            }
            if (content.optBoolean("turnComplete")) {
                transcript("REMOTE", "", final = true)
                transcript("AGENT", "", final = true)
            }
        }
        for (call in o.optJSONObject("toolCall")?.optJSONArray("functionCalls").objects()) {
            val name = call.getString("name")
            if (name !in setOf("ask_helm", "send_dtmf", "end_call")) continue
            val args = call.optJSONObject("args") ?: JSONObject()
            val summary = args.firstText("prompt", "query", "summary", "digits", "reason").ifBlank { args.toString() }
            val id = call.getString("id")
            pendingToolCalls[id] = name
            emit(LiveVoiceEvent.DelegationRequested(id, name, summary, args.toString()))
        }
        o.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            val cancelled = List(ids.length()) { ids.getString(it) }
            pendingToolCalls.keys.removeAll(cancelled.toSet())
            emit(LiveVoiceEvent.ToolCancelled(cancelled))
            flushControls()
        }
        o.optJSONObject("sessionResumptionUpdate")?.firstText("newHandle")?.takeIf { it.isNotBlank() }?.let {
            handle = it
            emit(LiveVoiceEvent.ResumptionToken(it))
        }
        if (o.has("goAway")) {
            transcript("REMOTE", "", final = true)
            transcript("AGENT", "", final = true)
            if (hasTurnAudio) turnEnd()
            resetOutputResampler()
            // IDs belong to this socket. Helm retains lookups and tone playback across the refresh.
            val endings = pendingToolCalls.filterValues { it == "end_call" }.keys.toList()
            pendingToolCalls.clear()
            if (endings.isNotEmpty()) {
                emit(LiveVoiceEvent.ToolCancelled(endings))
                deferredControls.addLast(json("type" to "note", "urgency" to "INTERRUPT",
                    "text" to "Connection refreshed before hangup. If the goodbye is finished, call end_call again."))
            }
            reconnect()
        }
    }

    override fun control(o: JSONObject) {
        val type = o.optString("type")
        val interrupt = type == "note" && o.optString("urgency") == "INTERRUPT"
        if ((type == "note" || type == "phase") &&
            (pendingToolCalls.isNotEmpty() || (hasTurnAudio && !interrupt))) {
            deferredControls.addLast(o)
            return
        }
        val urgency = when (o.optString("urgency")) {
            "INTERRUPT" -> "INTERRUPT"
            "WHEN_IDLE" -> "WHEN_IDLE"
            else -> "SILENT"
        }
        when (type) {
            "resolve" -> {
                val id = o.getString("requestId")
                if (id !in pendingToolCalls) {
                    if (o.getString("name") != "end_call") control(json(
                        "type" to "note", "text" to o.getString("result"),
                        "urgency" to if (urgency == "INTERRUPT") "WHEN_IDLE" else urgency,
                    ))
                    return
                }
                send(json("toolResponse" to json("functionResponses" to array(json(
                    "id" to id,
                    "name" to o.getString("name"),
                    "response" to json("result" to o.getString("result")),
                    "scheduling" to urgency,
                )))))
                pendingToolCalls.remove(id)
                flushControls()
            }
            "note" -> note("[Supervisor note] " + o.getString("text"), interrupt)
            "phase" -> note("Call phase: " + o.getString("phase"), false)
        }
    }

    private fun note(text: String, interrupt: Boolean) {
        // An open clientContent turn prevents VAD from closing the streaming audio turn.
        if (interrupt) send(json("clientContent" to json(
            "turns" to array(json("role" to "user", "parts" to array(json("text" to text)))),
            "turnComplete" to true,
        ))) else send(json("realtimeInput" to json("text" to text)))
    }
}
