package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import android.util.Log
import dev.mandel.layer.client.inference.LiveAsrEvent
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal fun ByteArray.rms(): Float {
    var total = 0.0
    for (i in 0 until size / 2) {
        val x = sample(i)
        total += x.toDouble() * x
    }
    return (sqrt(total / (size / 2)) / 32768).toFloat()
}

fun interface PeerSpeechRecognizer {
    suspend fun recognize(pcm16k: ByteArray): String?
}

/** A separate ASR request for each energy-delimited turn, never the agent's RX descriptor. */
class LayerPeerSpeechRecognizer(private val source: LiveSpeechSource) : PeerSpeechRecognizer {
    override suspend fun recognize(pcm16k: ByteArray): String? = coroutineScope {
        val (read, write) = ParcelFileDescriptor.createPipe()
        val writer = launch(Dispatchers.IO) {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use {
                    it.write(pcm16k)
                    it.write(ByteArray(32000))
                }
            }
        }
        try {
            source.listen(read).filterIsInstance<LiveAsrEvent.Final>().firstOrNull()?.text
        } finally {
            read.close()
            write.close()
            writer.cancel()
        }
    }
}

internal fun isEmptyOrHoldFiller(text: String): Boolean =
    when (text.lowercase().replace(Regex("""[\p{P}\s]+"""), " ").trim()) {
        "", "one moment", "just a moment", "hold on", "one second" -> true
        else -> false
    }

internal class ApexIvr {
    val greeting = "Thank you for calling Apex Health. For English, press 1. For Spanish, press 2."
    private val menu = "For prescriptions press 2, for appointments press 3, for insurance verification press 4."
    private val member = "Please enter your 6-digit member ID followed by the pound sign."
    private val birth = "Please enter your 8-digit date of birth, month day year."
    private var level = 1
    private var count = 0
    val complete get() = level == 5

    fun press(d: Char): String? = when (level) {
        1 -> if (d == '1') menu.also { level++ } else greeting
        2 -> if (d in "234") member.also { level++ } else menu
        3 -> when {
            d.isDigit() -> { count++; null }
            d == '#' && count == 6 -> { count = 0; level++; birth }
            else -> { count = 0; "That ID was invalid. $member" }
        }
        4 -> when {
            !d.isDigit() -> { count = 0; birth }
            ++count == 8 -> { level++; "Thank you. Please hold while I retrieve your record." }
            else -> null
        }
        else -> null
    }
}

