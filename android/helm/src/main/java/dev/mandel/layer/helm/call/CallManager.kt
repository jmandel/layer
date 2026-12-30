package dev.mandel.layer.helm.call

import android.content.Context
import android.util.Log
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.helm.ChatDb
import dev.mandel.layer.helm.ModelChoice
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal class LocalVoiceModelException : IllegalStateException(
    "Fast voice cannot use an on-phone LLM while live speech recognition is active. Choose a cloud model.",
)

internal fun fastVoiceModel(model: ModelChoice?): ModelChoice? {
    if (model?.onPhone == true) throw LocalVoiceModelException()
    return model
}

/** Helm restarted while it was still asking, and an approval is only good for the request it was shown with. */
internal const val APPROVAL_EXPIRED = "Approval expired"

internal const val WATCHDOG_NUDGE =
    "If the other party is waiting, respond briefly. If they asked you to hold, or a greeting or menu is still playing, stay quiet."

private val fixedEndReasons = setOf(APPROVAL_EXPIRED, "Hung up", "Remote hangup", "Maximum duration reached", "Call setup failed",
    "Denied by owner", "Superseded", "Session interrupted", "Chat closed", "Provider driver not yet configured")

/** The agent writes some end reasons itself, and those can describe the conversation. */
internal val CallSummary.endCategory: String? get() = when {
    endReason == null || endReason in fixedEndReasons -> endReason
    driverState == DriverState.FAILED -> "Agent failed"
    else -> "Agent ended the call"
}

internal fun bridgeSummary(state: JSONObject?): String {
    if (state == null) return "no bridge counters"
    fun n(key: String) = state.opt(key) ?: "?"
    return "rx=${n("rxRate")}Hz tx=${n("txRate")}Hz txBuffer=${n("txBufferFrames")} trackUnderruns=${n("trackUnderruns")} " +
        "ringUnderruns=${n("txUnderruns")} rearms=${n("txRearms")} overflows=${n("txOverflows")} " +
        "rxEvictions=${n("rxEvictions")} rxDropped=${n("rxDroppedFrames")} flushes=${n("flushes")} micMute=${n("micMute")} route=${n("commDevice")}"
}

