package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.LiveTtsVoice

enum class TtsVoice(val wire: String) {
    DEFAULT("default"), SUPERTONIC("supertonic"), ZONOS("zonos"),
    SAVED_CLONE("saved-clone"), RECORDED_CLONE("recorded-clone")
}

/** Process-local approval. A null model means Android system voice only. */
data class ApprovedSpeech(
    val modelId: String?,
    val voice: LiveTtsVoice = LiveTtsVoice.BUILT_IN,
    val savedVoiceId: String? = null,
    val clipId: String? = null,
)

enum class CallState { PREPARING, AWAITING_OWNER, DIALING, RINGING, ACTIVE, DRAINING, ENDED }
enum class DriverState { IDLE, CONNECTING, READY, RECONNECTING, FAILED, CLOSED }
enum class CallPhase { HUMAN, IVR, HOLD }
enum class Urgency { INTERRUPT, WHEN_IDLE, SILENT }
enum class InterruptReason { BARGE_IN, OWNER_TAKEOVER, HANGUP, REPLACED, ERROR }

data class AudioControl(
    val monitor: Boolean = true, val localMic: Boolean = false,
    val agentOutput: Boolean = true, val agentListen: Boolean = true,
)
data class CallCapabilities(
    val dtmf: Boolean = true, val ownerTakeover: Boolean = true, val localMonitor: Boolean = true,
)
data class DriverCapabilities(
    val fullDuplex: Boolean, val nativeToolDelegation: Boolean,
    val needsTruncation: Boolean, val supportsMidCallNotes: Boolean,
)
data class DialGrant(
    val id: String, val number: String, val normalizedNumber: String, val goal: String,
    val sharedFacts: List<String>, val driverKind: String, val maxDurationSec: Int? = null,
    val issuedAtMs: Long, val expiresAtMs: Long, val consumed: Boolean = false,
)

/** Process-local redemption ledger. Redeem the owner's original grant immediately before open. */
object DialPolicy {
    const val TTL_MS = 300_000L
    private val used = mutableMapOf<String, Long>()

    @JvmStatic fun normalize(number: String): String {
        val raw = number.replace(Regex("[ ().-]"), "")
        val normalized = when {
            raw.matches(Regex("[0-9]{10}")) -> "+1$raw"
            raw.matches(Regex("1[0-9]{10}")) -> "+$raw"
            raw.matches(Regex("\\+[1-9][0-9]{6,14}")) -> raw
            else -> throw IllegalArgumentException("Expected a full US or international number")
        }
        // Short codes (including emergency services) cannot pass the full-number check.
        if (normalized.startsWith("+1")) {
            val national = normalized.drop(2)
            require(national.matches(Regex("[2-9][0-9]{2}[2-9][0-9]{6}")))
            require(national.take(3) !in setOf("900", "976", "911", "988", "999"))
            require(national.substring(3, 6) != "976")
        }
        return normalized
    }

    @Synchronized fun validate(grant: DialGrant, nowMs: Long = System.currentTimeMillis()) {
        require(grant.id.isNotBlank() && !grant.consumed && grant.id !in used)
        require(grant.issuedAtMs >= 0 && nowMs in grant.issuedAtMs until grant.expiresAtMs)
        require(grant.expiresAtMs - grant.issuedAtMs <= TTL_MS)
        grant.maxDurationSec?.let { require(it > 0) }
        require(normalize(grant.number) == grant.normalizedNumber)
    }

    @Synchronized fun consume(grant: DialGrant, nowMs: Long = System.currentTimeMillis()): DialGrant {
        validate(grant, nowMs)
        used.entries.removeAll { it.value <= nowMs }
        used[grant.id] = grant.expiresAtMs
        return grant.copy(consumed = true)
    }
}

data class CallBrief(
    val callId: String, val number: String, val goal: String, val sharedFacts: List<String>,
    val instructions: String = "", val initialPhase: CallPhase = CallPhase.HUMAN,
    /** Who is being called, or blank if only the number is known. */
    val displayLabel: String = "",
)
enum class TranscriptSpeaker { REMOTE, AGENT, OWNER, TOOL, SYSTEM }
enum class TranscriptStatus { PARTIAL, FINAL, INTERRUPTED }
data class TranscriptEntry(
    val utteranceId: String, val rev: Int, val speaker: TranscriptSpeaker, val text: String,
    val status: TranscriptStatus, val atMs: Long, val metaJson: String? = null,
)
data class AudioChunk(
    val generation: Long, val itemId: String, val contentIndex: Int = 0, val pcm16k: ByteArray,
    val sampleRateHz: Int = 16_000, val endOfTurn: Boolean = false,
)
data class PlaybackReceipt(
    val generation: Long, val itemId: String?, val playedMs: Long, val truncated: Boolean,
    val reason: InterruptReason? = null,
)
sealed interface DriverConfig {
    val systemPrompt: String get() = ""

    val tts: TtsVoice? get() = null
    data class Script(override val tts: TtsVoice = TtsVoice.DEFAULT) : DriverConfig
    data class Cascade(
        val modelSelector: String, val voiceRate: Float = 1f,
        override val systemPrompt: String = "", val fillersEnabled: Boolean = true,
        override val tts: TtsVoice = TtsVoice.DEFAULT,
    ) : DriverConfig
    data class GptLive(
        val model: String, val voice: String, val optionsJson: String = "{}", override val systemPrompt: String = "",
    ) : DriverConfig
    data class GeminiLive(
        val model: String, val voice: String, val optionsJson: String = "{}", override val systemPrompt: String = "",
    ) : DriverConfig
    data class OpenAiRealtime(
        val model: String, val voice: String, val optionsJson: String = "{}", override val systemPrompt: String = "",
    ) : DriverConfig
}
sealed interface DriverEvent {
    data class TranscriptDelta(val entry: TranscriptEntry, val deliveredToListener: Boolean = false, val interruptedSpoken: String? = null) : DriverEvent
    data class DelegationRequested(
        val requestId: String, val kind: String, val summary: String, val argsJson: String,
    ) : DriverEvent
    data class DelegationsCancelled(val ids: List<String>) : DriverEvent
    data class DriverStateChanged(val state: DriverState, val detail: String = "") : DriverEvent
    data class PhaseChanged(val phase: CallPhase) : DriverEvent
    data object AgentAudio : DriverEvent
    /** [generation] is the sink's first generation after the interruption. */
    data class SpeechStarted(val generation: Long) : DriverEvent
    data class PlaybackFinished(val receipt: PlaybackReceipt) : DriverEvent
    data class CallEndRequested(val reason: String) : DriverEvent
    data class Error(val message: String, val fatal: Boolean) : DriverEvent
}
