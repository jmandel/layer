package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.LiveAsrEvent
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

class CascadeDriver(
    source: LiveSpeechSource,
    synth: SpeechSynthesizer,
    sink: InterruptibleAudioSink,
    private val llm: CallLlmClient,
    private val fillersEnabled: Boolean = true,
    private val fillerDelayMs: Long = 2800,
) : ScriptDriver(source, synth, sink) {
    private data class Prediction(
        val id: Long?, val text: String, val tokens: Channel<String>, val producer: Job,
    ) {
        @Volatile var failed = false
        fun cancel() {
            producer.cancel()
            tokens.cancel()
        }
    }

    private var prediction: Prediction? = null
    private var committed: Prediction? = null
    private var reply: Job? = null
    private var interruptedInput: Pair<Long?, String>? = null
    private val notes = ArrayDeque<String>()
    private val requests = mutableSetOf<String>()

    private fun predict(id: Long?, text: String, speculative: Boolean): Prediction {
        // The triggering utterance travels separately from the prior conversation.
        val history = entries.filterNot { id != null && it.utteranceId == "remote-$id" }
        val request = CallLlmRequest(brief, history, phase, text, speculative)
        val tokens = Channel<String>(Channel.UNLIMITED)
        lateinit var result: Prediction
        val producer = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                llm.stream(request).collect { tokens.send(it) }
                tokens.close()
            } catch (e: Exception) {
                result.failed = true
                tokens.close(e)
            }
        }
        result = Prediction(id, text, tokens, producer)
        producer.start()
        return result
    }

    private fun discard() {
        prediction?.cancel()
        prediction = null
    }

    override fun interrupt(reason: InterruptReason) {
        discard()
        if (reason == InterruptReason.BARGE_IN) {
            committed?.let { interruptedInput = it.id to it.text }
        } else interruptedInput = null
        committed?.cancel()
        committed = null
        reply?.cancel()
        reply = null
        super.interrupt(reason)
    }

    override fun onAsr(event: LiveAsrEvent) {
        when (event) {
            is LiveAsrEvent.Partial -> discard()
            is LiveAsrEvent.Speculative -> {
                discard()
                if (phase != CallPhase.HOLD && event.text.isNotBlank()) {
                    prediction = predict(event.utteranceId, event.text, true)
                }
            }
            is LiveAsrEvent.Final -> {
                val retry = interruptedInput
                interruptedInput = null
                if (phase == CallPhase.HOLD || event.text.isBlank()) {
                    discard()
                    if (phase != CallPhase.HOLD && retry != null && notes.isEmpty() && reply == null)
                        respond(predict(retry.first, retry.second, false))
                    else flushNotes()
                    return
                }
                val match = prediction?.takeIf { !it.failed && it.id == event.utteranceId && it.text == event.text }
                if (match == null) discard() else prediction = null
                if (reply != null) interrupt(InterruptReason.REPLACED)
                respond(match ?: predict(event.utteranceId, event.text, false))
            }
            else -> Unit
        }
    }

    private fun respond(turn: Prediction) {
        committed = turn
        reply = scope.launch {
            var filling = false
            val filler = if (fillersEnabled && phase == CallPhase.HUMAN) launch {
                delay(fillerDelayMs)
                if (phase == CallPhase.HUMAN) {
                    filling = true
                    say("One moment.")
                }
            } else null
            try {
                val buffer = StringBuilder()
                for (delta in turn.tokens) {
                    ensureActive()
                    buffer.append(delta)
                    while (true) {
                        val clause = nextClause(buffer, false) ?: break
                        if (filling) filler?.join() else filler?.cancel()
                        if (!execute(clause)) return@launch
                    }
                }
                if (filling) filler?.join() else filler?.cancel()
                while (true) {
                    val clause = nextClause(buffer, true) ?: break
                    if (!execute(clause)) break
                }
                drainSpeech()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (committed === turn) super.interrupt(InterruptReason.ERROR)
                publish(DriverEvent.Error(e.message ?: "Reply failed", false))
            } finally {
                filler?.cancel()
                turn.cancel()
                if (committed === turn) {
                    committed = null
                    reply = null
                    flushNotes()
                }
            }
        }
    }

    // Hold incomplete directives across arbitrary token boundaries. Never read them aloud.
    // Never split on commas/semicolons or abbreviations like "Dr." / "a.m." — mid-sentence TTS gaps invite false barge-ins.
    private fun nextClause(buffer: StringBuilder, finished: Boolean): String? {
        while (buffer.isNotEmpty() && buffer.first().isWhitespace()) buffer.deleteCharAt(0)
        if (buffer.isEmpty()) return null
        val end = if (buffer.first() == '[') {
            val close = buffer.indexOf("]")
            if (close < 0) return null
            close + 1
        } else {
            var split = -1
            for (i in buffer.indices) {
                val c = buffer[i]
                if (c == '[') { split = i; break }
                if (c == '\n') { split = i + 1; break }
                if (c in ".!?") {
                    val atEnd = i + 1 == buffer.length
                    if (atEnd && !finished) break
                    if (atEnd || buffer[i + 1].isWhitespace() || buffer[i + 1] == '[') {
                        if (c == '.' && isAbbreviation(buffer, i, finished)) continue
                        split = i + 1
                        break
                    }
                }
            }
            when {
                split > 0 -> split
                finished -> buffer.length
                else -> return null
            }
        }
        return buffer.substring(0, end).trim().also { buffer.delete(0, end) }
    }

    private fun isAbbreviation(buffer: CharSequence, dotIndex: Int, finished: Boolean): Boolean {
        var start = dotIndex
        while (start > 0 && buffer[start - 1].isLetter()) start--
        val word = buffer.subSequence(start, dotIndex).toString().lowercase()
        if (word == "no") {
            val next = (dotIndex + 1 until buffer.length).firstOrNull { !buffer[it].isWhitespace() }
            return if (next == null) !finished else buffer[next].isDigit()
        }
        return word.length == 1 || word in ABBREVIATIONS
    }

    private companion object {
        val ABBREVIATIONS = setOf("dr", "mr", "mrs", "ms", "st", "jr", "sr", "inc", "prof", "am", "pm")
    }

    private suspend fun execute(clause: String): Boolean {
        currentCoroutineContext().ensureActive()
        if (phase == CallPhase.HOLD) return false
        if (!clause.startsWith('[')) {
            queueClause(clause)
            return true
        }
        if (!drainSpeech()) return false
        val tag = clause.drop(1).dropLast(1)
        val value = tag.substringAfter(':', "").trim()
        when (tag.substringBefore(':')) {
            "DTMF" -> sendDtmf(value)
            "ASK_HELM" -> {
                val id = UUID.randomUUID().toString()
                requests.add(id)
                transcript(entry("ASK_HELM $value", TranscriptSpeaker.TOOL).copy(
                    metaJson = JSONObject().put("kind", "ask_helm").put("requestId", id).toString()))
                publish(DriverEvent.DelegationRequested(id, "ask_helm", value,
                    JSONObject().put("question", value).toString()))
            }
            "END_CALL" -> {
                publish(DriverEvent.CallEndRequested(value.ifBlank { "Conversation complete" }))
                return false
            }
            "PHASE" -> setPhase(CallPhase.valueOf(value))
            else -> publish(DriverEvent.Error("Unknown call directive", false))
        }
        return phase != CallPhase.HOLD
    }

    override suspend fun setPhase(phase: CallPhase) = withContext(serial) {
        if (this@CascadeDriver.phase != phase) {
            discard()
            this@CascadeDriver.phase = phase
            publish(DriverEvent.PhaseChanged(phase))
            if (phase == CallPhase.HOLD) interrupt(InterruptReason.REPLACED)
            else flushNotes()
        }
    }

    override suspend fun note(text: String, urgency: Urgency) = withContext(serial) {
        super.note(text, urgency)
        enqueue(text, urgency)
    }

    override suspend fun resolve(requestId: String, resultText: String, urgency: Urgency) = withContext(serial) {
        if (requests.remove(requestId)) {
            super.resolve(requestId, resultText, urgency)
            enqueue(resultText, urgency)
        }
    }

    private fun enqueue(text: String, urgency: Urgency) {
        discard()
        if (urgency == Urgency.SILENT) return
        notes.addLast(text)
        if (urgency == Urgency.INTERRUPT) remoteSpeaking = false
        flushNotes()
    }

    private fun flushNotes() {
        if (notes.isEmpty() || remoteSpeaking || reply != null || phase == CallPhase.HOLD) return
        val text = notes.joinToString("\n")
        notes.clear()
        respond(predict(null, text, false))
    }
}
