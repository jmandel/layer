package dev.mandel.layer.helm.call

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

data class CallSpec(
    val number: String, val goal: String, val sharedFacts: List<String> = emptyList(),
    val driver: DriverConfig = DriverConfig.Cascade("fast-local"), val displayLabel: String = "",
    val maxDurationSec: Int? = null, val phase: CallPhase = CallPhase.HUMAN,
    val control: AudioControl = AudioControl(), val wakeOnRemoteFinal: Boolean? = null,
    val attached: Boolean = false,
)

data class CallSummary(
    val id: String, val chatId: String, val number: String, val normalizedNumber: String,
    val displayLabel: String, val goal: String, val sharedFacts: List<String>,
    val driver: DriverConfig, val state: CallState, val driverState: DriverState,
    val phase: CallPhase, val control: AudioControl, val startedAt: Long,
    val endedAt: Long?, val endReason: String?, val maxDurationSec: Int? = null,
    val connectedAt: Long? = null, val originEntryId: String? = null,
    val attached: Boolean = false,
)

internal fun CallSummary.talkSeconds(end: Long? = endedAt): Long =
    if (connectedAt == null || end == null) 0 else (end - connectedAt).coerceAtLeast(0) / 1000

internal val CallSummary.cellular get() = attached || !normalizedNumber.startsWith(TEST_PREFIX)
internal val CallSummary.listenOnly get() = control.localMic && !control.agentOutput && control.agentListen

internal const val UNKNOWN_RECIPIENT = "Phone call"
internal const val CURRENT_CALL_LABEL = "Current call"

/** A name worth showing or saying. A label that only repeats the number is not one. */
internal fun recipientName(label: String): String =
    label.replace(Regex("\\s+"), " ").trim().takeIf { name ->
        name != UNKNOWN_RECIPIENT && name != CURRENT_CALL_LABEL && name.any(Char::isLetter)
    }.orEmpty()

internal val CallSummary.ongoing get() = state != CallState.ENDED && state != CallState.AWAITING_OWNER

data class DelegationRequest(val requestId: String, val kind: String, val summary: String, val argsJson: String)

data class CallDetailState(
    val summary: CallSummary, val grant: DialGrant? = null,
    val entries: List<TranscriptEntry> = emptyList(), val delegations: List<DelegationRequest> = emptyList(),
    val pendingDriver: DriverConfig = summary.driver,
    val clipId: String? = null,
    val clipDurationMs: Int = 0,
    val recording: Boolean = false,
    val previewing: Boolean = false,
    val approvedSpeech: ApprovedSpeech? = null,
    val usedSystemVoice: Boolean = false,
)

data class CallMeters(
    val rxLevel: Float = 0f, val txLevel: Float = 0f, val durationSec: Long = 0,
    val remoteSpeakingStartMs: Long? = null,
)

internal val DriverConfig.kind get() = when (this) {
    is DriverConfig.Script -> "script"
    is DriverConfig.Cascade -> "cascade"
    is DriverConfig.GptLive -> "gpt_live"
    is DriverConfig.GeminiLive -> "gemini_live"
    is DriverConfig.OpenAiRealtime -> "openai_realtime"
}

internal fun DriverConfig.json(): String {
    fun live(model: String, voice: String, options: String) =
        JSONObject().put("model", model).put("voice", voice).put("options", options)
    return when (this) {
        is DriverConfig.Script -> JSONObject()
        is DriverConfig.Cascade -> JSONObject().put("modelSelector", modelSelector)
            .put("voiceRate", voiceRate.toDouble()).put("fillers", fillersEnabled)
        is DriverConfig.GptLive -> live(model, voice, optionsJson)
        is DriverConfig.GeminiLive -> live(model, voice, optionsJson)
        is DriverConfig.OpenAiRealtime -> live(model, voice, optionsJson)
    }.apply {
        if (systemPrompt.isNotEmpty()) put("systemPrompt", systemPrompt)
        tts?.let { put("tts", it.wire) }
    }.toString()
}

