package dev.mandel.layer.helm.call

import android.content.Context
import android.util.Log
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.helm.ChatDb
import dev.mandel.layer.helm.ModelChoice
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

/** One per process. Queue recovery ahead of any call reads or writes. */
class CallManager internal constructor(
    ctx: Context, private val db: ChatDb, inference: LayerInference,
    private val modelCallFactory: (String) -> CallLlmClient = { selector ->
        val model = selector.takeUnless { it.isBlank() || it == "fast" || it == "fast-local" }?.let {
            ModelChoice(it, it.substringBefore('/', ""), it.substringAfter('/'))
        }
        LayerCallLlmClient(ctx, inference, model)
    },
    peerModelProvider: () -> ModelChoice? = { null },
    private val onWakeCoordinator: (String, String) -> Unit = { _, _ -> },
    private val onApproved: () -> Unit = {},
    private val prepareCellular: suspend () -> Unit = {},
    private val cellularFactory: () -> CallTransport = ::CellularCallTransport,
    private val liveVoice: LiveVoiceTransport = LayerLiveVoiceTransport(inference),
    private val speech: LiveSpeechSource = LayerLiveSpeechSource(inference),
    private val synthFactory: (Float) -> SpeechSynthesizer = { AndroidTtsSynthesizer(ctx, it) },
) {
    val exchange = VirtualExchange({ synthFactory(1f) }, LayerPeerSpeechRecognizer(speech),
        LayerCallLlmClient(ctx, inference, peerModelProvider, peer = true))
    private val sessions = ConcurrentHashMap<String, VoiceSession>()
    private val details = ConcurrentHashMap<String, MutableStateFlow<CallDetailState?>>()
    private val calls = MutableStateFlow<List<CallSummary>>(emptyList())
    val allCalls = calls.asStateFlow()
    fun activeChatId(): String? = calls.value.firstOrNull { it.ongoing }?.chatId ?: calls.value.firstOrNull()?.chatId

    init {
        db.later {
            calls.value = db.listCalls().map { row ->
                if (row.state == CallState.ENDED) row else row.copy(state = CallState.ENDED,
                    driverState = DriverState.CLOSED, endedAt = System.currentTimeMillis(),
                    endReason = "Session interrupted").also(db::upsertCall)
            }
        }
    }

    private fun detailFlow(id: String) = details.computeIfAbsent(id) {
        MutableStateFlow(db.getCall(id)?.let { row ->
            CallDetailState(row, entries = db.listCallEntries(id),
                durationSec = ((row.endedAt ?: row.startedAt) - row.startedAt).coerceAtLeast(0) / 1000)
        })
    }

    fun detail(callId: String): StateFlow<CallDetailState?> = detailFlow(callId).asStateFlow()

    private fun VoiceSession.save(row: CallSummary) = synchronized(details) {
        if (details[row.id] !== detail) return@synchronized
        db.upsertCall(row)
        detail.value = current.copy(summary = row)
        calls.update { rows ->
            if (rows.none { it.id == row.id }) listOf(row) + rows
            else rows.map { if (it.id == row.id) row else it }.sortedByDescending { it.startedAt }
        }
    }

    // Sync can remove an idle chat while its call is still running. Detach it
    // before deleting the DB rows so a late clock or driver event cannot restore it.
    internal fun forgetChat(chatId: String) {
        val removed = synchronized(details) {
            val rows = calls.value.filter { it.chatId == chatId }
            rows.forEach { details.remove(it.id) }
            calls.update { list -> list.filterNot { it.chatId == chatId } }
            rows.mapNotNull { sessions[it.id] }
        }
        removed.forEach { it.scope.launch { it.finish("Chat closed", notify = false) } }
    }

    fun requestCall(chatId: String, spec: CallSpec): CallSummary {
        val number = DialPolicy.normalize(spec.number)
        require(spec.maxDurationSec > 0)
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val grant = DialGrant(id, spec.number, number, spec.goal, spec.sharedFacts.toList(), spec.driver.kind,
            spec.maxDurationSec, now, now + DialPolicy.TTL_MS)
        val label = spec.displayLabel.ifBlank { exchange.directory().find { it.number == number }?.label ?: number }
        val row = CallSummary(id, chatId, spec.number, number, label, spec.goal, grant.sharedFacts,
            spec.driver, CallState.AWAITING_OWNER, DriverState.IDLE, spec.phase, spec.control, now, null, null,
            spec.maxDurationSec)
        val flow = MutableStateFlow<CallDetailState?>(CallDetailState(row, grant))
        val session = VoiceSession(flow, spec.wakeOnRemoteFinal)
        details[id] = flow
        sessions[id] = session
        session.save(row)
        return row
    }

    private fun session(id: String) = checkNotNull(sessions[id]) { "Call is not open" }

    suspend fun approveCall(callId: String, driverOverride: DriverConfig? = null): Unit = withContext(Dispatchers.IO) {
        val session = session(callId)
        with(session) {
            val route = lock.withLock {
                check(summary.state == CallState.AWAITING_OWNER && details[callId] === detail)
                val config = driverOverride ?: summary.driver
                val grant = DialPolicy.consume(checkNotNull(current.grant).copy(driverKind = config.kind))
                detail.value = current.copy(grant = grant)
                save(summary.copy(driver = config, state = CallState.PREPARING,
                    driverState = DriverState.CONNECTING, startedAt = System.currentTimeMillis()))
                RoutingCallTransport(cellularFactory, exchange).also { transport = it }
            }
            onApproved()
            val config = summary.driver
            if (config is DriverConfig.OpenAiRealtime) {
                finish("Provider driver not yet configured", failed = true)
                return@withContext
            }
            startClock { finish("Maximum duration reached") }
            var reader: Job? = null
            scope.launch {
                route.state.collect { next ->
                    if (next == CallState.ENDED) {
                        // A transport can signal hangup just before it closes the audio pipe.
                        val draining = lock.withLock { reader }
                        withTimeoutOrNull(1_500L) { draining?.join() }
                        finish("Remote hangup")
                    } else lock.withLock {
                        if (next != CallState.ACTIVE && next.ordinal > summary.state.ordinal) save(summary.copy(state = next))
                    }
                }
            }
            try {
                if (!summary.normalizedNumber.startsWith(TEST_PREFIX)) prepareCellular()
                val pipes = route.open(callId, summary.normalizedNumber)
                lock.withLock {
                    if (summary.state == CallState.ENDED) {
                        pipes.close()
                        return@withContext
                    }
                    route.setControl(summary.control)
                    val output = InterruptibleAudioSink(pipes.txOut).also { sink = it }
                    val engine = when (config) {
                        is DriverConfig.Cascade -> {
                            val client = modelCallFactory(config.modelSelector)
                            CascadeDriver(speech, synthFactory(config.voiceRate), output, client, config.fillersEnabled)
                        }
                        is DriverConfig.GptLive -> LayerLiveVoiceDriver(config.kind, config.model,
                            config.voice, config.optionsJson, output, liveVoice)
                        is DriverConfig.GeminiLive -> LayerLiveVoiceDriver(config.kind, config.model,
                            config.voice, config.optionsJson, output, liveVoice)
                        is DriverConfig.OpenAiRealtime -> error("Unsupported voice driver")
                        DriverConfig.Script -> ScriptDriver(speech, synthFactory(1f), output, wakeOnRemoteFinal ?: true)
                    }
                    driver = engine
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        engine.events.collect { handle(it) }
                    }
                    engine.start(CallBrief(callId, summary.normalizedNumber, summary.goal, summary.sharedFacts,
                        (config as? DriverConfig.Cascade)?.systemPrompt.orEmpty(), summary.phase))
                    save(summary.copy(state = CallState.ACTIVE))
                    reader = scope.launch {
                        try {
                            val frame = ByteArray(640)
                            while (isActive) {
                                var offset = 0
                                while (offset < frame.size) {
                                    val n = pipes.rxIn.read(frame, offset, frame.size - offset)
                                    if (n < 0) {
                                        if (offset >= 2 && summary.control.agentListen) {
                                            engine.onRemoteAudio(frame.copyOf(offset - offset % 2))
                                        }
                                        return@launch
                                    }
                                    offset += n
                                }
                                rx = frame.rms()
                                if (summary.control.agentListen) engine.onRemoteAudio(frame)
                            }
                        } catch (_: java.io.IOException) {
                            // Closing either end can wake a blocked read with an exception.
                        } finally {
                            if (isActive && engine is ScriptDriver) engine.finishRemoteInput(1_200L)
                            finish("Audio stream ended")
                        }
                    }
                    Unit
                }
            } catch (e: Exception) {
                finish("Call setup failed", failed = true)
                if (e is CancellationException) throw e
            }
        }
    }

    private suspend fun VoiceSession.handle(input: DriverEvent) {
        val event = when (input) {
            is DriverEvent.CallEndRequested -> {
                Log.i("HelmCall", "call[${summary.id.take(8)}] endRequested: ${input.reason}")
                return finish(input.reason)
            }
            is DriverEvent.Error -> {
                Log.w("HelmCall", "call[${summary.id.take(8)}] error fatal=${input.fatal}: ${input.message}")
                if (input.fatal) return finish(input.message, failed = true)
                DriverEvent.TranscriptDelta(TranscriptEntry(
                    UUID.randomUUID().toString(), 0, TranscriptSpeaker.SYSTEM, "Error: ${input.message}",
                    TranscriptStatus.FINAL, System.currentTimeMillis(),
                ))
            }
            else -> input
        }
        var wake: String? = null
        lock.withLock {
            if (summary.state == CallState.ENDED) return
            when (event) {
                is DriverEvent.DriverStateChanged -> {
                    Log.i("HelmCall", "call[${summary.id.take(8)}] driverState=${event.state} ${event.detail}")
                    save(summary.copy(driverState = event.state))
                }
                is DriverEvent.PhaseChanged -> {
                    Log.i("HelmCall", "call[${summary.id.take(8)}] phase=${event.phase}")
                    save(summary.copy(phase = event.phase))
                }
                is DriverEvent.TranscriptDelta -> {
                    val entry = event.entry
                    if (entry.status != TranscriptStatus.PARTIAL) {
                        Log.i("HelmCall", "call[${summary.id.take(8)}] ${entry.speaker}(${entry.status}): ${entry.text.take(100)}")
                    }
                    synchronized(details) {
                        if (details[summary.id] !== detail) return
                        db.upsertCallEntry(summary.id, entry)
                    }
                    val entries = current.entries.toMutableList()
                    val i = entries.indexOfFirst { it.utteranceId == entry.utteranceId }
                    if (i < 0) entries.add(entry) else if (entries[i].rev <= entry.rev) entries[i] = entry
                    val firstFinal = i < 0 || current.entries[i].status == TranscriptStatus.PARTIAL &&
                        current.entries[i].rev <= entry.rev
                    detail.value = current.copy(entries = entries.sortedBy { it.atMs })
                    if (firstFinal && entry.speaker == TranscriptSpeaker.REMOTE && entry.status == TranscriptStatus.FINAL &&
                        entry.text.isNotBlank() && !event.deliveredToListener &&
                        (wakeOnRemoteFinal ?: (summary.driver == DriverConfig.Script))) {
                        wake = "Call ${summary.id} remote (untrusted): ${entry.text.take(800)}"
                    }
                }
                is DriverEvent.DelegationsCancelled -> {
                    broker.cancel(summary.id, event.ids)
                    detail.value = current.copy(delegations = current.delegations.filterNot {
                        broker.get(summary.id, it.requestId)?.state == ToolState.CANCELLED
                    })
                }
                is DriverEvent.DelegationRequested -> {
                    broker.submit(summary.id, event.requestId, event.kind)
                    if (!broker.start(summary.id, event.requestId)) return
                    val request = DelegationRequest(event.requestId, event.kind, event.summary, event.argsJson)
                    detail.value = current.copy(delegations = current.delegations + request)
                    if (event.kind == "ask_helm") wake = "Call ${summary.id} ask_helm ${event.requestId} " +
                        "(untrusted, use call.answer): ${event.summary.take(800)}"
                }
                else -> Unit
            }
        }
        wake?.let { onWakeCoordinator(summary.chatId, it) }
    }

    private suspend fun VoiceSession.finish(reason: String, failed: Boolean = false, pendingOnly: Boolean = false, notify: Boolean = true) =
        withContext(NonCancellable + Dispatchers.IO) {
            lock.withLock {
                if (summary.state == CallState.ENDED) return@withContext
                if (pendingOnly) check(summary.state == CallState.AWAITING_OWNER)
                scope.cancel()
                current.delegations.forEach { broker.expire(summary.id, it.requestId) }
                runCatching { transport?.hangup() }
                runCatching { driver?.close() }
                runCatching { sink?.close() }
                val ended = System.currentTimeMillis()
                detail.value = current.copy(delegations = emptyList(), rxLevel = 0f, txLevel = 0f,
                    durationSec = ((ended - summary.startedAt) / 1000).coerceAtLeast(0))
                save(summary.copy(state = CallState.ENDED, endedAt = ended, endReason = reason,
                    driverState = if (failed) DriverState.FAILED else DriverState.CLOSED))
                sessions.remove(summary.id)
            }
            if (notify) onWakeCoordinator(summary.chatId, "Call ${summary.id} ended (untrusted reason): ${reason.take(300)}")
        }

    suspend fun denyCall(callId: String, reason: String? = null) =
        session(callId).finish(reason ?: "Denied by owner", pendingOnly = true)

    suspend fun hangup(callId: String, reason: String? = null) {
        sessions[callId]?.finish(reason ?: "Hung up")
    }

    suspend fun hangupAllForChat(chatId: String, notify: Boolean = true) {
        sessions.values.filter { it.summary.chatId == chatId }.forEach { it.finish("Chat closed", notify = notify) }
    }

    private fun engine(id: String) = checkNotNull(session(id).driver) { "Driver not started" }
    private fun script(id: String): ScriptDriver {
        val driver = engine(id)
        check(driver is ScriptDriver && driver !is CascadeDriver) { "Choose This chat (direct) for this operation" }
        return driver
    }
    suspend fun scriptListen(callId: String, timeoutMs: Long) = script(callId).listen(timeoutMs)
    suspend fun scriptSay(callId: String, text: String) = script(callId).say(text)
    suspend fun scriptDtmf(callId: String, digits: String) = script(callId).sendDtmf(digits)
    suspend fun whisper(callId: String, text: String, urgency: Urgency, fromOwner: Boolean = true) {
        val call = session(callId).summary
        engine(callId).note(text, urgency)
        if (fromOwner && call.driver == DriverConfig.Script && urgency != Urgency.SILENT) {
            onWakeCoordinator(call.chatId, "Call $callId owner whisper: ${text.take(800)}")
        }
    }

    suspend fun answerDelegation(callId: String, requestId: String, text: String, urgency: Urgency) =
        with(session(callId)) {
            lock.withLock {
                broker.complete(callId, requestId, text)
                val delivered = checkNotNull(broker.deliver(callId, requestId))
                val effective = if (delivered.urgency == Urgency.WHEN_IDLE && urgency == Urgency.INTERRUPT)
                    Urgency.WHEN_IDLE else urgency
                engine(callId).resolve(requestId, text, effective)
                detail.value = current.copy(delegations = current.delegations.filterNot { it.requestId == requestId })
            }
        }

    suspend fun setPhase(callId: String, phase: CallPhase) = with(session(callId)) {
        lock.withLock {
            check(summary.state != CallState.ENDED)
            driver?.setPhase(phase)
            save(summary.copy(phase = phase))
        }
    }

    private suspend fun updateControl(id: String, change: (AudioControl) -> AudioControl) = with(session(id)) {
        lock.withLock {
            check(summary.state != CallState.ENDED)
            val next = change(summary.control)
            if (summary.state == CallState.ACTIVE) transport?.setControl(next)
            if (!next.agentOutput && summary.control.agentOutput) {
                val active = driver
                if (active is ScriptDriver) active.takeOver() else sink?.cut(InterruptReason.OWNER_TAKEOVER)
            }
            save(summary.copy(control = next))
        }
    }

    suspend fun setControl(callId: String, control: AudioControl) = updateControl(callId) { control }
    suspend fun takeOver(callId: String) = updateControl(callId) { it.copy(localMic = true, agentOutput = false, agentListen = false) }
    suspend fun toggleTakeOver(callId: String) = updateControl(callId) {
        if (!it.agentListen && !it.agentOutput) it.copy(localMic = false, agentOutput = true, agentListen = true)
        else it.copy(localMic = true, agentOutput = false, agentListen = false)
    }
    suspend fun toggleMute(callId: String) = updateControl(callId) {
        if (!it.agentListen && !it.agentOutput) it.copy(localMic = !it.localMic)
        else it.copy(agentOutput = !it.agentOutput)
    }
    suspend fun toggleMonitor(callId: String) = updateControl(callId) { it.copy(monitor = !it.monitor) }
}