internal class VirtualPeerRunner(
    private val callId: String, private val line: VirtualLineInfo,
    private val synth: SpeechSynthesizer, private val sink: InterruptibleAudioSink,
    private val recognizer: PeerSpeechRecognizer?, private val llm: CallLlmClient?,
) {
    private data class Input(val digit: Char? = null, val pcm: ByteArray? = null)
    private val inputs = Channel<Input>(128)
    private val detector = DtmfDetector()
    private val speech = ByteArrayOutputStream()
    private var quiet = 0
    private var tone = false
    @Volatile private var speaking = false
    private var item = 0
    private val history = mutableListOf<TranscriptEntry>()

    /** Called by the 20 ms input clock, independently of speech synthesis and inference. */
    fun accept(frame: ByteArray) {
        for (digit in detector.feed(frame)) {
            inputs.trySend(Input(digit))
            if (speaking) sink.cut(InterruptReason.BARGE_IN)
            tone = true
            speech.reset()
        }
        if (speaking) {
            speech.reset()
            quiet = 0
            return
        }
        if (frame.rms() > .012f) {
            quiet = 0
        } else if (++quiet >= 2) tone = false
        if (!tone && (quiet == 0 || speech.size() > 0)) speech.write(frame)
        if (quiet >= 22 || speech.size() >= 32 * 20000) {
            if (speech.size() >= 32 * 540 && line.spec != VirtualPeerSpec.ApexIvr) {
                inputs.trySend(Input(pcm = speech.toByteArray()))
            }
            speech.reset()
        }
    }

    private suspend fun say(text: String) {
        speaking = true
        try {
            delay(80)
            val generation = sink.generation
            check(synth.speakToSink(text, generation, "peer-${item++}", sink) || generation != sink.generation)
            sink.awaitDrained(generation)
        } finally {
            speech.reset()
            quiet = 0
            speaking = false
        }
    }

    private suspend fun play(bytes: ByteArray) {
        speaking = true
        try {
            val generation = sink.generation
            sink.offer(AudioChunk(generation, "peer-${item++}", pcm16k = bytes, endOfTurn = true))
            sink.awaitDrained(generation)
        } finally {
            speech.reset()
            quiet = 0
            speaking = false
        }
    }

    private suspend fun hold(seconds: Int) {
        val notes = intArrayOf(330, 494, 440, 370, 294, 440, 554, 494)
        repeat(seconds * 2) { beat ->
            val pcm = ByteArray(16000)
            repeat(8000) { i ->
                val envelope = minOf(i, 7999 - i, 400) / 400.0
                pcm.putSample(i, (2600 * envelope * sin(2 * PI * notes[beat % notes.size] * i / 16000)).toInt())
            }
            play(pcm)
        }
    }

    suspend fun run() {
        when (val spec = line.spec) {
            VirtualPeerSpec.Echo -> {
                say("Echo and DTMF test line. Speak or press a key.")
                for (input in inputs) {
                    if (input.digit != null) say("Detected tone ${input.digit}")
                    else {
                        delay(80)
                        play(checkNotNull(input.pcm))
                        say("Simulated round trip time, 80 milliseconds.")
                    }
                }
            }
            VirtualPeerSpec.ApexIvr -> {
                val ivr = ApexIvr()
                say(ivr.greeting)
                while (!ivr.complete) ivr.press(inputs.receive().digit ?: continue)?.let { say(it) }
                hold(5)
                say("Your verification is complete. Your reference code is A-P-X-4-9-2. Goodbye.")
            }
            VirtualPeerSpec.HoldTransfer -> {
                say("Welcome to the service desk.")
                say("One second, transferring you")
                hold(4)
                say("Oh, this is Radiology, let me transfer you back to Front Desk")
                hold(3)
                say("Hi, this is Sam at Front Desk, sorry for the transfer! How can I help?")
                while (inputs.receive().pcm == null) continue
                say("That's confirmed. Your reference code is 7-3-1-5.")
            }
            is VirtualPeerSpec.Scripted -> {
                say(spec.greeting)
                hold(spec.holdSec)
                val turns = spec.turns.iterator()
                for (input in inputs) {
                    if (input.digit != null) spec.dtmfRoutes[input.digit.toString()]?.let { say(it) }
                    else if (turns.hasNext()) say(turns.next())
                }
            }
            VirtualPeerSpec.CedarDental -> converse(CedarDesk.persona, CedarDesk())
            is VirtualPeerSpec.Persona -> converse(spec, null)
            is VirtualPeerSpec.TcpBridge -> error("TCP lines use the socket bridge")
        }
    }

    private suspend fun attempt(timeoutMs: Long = 15_000L, block: suspend () -> String?): String? = try {
        withTimeoutOrNull(timeoutMs) { block()?.trim()?.takeIf(String::isNotEmpty) }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Log.w("HelmCall", "peer attempt failed: ${e.message}")
        null
    }

    private suspend fun converse(persona: VirtualPeerSpec.Persona, desk: CedarDesk?) {
        val brief = CallBrief(callId, line.number, "Play the role of ${persona.name}", emptyList(), persona.systemPrompt)
        fun remember(speaker: TranscriptSpeaker, text: String) {
            history += TranscriptEntry(history.size.toString(), 0, speaker, text, TranscriptStatus.FINAL, System.currentTimeMillis())
        }
        delay(250)
        var gated = persona.ivrPrompt != null
        if (gated) say(checkNotNull(persona.ivrPrompt))
        else say(persona.openingLine)
        remember(TranscriptSpeaker.AGENT, persona.openingLine)
        for (input in inputs) {
            val text = input.pcm?.let { attempt(6_000L) { recognizer?.recognize(it) } }.orEmpty()
            Log.i("HelmCall", "peer rx digit=${input.digit} text=${text.take(80)} gated=$gated")
            if (input.pcm != null && isEmptyOrHoldFiller(text)) continue
            if (gated) {
                val accepted = input.digit?.toString() == persona.ivrAcceptDigit && input.digit != null ||
                    input.pcm != null && (persona.ivrAcceptDigit == null || desk != null &&
                        ("appointment" in text.lowercase() || "schedul" in text.lowercase()))
                if (!accepted) {
                    say(checkNotNull(persona.ivrPrompt))
                    continue
                }
                gated = false
                say(persona.openingLine)
                continue
            }
            if (input.pcm == null) continue
            val fallback = desk?.reply(text) ?: "Could you tell me a little more?"
            val reply = if (llm == null) null else attempt(15_000L) {
                val request = CallLlmRequest(brief, history.toList(), CallPhase.HUMAN, text, false)
                val result = StringBuilder()
                llm.stream(request).collect { result.append(it) }
                result.toString().replace(Regex("\\[[^]]*]"), "")
            }
            Log.i("HelmCall", "peer reply source=${if (reply != null) "llm" else "fallback"} text=${(reply ?: fallback).take(80)}")
            remember(TranscriptSpeaker.REMOTE, text)
            val answer = reply ?: fallback
            say(answer)
            remember(TranscriptSpeaker.AGENT, answer)
            if (CedarDesk.SPOKEN_CODE in answer || "CSD-4829" in answer) return
        }
    }
}