internal fun decodeDriver(kind: String, json: String): DriverConfig = with(JSONObject(json)) {
    val tts = TtsVoice.entries.find { it.wire == opt("tts") } ?: TtsVoice.DEFAULT
    when (kind) {
        "script" -> DriverConfig.Script(tts)
        "cascade" -> DriverConfig.Cascade(getString("modelSelector"), getDouble("voiceRate").toFloat(),
            optString("systemPrompt"), getBoolean("fillers"), tts)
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
    var clip: VoiceClip? = null
    @Volatile var voiceOperation: Job? = null
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var consumedBurstStartMs: Long? = null
    var lastRemoteUtteranceId: String? = null
    var nudgedUtteranceId: String? = null
    var nudgedAtMs = 0L
    var readyAtMs = 0L
    var lastRemoteFinalMs = 0L
    @Volatile var lastAgentActivityMs = 0L
    var silenceTimer: Job? = null
    @Volatile var pickupTimer: Job? = null
    @Volatile var pickupClosed = false
        private set

    fun closePickup() {
        pickupClosed = true
        pickupTimer?.cancel()
    }

    val broker = CallToolBroker()
    val current get() = checkNotNull(detail.value)
    val summary get() = current.summary
    var line: CallLine? = null
    // A virtual line records itself. This one covers a cellular call from before dialing until it ends.
    @Volatile var cellularRecorder: CallDiagnosticsRecorder? = null
    val recorder get() = cellularRecorder ?: (line as? VirtualLine)?.recorder
    @Volatile var lastBridge: JSONObject? = null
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
    @Volatile var expired = false
    private var ticks = 0

    override fun tick(seq: Long, rx: ShortArray, tx: ShortArray) {
        rx.encode(bytes)
        if (!expired && summary.state == CallState.ACTIVE) driver?.onRemoteAudio(bytes)
        sink.pull(tx)
    }

    override fun playoutStats() = sink.stats

    override fun sent(seq: Long, rx: ShortArray, tx: ShortArray, rxRms: Float, txRms: Float) {
        cellularRecorder?.frame(seq, rx, tx, rxRms, txRms, if (seq % 50 == 49L) sink.stats else null)
    }

    // The last half second. A torn read by an event only blurs a diagnostic.
    private val recentRx = FloatArray(25)
    private val recentTx = FloatArray(25)

    /** What each side sounded like just before an interruption. */
    fun bargeIn(generation: Long) {
        val rx = recentRx.max()
        val tx = recentTx.max()
        val now = meters.value
        recorder?.event("bargeIn") {
            put("generation", generation).put("rxRms", now.rxLevel.toDouble()).put("txRms", now.txLevel.toDouble())
            put("rxPeakRms500", rx.toDouble()).put("txPeakRms500", tx.toDouble())
        }
    }

    // Only the audio thread writes these. Publish start/end together for late transcripts.
    @Volatile private var activeBurst: RemoteBurst? = null
    // Keep the whole turn available for late text, even after agent activity seals it.
    @Volatile private var remoteTurn: RemoteBurst? = null
    private var beforeBurst: RemoteBurst? = null
    private var lastTxMs = 0L
    private var remoteBurstMs = 0L
    val lastRemoteAudioMs get() = remoteTurn?.endMs
    val remoteAudioActive get() = activeBurst != null

    fun transcriptBurst(old: TranscriptEntry?, now: Long): RemoteBurst? {
        val burst = remoteTurn ?: return null
        if (burst.startMs == consumedBurstStartMs || burst.startMs !in (now - 60_000L) until now) return null
        // A delayed FINAL must not consume the next speaker turn.
        if (old != null && old.atMs != burst.startMs.coerceAtLeast(summary.startedAt)) return null
        return burst
    }

    override fun levels(rx: Float, tx: Float) {
        recentRx[ticks % recentRx.size] = rx
        recentTx[ticks % recentTx.size] = tx
        if (ticks++ % 5 != 0) return
        val active = summary.state == CallState.ACTIVE
        val now = System.currentTimeMillis()
        if (active) sampleLevels(rx, tx, now)
        val liveRemote = if (!active) null else remoteTurn?.takeIf {
            it.startMs != consumedBurstStartMs &&
                maxOf(lastTxMs, lastAgentActivityMs) <= it.endMs &&
                (activeBurst != null || now - it.endMs < 2_000L)
        }?.startMs
        meters.value = CallMeters(rx, tx, summary.talkSeconds(now), liveRemote)
    }

    internal fun sampleLevels(rx: Float, tx: Float, now: Long) {
        if (tx > .015f) lastTxMs = now
        val burst = activeBurst
        if (rx > .015f) {
            val onset = now - 100L
            val turn = remoteTurn
            if (burst == null) beforeBurst = turn
            val merge = turn != null && turn.startMs != consumedBurstStartMs &&
                maxOf(lastTxMs, lastAgentActivityMs) <= turn.endMs && onset - turn.endMs < 4_000L
            remoteTurn = RemoteBurst(if (merge) turn.startMs else onset, now)
            activeBurst = RemoteBurst(burst?.startMs ?: onset, now)
            remoteBurstMs += 100L
            if (remoteBurstMs == 300L) closePickup()
        } else if (burst != null && now - burst.endMs >= 500L) {
            val speech = remoteBurstMs >= 300L
            val turn = checkNotNull(remoteTurn)
            if (!speech) remoteTurn = beforeBurst
            activeBurst = null
            remoteBurstMs = 0L
            if (speech) onRemoteAudioBurstEnded(turn.startMs, burst.endMs)
        }
    }
}

internal fun DriverConfig.withoutRecording(): DriverConfig = when {
    tts != TtsVoice.RECORDED_CLONE -> this
    this is DriverConfig.Cascade -> copy(tts = TtsVoice.DEFAULT)
    else -> DriverConfig.Script()
}
