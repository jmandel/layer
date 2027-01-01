package dev.mandel.layer.helm.call

import android.content.Context
import android.util.Log
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.LiveTtsVoice
import dev.mandel.layer.client.inference.SynthesisCapability
import dev.mandel.layer.client.inference.VoiceReference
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

enum class HangupOutcome {
    ENDED,
    DRAINING,
    OWNER_IN_CONTROL,
    CALLER_SPEAKING,
    PLAYBACK_PENDING,
}

internal class LocalVoiceModelException : IllegalStateException(
    "Fast voice cannot use an on-phone LLM while live speech recognition is active. Choose a cloud model.",
)

internal fun fastVoiceModel(model: ModelChoice?): ModelChoice? {
    if (model?.onPhone == true) throw LocalVoiceModelException()
    return model
}

/** Helm restarted while it was still asking, and an approval is only good for the request it was shown with. */
internal const val APPROVAL_EXPIRED = "Approval expired"
internal const val DETACHED = "Detached"

internal const val PICKUP_GREETING_NUDGE =
    "The call has connected and the line is quiet. Give your brief, natural opening greeting now."

internal const val WATCHDOG_NUDGE =
    "If the other party is waiting for an answer, respond briefly. Stay quiet during a greeting, menu, transfer, or requested hold. " +
        "If an authorized voicemail recording has started, leave the complete message now. Do not repeat a message already delivered."

private val fixedEndReasons = setOf(APPROVAL_EXPIRED, DETACHED, "Hung up", "Remote hangup", "Maximum duration reached", "Call setup failed",
    "Denied by owner", "Superseded", "Session interrupted", "Chat closed", "Provider driver not yet configured")

