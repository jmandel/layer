package dev.mandel.layer.helm.call

import dev.mandel.layer.helm.Tools
import dev.mandel.layer.helm.TurnAuthority
import dev.mandel.layer.helm.number
import dev.mandel.layer.helm.text
import org.json.JSONArray
import org.json.JSONObject

private fun JSONObject.strings(key: String): List<String> {
    if (!has(key)) return emptyList()
    val array = getJSONArray(key)
    return List(array.length()) { array.get(it) as? String ?: error("Expected strings in $key") }
}

private fun JSONObject.flag(key: String): Boolean? =
    if (!has(key)) null else get(key) as? Boolean ?: error("Expected boolean $key")

private fun JSONObject.driver(): DriverConfig {
    val d = if (has("driver")) getJSONObject("driver") else JSONObject()
    val prompt = d.optString("systemPrompt").ifBlank { d.optString("instructions") }
    val options = d.opt("options")?.toString() ?: "{}"
    return when (d.optString("kind", "cascade").replace('_', '-')) {
        "fast-voice", "cascade" -> DriverConfig.Cascade(d.optString("modelSelector", ""),
            d.optDouble("voiceRate", 1.0).toFloat().also { require(it.isFinite() && it > 0) },
            prompt, d.flag("fillersEnabled") ?: true)
        "direct", "this-chat", "script" -> DriverConfig.Script
        "gpt-live" -> DriverConfig.GptLive(d.optString("model"), d.optString("voice"), options, prompt)
        "gemini-live" -> DriverConfig.GeminiLive(d.optString("model"), d.optString("voice"), options, prompt)
        else -> error("Unknown call driver")
    }
}

private fun JSONObject.spec() = CallSpec(
    text("number"), text("goal"), strings("sharedFacts"), driver(), optString("displayLabel"),
    if (has("maxDurationSec")) number("maxDurationSec", 1, Int.MAX_VALUE.toLong()).toInt() else 600,
    CallPhase.valueOf(optString("phase", "HUMAN").uppercase()),
    wakeOnRemoteFinal = flag("wakeOnRemoteFinal") ?: optJSONObject("driver")?.flag("wakeOnRemoteFinal"),
)

private fun JSONObject.peer(): VirtualPeerSpec = when (optString("kind", "scripted")) {
    "echo" -> VirtualPeerSpec.Echo
    "scripted" -> {
        val routes = if (has("dtmfRoutes")) getJSONObject("dtmfRoutes") else JSONObject()
        VirtualPeerSpec.Scripted(text("greeting"), routes.keys().asSequence().associateWith { routes.text(it) },
            strings("turns"), if (has("holdSec")) number("holdSec", 0, 3600).toInt() else 0)
    }
    "persona" -> VirtualPeerSpec.Persona(text("name"), text("systemPrompt"), text("openingLine"),
        opt("ivrPrompt") as? String, opt("ivrAcceptDigit") as? String)
    else -> error("Unknown test line kind")
}

private fun VirtualLineInfo.info() = JSONObject().put("number", number).put("label", label).put("builtIn", builtIn)

private fun CallSummary.info() = JSONObject().put("id", id).put("state", state.name)
    .put("number", normalizedNumber).put("displayLabel", displayLabel).put("goal", goal)
    .put("driver", JSONObject().put("kind", when (driver) {
        DriverConfig.Script -> "direct"
        is DriverConfig.Cascade -> "fast-voice"
        else -> driver.kind.replace('_', '-')
    })).put("driverState", driverState.name)
    .put("phase", phase.name).put("startedAt", startedAt).put("endedAt", endedAt).put("endReason", endReason)
    .put("maxDurationSec", maxDurationSec).put("control", JSONObject(control.json()))

internal suspend fun CallManager.dispatchCall(
    chatId: String, authority: TurnAuthority, off: Set<Tools.Group>, op: String, a: JSONObject,
): String {
    check(authority.coordinator && Tools.Group.CALLS !in off) { "Call tools unavailable" }
    val mine = allCalls.value.filter { it.chatId == chatId }
    when (op) {
        "callDial" -> {
            val row = requestCall(chatId, a.spec())
            return JSONObject().put("id", row.id).put("state", row.state.name).toString()
        }
        "callList" -> return JSONArray(mine.map { it.info() }).toString()
        "callTestDirectory" -> return JSONArray(exchange.directory().map { it.info() }).toString()
        "callAllocateTestLine" -> return exchange.allocate(a.optString("label", "Test line"), a.peer(),
            if (a.has("number")) a.text("number") else null).info().toString()
        "callReleaseTestLine" -> return exchange.release(a.text("number")).toString()
    }
    val id = a.text("id")
    require(mine.any { it.id == id }) { "Unknown call in this chat" }
    fun urgency() = Urgency.valueOf(a.optString("urgency", "WHEN_IDLE").uppercase())
    when (op) {
        "callStatus" -> {
            val state = checkNotNull(detail(id).value)
            return state.summary.info().put("durationSec", meters(id).value.durationSec)
                .put("delegations", JSONArray(state.delegations.map {
                    JSONObject().put("requestId", it.requestId).put("kind", it.kind).put("summary", it.summary)
                })).toString()
        }
        "callTranscript" -> {
            val since = if (a.has("sinceRev")) a.number("sinceRev", -1, Int.MAX_VALUE.toLong()) else -1L
            return JSONArray(checkNotNull(detail(id).value).entries.filter { it.rev > since }.map {
                JSONObject().put("utteranceId", it.utteranceId).put("rev", it.rev).put("speaker", it.speaker.name)
                    .put("status", it.status.name).put("text", it.text).put("atMs", it.atMs)
            }).toString()
        }
        "callNote" -> whisper(id, a.text("text"), urgency(), fromOwner = false)
        "callAnswer" -> answerDelegation(id, a.text("requestId"), a.text("text"), urgency())
        "callSetPhase" -> setPhase(id, CallPhase.valueOf(a.text("phase").uppercase()))
        "callHangup" -> hangup(id)
        "callListen" -> {
            val timeout = if (a.has("timeoutMs")) a.number("timeoutMs", 1, 3_600_000) else 15_000L
            return scriptListen(id, timeout)?.let { JSONObject.quote(it) } ?: "null"
        }
        "callSay" -> scriptSay(id, a.text("text"))
        "callDtmf" -> scriptDtmf(id, a.text("digits").also { require(it.length <= 128) })
        else -> error("Unknown call operation")
    }
    return """{"ok":true}"""
}
