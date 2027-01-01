package dev.mandel.layer.helm.call

import dev.mandel.layer.helm.Entry
import dev.mandel.layer.helm.ToolRun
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
    val kind = d.optString("kind", "cascade").replace('_', '-')
    val tts = if (!d.has("tts")) TtsVoice.DEFAULT else {
        require(kind in setOf("fast-voice", "cascade", "direct", "this-chat", "script")) { "Live drivers cannot set tts" }
        requireNotNull(TtsVoice.entries.find { it != TtsVoice.RECORDED_CLONE && it.wire == d.opt("tts") }) {
            "Expected tts default, supertonic, zonos or saved-clone"
        }
    }
    return when (kind) {
        "fast-voice", "cascade" -> DriverConfig.Cascade(d.optString("modelSelector", ""),
            d.optDouble("voiceRate", 1.0).toFloat().also { require(it.isFinite() && it > 0) },
            prompt, d.flag("fillersEnabled") ?: true, tts)
        "direct", "this-chat", "script" -> DriverConfig.Script(tts)
        "gpt-live" -> DriverConfig.GptLive(d.optString("model"), d.optString("voice"), options, prompt)
        "gemini-live" -> DriverConfig.GeminiLive(d.optString("model"), d.optString("voice"), options, prompt)
        else -> error("Unknown call driver")
    }
}

private fun JSONObject.spec() = CallSpec(
    text("number"), text("goal"), strings("sharedFacts"), driver(), optString("displayLabel"),
    if (has("maxDurationSec")) number("maxDurationSec", 1, Int.MAX_VALUE.toLong()).toInt() else null,
    CallPhase.valueOf(optString("phase", "HUMAN").uppercase()),
    wakeOnRemoteFinal = flag("wakeOnRemoteFinal") ?: optJSONObject("driver")?.flag("wakeOnRemoteFinal"),
)

private fun JSONObject.attachSpec(): CallSpec {
    val mode = optString("mode", "listen").lowercase().replace('_', '-')
    require(mode == "listen" || mode == "speak") { "Expected mode listen or speak" }
    val listenOnly = mode == "listen"
    val driverConfig = if (listenOnly) {
        if (has("driver")) {
            val d = getJSONObject("driver")
            val kind = d.optString("kind", "direct").replace('_', '-')
            require(kind in setOf("direct", "this-chat", "script")) { "Listen mode does not use a speaking driver" }
        }
        DriverConfig.Script()
    } else driver()
    val control = if (listenOnly) AudioControl(monitor = false, localMic = true, agentOutput = false, agentListen = true)
        else AudioControl(monitor = false, localMic = false, agentOutput = true, agentListen = true)
    return CallSpec(
        number = "",
        goal = text("goal"),
        sharedFacts = strings("sharedFacts"),
        driver = driverConfig,
        displayLabel = optString("displayLabel"),
        maxDurationSec = if (has("maxDurationSec")) number("maxDurationSec", 1, Int.MAX_VALUE.toLong()).toInt() else null,
        phase = CallPhase.valueOf(optString("phase", "HUMAN").uppercase()),
        control = control,
        wakeOnRemoteFinal = flag("wakeOnRemoteFinal") ?: optJSONObject("driver")?.flag("wakeOnRemoteFinal"),
        attached = true,
    )
}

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

internal val DriverConfig.publicKind get() = when (this) {
    is DriverConfig.Script -> "direct"
    is DriverConfig.Cascade -> "fast-voice"
    else -> kind.replace('_', '-')
}

private fun CallSummary.info() = JSONObject().put("id", id).put("state", state.name)
    .put("attached", attached).put("mode", if (listenOnly) "listen" else "speak")
    .put("number", normalizedNumber).put("displayLabel", displayLabel).put("goal", goal)
    .put("driver", JSONObject().put("kind", driver.publicKind).put("tts", driver.tts?.wire))
    .put("driverState", driverState.name)
    .put("phase", phase.name).put("startedAt", startedAt).put("connectedAt", connectedAt).put("endedAt", endedAt).put("endReason", endReason)
    .put("maxDurationSec", maxDurationSec).put("control", JSONObject(control.json()))

/** Shared by every JS entry from one model response. */
internal class CallTurn(sequences: Map<String, Long>) {
    private val expected = sequences.toMutableMap()
    private data class RecordedCallOp(val op: String, val callId: String, val ok: Boolean, val interrupted: Boolean)
    private val operations = mutableMapOf<String, MutableList<RecordedCallOp>>()
    private val allowed = setOf("callSay", "callDtmf", "callSetPhase", "callHangup", "callDetach")
    private val blocked = mutableSetOf<String>()
    private var eligible = true

    fun preventYield() { eligible = false }

