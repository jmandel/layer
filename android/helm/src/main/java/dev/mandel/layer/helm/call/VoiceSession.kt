package dev.mandel.layer.helm.call

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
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
)

data class CallMeters(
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
            .put("voiceRate", voiceRate.toDouble()).put("fillers", fillersEnabled)
        is DriverConfig.GptLive -> live(model, voice, optionsJson)
        is DriverConfig.GeminiLive -> live(model, voice, optionsJson)
        is DriverConfig.OpenAiRealtime -> live(model, voice, optionsJson)
    }.apply { if (systemPrompt.isNotEmpty()) put("systemPrompt", systemPrompt) }.toString()
}

internal fun decodeDriver(kind: String, json: String): DriverConfig = with(JSONObject(json)) {
    when (kind) {
        "script" -> DriverConfig.Script
        "cascade" -> DriverConfig.Cascade(getString("modelSelector"), getDouble("voiceRate").toFloat(),
            optString("systemPrompt"), getBoolean("fillers"))
        "gpt_live" -> DriverConfig.GptLive(getString("model"), getString("voice"), getString("options"), optString("systemPrompt"))
        "gemini_live" -> DriverConfig.GeminiLive(getString("model"), getString("voice"), getString("options"), optString("systemPrompt"))
        "openai_realtime" -> DriverConfig.OpenAiRealtime(getString("model"), getString("voice"), getString("options"), optString("systemPrompt"))
        else -> error("Unknown voice driver")
    }
}

internal fun AudioControl.json() = JSONObject().put("monitor", monitor).put("localMic", localMic)
    .put("agentOutput", agentOutput).put("agentListen", agentListen).toString()

internal fun decodeControl(json: String) = with(JSONObject(json)) {
    AudioControl(getBoolean("monitor"), getBoolean("localMic"), getBoolean("agentOutput"), getBoolean("agentListen"))
}

internal data class RemoteBurst(val startMs: Long, val endMs: Long)

/** Mutations are serialized by lock. The watchdog also covers transport setup. */
internal class VoiceSession(
    val detail: MutableStateFlow<CallDetailState?>,
    val wakeOnRemoteFinal: Boolean?,
    private val onRemoteAudioBurstEnded: VoiceSession.(Long, Long) -> Unit,
) : FramePort {
    val lock = Mutex()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Latest remote activity from text (including partials) or received audio.
    var consumedBurstStartMs: Long? = null
    var lastRemoteUtteranceId: String? = null
    var nudgedUtteranceId: String? = null
    var lastRemoteFinalMs = 0L
    var lastAgentActivityMs = 0L
    var silenceTimer: Job? = null
    val broker = CallToolBroker()
    val current get() = checkNotNull(detail.value)
    val summary get() = current.summary
    var line: CallLine? = null
    val recorder get() = (line as? VirtualLine)?.recorder
    @Volatile var driver: ConversationDriver? = null
    val sink by lazy {
        InterruptibleAudioSink().apply {
            onCut = { receipt ->
                recorder?.event("cut") {
                    put("reason", receipt.reason?.name).put("playedMs", receipt.playedMs)
                }
            }
        }
    }
    private val bytes = ByteArray(FRAME * 2)
    val meters = MutableStateFlow(CallMeters())
    private var start = 0L
    private var ticks = 0

    override fun tick(seq: Long, rx: ShortArray, tx: ShortArray) {
        rx.encode(bytes)
        if (summary.state == CallState.ACTIVE) driver?.onRemoteAudio(bytes)
        sink.pull(tx)
    }

    override fun playoutStats() = sink.stats

    // Only the audio thread writes these. Publish start/end together for late transcripts.
    @Volatile private var activeBurst: RemoteBurst? = null
    @Volatile private var lastBurst: RemoteBurst? = null
    private var remoteBurstMs = 0L
    val remoteAudioActive get() = activeBurst != null

    fun transcriptBurst(old: TranscriptEntry?, now: Long): RemoteBurst? {
        val burst = activeBurst ?: lastBurst ?: return null
        if (burst.startMs == consumedBurstStartMs || burst.startMs !in (now - 20_000L) until now) return null
        // A delayed FINAL must not consume the next speaker turn.
        if (old != null && old.atMs != burst.startMs.coerceAtLeast(summary.startedAt)) return null
        return burst
    }

    override fun levels(rx: Float, tx: Float) {
        if (ticks++ % 5 != 0) return
        meters.value = CallMeters(rx, tx, (System.nanoTime() - start) / 1_000_000_000)
        if (summary.state != CallState.ACTIVE) return
        val now = System.currentTimeMillis()
        val burst = activeBurst
        if (rx > .015f) {
            activeBurst = RemoteBurst(burst?.startMs ?: (now - 100L), now)
            remoteBurstMs += 100L
        } else if (burst != null && now - burst.endMs >= 500L) {
            val speech = remoteBurstMs >= 300L
            if (speech) lastBurst = burst
            activeBurst = null
            remoteBurstMs = 0L
            if (speech) onRemoteAudioBurstEnded(burst.startMs, burst.endMs)
        }
    }

    fun startClock(timeout: suspend () -> Unit) {
        start = System.nanoTime()
        scope.launch {
            delay(summary.maxDurationSec * 1000L)
            timeout()
        }
    }
}
