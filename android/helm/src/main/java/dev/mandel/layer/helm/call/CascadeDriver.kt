package dev.mandel.layer.helm.call

import dev.mandel.layer.client.inference.LiveAsrEvent
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.json.JSONObject

class CascadeDriver(
    source: LiveSpeechSource,
    synth: SpeechSynthesizer,
    sink: InterruptibleAudioSink,
    private val llm: CallLlmClient,
    private val fillersEnabled: Boolean = true,
    private val fillerDelayMs: Long = 2800,
    private val ownerInControl: () -> Boolean = { false },
    private val timing: (String, JSONObject.() -> Unit) -> Unit = { _, _ -> },
) : ScriptDriver(source, synth, sink) {
    private class Clause(val text: String, val pcm: Channel<ByteArray>? = null) {
        val consumed = CompletableDeferred<Unit>()
    }

    private class Prediction(val id: Long?, val text: String) {
        val clauses = Channel<Clause>(16)
        lateinit var producer: Job
        @Volatile var failed = false
        fun cancel() {
            producer.cancel()
            clauses.cancel()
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
        val turn = Prediction(id, text)
        if (speculative) timing("speculative") { put("utteranceId", id) }
        turn.producer = scope.launch {
            val tokens = Channel<String>(256)
            val llmJob = launch(Dispatchers.IO) {
                var first = true
                try {
                    llm.stream(request).collect {
                        if (first && it.isNotEmpty()) {
                            first = false
                            timing("llmFirstToken") { put("utteranceId", id).put("speculative", speculative) }
                        }
                        tokens.send(it)
                    }
                    tokens.close()
                } catch (e: Exception) {
                    if (isActive) turn.failed = true
                    tokens.close(e)
                }
            }
            try {
                val reader = ClauseReader(tokens)
                var first = true
                while (isActive) {
                    val clause = reader.read(first) ?: break
                    if (clause.startsWith('[')) {
                        turn.clauses.send(Clause(clause))
                        if (clause.startsWith("[END_CALL") || clause == "[PHASE:HOLD]") break
                        continue
                    }
                    val early = first && speculative && prediction === turn && synth is SpeculativeSpeech
                    if (first) timing("firstClause") { put("utteranceId", id).put("speculative", early) }
                    val item = Clause(clause, if (early) privatePcm(turn, clause) else null)
                    turn.clauses.send(item)
                    // Let tokens accumulate during synthesis, then batch only what is ready.
                    item.consumed.await()
                    first = false
                }
                turn.clauses.close()
            } catch (e: Exception) {
                turn.failed = true
                turn.clauses.close(e)
            } finally {
                llmJob.cancel()
            }
        }
        return turn
    }

    private fun CoroutineScope.privatePcm(turn: Prediction, text: String): Channel<ByteArray> {
        // At most 58 x 8192 bytes queued (~15 seconds). Backpressure also covers late finals.
        val pcm = Channel<ByteArray>(58)
        launch {
            var sent = false
            try {
                (synth as SpeculativeSpeech).synthesizePrivate(text) { bytes ->
                    if (bytes.isNotEmpty()) {
                        if (!sent) timing("ttsFirstPcm") { put("utteranceId", turn.id).put("speculative", true) }
                        sent = true
                        var offset = 0
                        while (offset < bytes.size) {
                            val end = minOf(offset + 8192, bytes.size)
                            pcm.send(if (end == bytes.size && offset == 0) bytes else bytes.copyOfRange(offset, end))
                            offset = end
                        }
                    }
                }
                pcm.close()
            } catch (e: Exception) {
                // Never replay a partially streamed clause or invoke a fallback while speculative.
                if (isActive) turn.failed = true
                pcm.close(if (sent) e else null)
            }
        }
        return pcm
    }

    private fun discard(reason: String = "context", outcome: String = "cancelled") {
        val turn = prediction ?: return
        prediction = null
        turn.cancel()
        timing("specOutcome") { put("utteranceId", turn.id).put("outcome", outcome).put("reason", reason) }
    }

    override suspend fun stopReplies() = withContext(serial) {
        discard("deadline")
        notes.clear()
        super.stopReplies()
    }

    override fun interrupt(reason: InterruptReason) {
        discard(reason.name)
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
        if (ownerInControl()) return
        when (event) {
            is LiveAsrEvent.Partial -> discard("partial")
            is LiveAsrEvent.Speculative -> {
                discard("superseded")
                if (phase != CallPhase.HOLD && event.text.isNotBlank()) {
                    prediction = predict(event.utteranceId, event.text, true)
                }
            }
            is LiveAsrEvent.Final -> {
                timing("final") {
                    put("utteranceId", event.utteranceId).put("decodeMs", event.decodeMs).put("endMs", event.endMs)
                }
                val retry = interruptedInput
                interruptedInput = null
                if (phase == CallPhase.HOLD || event.text.isBlank()) {
                    discard("empty", "miss")
                    if (phase != CallPhase.HOLD && retry != null && notes.isEmpty() && reply == null)
                        respond(predict(retry.first, retry.second, false))
                    else flushNotes()
                    return
                }
                val match = prediction?.takeIf { !it.failed && it.id == event.utteranceId && it.text == event.text }
                if (match == null) discard(if (prediction?.failed == true) "failed" else "mismatch", "miss")
                else {
                    prediction = null
                    timing("specOutcome") { put("utteranceId", match.id).put("outcome", "hit").put("reason", "match") }
                }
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
                    say("Just a moment while I check on that.")
                }
            } else null
            try {
                var first = true
                for (item in turn.clauses) {
                    if (filling) filler?.join() else filler?.cancel()
                    ensureActive()
                    if (stopping || phase == CallPhase.HOLD) break
                    if (item.text.startsWith('[')) {
                        if (!execute(item.text)) break
                    } else {
                        val measure = {
                            timing("ttsFirstPcm") { put("utteranceId", turn.id).put("speculative", false) }
                        }
                        queueClause(item.text, item.pcm, if (first) measure else null)
                        item.consumed.complete(Unit)
                        first = false
                    }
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

    private inner class ClauseReader(val tokens: Channel<String>) {
        private val buffer = StringBuilder()
        private var finished = false

        private fun take(delta: ChannelResult<String>) {
            delta.exceptionOrNull()?.let { throw it }
            if (delta.isClosed) finished = true else buffer.append(delta.getOrThrow())
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        suspend fun read(first: Boolean): String? {
            var text: String
            while (true) {
                val end = clauseEnd(buffer, finished)
                if (end != null) {
                    text = buffer.substring(0, end).trim()
                    buffer.delete(0, end)
                    break
                }
                if (finished) return null
                take(tokens.receiveCatching())
            }
            if (text.startsWith('[')) return text
            if (first && (text.length > 24 || text.split(WHITESPACE).size > 2)) return text

            // Only a tiny opener may wait. The deadline spans all remaining token reads.
            // Cancelling a receive can lose the token it just took. A select's timeout can't.
            val deadline = System.nanoTime() + 80_000_000L
            while (first && !finished && '[' !in buffer && clauseEnd(buffer, false) == null) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                take(select<ChannelResult<String>?> {
                    tokens.onReceiveCatching { it }
                    onTimeout(left) { null }
                } ?: break)
            }
            while (!finished && buffer.length < 100 && '[' !in buffer) {
                val delta = tokens.tryReceive()
                delta.exceptionOrNull()?.let { throw it }
                if (delta.isClosed) finished = true
                buffer.append(delta.getOrNull() ?: break)
            }
            while (text.length < 100) {
                val end = clauseEnd(buffer, finished) ?: break
                if (buffer.first() == '[' || text.length + 1 + end > 100) break
                text += " " + buffer.substring(0, end).trim()
                buffer.delete(0, end)
            }
            return text
        }
    }

    // Hold incomplete directives across arbitrary token boundaries. Never read them aloud.
    // Never split on commas/semicolons or abbreviations like "Dr." / "a.m." — mid-sentence TTS gaps invite false barge-ins.
    private fun clauseEnd(buffer: StringBuilder, finished: Boolean): Int? {
        while (buffer.isNotEmpty() && buffer.first().isWhitespace()) buffer.deleteCharAt(0)
        if (buffer.isEmpty()) return null
        return if (buffer.first() == '[') {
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
                    if (atEnd && !finished && c == '.' && buffer.getOrNull(i - 1)?.isDigit() == true) break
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
        val WHITESPACE = Regex("\\s+")
        val ABBREVIATIONS = setOf("dr", "mr", "mrs", "ms", "st", "jr", "sr", "inc", "prof", "am", "pm")
    }

    private suspend fun execute(clause: String): Boolean {
        currentCoroutineContext().ensureActive()
        if (!drainSpeech() || stopping) return false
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
        if (stopping || ownerInControl() || notes.isEmpty() || remoteSpeaking || reply != null || phase == CallPhase.HOLD) return
        val text = notes.joinToString("\n")
        notes.clear()
        respond(predict(null, text, false))
    }
}