    fun expected(id: String) = expected[id]
    fun heard(id: String, sequence: Long) { expected[id] = sequence }

    suspend fun record(entryId: String, op: String, args: JSONObject, execute: suspend () -> String): String {
        val ops = operations.getOrPut(entryId) { mutableListOf() }
        val id = args.optString("id")
        try {
            val result = if (id in blocked && op in setOf("callSay", "callDtmf", "callHangup"))
                """{"ok":false,"interrupted":true,"reason":"previous_say_interrupted"}"""
            else execute()
            // Only inspect structured host receipts, never the program's printed text.
            val receipt = if ((op in allowed || op == "callStatus") && result.startsWith("{")) JSONObject(result) else null
            val ok = if (op == "callStatus") {
                id.isNotBlank() && receipt?.optString("id") == id && receipt.optString("state") == "ACTIVE" &&
                    !receipt.has("error") && receipt.optBoolean("ok", true)
            } else receipt?.optBoolean("ok") == true
            val recorded = RecordedCallOp(op, id, ok,
                receipt?.optBoolean("interrupted") == true)
            if (op == "callSay" && (!recorded.ok || recorded.interrupted)) blocked.add(id)
            if (op == "callListen") blocked.remove(id)
            ops.add(recorded)
            return result
        } catch (e: Throwable) {
            preventYield()
            throw e
        }
    }

    fun ended(entries: List<Entry>, wakes: (String) -> Boolean): Boolean {
        if (!eligible) return false
        val ops = entries.flatMap {
            if (it.tool?.state != ToolRun.State.DONE) return false
            val block = operations[it.id] ?: return false
            if (block.any { op -> op.op == "callStatus" }) {
                val id = block.first().callId
                if (block.any { op -> op.callId != id } ||
                    block.indexOfLast { op -> op.op == "callStatus" } >= block.indexOfFirst { op -> op.op == "callSay" })
                    return false
            }
            block
        }
        return ops.any { it.op == "callSay" || it.op == "callDtmf" } &&
            ops.all { (it.op in allowed || it.op == "callStatus") && it.ok && !it.interrupted && wakes(it.callId) }
    }
}

internal suspend fun CallManager.dispatchCall(
    chatId: String, authority: TurnAuthority, off: Set<Tools.Group>, op: String, a: JSONObject, turn: CallTurn? = null,
    originEntryId: String? = null,
): String {
    check(authority.coordinator && Tools.Group.CALLS !in off) { "Call tools unavailable" }
    val mine = allCalls.value.filter { it.chatId == chatId }
    when (op) {
        "callDial" -> {
            val row = requestCall(chatId, a.spec(), originEntryId)
            return JSONObject().put("id", row.id).put("state", row.state.name).toString()
        }
        "callAttach" -> {
            val row = requestAttach(chatId, a.attachSpec(), originEntryId)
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
        "callHangup" -> return when (hangup(id, automatic = true, force = a.opt("force") == true)) {
            HangupOutcome.ENDED -> """{"ok":true}"""
            HangupOutcome.DRAINING -> """{"ok":true,"reason":"already_ending"}"""
            HangupOutcome.CALLER_SPEAKING -> """{"ok":false,"reason":"caller_speaking","hint":"If a delegation is pending, resolve it with a SILENT call.answer and let the live voice continue. For continuous hold music or line noise only, use call.hangup(id, {force:true})."}"""
            HangupOutcome.PLAYBACK_PENDING -> """{"ok":false,"reason":"playback_pending"}"""
            HangupOutcome.OWNER_IN_CONTROL -> """{"ok":false,"reason":"owner_in_control"}"""
        }
        "callDetach" -> {
            detach(id)
            return """{"ok":true}"""
        }
        "callListen" -> {
            val timeout = if (a.has("timeoutMs")) a.number("timeoutMs", 1, 3_600_000) else 15_000L
            return scriptListen(id, timeout) { turn?.heard(id, it) }?.let { JSONObject.quote(it) } ?: "null"
        }
        "callSay" -> {
            val r = scriptSay(id, a.text("text"), turn?.expected(id))
            return JSONObject().put("ok", r.ok).put("interrupted", r.interrupted)
                .put("spokenText", r.spokenText).put("reason", r.reason).toString()
        }
        "callTestTone" -> {
            val r = testTone(id)
            return JSONObject().put("ok", r.ok).put("interrupted", r.interrupted).put("reason", r.reason).toString()
        }
        "callDtmf" -> {
            val receipt = scriptDtmf(id, a.text("digits").also { require(it.length <= 128) })
            return JSONObject().put("ok", !receipt.truncated).put("interrupted", receipt.truncated)
                .put("reason", receipt.reason?.name).toString()
        }
        else -> error("Unknown call operation")
    }
    return """{"ok":true}"""
}