/** One per process. Queue recovery ahead of any call reads or writes. */
class CallManager internal constructor(
    ctx: Context, private val db: ChatDb, inference: LayerInference,
    private val modelCallFactory: (String) -> CallLlmClient = { selector ->
        val model = selector.takeUnless { it.isBlank() || it == "fast" || it == "fast-local" }?.let {
            ModelChoice(it, it.substringBefore('/', ""), it.substringAfter('/'))
        }
        LayerCallLlmClient(ctx, inference, fastVoiceModel(model))
    },
    liveVoiceProviders: () -> Set<String> = { emptySet() },
    private val onWakeCoordinator: (String, String) -> Unit = { _, _ -> },
    private val onApproved: () -> Unit = {},
    private val prepareCellular: suspend () -> Unit = {},
    private val cellularFactory: () -> CallLine = ::CellularCallTransport,
    private val liveVoice: LiveVoiceTransport = LayerLiveVoiceTransport(inference),
    speech: LiveSpeechSource? = null,
    private val silenceTimeoutMs: Long = 3_000L,
    private val synthFactory: (Float) -> SpeechSynthesizer = { rate ->
        LayerTtsSynthesizer(inference, lazy { AndroidTtsSynthesizer(ctx, rate) }, voiceRate = rate)
    },
    peerSynthFactory: (Float) -> SpeechSynthesizer = { AndroidTtsSynthesizer(ctx, it) },
) {
    private val directSpeech = speech ?: LayerLiveSpeechSource(inference, LiveAsrProfile.DIRECT)
    private val fastSpeech = speech ?: LayerLiveSpeechSource(inference, LiveAsrProfile.FAST_VOICE)
    private val virtualRecordings = ctx.externalCacheDir?.let { File(it, "call-recordings") }
    // Real conversations stay in private storage. Shell programs can read the external cache.
    private val cellularRecordings = File(ctx.noBackupFilesDir, "call-diagnostics")
    val exchange = VirtualExchange({ peerSynthFactory(1f) },
        LayerPeerSpeechRecognizer(speech ?: LayerLiveSpeechSource(inference, LiveAsrProfile.PEER)),
        liveVoice, liveVoiceProviders,
        virtualRecordings)
    private val requestLock = Mutex()
    private val sessions = ConcurrentHashMap<String, VoiceSession>()
    private val details = ConcurrentHashMap<String, MutableStateFlow<CallDetailState?>>()
    private val calls = MutableStateFlow<List<CallSummary>>(emptyList())
    val allCalls = calls.asStateFlow()
    fun activeChatId(): String? = calls.value.firstOrNull { it.ongoing }?.chatId ?: calls.value.firstOrNull()?.chatId

    init {
        db.later {
            val recovered = db.listCalls().map { row ->
                if (row.state == CallState.ENDED) row else row.copy(state = CallState.ENDED,
                    driverState = DriverState.CLOSED, endedAt = System.currentTimeMillis(),
                    endReason = if (row.state == CallState.AWAITING_OWNER) APPROVAL_EXPIRED else "Session interrupted").also(db::upsertCall)
            }
            calls.update { live -> live + recovered.filterNot { row -> live.any { it.id == row.id } } }
        }
    }

    private fun detailFlow(id: String) = details.computeIfAbsent(id) {
        MutableStateFlow(db.getCall(id)?.let { row ->
            CallDetailState(row, entries = db.listCallEntries(id))
        })
    }

    fun peekDetail(callId: String): StateFlow<CallDetailState?>? = details[callId]

    fun meters(callId: String): StateFlow<CallMeters> {
        sessions[callId]?.let { return it.meters }
        val row = details[callId]?.value?.summary
        val duration = row?.let { ((it.endedAt ?: it.startedAt) - it.startedAt).coerceAtLeast(0) / 1000 } ?: 0L
        return MutableStateFlow(CallMeters(durationSec = duration))
    }

    fun detail(callId: String): StateFlow<CallDetailState?> = detailFlow(callId).asStateFlow()

    private fun VoiceSession.save(row: CallSummary) = synchronized(details) {
        if (details[row.id] !== detail) return@synchronized
        detail.value = current.copy(summary = row)
        if (!canNudge()) silenceTimer?.cancel()
        calls.update { rows ->
            if (rows.none { it.id == row.id }) listOf(row) + rows
            else rows.map { if (it.id == row.id) row else it }.sortedByDescending { it.startedAt }
        }
        db.later { if (details[row.id] === detail) db.upsertCall(row) }
    }

    // Sync can remove an idle chat while its call is still running. Detach it
    // before deleting the DB rows so a late clock or driver event cannot restore it.
    internal fun forgetChat(chatId: String) {
        val removed = synchronized(details) {
            val rows = calls.value.filter { it.chatId == chatId }
            rows.forEach { details.remove(it.id) }
            db.later {
                for (row in rows) for (type in listOf("wav", "jsonl")) File(cellularRecordings, "${row.id}.$type").delete()
            }
            calls.update { list -> list.filterNot { it.chatId == chatId } }
            rows.mapNotNull { sessions[it.id] }
        }
        removed.forEach { it.scope.launch { it.requestEnd("Chat closed", notify = false) } }
    }

    suspend fun requestCall(chatId: String, spec: CallSpec): CallSummary = requestLock.withLock {
        val number = DialPolicy.normalize(spec.number)
        require(spec.maxDurationSec > 0)
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val label = recipientName(spec.displayLabel).ifEmpty {
            exchange.directory().find { it.number == number }?.label ?: UNKNOWN_RECIPIENT
        }
        val row = CallSummary(id, chatId, spec.number, number, label, spec.goal, spec.sharedFacts.toList(),
            spec.driver, CallState.AWAITING_OWNER, DriverState.IDLE, spec.phase, spec.control, now, null, null,
            spec.maxDurationSec).run { copy(control = safe(control)) }
        sessions.values.filter { it.summary.chatId == chatId && it.summary.state == CallState.AWAITING_OWNER }
            .forEach { it.requestEnd("Superseded", pendingOnly = true, notify = false, automatic = true) }
        val flow = MutableStateFlow<CallDetailState?>(CallDetailState(row))
        val session = VoiceSession(flow, spec.wakeOnRemoteFinal) { start, end ->
            scope.launch {
                lock.withLock {
                    if (!summary.liveDriver || end <= lastRemoteFinalMs) return@withLock
                    if (lastRemoteFinalMs < start || lastRemoteUtteranceId == null) lastRemoteUtteranceId = "rx-$start"
                    if (lastRemoteUtteranceId == nudgedUtteranceId && end > nudgedAtMs) nudgedUtteranceId = null
                    lastRemoteFinalMs = end
                    armWatchdog()
                }
            }
        }
        details[id] = flow
        sessions[id] = session
        session.save(row)
        row
    }

    /** Asks the owner anew, with what the expired request said. */
    suspend fun requestAgain(callId: String) {
        val row = calls.value.firstOrNull { it.id == callId && it.endReason == APPROVAL_EXPIRED } ?: return
        // A second tap, or a newer request, is already waiting.
        if (calls.value.any { it.chatId == row.chatId && it.state != CallState.ENDED }) return
        with(row) { requestCall(chatId, CallSpec(number, goal, sharedFacts, driver, displayLabel, maxDurationSec, phase, control)) }
    }

    /** Counters of a call's audio bridge. A test line has none. */
    internal fun bridgeState(callId: String): String? = sessions[callId]?.lastBridge?.let(::bridgeSummary)

    private fun session(id: String) = checkNotNull(sessions[id]) { "Call is not open" }

    suspend fun approveCall(callId: String, driverOverride: DriverConfig? = null): Unit = withContext(Dispatchers.IO) {
        val session = session(callId)
        with(session) {
            lock.withLock {
                check(summary.state == CallState.AWAITING_OWNER && details[callId] === detail)
                val config = driverOverride ?: summary.driver
                val now = System.currentTimeMillis()
                val grant = with(summary) {
                    DialGrant(id, number, normalizedNumber, goal, sharedFacts, config.kind, maxDurationSec,
                        issuedAtMs = now, expiresAtMs = now + DialPolicy.TTL_MS)
                }
                detail.value = current.copy(grant = DialPolicy.consume(grant, now))
                save(summary.copy(driver = config, state = CallState.PREPARING,
                    driverState = DriverState.CONNECTING, startedAt = now))
            }
            onApproved()
            val config = summary.driver
            if (config is DriverConfig.OpenAiRealtime) {
                requestEnd("Provider driver not yet configured", failed = true)
                return@withContext
            }
            startClock {
                if (summary.ownerInControl) {
                    Log.i("HelmCall", "Duration limit deferred while owner controls call $callId")
                    detail.filterNotNull().first { !it.summary.ownerInControl }
                }
                requestEnd("Maximum duration reached", automatic = true)
            }
            try {
                val number = summary.normalizedNumber
                val route = if (number.startsWith(TEST_PREFIX)) exchange.openLine(number) else cellularFactory()
                lock.withLock {
                    if (summary.state == CallState.ENDED) return@withContext
                    line = route
                    if (route is VirtualLine) route.setControl(summary.control)
                    else cellularRecorder = CallDiagnosticsRecorder(cellularRecordings, callId, CELLULAR_AUDIO_FRAMES)
                }
                scope.launch {
                    route.state.collect { next ->
                        if (next == CallState.ENDED) {
                            val engine = lock.withLock {
                                if (summary.state != CallState.ACTIVE) return@withLock null
                                save(summary.copy(state = CallState.DRAINING))
                                driver
                            }
                            engine?.finishRemoteInput(2_000L)
                            requestEnd("Remote hangup")
                        } else lock.withLock {
                            if (next != CallState.ACTIVE && next.ordinal > summary.state.ordinal) save(summary.copy(state = next))
                        }
                    }
                }
                suspend fun startDriver() {
                    val output = sink
                    val engine = when (config) {
                        is DriverConfig.Cascade -> {
                            val client = modelCallFactory(config.modelSelector)
                            CascadeDriver(fastSpeech, synthFactory(config.voiceRate), output, client, config.fillersEnabled)
                        }
                        is DriverConfig.GptLive -> LayerLiveVoiceDriver(config.kind, config.model,
                            config.voice, config.optionsJson, output, liveVoice)
                        is DriverConfig.GeminiLive -> LayerLiveVoiceDriver(config.kind, config.model,
                            config.voice, config.optionsJson, output, liveVoice)
                        is DriverConfig.OpenAiRealtime -> error("Unsupported voice driver")
                        DriverConfig.Script -> ScriptDriver(directSpeech, synthFactory(1f), output, wakeOnRemoteFinal ?: true)
                    }
                    driver = engine
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        engine.events.collect { handle(it) }
                    }
                    engine.start(CallBrief(callId, summary.normalizedNumber, summary.goal, summary.sharedFacts,
                        config.systemPrompt, summary.phase, recipientName(summary.displayLabel)))
                }

                val cellular = summary.cellular
                val preconnect = cellular || !summary.liveDriver
                if (cellular) prepareCellular()
                if (preconnect) lock.withLock {
                    if (summary.state == CallState.ENDED) return@withContext
                    // Register the driver before dialing so finish() owns cleanup on open failure.
                    startDriver()
                }
                recorder?.event("dial")
                route.open(callId, number, session)
                recorder?.event("open")
                lock.withLock {
                    if (summary.state == CallState.ENDED) return@withContext
                    route.setControl(summary.control)
                    if (!preconnect) startDriver()
                    save(summary.copy(state = CallState.ACTIVE))
                    recorder?.event("active")
                }
                if (cellular) scope.launch {
                    recordBridge("open")
                    while (true) {
                        delay(1_000)
                        recordBridge("poll")
                    }
                }
            } catch (e: Exception) {
                val message = (e as? LocalVoiceModelException)?.message ?: "Call setup failed"
                requestEnd(message, failed = true)
                if (e is CancellationException) throw e
            }
        }
    }

    // Only +999 lines have a local monitor. On a real call it would feed the speaker back to the mic.
    private fun CallSummary.safe(next: AudioControl) = if (cellular) next.copy(monitor = false) else next

    private suspend fun VoiceSession.recordBridge(at: String) {
        val log = cellularRecorder ?: return
        val state = try { line?.bridgeState() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null } ?: return
        // Free text can quote the number. Everything else is a counter or a setting.
        state.remove("callId")
        state.remove("detail")
        lastBridge = state
        log.event("bridge") {
            put("at", at)
            for (key in state.keys()) put(key, state.get(key))
        }
    }

    private suspend fun VoiceSession.flushLine(generation: Long, reason: InterruptReason) {
        val began = System.nanoTime()
        line?.flush(generation)
        val ms = (System.nanoTime() - began) / 100_000 / 10.0
        recorder?.event("flush") { put("generation", generation).put("reason", reason.name).put("durationMs", ms) }
        // The bridge notes what it discarded. Reading that first would hold up the flush.
        if (cellularRecorder != null) scope.launch { recordBridge("flush") }
    }

    private suspend fun VoiceSession.finishDiagnostics() {
        val log = cellularRecorder ?: return
        runCatching {
            recordBridge("end")
            val row = summary
            log.event("end") {
                put("reason", row.endCategory).put("durationMs", (row.endedAt ?: row.startedAt) - row.startedAt)
            }
            Log.i("HelmCall", "call[${row.id.take(8)}] audio ${bridgeSummary(lastBridge)}")
        }
        log.close()
    }

    private val CallSummary.ownerInControl get() = control.localMic || (!control.agentOutput && !control.agentListen)

    private val CallSummary.liveDriver get() = driver is DriverConfig.GeminiLive || driver is DriverConfig.GptLive

    private fun VoiceSession.canNudge() = with(summary) {
        state == CallState.ACTIVE && driverState == DriverState.READY &&
            liveDriver && control.agentOutput && control.agentListen &&
            phase == CallPhase.HUMAN && !ownerInControl && current.delegations.isEmpty()
    }

    private fun VoiceSession.agentActivity() {
        lastAgentActivityMs = System.currentTimeMillis()
        silenceTimer?.cancel()
        silenceTimer = null
    }

    private fun VoiceSession.unanswered() = lastRemoteFinalMs > lastAgentActivityMs &&
        lastRemoteUtteranceId != null && lastRemoteUtteranceId != nudgedUtteranceId

    private fun VoiceSession.armWatchdog(restartTimeout: Boolean = false) {
        silenceTimer?.cancel()
        if (!canNudge() || !unanswered()) return
        val since = maxOf(lastRemoteFinalMs, readyAtMs)
        val elapsed = if (restartTimeout) 0L else {
            (System.currentTimeMillis() - since).coerceIn(0L, silenceTimeoutMs)
        }
        silenceTimer = scope.launch {
            var waitMs = silenceTimeoutMs - elapsed
            var played = false
            while (true) {
                delay(waitMs)
                waitMs = silenceTimeoutMs
                while (sink.stats.bufferedSamples > 0) {
                    delay(100)
                    played = true
                }
                // Require a full quiet interval after the last buffered frame.
                if (played) {
                    played = false
                    continue
                }
                lock.withLock {
                    if (!isActive || !canNudge() || !unanswered()) return@launch
                    if (remoteAudioActive || sink.stats.bufferedSamples > 0) {
                        played = true
                        return@withLock
                    }
                    nudgedUtteranceId = lastRemoteUtteranceId
                    nudgedAtMs = System.currentTimeMillis()
                    recorder?.event("watchdog") {
                        put("lastRemoteFinalMs", lastRemoteFinalMs).put("utteranceId", lastRemoteUtteranceId)
                    }
                    driver?.note(WATCHDOG_NUDGE, Urgency.INTERRUPT)
                    return@launch
                }
            }
        }
    }

    private fun TranscriptEntry.recordedEnd(fallback: Long): Long =
        metaJson?.let { runCatching { JSONObject(it).optLong("endMs", fallback) }.getOrNull() } ?: fallback

    private fun TranscriptEntry.timed(endMs: Long, fields: JSONObject.() -> Unit = {}): TranscriptEntry {
        val meta = metaJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        return copy(metaJson = meta.put("startMs", atMs).put("endMs", endMs).apply(fields).toString())
    }

    private fun VoiceSession.persist(entry: TranscriptEntry) {
        val id = summary.id
        db.later { if (details[id] === detail) db.upsertCallEntry(id, entry) }
    }

    private suspend fun VoiceSession.handle(input: DriverEvent) {
        val event = when (input) {
            is DriverEvent.CallEndRequested -> {
                Log.i("HelmCall", "call[${summary.id.take(8)}] endRequested: ${input.reason}")
                return requestEnd(input.reason, automatic = true)
            }
            is DriverEvent.Error -> {
                Log.w("HelmCall", "call[${summary.id.take(8)}] error fatal=${input.fatal}: ${input.message}")
                if (input.fatal) return requestEnd(input.message, failed = true, automatic = true)
                DriverEvent.TranscriptDelta(TranscriptEntry(
                    UUID.randomUUID().toString(), 0, TranscriptSpeaker.SYSTEM, "Error: ${input.message}",
                    TranscriptStatus.FINAL, System.currentTimeMillis(),
                ))
            }
            else -> input
        }
        var wake: String? = null
        lock.withLock {
            if (summary.state == CallState.ENDED || driver == null) return
            when (event) {
                DriverEvent.AgentAudio -> agentActivity()
                is DriverEvent.SpeechStarted -> {
                    bargeIn(event.generation)
                    flushLine(event.generation, InterruptReason.BARGE_IN)
                    armWatchdog(restartTimeout = true)
                }
                is DriverEvent.DriverStateChanged -> {
                    Log.i("HelmCall", "call[${summary.id.take(8)}] driverState=${event.state} ${event.detail}")
                    recorder?.event("driver") { put("state", event.state.name) }
                    if (event.state == DriverState.READY) {
                        readyAtMs = System.currentTimeMillis()
                        recorder?.event("driverReady")
                    }
                    save(summary.copy(driverState = event.state))
                    if (event.state == DriverState.READY) armWatchdog(restartTimeout = true)
                }
                is DriverEvent.PhaseChanged -> {
                    Log.i("HelmCall", "call[${summary.id.take(8)}] phase=${event.phase}")
                    save(summary.copy(phase = event.phase))
                }
                is DriverEvent.TranscriptDelta -> {
                    val id = summary.id
                    if (details[id] !== detail) return
                    val entries = current.entries.toMutableList()
                    val i = entries.indexOfFirst { it.utteranceId == event.entry.utteranceId }
                    val old = entries.getOrNull(i)
                    if (old != null && old.rev > event.entry.rev) return
                    val now = System.currentTimeMillis()
                    val changed = old?.text != event.entry.text
                    val burst = if (summary.liveDriver && event.entry.speaker == TranscriptSpeaker.REMOTE) {
                        transcriptBurst(old, now)
                    } else null
                    val start = old?.atMs ?: burst?.startMs?.coerceAtLeast(summary.startedAt) ?: event.entry.atMs
                    val end = when {
                        burst != null -> burst.endMs.coerceIn(start, now)
                        event.entry.speaker == TranscriptSpeaker.TOOL && event.entry.text.startsWith("DTMF ") ->
                            start + 250L
                        event.entry.speaker == TranscriptSpeaker.REMOTE && !changed -> old.recordedEnd(now)
                        event.entry.speaker == TranscriptSpeaker.AGENT && summary.liveDriver ->
                            now + sink.stats.bufferedSamples / 16
                        else -> now
                    }
                    val entry = event.entry.copy(atMs = start,
                        metaJson = event.entry.metaJson ?: old?.metaJson).timed(end)
                    if (burst != null && entry.status == TranscriptStatus.FINAL) consumedBurstStartMs = burst.startMs
                    val firstFinal = old == null || old.status == TranscriptStatus.PARTIAL
                    when (entry.speaker) {
                        TranscriptSpeaker.AGENT, TranscriptSpeaker.TOOL -> agentActivity()
                        TranscriptSpeaker.REMOTE -> if (changed && entry.text.isNotBlank() &&
                            entry.status != TranscriptStatus.INTERRUPTED) {
                            // Late text identifies the same turn that may already have been nudged.
                            if (burst != null && nudgedUtteranceId == "rx-${burst.startMs}") {
                                nudgedUtteranceId = entry.utteranceId
                            }
                            lastRemoteUtteranceId = entry.utteranceId
                            lastRemoteFinalMs = if (burst != null) end else now
                            armWatchdog()
                        }
                        else -> Unit
                    }
                    if (old == null) {
                        entries.add(entry)
                        entries.sortBy { it.atMs }
                    } else entries[i] = entry
                    detail.value = current.copy(entries = entries)
                    persist(entry)
                    if (old == null || entry.status != TranscriptStatus.PARTIAL) {
                        Log.i("HelmCall", "call[${id.take(8)}] ${entry.speaker}(${entry.status}) ${entry.utteranceId} rev=${entry.rev}")
                    }
                    recorder?.event("transcript") {
                        put("utteranceId", entry.utteranceId).put("rev", entry.rev).put("speaker", entry.speaker.name)
                        put("status", entry.status.name).put("atMs", entry.atMs)
                    }
                    if (firstFinal && entry.speaker == TranscriptSpeaker.REMOTE && entry.status == TranscriptStatus.FINAL &&
                        (entry.text.isNotBlank() || event.interruptedSpoken != null) && !event.deliveredToListener &&
                        (summary.phase != CallPhase.IVR || summary.driver !is DriverConfig.Cascade) &&
                        (wakeOnRemoteFinal ?: (summary.driver == DriverConfig.Script))) {
                        val message = if (entry.text.isBlank()) "Remote interrupted (no speech recognized)"
                            else "remote (untrusted): ${entry.text.take(800)}"
                        val cut = event.interruptedSpoken?.let { " (cut off after: ${JSONObject.quote(it)})" }.orEmpty()
                        wake = "Call ${summary.id} $message$cut"
                    }
                }
                is DriverEvent.DelegationsCancelled -> {
                    broker.cancel(summary.id, event.ids)
                    // Detached lookups may still deliver a late result, but the agent has stopped waiting.
                    val (cancelled, remaining) = current.delegations.partition {
                        it.requestId in event.ids && when (broker.get(summary.id, it.requestId)?.state) {
                            ToolState.CANCELLED, ToolState.DETACHED -> true
                            else -> false
                        }
                    }
                    detail.value = current.copy(delegations = remaining)
                    for (request in cancelled) if (request.kind == "ask_helm") {
                        recordSupervision(TranscriptSpeaker.TOOL, "ask_helm cancelled", "lookup_cancelled",
                            Urgency.SILENT, request.requestId)
                    }
                }
                is DriverEvent.DelegationRequested -> {
                    agentActivity()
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

    private suspend fun VoiceSession.requestEnd(
        reason: String, failed: Boolean = false, pendingOnly: Boolean = false,
        notify: Boolean = true, automatic: Boolean = false,
    ) = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock {
            if (summary.state == CallState.ENDED) return@withContext
            // Decide under the same lock as takeover, after any pending line I/O.
            if (automatic && summary.state == CallState.DRAINING) return@withContext
            if (automatic && summary.ownerInControl) {
                Log.i("HelmCall", "Keeping owner call ${summary.id} active: $reason")
                if (failed && driver != null) disconnectAgent()
                return@withContext
            }
            if (pendingOnly) {
                if (automatic && summary.state != CallState.AWAITING_OWNER) return@withContext
                check(summary.state == CallState.AWAITING_OWNER)
            }
            finish(reason, failed)
        }
        if (notify) onWakeCoordinator(summary.chatId, "Call ${summary.id} ended (untrusted reason): ${reason.take(300)}")
    }

    private fun VoiceSession.disconnectAgent() {
        runCatching { driver?.close() }
        driver = null
        val note = TranscriptEntry(UUID.randomUUID().toString(), 0, TranscriptSpeaker.SYSTEM,
            "Voice agent disconnected; call remains active with you.", TranscriptStatus.FINAL, System.currentTimeMillis())
        detail.value = current.copy(entries = current.entries + note)
        persist(note)
        save(summary.copy(driverState = DriverState.FAILED))
    }

    private suspend fun VoiceSession.finish(reason: String, failed: Boolean) {
        scope.cancel()
        current.delegations.forEach { broker.expire(summary.id, it.requestId) }
        runCatching { line?.hangup() }
        runCatching { driver?.close() }
        val ended = System.currentTimeMillis()
        val entries = current.entries.map {
            if (it.status != TranscriptStatus.PARTIAL) it
            else {
                val end = if (it.speaker == TranscriptSpeaker.REMOTE) it.recordedEnd(ended) else ended
                it.copy(status = TranscriptStatus.FINAL).timed(end).also { final -> persist(final) }
            }
        }
        detail.value = current.copy(entries = entries, delegations = emptyList())
        meters.value = CallMeters(durationSec = ((ended - summary.startedAt) / 1000).coerceAtLeast(0))
        save(summary.copy(state = CallState.ENDED, endedAt = ended, endReason = reason,
            driverState = if (failed) DriverState.FAILED else DriverState.CLOSED))
        sessions.remove(summary.id)
        finishDiagnostics()
    }

    private fun recordings(id: String) = listOfNotNull(cellularRecordings, virtualRecordings)
        .firstOrNull { File(it, "$id.jsonl").isFile }

    /** Only [ServerProvider] reads these, for tools/helm-calls. */
    internal fun diagnosticFile(id: String, audio: Boolean): File? {
        require(id.matches(Regex("[A-Za-z0-9-]+")))
        return recordings(id)?.let { File(it, if (audio) "$id.wav" else "$id.jsonl") }?.takeIf { it.isFile }
    }

    /** No numbers, names, goals or model-written reasons. */
    internal fun diagnosticListing(): String = JSONArray(db.listCalls().map { row ->
        JSONObject().put("id", row.id).put("at", row.startedAt).put("line", if (row.cellular) "cellular" else "virtual")
            .put("state", row.state.name).put("durationMs", row.endedAt?.let { it - row.startedAt })
            .put("endReason", row.endCategory).put("driver", row.driver.kind)
            .put("diagnostics", recordings(row.id) != null)
    }).toString()

    suspend fun denyCall(callId: String, reason: String? = null) =
        session(callId).requestEnd(reason ?: "Denied by owner", pendingOnly = true)

    suspend fun hangup(callId: String, reason: String? = null) {
        sessions[callId]?.requestEnd(reason ?: "Hung up")
    }

    suspend fun hangupAllForChat(chatId: String, notify: Boolean = true) {
        sessions.values.filter { it.summary.chatId == chatId }.forEach { it.requestEnd("Chat closed", notify = notify) }
    }

    private fun engine(id: String) = checkNotNull(session(id).driver) { "Driver not started" }
    private fun script(id: String): ScriptDriver {
        val driver = engine(id)
        check(driver is ScriptDriver && driver !is CascadeDriver) { "Choose This chat (direct) for this operation" }
        return driver
    }
    suspend fun scriptListen(callId: String, timeoutMs: Long, onHeard: (Long) -> Unit = {}): String? {
        val (sequence, text) = script(callId).listenWithSequence(timeoutMs) ?: return null
        onHeard(sequence)
        return text
    }
    internal fun wakesOnRemoteFinalOrEnded(callId: String): Boolean {
        val row = allCalls.value.firstOrNull { it.id == callId } ?: return false
        return row.state == CallState.ENDED ||
            (row.driver == DriverConfig.Script && sessions[callId]?.wakeOnRemoteFinal != false)
    }

    internal fun remoteSequences(chatId: String) = sessions.values.mapNotNull { session ->
        val row = session.summary
        if (row.chatId == chatId && row.driver == DriverConfig.Script)
            row.id to ((session.driver as? ScriptDriver)?.currentRemoteSeq() ?: 0L)
        else null
    }.toMap()

    suspend fun scriptSay(callId: String, text: String, expectedRemoteSeq: Long? = null) =
        script(callId).say(text, expectedRemoteSeq)
    internal suspend fun testTone(callId: String): SayResult {
        val driver = script(callId)
        val log = sessions[callId]?.recorder
        log?.event("testTone") { put("state", "start") }
        return driver.testTone().also { log?.event("testTone") { put("state", if (it.interrupted) "cut" else "end") } }
    }
    suspend fun scriptDtmf(callId: String, digits: String) = script(callId).sendDtmf(digits)

    private fun VoiceSession.recordSupervision(
        speaker: TranscriptSpeaker, text: String, kind: String, urgency: Urgency, requestId: String? = null,
    ) {
        agentActivity()
        val now = System.currentTimeMillis()
        val entry = TranscriptEntry(UUID.randomUUID().toString(), 0, speaker, text,
            TranscriptStatus.FINAL, now).timed(now) {
            put("kind", kind).put("urgency", urgency.name)
            if (requestId != null) put("requestId", requestId)
        }
        detail.value = current.copy(entries = current.entries + entry)
        persist(entry)
        recorder?.event("supervision") {
            put("kind", kind).put("urgency", urgency.name).put("utteranceId", entry.utteranceId)
            if (requestId != null) put("requestId", requestId)
        }
    }

    suspend fun whisper(callId: String, text: String, urgency: Urgency, fromOwner: Boolean = true) {
        val call = with(session(callId)) {
            lock.withLock {
                engine(callId).note(text, urgency)
                if (fromOwner) {
                    recordSupervision(TranscriptSpeaker.OWNER, text, "owner_whisper", urgency)
                } else {
                    recordSupervision(TranscriptSpeaker.SYSTEM, "Supervisor note (${urgency.name.lowercase()}): $text",
                        "supervisor_note", urgency)
                }
                summary
            }
        }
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
                recordSupervision(TranscriptSpeaker.TOOL, "Supervisor answer: $text", "supervisor_answer", effective, requestId)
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

    private suspend fun updateControl(id: String, change: VoiceSession.(AudioControl) -> AudioControl) = with(session(id)) {
        lock.withLock {
            check(summary.state != CallState.ENDED)
            val next = summary.safe(change(summary.control))
            if (summary.state == CallState.ACTIVE) line?.setControl(next)
            if (!next.agentOutput && summary.control.agentOutput) {
                val active = driver
                if (active is ScriptDriver) active.takeOver() else sink.cut(InterruptReason.OWNER_TAKEOVER)
                flushLine(sink.generation, InterruptReason.OWNER_TAKEOVER)
            }
            save(summary.copy(control = next))
        }
    }

    suspend fun setControl(callId: String, control: AudioControl) = updateControl(callId) { control }
    suspend fun takeOver(callId: String) = updateControl(callId) { it.copy(localMic = true, agentOutput = false, agentListen = false) }
    suspend fun toggleTakeOver(callId: String) = updateControl(callId) {
        if (!it.agentListen && !it.agentOutput) {
            if (driver == null || summary.driverState == DriverState.FAILED) it
            else it.copy(localMic = false, agentOutput = true, agentListen = true)
        } else it.copy(localMic = true, agentOutput = false, agentListen = false)
    }
    suspend fun toggleMute(callId: String) = updateControl(callId) {
        if (!it.agentListen && !it.agentOutput) it.copy(localMic = !it.localMic)
        else it.copy(agentOutput = !it.agentOutput)
    }
    suspend fun toggleMonitor(callId: String) = updateControl(callId) { it.copy(monitor = !it.monitor) }
}
