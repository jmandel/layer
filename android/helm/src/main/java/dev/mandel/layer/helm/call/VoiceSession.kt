package dev.mandel.layer.helm.call

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

data class CallSpec(
    val number: String, val goal: String, val sharedFacts: List<String> = emptyList(),
    val driver: DriverConfig = DriverConfig.Cascade("fast-local"), val displayLabel: String = "",
    val maxDurationSec: Int = 600, val phase: CallPhase = CallPhase.HUMAN,
    val control: AudioControl = AudioControl(), val wakeOnRemoteFinal: Boolean? = null,
)

data class CallSummary(
    val id: String, val chatId: String, val number: String, val normalizedNumber: String,
    val displayLabel: String, val goal: String, val sharedFacts: List<String>,
    val driver: DriverConfig, val state: CallState, val driverState: DriverState,
    val phase: CallPhase, val control: AudioControl, val startedAt: Long,
    val endedAt: Long?, val endReason: String?, val maxDurationSec: Int,
)

internal val CallSummary.ongoing get() = state != CallState.ENDED && state != CallState.AWAITING_OWNER

data class DelegationRequest(val requestId: String, val kind: String, val summary: String, val argsJson: String)

data class CallDetailState(
    val summary: CallSummary, val grant: DialGrant? = null,
    val entries: List<TranscriptEntry> = emptyList(), val delegations: List<DelegationRequest> = emptyList(),
    val rxLevel: Float = 0f, val txLevel: Float = 0f, val durationSec: Long = 0,
)

internal val DriverConfig.kind get() = when (this) {
    DriverConfig.Script -> "script"
    is DriverConfig.Cascade -> "cascade"
    is DriverConfig.GptLive -> "gpt_live"
    is DriverConfig.GeminiLive -> "gemini_live"
    is DriverConfig.OpenAiRealtime -> "openai_realtime"
}

internal fun DriverConfig.json(): String {
    fun live(model: String, voice: String, options: String) =
        JSONObject().put("model", model).put("voice", voice).put("options", options)
    return when (this) {
        DriverConfig.Script -> JSONObject()
        is DriverConfig.Cascade -> JSONObject().put("modelSelector", modelSelector)
            .put("voiceRate", voiceRate.toDouble()).put("systemPrompt", systemPrompt).put("fillers", fillersEnabled)
        is DriverConfig.GptLive -> live(model, voice, optionsJson)
        is DriverConfig.GeminiLive -> live(model, voice, optionsJson)
        is DriverConfig.OpenAiRealtime -> live(model, voice, optionsJson)
    }.toString()
}

internal fun decodeDriver(kind: String, json: String): DriverConfig = with(JSONObject(json)) {
    when (kind) {
        "script" -> DriverConfig.Script
        "cascade" -> DriverConfig.Cascade(getString("modelSelector"), getDouble("voiceRate").toFloat(),
            getString("systemPrompt"), getBoolean("fillers"))
        "gpt_live" -> DriverConfig.GptLive(getString("model"), getString("voice"), getString("options"))
        "gemini_live" -> DriverConfig.GeminiLive(getString("model"), getString("voice"), getString("options"))
        "openai_realtime" -> DriverConfig.OpenAiRealtime(getString("model"), getString("voice"), getString("options"))
        else -> error("Unknown voice driver")
    }
}

internal fun AudioControl.json() = JSONObject().put("monitor", monitor).put("localMic", localMic)
    .put("agentOutput", agentOutput).put("agentListen", agentListen).toString()

internal fun decodeControl(json: String) = with(JSONObject(json)) {
    AudioControl(getBoolean("monitor"), getBoolean("localMic"), getBoolean("agentOutput"), getBoolean("agentListen"))
}

/** Mutations are serialized by lock. The watchdog also covers transport setup. */
internal class VoiceSession(val detail: MutableStateFlow<CallDetailState?>, val wakeOnRemoteFinal: Boolean?) {
    val lock = Mutex()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val broker = CallToolBroker()
    val current get() = checkNotNull(detail.value)
    val summary get() = current.summary
    var transport: CallTransport? = null
    var driver: ConversationDriver? = null
    var sink: InterruptibleAudioSink? = null
    @Volatile var rx = 0f

    fun startClock(timeout: suspend () -> Unit) {
        val start = System.nanoTime()
        scope.launch {
            delay(summary.maxDurationSec * 1000L)
            timeout()
        }
        scope.launch {
            while (isActive) {
                delay(80)
                lock.withLock {
                    detail.value = current.copy(rxLevel = rx, txLevel = sink?.level?.value ?: 0f,
                        durationSec = (System.nanoTime() - start) / 1_000_000_000)
                }
            }
        }
    }
}