private object NoOpSpeechSynthesizer : SpeechSynthesizer {
    override suspend fun speakToSink(text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink) = false
    override fun close() {}
}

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
    private val ctx: Context, private val db: ChatDb, private val inference: LayerInference,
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
    private val pickupGreetingTimeoutMs: Long = 1_800L,
    private val synthFactory: ((Float) -> SpeechSynthesizer)? = null,
    private val capabilities: suspend () -> Capabilities? = { inference.capabilities() },
    private val displayedSynthesis: (() -> List<SynthesisCapability>)? = null,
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
        val duration = row?.talkSeconds() ?: 0L
        return MutableStateFlow(CallMeters(durationSec = duration))
    }

    fun detail(callId: String): StateFlow<CallDetailState?> = detailFlow(callId).asStateFlow()

    private fun VoiceSession.save(row: CallSummary, state: CallDetailState = current) = synchronized(details) {
        // Always commit to the session's private detail flow so a detached/forgotten session
        // immediately observes ENDED and can never dial with a stale summary.
        detail.value = state.copy(summary = row)
        if (canNudge(pickup = true)) {
            if (!pickupClosed && pickupTimer == null) armPickupGreeting()
        } else {
            pickupTimer?.cancel()
            pickupTimer = null
            silenceTimer?.cancel()
        }
        if (details[row.id] !== detail) return@synchronized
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
        removed.forEach { it.scope.launch { it.requestEnd("Chat closed", notify = false, detach = it.summary.attached) } }
    }

    private suspend fun registerPending(
        chatId: String, row: CallSummary, wakeOnRemoteFinal: Boolean?,
    ): CallSummary {
        sessions.values.filter { it.summary.chatId == chatId && it.summary.state == CallState.AWAITING_OWNER }
            .forEach { it.requestEnd("Superseded", pendingOnly = true, notify = false, automatic = true, detach = it.summary.attached) }
        val flow = MutableStateFlow<CallDetailState?>(CallDetailState(row))
        val session = VoiceSession(flow, wakeOnRemoteFinal) { start, end ->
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
        details[row.id] = flow
        sessions[row.id] = session
        session.save(row)
        return row
    }

    suspend fun requestCall(chatId: String, spec: CallSpec, originEntryId: String? = null): CallSummary = requestLock.withLock {
        val number = DialPolicy.normalize(spec.number)
        spec.maxDurationSec?.let { require(it > 0) }
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val label = recipientName(spec.displayLabel).ifEmpty {
            exchange.directory().find { it.number == number }?.label ?: UNKNOWN_RECIPIENT
        }
        val row = CallSummary(id, chatId, spec.number, number, label, spec.goal, spec.sharedFacts.toList(),
            spec.driver, CallState.AWAITING_OWNER, DriverState.IDLE, spec.phase, spec.control, now, null, null,
            spec.maxDurationSec, originEntryId = originEntryId, attached = false).run { copy(control = safe(control)) }
        registerPending(chatId, row, spec.wakeOnRemoteFinal)
    }

    suspend fun requestAttach(chatId: String, spec: CallSpec, originEntryId: String? = null): CallSummary = requestLock.withLock {
        spec.maxDurationSec?.let { require(it > 0) }
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val label = recipientName(spec.displayLabel).ifEmpty { CURRENT_CALL_LABEL }
        val listenOnly = spec.control.localMic && !spec.control.agentOutput && spec.control.agentListen
        val driver = if (listenOnly) DriverConfig.Script() else spec.driver
        val control = if (listenOnly) AudioControl(monitor = false, localMic = true, agentOutput = false, agentListen = true)
            else AudioControl(monitor = false, localMic = false, agentOutput = true, agentListen = true)
        val row = CallSummary(id, chatId, "", "", label, spec.goal, spec.sharedFacts.toList(),
            driver, CallState.AWAITING_OWNER, DriverState.IDLE, spec.phase, control, now, null, null,
            spec.maxDurationSec, originEntryId = originEntryId, attached = true)
        val wake = spec.wakeOnRemoteFinal ?: if (listenOnly) false else null
        registerPending(chatId, row, wake)
    }

    /** Asks the owner anew, with what the expired request said. */
    suspend fun requestAgain(callId: String) {
        val row = calls.value.firstOrNull { it.id == callId && it.endReason == APPROVAL_EXPIRED } ?: return
        // A second tap, or a newer request, is already waiting.
        if (calls.value.any { it.chatId == row.chatId && it.state != CallState.ENDED }) return
        with(row) {
            val spec = CallSpec(number, goal, sharedFacts, driver.withoutRecording(), displayLabel, maxDurationSec, phase, control, attached = attached)
            if (attached) requestAttach(chatId, spec, originEntryId) else requestCall(chatId, spec, originEntryId)
        }
    }

    /** Counters of a call's audio bridge. A test line has none. */
    internal fun bridgeState(callId: String): String? = sessions[callId]?.lastBridge?.let(::bridgeSummary)

    private fun session(id: String) = checkNotNull(sessions[id]) { "Call is not open" }

    private fun VoiceSession.checkPending() {
        check(summary.state == CallState.AWAITING_OWNER && details[summary.id] === detail) { "Approval expired." }
    }

    suspend fun setPendingDriver(id: String, driver: DriverConfig) = with(session(id)) {
        lock.withLock {
            checkPending()
            check(driver.tts != TtsVoice.RECORDED_CLONE || clip != null) { "Record a voice first." }
            detail.value = current.copy(pendingDriver = driver)
        }
    }

    private fun checkVoiceAvailable() {
        check(sessions.values.none { it.summary.ongoing }) { "Finish the ongoing call first." }
    }

    suspend fun attachClip(id: String, pcm16k: ByteArray, durationMs: Int = pcm16k.size / 32) {
        require(durationMs == pcm16k.size / 32)
        val caller = currentCoroutineContext().job
        withContext(Dispatchers.IO) {
            with(session(id)) {
                lock.withLock {
                    checkPending()
                    checkVoiceAvailable()
                    val next = VoiceClip.create(ctx.cacheDir, pcm16k)
                    try {
                        synchronized(details) {
                            caller.ensureActive()
                            checkPending()
                            checkVoiceAvailable()
                            if (voiceOperation !== caller) voiceOperation?.cancel()
                            clip?.close()
                            clip = next
                            detail.value = current.copy(clipId = next.id, clipDurationMs = durationMs,
                                pendingDriver = current.pendingDriver.withoutRecording())
                        }
                    } catch (t: Throwable) {
                        next.close()
                        throw t
                    }
                }
            }
        }
    }

    suspend fun clearClip(id: String) = with(session(id)) {
        lock.withLock {
            checkPending()
            voiceOperation?.cancel()
            clip?.close()
            clip = null
            detail.value = current.copy(clipId = null, clipDurationMs = 0,
                pendingDriver = current.pendingDriver.withoutRecording())
        }
    }

    // Serialize registration with approval, but never hold a session lock during capture or playback.
    private suspend fun voiceOperation(id: String, recording: Boolean, action: suspend VoiceSession.() -> Unit) =
        coroutineScope {
            val job = currentCoroutineContext().job
            with(session(id)) {
                lock.withLock {
                    checkPending()
                    synchronized(details) {
                        checkVoiceAvailable()
                        check(sessions.values.none { it.voiceOperation != null }) { "Voice recording or preview in use." }
                        voiceOperation = job
                        detail.value = current.copy(recording = recording, previewing = !recording)
                    }
                }
                try {
                    action()
                } finally {
                    withContext(NonCancellable) {
                        lock.withLock {
                            voiceOperation = null
                            detail.value = current.copy(recording = false, previewing = false)
                        }
                    }
                }
            }
        }

    suspend fun recordClip(id: String, stop: () -> Boolean, onLevel: suspend (Int, Float) -> Unit) =
        voiceOperation(id, recording = true) {
            val bytes = VoiceReference.record(stop, onLevel)
            attachClip(id, bytes)
        }

    /** Caller owns transient focus and playback. [play] receives mono PCM16 at 16 kHz. */
    suspend fun previewClip(
        id: String, text: String = "Hello, this is how I sound.",
        onFinished: suspend () -> Unit = {}, play: suspend (ByteArray) -> Unit,
    ) =
        voiceOperation(id, recording = false) {
            try {
                val reference = checkNotNull(clip) { "Record a voice first." }
                val caps = capabilities()
                val speech = resolveSpeech(TtsVoice.RECORDED_CLONE, caps, reference.id)
                currentCoroutineContext().ensureActive()
                LayerTtsSynthesizer(inference, lazy { error("Preview has no fallback") }, speech = speech,
                    ttsProtocolVersion = checkNotNull(caps).ttsProtocolVersion, duplicateReference = reference::dup,
                    allowFallback = false).use { it.preview(text, play) }
            } finally {
                onFinished()
            }
        }

    /** Pass the rendered detail to reject a stale tap from either approval card. */
    suspend fun approveCall(
        callId: String, driverOverride: DriverConfig? = null, expected: CallDetailState? = null,
        expectedSavedVoiceId: String? = null,
    ): Unit = withContext(Dispatchers.IO) {
        val session = session(callId)
        with(session) {
            val shown = expected ?: current
            checkPending()
            val attached = summary.attached
            val listenOnly = summary.listenOnly
            val config = if (listenOnly) DriverConfig.Script() else (driverOverride ?: shown.pendingDriver)
            val displayed = displayedSynthesis?.invoke()
            val needSpeech = !listenOnly && config.tts != null
            val caps = if (needSpeech) capabilities() else null
            val operations = mutableListOf<Job>()
            val (approved, reference) = lock.withLock {
                checkPending()
                check(shown.summary.id == callId && current.pendingDriver == shown.pendingDriver && current.clipId == shown.clipId) {
                    "Review the changed call."
                }
                val speech = if (needSpeech) resolveSpeech(checkNotNull(config.tts), caps, clip?.id) else null
                if (speech?.voice == LiveTtsVoice.SAVED_CLONE) {
                    check(expectedSavedVoiceId != null && expectedSavedVoiceId == speech.savedVoiceId &&
                        (displayed == null || displayed.any { it.modelId == speech.modelId && it.savedVoiceId == speech.savedVoiceId })) {
                        "Saved voice changed. Refresh and select it again."
                    }
                }
                check(speech?.clipId == null || speech.clipId == shown.clipId)
                val now = System.currentTimeMillis()
                val grant = if (attached) null else with(summary) {
                    DialGrant(id, number, normalizedNumber, goal, sharedFacts, config.kind, maxDurationSec,
                        issuedAtMs = now, expiresAtMs = now + DialPolicy.TTL_MS)
                }
                synchronized(details) {
                    checkPending()
                    sessions.values.mapNotNullTo(operations) { it.voiceOperation }
                    operations.forEach { it.cancel() }
                    val approval = current.copy(grant = grant?.let { DialPolicy.consume(it, now) }, approvedSpeech = speech,
                        pendingDriver = config, usedSystemVoice = speech != null && speech.modelId == null)
                    save(summary.copy(driver = config, state = CallState.PREPARING,
                        driverState = DriverState.CONNECTING, startedAt = now), approval)
                }
                speech to clip?.takeIf { it.id == speech?.clipId }
            }
            try {
                operations.joinAll()
                if (summary.state == CallState.ENDED || details[callId] !== detail) return@withContext
                onApproved()
            } catch (e: Exception) {
                withContext(NonCancellable) { requestEnd("Call setup failed", failed = true, detach = attached) }
                throw e
            }
            if (config is DriverConfig.OpenAiRealtime) {
                requestEnd("Provider driver not yet configured", failed = true, detach = attached)
                return@withContext
            }
            try {
                val number = summary.normalizedNumber
                val route = if (!attached && number.startsWith(TEST_PREFIX)) exchange.openLine(number) else cellularFactory()
                lock.withLock {
                    if (summary.state == CallState.ENDED || details[callId] !== detail) return@withContext
                    line = route
                    if (route is VirtualLine) route.setControl(summary.control)
                    else cellularRecorder = CallDiagnosticsRecorder(cellularRecordings, callId,
                        if (attached) 0L else CELLULAR_AUDIO_FRAMES)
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
                            val detailText = runCatching { route.bridgeState()?.optString("detail") }.getOrNull()
                            if (attached && detailText == "Another call started") {
                                requestEnd("Another call started", detach = true)
                            } else {
                                requestEnd("Remote hangup", detach = false)
                            }
                        } else lock.withLock {
                            if (next != CallState.ACTIVE && next.ordinal > summary.state.ordinal) save(summary.copy(state = next))
                        }
                    }
                }
                fun synthesizer(rate: Float): SpeechSynthesizer {
                    if (listenOnly) return NoOpSpeechSynthesizer
                    synthFactory?.let { return it(rate) }
                    val speech = checkNotNull(approved)
                    val fallback = lazy { AndroidTtsSynthesizer(ctx, rate) }
                    if (speech.modelId == null) return fallback.value
                    return LayerTtsSynthesizer(inference, fallback, rate, speech, checkNotNull(caps).ttsProtocolVersion,
                        reference?.let { it::dup }, onFallback = {
                            scope.launch { lock.withLock { detail.value = current.copy(usedSystemVoice = true) } }
                        })
                }
                suspend fun startDriver() {
                    val output = sink
                    val engine = when (config) {
                        is DriverConfig.Cascade -> {
                            val client = modelCallFactory(config.modelSelector)
                            CascadeDriver(fastSpeech, synthesizer(config.voiceRate), output, client, config.fillersEnabled,
                                ownerInControl = { summary.ownerInControl },
                                timing = { type, fields -> recorder?.event(type, fields) })
                        }
                        is DriverConfig.GptLive -> LayerLiveVoiceDriver(config.kind, config.model,
                            config.voice, config.optionsJson, output, liveVoice,
                            agentOutput = { summary.control.agentOutput && !summary.ownerInControl })
                        is DriverConfig.GeminiLive -> LayerLiveVoiceDriver(config.kind, config.model,
                            config.voice, config.liveOptions(summary.cellular), output, liveVoice,
                            agentOutput = { summary.control.agentOutput && !summary.ownerInControl })
                        is DriverConfig.OpenAiRealtime -> error("Unsupported voice driver")
                        is DriverConfig.Script -> ScriptDriver(directSpeech, synthesizer(1f), output, wakeOnRemoteFinal ?: !listenOnly)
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
                    if (summary.state == CallState.ENDED || details[callId] !== detail) return@withContext
                    // Register the driver before dialing/attaching so finish() owns cleanup on open failure.
                    startDriver()
                    // Revalidate after driver startup in case forgetChat() detached the session while starting.
                    if (summary.state == CallState.ENDED || details[callId] !== detail) {
                        runCatching { driver?.close() }
                        driver = null
                        return@withContext
                    }
                }
                if (summary.state == CallState.ENDED || synchronized(details) { details[callId] !== detail }) {
                    return@withContext
                }
                recorder?.event(if (attached) "attach" else "dial")
                if (attached) route.attach(callId, summary.control.agentOutput && !summary.control.localMic, session)
                else route.open(callId, number, session)
                recorder?.event("open")
                var endedBeforeOpenCompleted = false
                lock.withLock {
                    if (summary.state == CallState.ENDED || details[callId] !== detail) {
                        endedBeforeOpenCompleted = true
                        return@withLock
                    }
                    save(summary.copy(connectedAt = System.currentTimeMillis()))
                    summary.maxDurationSec?.let { startDeadline(it) }
                    route.setControl(summary.control)
                    if (!preconnect) startDriver()
                    save(summary.copy(state = CallState.ACTIVE))
                    recorder?.event("active")
                }
                if (endedBeforeOpenCompleted) {
                    runCatching { if (attached) route.detach() else route.hangup() }
                    return@withContext
                }
                if (cellular) scope.launch {
                    recordBridge("open")
                    while (true) {
                        delay(1_000)
                        recordBridge("poll")
                    }
                }
            } catch (e: Exception) {
                val message = (e as? LocalVoiceModelException)?.message
                    ?: e.message?.takeIf { attached && it.isNotBlank() }
                    ?: "Call setup failed"
                withContext(NonCancellable) { requestEnd(message, failed = true, detach = attached) }
                if (e is CancellationException) throw e
            }
        }
    }

    private fun VoiceSession.startDeadline(seconds: Int) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        scope.launch {
            fun remainingMs() = (deadline - System.nanoTime() + 999_999L) / 1_000_000L
            if (seconds >= 30) {
                delay(remainingMs() - 15_000L)
                if (!summary.ownerInControl && summary.state == CallState.ACTIVE) {
                    val warning = "About 15 seconds left. Please wrap up now."
                    // A stalled supervisor or provider must not postpone expiry.
                    launch {
                        try {
                            whisper(summary.id, warning, Urgency.WHEN_IDLE, fromOwner = false)
                            if (summary.driver is DriverConfig.Script) {
                                onWakeCoordinator(summary.chatId, "Call ${summary.id} $warning")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            Log.w("HelmCall", "Could not deliver duration warning")
                        }
                    }
                }
            }
            delay(remainingMs())
            expired = true
            closePickup()
            silenceTimer?.cancel()
            val reason = "Maximum duration reached"
            if (summary.attached) {
                // Attached calls always detach on timeout — never hang up the owner's call or wait forever on ownerInControl.
                withTimeoutOrNull(5_000L) { driver?.stopReplies() }
                requestEnd(reason, automatic = true, detach = true)
                return@launch
            }
            withTimeoutOrNull(5_000L) {
                driver?.stopReplies()
                hangup(summary.id, reason, automatic = true, force = true)
            }
            // The owner can take over at any point, including during the playout fence.
            while (isActive) {
                detail.filterNotNull().first { !it.summary.ownerInControl }
                if (requestEnd(reason, automatic = true) != HangupOutcome.OWNER_IN_CONTROL) break
            }
        }
    }

    // Only +999 lines have a local monitor. On a real call it would feed the speaker back to the mic.
    private fun CallSummary.safe(next: AudioControl) = if (cellular) next.copy(monitor = false) else next

    private suspend fun VoiceSession.recordBridge(at: String) {
        val log = cellularRecorder ?: return
        var failed = false
        suspend fun pollState(): JSONObject? = try {
            failed = false
            line?.bridgeState()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
            null
        }
        var state = pollState()
        // On teardown, retry past CallBridge's 500 ms trackLock window whenever a bridge exists or
        // a Binder error occurred, so RX EOF does not drop the terminal "Ended" snapshot.
        var incomplete = false
        if (at == "end" && (state != null || failed || lastBridge != null)) {
            var tries = 0
            while (state?.optString("state") != "Ended" && tries++ < 15) {
                delay(50L)
                val next = pollState()
                if (next != null) state = next
            }
            incomplete = state?.optString("state") != "Ended"
        }
        val finalState = state ?: if (at == "end" && (failed || lastBridge != null)) JSONObject() else return
        // Free text can quote the number. Everything else is a counter or a setting.
        finalState.remove("callId")
        finalState.remove("detail")
        if (state != null) lastBridge = finalState
        log.event("bridge") {
            put("at", at)
            if (incomplete) put("incomplete", true)
            for (key in finalState.keys()) put(key, finalState.get(key))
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

    private fun String.singleLine() = replace(Regex("[\\r\\n\\u0085\\u2028\\u2029]+"), " ")

    private fun CallSummary.trustedStatus() = buildString {
        append("\nStatus (trusted): state=$state driver=${driver.publicKind}")
        driver.tts?.let { append(" tts=${it.wire}") }
        if (attached) append(" mode=${if (listenOnly) "listen" else "speak"}")
        append(" phase=$phase to=${displayLabel.singleLine()}")
        if (normalizedNumber.isNotEmpty()) append(" ($normalizedNumber)")
        if (ownerInControl) append(" ownerInControl=true")
    }

    private val AudioControl.ownerInControl get() = localMic || (!agentOutput && !agentListen)
    private val CallSummary.ownerInControl get() = control.ownerInControl

    private val CallSummary.liveDriver get() = driver is DriverConfig.GeminiLive || driver is DriverConfig.GptLive

    private fun VoiceSession.canNudge(pickup: Boolean = false) = with(summary) {
        state == CallState.ACTIVE && driverState == DriverState.READY &&
            !expired && (liveDriver || (pickup && driver is DriverConfig.Cascade)) &&
            control.agentOutput && control.agentListen &&
            phase == CallPhase.HUMAN && !ownerInControl && current.delegations.isEmpty()
    }

    private fun VoiceSession.armPickupGreeting() {
        pickupTimer = scope.launch {
            while (true) {
                delay(pickupGreetingTimeoutMs)
                lock.withLock {
                    if (!isActive || !canNudge(pickup = true) || pickupClosed ||
                        lastAgentActivityMs != 0L || lastRemoteFinalMs != 0L) return@launch
                    if (remoteAudioActive || sink.stats.bufferedSamples > 0) return@withLock
                    driver?.note(PICKUP_GREETING_NUDGE, Urgency.INTERRUPT)
                    closePickup()
                    return@launch
                }
            }
        }
    }

    private fun VoiceSession.agentActivity() {
        closePickup()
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
            while (true) {
                delay(waitMs)
                if (sink.stats.bufferedSamples > 0) {
                    while (sink.stats.bufferedSamples > 0) delay(100)
                    waitMs = silenceTimeoutMs
                    continue
                }
                lock.withLock {
                    if (!isActive || !canNudge() || !unanswered()) return@launch
                    // Playback needs a fresh quiet interval. A brief RX spike only needs to clear.
                    if (remoteAudioActive || sink.stats.bufferedSamples > 0) {
                        waitMs = 100L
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

    private fun VoiceSession.delegationContext(): String {
        val lines = ArrayDeque<String>()
        var remaining = 1200
        for (entry in current.entries.asReversed()) {
            if (entry.speaker != TranscriptSpeaker.REMOTE && entry.speaker != TranscriptSpeaker.AGENT) continue
            val label = "${entry.speaker} (${entry.status}) "
            val budget = remaining - label.length - 1
            if (budget < 2) break
            var text = entry.text.takeLast(budget - 2)
            var quoted = JSONObject.quote(text)
            while (quoted.length > budget) {
                text = text.drop(text.length / 4 + 1)
                quoted = JSONObject.quote(text)
            }
            lines.addFirst(label + quoted)
            remaining -= lines.first().length + 1
            if (lines.size == 6 || remaining < 40) break
        }
        return "GPT-Live requested assistance. Check approved facts, call.status and call.transcript before acting. " +
            "Recent conversation (untrusted):\n" + lines.joinToString("\n")
    }

    private suspend fun VoiceSession.handle(input: DriverEvent) {
        val event = when (input) {
            is DriverEvent.CallEndRequested -> {
                Log.i("HelmCall", "call[${summary.id.take(8)}] endRequested")
                if (summary.listenOnly) return
                if (summary.cellular && !summary.ownerInControl) {
                    awaitCellularPlayoutFence()
                }
                requestEnd(input.reason, automatic = true)
                return
            }
            is DriverEvent.Error -> {
                Log.w("HelmCall", "call[${summary.id.take(8)}] error fatal=${input.fatal} len=${input.message.length}")
                if (input.fatal) {
                    requestEnd(input.message, failed = true, automatic = true, detach = summary.attached)
                    return
                }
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
                    closePickup()
                    bargeIn(event.generation)
                    flushLine(event.generation, InterruptReason.BARGE_IN)
                    armWatchdog(restartTimeout = true)
                }
                is DriverEvent.DriverStateChanged -> {
                    Log.i("HelmCall", "call[${summary.id.take(8)}] driverState=${event.state} hasDetail=${event.detail.isNotBlank()}")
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
                    if (event.entry.speaker == TranscriptSpeaker.REMOTE) closePickup()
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
                        (wakeOnRemoteFinal ?: (summary.driver is DriverConfig.Script))) {
                        val message = if (entry.text.isBlank()) "remote (untrusted): Remote interrupted (no speech recognized)"
                            else "remote (untrusted): ${entry.text.take(800).singleLine()}"
                        val cut = event.interruptedSpoken?.let { " (cut off after: ${JSONObject.quote(it)})" }.orEmpty()
                        wake = "Call ${summary.id} $message$cut${summary.trustedStatus()}"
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
                    if (event.kind == "ask_helm") {
                        val context = if (event.summary.isBlank()) delegationContext() else event.summary.take(800)
                        wake = "Call ${summary.id} ask_helm ${event.requestId.singleLine()} (untrusted, use call.answer): ${context.singleLine()}${summary.trustedStatus()}"
                    }
                }
                else -> Unit
            }
        }
        wake?.let { onWakeCoordinator(summary.chatId, it) }
    }

    /**
     * Waits briefly for CallBridge's uplink pipe, UplinkRing, and AudioTrack tail to finish
     * transmitting after Helm's sink drained so automatic hangup never clips the final goodbye.
     */
    private suspend fun VoiceSession.awaitCellularPlayoutFence(check: HangupCheck? = null) {
        fun interrupted() = summary.state != CallState.ACTIVE || summary.ownerInControl ||
            check?.callerSpeaking(this) == true

        val bridge = line ?: return
        if (interrupted()) return
        val startNs = System.nanoTime()
        // 1. Serialize after any in-flight tick/write so the last speech frame has entered the pipe,
        //    bounded so a stalled bridge pipe can never block automatic hangup indefinitely.
        withTimeoutOrNull(120L) { runCatching { bridge.awaitUplinkWritten() } }
        val initial = runCatching { bridge.bridgeState() }.getOrNull() ?: return
        val startPushed = initial.optLong("txPushedFrames", -1L)

        // 2. Wait briefly for CallBridge.inject() to drain the pipe into UplinkRing so we don't
        //    observe a premature ringOccupancy == 0 before the final frame arrives.
        var lastState = initial
        val ingressDeadlineNs = startNs + 120_000_000L
        while (System.nanoTime() < ingressDeadlineNs) {
            if (interrupted()) return
            if (lastState.optInt("ringOccupancy", 0) > 0) break
            if (startPushed >= 0L && lastState.optLong("txPushedFrames", startPushed) > startPushed) break
            delay(20L)
            lastState = runCatching { bridge.bridgeState() }.getOrNull() ?: return
        }

        // 3. Wait for UplinkRing to drain completely (bounded monotonic timeout).
        val ringDeadlineNs = startNs + 500_000_000L
        while (System.nanoTime() < ringDeadlineNs) {
            if (interrupted()) return
            if (lastState.optInt("ringOccupancy", 0) <= 0) break
            delay(25L)
            lastState = runCatching { bridge.bridgeState() }.getOrNull() ?: return
        }

        // 4. Wait for AudioTrack hardware buffer + telecom DSP tail (using txBufferFrames so a
        //    prior barge-in flush resetting playbackHeadPosition never skews the estimate).
        if (interrupted()) return
        val txRate = lastState.optInt("txRate", 0)
        val txBufFrames = lastState.optInt("txBufferFrames", 0)
        val tailMs = if (txRate > 0 && txBufFrames > 0) {
            (txBufFrames * 1000L / txRate + 100L).coerceIn(100L, 220L)
        } else {
            140L
        }
        val tailDeadlineNs = System.nanoTime() + tailMs * 1_000_000L
        while (System.nanoTime() < tailDeadlineNs) {
            if (interrupted()) return
            val remainingMs = ((tailDeadlineNs - System.nanoTime()) / 1_000_000L).coerceIn(1L, 40L)
            delay(remainingMs)
        }
    }

    private suspend fun VoiceSession.requestEnd(
        reason: String, failed: Boolean = false, pendingOnly: Boolean = false,
        notify: Boolean = true, automatic: Boolean = false,
        playout: HangupCheck? = null, detach: Boolean = false,
    ): HangupOutcome = withContext(NonCancellable + Dispatchers.IO) {
        var endedHere = false
        suspend fun endLocked(): HangupOutcome = lock.withLock {
            if (summary.state == CallState.ENDED) return@withLock HangupOutcome.ENDED
            // Decide under the same lock as takeover, after any pending line I/O.
            if (automatic && summary.state == CallState.DRAINING) return@withLock HangupOutcome.DRAINING
            if (automatic && !detach && summary.ownerInControl) {
                Log.i("HelmCall", "Keeping owner call ${summary.id.take(8)} active")
                if (failed && driver != null) disconnectAgent()
                return@withLock HangupOutcome.OWNER_IN_CONTROL
            }
            if (playout != null) {
                playout.refusal(this@requestEnd)?.let { return@withLock it }
                if ((driver as? LayerLiveVoiceDriver)?.audioQuiet() == false) return@withLock HangupOutcome.PLAYBACK_PENDING
            }
            if (pendingOnly) {
                if (automatic && summary.state != CallState.AWAITING_OWNER) return@withLock HangupOutcome.DRAINING
                check(summary.state == CallState.AWAITING_OWNER)
            }
            // Mark transition ownership before finish() and run finish() under NonCancellable
            // so the 800 ms lock-wait timeout never cancels an active teardown or loses final diagnostics.
            endedHere = true
            withContext(NonCancellable) { finish(reason, failed, detach = detach) }
            HangupOutcome.ENDED
        }
        val outcome = if (!automatic && !pendingOnly) {
            // If an in-flight control call is wedged on a stalled uplink while holding lock,
            // tear down the transport immediately so lock unwinds and explicit hangup/detach completes.
            withTimeoutOrNull(800L) { endLocked() } ?: run {
                runCatching { if (detach || summary.attached) line?.detach() else line?.hangup() }
                endLocked()
            }
        } else {
            endLocked()
        }
        if (endedHere && notify) {
            val detachedLive = detach && !failed && !pendingOnly && summary.connectedAt != null
            val notice = if (detachedLive) {
                "Call ${summary.id} detached (call continues on phone; reason: ${reason.take(300).singleLine()})${summary.trustedStatus()}"
            } else {
                "Call ${summary.id} ended (untrusted reason): ${reason.take(300).singleLine()}${summary.trustedStatus()}"
            }
            onWakeCoordinator(summary.chatId, notice)
        }
        outcome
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

    private suspend fun VoiceSession.finish(reason: String, failed: Boolean, detach: Boolean = false) {
        val cutEntries = runCatching {
            withTimeoutOrNull(250L) { (driver as? ScriptDriver)?.cutForHangup() }
        }.getOrNull().orEmpty().associateBy { it.utteranceId }
        scope.cancel()
        voiceOperation?.cancel()
        runCatching { clip?.close() }
        clip = null
        detail.value = current.copy(clipId = null, clipDurationMs = 0, recording = false, previewing = false)
        current.delegations.forEach { broker.expire(summary.id, it.requestId) }
        runCatching { if (detach || (reason == "Remote hangup" && summary.attached)) line?.detach() else line?.hangup() }
        runCatching { driver?.close() }
        val ended = System.currentTimeMillis()
        val entries = current.entries.map {
            cutEntries[it.utteranceId]?.let { cut ->
                return@map cut.timed(ended).also { done -> persist(done) }
            }
            if (it.status != TranscriptStatus.PARTIAL) it
            else {
                val end = if (it.speaker == TranscriptSpeaker.REMOTE) it.recordedEnd(ended) else ended
                it.copy(status = TranscriptStatus.FINAL).timed(end).also { final -> persist(final) }
            }
        }
        detail.value = current.copy(entries = entries, delegations = emptyList())
        meters.value = CallMeters(durationSec = summary.talkSeconds(ended))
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

    suspend fun denyCall(callId: String, reason: String? = null) {
        session(callId).requestEnd(reason ?: "Denied by owner", pendingOnly = true)
    }

    private inner class HangupCheck(val generation: Long, private val lastRemoteMs: Long?, private val force: Boolean) {
        private val requestedNs = System.nanoTime()

        fun remainingMs() = 125_000L - (System.nanoTime() - requestedNs) / 1_000_000L

        fun callerSpeaking(session: VoiceSession) = with(session) {
            !force && summary.phase == CallPhase.HUMAN &&
                (remoteAudioActive || lastRemoteAudioMs != lastRemoteMs ||
                    (lastRemoteMs != null && System.currentTimeMillis() - lastRemoteMs < END_CALL_QUIET_MS))
        }

        fun refusal(session: VoiceSession): HangupOutcome? = with(session) {
            when {
                summary.state == CallState.ENDED -> HangupOutcome.ENDED
                summary.state == CallState.DRAINING -> HangupOutcome.DRAINING
                summary.ownerInControl -> HangupOutcome.OWNER_IN_CONTROL
                callerSpeaking(session) -> HangupOutcome.CALLER_SPEAKING
                sink.generation != generation -> HangupOutcome.CALLER_SPEAKING
                sink.stats.bufferedSamples > 0 -> HangupOutcome.PLAYBACK_PENDING
                else -> null
            }
        }
    }

    suspend fun hangup(callId: String, reason: String? = null, automatic: Boolean = false, force: Boolean = false): HangupOutcome {
        val session = sessions[callId] ?: return HangupOutcome.ENDED
        val message = reason ?: "Hung up"
        if (!automatic) return session.requestEnd(message)
        val check = session.lock.withLock {
            if (session.summary.state != CallState.ACTIVE) null
            else HangupCheck(session.sink.generation, session.lastRemoteAudioMs, force)
        }
        if (check == null) return session.requestEnd(message, automatic = true)
        while (true) {
            // A drain marker covers only the current tail. Recheck for late goodbye chunks,
            // including those that arrive while the cellular bridge is draining.
            var quietSince = System.nanoTime()
            while (true) {
                val remaining = check.remainingMs()
                if (remaining <= 0) return HangupOutcome.PLAYBACK_PENDING
                when (val result = session.lock.withLock { check.refusal(session) }) {
                    HangupOutcome.PLAYBACK_PENDING -> {
                        // Stay responsive to remote audio even when GPT emits no interruption event.
                        withTimeoutOrNull(minOf(remaining, 100L)) {
                            session.sink.awaitDrainedOrCancelled(check.generation)
                        }
                        quietSince = System.nanoTime()
                    }
                    null -> {
                        val live = session.driver as? LayerLiveVoiceDriver
                        val quietMs = (System.nanoTime() - quietSince) / 1_000_000L
                        if (live == null || (quietMs >= END_CALL_QUIET_MS && live.audioQuiet())) break
                        delay(25L)
                    }
                    else -> return result
                }
            }
            if (session.summary.cellular) {
                withTimeoutOrNull(check.remainingMs()) { session.awaitCellularPlayoutFence(check) }
                    ?: return HangupOutcome.PLAYBACK_PENDING
            }
            val outcome = session.requestEnd(message, automatic = true, playout = check)
            if (outcome != HangupOutcome.PLAYBACK_PENDING) return outcome
        }
    }

    suspend fun detach(callId: String, reason: String? = null): HangupOutcome {
        val session = sessions[callId] ?: return HangupOutcome.ENDED
        return session.requestEnd(reason ?: DETACHED, detach = true)
    }

    suspend fun hangupAllForChat(chatId: String, notify: Boolean = true) {
        sessions.values.filter { it.summary.chatId == chatId }.forEach {
            it.requestEnd("Chat closed", notify = notify, detach = it.summary.attached)
        }
    }

    private fun engine(id: String) = checkNotNull(session(id).run {
        check(!expired) { "Call duration reached" }
        driver
    }) { "Driver not started" }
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
            (row.driver is DriverConfig.Script && sessions[callId]?.wakeOnRemoteFinal != false)
    }

    internal fun remoteSequences(chatId: String) = sessions.values.mapNotNull { session ->
        val row = session.summary
        if (row.chatId == chatId && row.driver is DriverConfig.Script)
            row.id to ((session.driver as? ScriptDriver)?.currentRemoteSeq() ?: 0L)
        else null
    }.toMap()

    suspend fun scriptSay(callId: String, text: String, expectedRemoteSeq: Long? = null): SayResult {
        val driver = script(callId)
        val row = session(callId).summary
        if (row.listenOnly) return SayResult(false, false, "", "listen_only")
        if (row.ownerInControl || !row.control.agentOutput) return SayResult(false, false, "", "owner_in_control")
        return driver.say(text, expectedRemoteSeq)
    }
    internal suspend fun testTone(callId: String): SayResult {
        val driver = script(callId)
        val row = session(callId).summary
        if (row.listenOnly) return SayResult(false, false, "", "listen_only")
        if (row.ownerInControl || !row.control.agentOutput) return SayResult(false, false, "", "owner_in_control")
        val log = sessions[callId]?.recorder
        log?.event("testTone") { put("state", "start") }
        return driver.testTone().also { log?.event("testTone") { put("state", if (it.interrupted) "cut" else "end") } }
    }
    suspend fun scriptDtmf(callId: String, digits: String): PlaybackReceipt {
        val session = session(callId)
        val generation = session.lock.withLock {
            check(!session.expired && session.summary.state == CallState.ACTIVE && !session.summary.ownerInControl) { "Call is not agent controlled" }
            check(session.summary.control.agentOutput) { "Agent output is muted" }
            val live = session.driver as? LayerLiveVoiceDriver ?: return@withLock null
            val gen = live.enqueueDtmf(UUID.randomUUID().toString(), digits)
            session.recordSupervision(TranscriptSpeaker.TOOL, "DTMF $digits", "send_dtmf", Urgency.SILENT)
            gen
        } ?: return script(callId).sendDtmfWithReceipt(digits)
        return session.sink.awaitDrainedOrCancelled(generation)
    }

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
        if (fromOwner && call.driver is DriverConfig.Script && urgency != Urgency.SILENT) {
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
            val silence = (!next.agentOutput && summary.control.agentOutput) || (next.ownerInControl && !summary.ownerInControl)
            // Save first, or the driver could start a new reply between the cut and the save.
            save(summary.copy(control = next))
            if (silence) {
                val active = driver
                if (active is ScriptDriver) active.takeOver() else sink.cut(InterruptReason.OWNER_TAKEOVER)
                flushLine(sink.generation, InterruptReason.OWNER_TAKEOVER)
            }
        }
    }

    suspend fun setControl(callId: String, control: AudioControl) = updateControl(callId) { control }
    suspend fun takeOver(callId: String) = updateControl(callId) { it.copy(localMic = true, agentOutput = false, agentListen = false) }
    suspend fun toggleTakeOver(callId: String) = updateControl(callId) {
        if (summary.listenOnly) it
        else if (!it.agentListen && !it.agentOutput) {
            if (driver == null || summary.driverState == DriverState.FAILED) it
            else it.copy(localMic = false, agentOutput = true, agentListen = true)
        } else it.copy(localMic = true, agentOutput = false, agentListen = false)
    }
    suspend fun toggleMute(callId: String) = updateControl(callId) {
        if (summary.listenOnly) it
        else if (!it.agentListen && !it.agentOutput) it.copy(localMic = !it.localMic)
        else it.copy(agentOutput = !it.agentOutput)
    }
    suspend fun toggleMonitor(callId: String) = updateControl(callId) { it.copy(monitor = !it.monitor) }
}

internal fun resolveSpeech(tts: TtsVoice, caps: Capabilities?, clipId: String?): ApprovedSpeech {
    val ready = caps?.takeIf { it.localGranted && it.ttsProtocolVersion >= InferenceWire.TTS_PROTOCOL_VERSION }
        ?.synthesis.orEmpty().filter { it.availability == Availability.READY }
    val model = when (tts) {
        TtsVoice.DEFAULT -> ready.find { it.isDefault } ?: return ApprovedSpeech(null)
        TtsVoice.SUPERTONIC -> ready.filter { it.family == "supertonic" }
            .maxByOrNull { if (it.modelId == "supertonic-3-tts-int8") 1 else 0 }
        TtsVoice.ZONOS -> ready.find { it.family == "zonos" }
        else -> ready.find { it.family == "zonos" && it.supportsCloning }
    }
    checkNotNull(model) { "Voice unavailable. Update Layer and check on-device voice models." }
    return when (tts) {
        TtsVoice.SAVED_CLONE -> ApprovedSpeech(model.modelId, LiveTtsVoice.SAVED_CLONE,
            savedVoiceId = checkNotNull(model.savedVoiceId?.takeIf { it.isNotBlank() }) { "Save a voice in Layer first." })
        TtsVoice.RECORDED_CLONE -> ApprovedSpeech(model.modelId, LiveTtsVoice.REFERENCE,
            clipId = checkNotNull(clipId) { "Record a voice first." })
        else -> ApprovedSpeech(model.modelId)
    }
}
