package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import android.util.Log
import dev.mandel.layer.client.inference.LiveAsrEvent
import dev.mandel.layer.helm.call.VirtualPeerSpec.TimelineStep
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
        "", "one moment", "just a moment", "just a moment while i check on that", "hold on", "one second" -> true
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
    private val synth: Lazy<SpeechSynthesizer>, private val sink: InterruptibleAudioSink,
    private val recognizer: PeerSpeechRecognizer?, private val liveVoice: LiveVoiceTransport?,
    private val liveVoiceProviders: () -> Set<String>,
) {
    private data class Input(val digit: Char? = null, val pcm: ByteArray? = null)
    private val inputs = Channel<Input>(128)
    private val detector = DtmfDetector()
    private val speech = ByteArrayOutputStream()
    private val quietFrames = if (line.spec is VirtualPeerSpec.Persona || line.spec == VirtualPeerSpec.CedarDental) 35 else 22
    private var quiet = 0
    private var tone = false
    @Volatile private var speaking = false
    private var item = 0
    @Volatile private var livePeer: LayerLiveVoiceDriver? = null
    private val timeline = (line.spec as? VirtualPeerSpec.Timeline)?.let { TimelinePlayer(it.steps, sink) }

    /** Called by the 20 ms input clock, independently of speech synthesis and inference. */
    fun accept(frame: ByteArray) {
        livePeer?.let { return it.onRemoteAudio(frame) }
        val digits = detector.feed(frame)
        timeline?.let { return it.tick(frame, digits) }
        for (digit in digits) {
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
        if (quiet >= quietFrames || speech.size() >= 32 * 20000) {
            if (speech.size() >= (quietFrames + 5) * FRAME * 2 && line.spec != VirtualPeerSpec.ApexIvr) {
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
            check(synth.value.speakToSink(text, generation, "peer-${item++}", sink) || generation != sink.generation)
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
            is VirtualPeerSpec.Timeline -> checkNotNull(timeline).done.await()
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

    private suspend fun recognize(input: Input): String {
        val pcm = input.pcm ?: return ""
        return try {
            withTimeoutOrNull(6_000L) { recognizer?.recognize(pcm) }.orEmpty().trim()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w("HelmCall", "peer recognition failed: ${e.message}")
            ""
        }
    }

    private fun pickLiveProvider(): String? {
        val available = liveVoiceProviders()
        return when {
            "gemini_live" in available -> "gemini_live"
            "gpt_live" in available -> "gpt_live"
            else -> null
        }
    }

    private suspend fun converse(persona: VirtualPeerSpec.Persona, desk: CedarDesk?) {
        if (persona.ivrPrompt != null) {
            delay(250)
            say(persona.ivrPrompt)
            for (input in inputs) {
                if (input.digit != null && input.digit.toString() == persona.ivrAcceptDigit) break
                if (input.pcm != null) {
                    val text = recognize(input).lowercase()
                    if (isEmptyOrHoldFiller(text)) continue
                    if (persona.ivrAcceptDigit == null || "appointment" in text || "schedul" in text) break
                }
                say(persona.ivrPrompt)
            }
        }
        val provider = pickLiveProvider()
        if (provider != null && liveVoice != null) {
            if (converseLive(persona, provider, liveVoice)) return
            Log.w("HelmCall", "${persona.name} unavailable before first turn, switching to offline reception")
            sink.cut(InterruptReason.REPLACED)
        }

        say(persona.openingLine)
        for (input in inputs) {
            val text = recognize(input)
            if (isEmptyOrHoldFiller(text)) continue
            val answer = desk?.reply(text) ?: "Could you tell me a little more?"
            say(answer)
            if (CedarDesk.SPOKEN_CODE in answer) return
        }
    }

    private suspend fun converseLive(
        persona: VirtualPeerSpec.Persona, provider: String, transport: LiveVoiceTransport,
    ): Boolean {
        val voice = if (provider == "gemini_live") "Kore" else "cedar"
        val closing = if (provider == "gemini_live") "Call end_call after saying goodbye."
            else "After saying goodbye, stay quiet and let the caller hang up. Do not delegate."
        val prompt = persona.systemPrompt + "\n\n" + """
            Speak naturally on the phone in short turns. Listen and yield immediately if interrupted.
            Handle questions yourself using office policy. Never ask Helm for help.
            State any confirmation code clearly before saying goodbye. $closing
        """.trimIndent()
        val driver = LayerLiveVoiceDriver(provider, "", voice, "{}", sink, transport,
            rawInstructions = true, closeSink = false)
        try {
            val events = driver.events.onEach { event ->
                when (event) {
                    is DriverEvent.TranscriptDelta -> {
                        val entry = event.entry
                        if (entry.speaker == TranscriptSpeaker.REMOTE || entry.speaker == TranscriptSpeaker.AGENT)
                            Log.i("HelmCall", "peer[${callId.take(8)}] ${entry.speaker} status=${entry.status} len=${entry.text.length}")
                    }
                    is DriverEvent.DelegationRequested -> driver.resolve(event.requestId,
                        "Handle it yourself using your office policy.", Urgency.SILENT)
                    else -> Unit
                }
            }
            fun ended(event: DriverEvent) = event is DriverEvent.CallEndRequested ||
                event is DriverEvent.Error && event.fatal
            val ready = withTimeoutOrNull(15_000L) {
                driver.start(CallBrief("peer-$callId", line.number, persona.name, emptyList(), prompt))
                events.first { ended(it) || it is DriverEvent.DriverStateChanged && it.state == DriverState.READY }
            }
            if (ready !is DriverEvent.DriverStateChanged) return false
            livePeer = driver
            driver.note("The caller just connected to reception. Greet them now: ${persona.openingLine}", Urgency.INTERRUPT)
            events.first(::ended)
            return driver.completedTurn
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (driver.completedTurn) throw e
            return false
        } finally {
            livePeer = null
            driver.close()
        }
    }
}

/** Advance only on the line clock. Queue at most one frame for the next pull. */
private class TimelinePlayer(
    private val steps: List<TimelineStep>, private val sink: InterruptibleAudioSink,
) {
    val done = CompletableDeferred<Unit>()
    private var index = 0
    private var elapsedMs = 0
    private var speechMs = 0

    fun tick(frame: ByteArray, digits: String) {
        if (done.isCompleted) return
        var consumed = false
        while (index < steps.size) {
            val step = steps[index]
            when (step) {
                is TimelineStep.PlayPcm -> {
                    val offset = elapsedMs * 32
                    val interrupted = step.allowBargeIn && !consumed && (digits.isNotEmpty() || frame.rms() > .012f)
                    if (offset < step.pcm16k.size && !interrupted) {
                        play(step.pcm16k.copyOfRange(offset, minOf(offset + FRAME * 2, step.pcm16k.size)))
                        return
                    }
                }
                is TimelineStep.PlayTone -> if (elapsedMs < step.durationMs) {
                    val pcm = ByteArray(minOf(20, step.durationMs - elapsedMs) * 32)
                    repeat(pcm.size / 2) { i ->
                        val angle = 2 * PI * step.hz * (elapsedMs * 16 + i) / 16000
                        pcm.putSample(i, (6000 * sin(angle)).toInt())
                    }
                    play(pcm)
                    return
                }
                is TimelineStep.Pause -> if (elapsedMs < step.durationMs) {
                    elapsedMs += 20
                    return
                }
                is TimelineStep.WaitDtmf -> {
                    if (consumed) return
                    if (step.digit !in digits) return waitFrame(step.timeoutMs)
                    consumed = true
                }
                is TimelineStep.WaitSpeech -> {
                    if (consumed) return
                    speechMs = if (digits.isEmpty() && frame.rms() > .012f) speechMs + 20 else 0
                    if (speechMs < step.minSpeechMs) return waitFrame(step.timeoutMs)
                    consumed = true
                }
                TimelineStep.Hangup -> break
            }
            index++
            elapsedMs = 0
            speechMs = 0
        }
        done.complete(Unit)
    }

    private fun play(pcm: ByteArray) {
        sink.offer(AudioChunk(sink.generation, "step-$index", pcm16k = pcm, endOfTurn = true))
        elapsedMs += 20
    }

    private fun waitFrame(timeoutMs: Long) {
        elapsedMs += 20
        if (elapsedMs >= timeoutMs) done.complete(Unit)
    }
}
