package dev.mandel.layer.helm

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LocalLayerSignals
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.helm.call.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun callTime(seconds: Long) =
    "${(seconds / 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"

/** What the line is doing before anyone answers. */
private val CallSummary.progress get() = when (state) {
    CallState.DIALING -> "Dialing"
    CallState.RINGING -> "Ringing"
    else -> "Connecting"
}

/** What the owner is agreeing to. The limit runs from the answer, and a sentence under way gets to finish. */
internal fun callLimit(seconds: Int?, attached: Boolean = false) = when {
    seconds == null -> if (attached) "No time limit · Detach or hang up anytime" else "No time limit · Hang up or take over anytime"
    seconds % 60 == 0 -> "${pluralize(seconds / 60, "minute")} after ${if (attached) "attach · Detaches automatically" else "answer · Allows time to finish speaking"}"
    else -> "${pluralize(seconds, "second")} after ${if (attached) "attach · Detaches automatically" else "answer · Allows time to finish speaking"}"
}

internal fun callClock(seconds: Long, limit: Int?) =
    listOfNotNull(callTime(seconds), limit?.let { callTime(it.toLong()) }).joinToString(" of ")

@Composable
internal fun callSegment(call: CallSummary, selected: Boolean): ActivitySegment {
    val elapsed by produceState(0L, call.id, call.connectedAt, call.ongoing) {
        while (call.ongoing && call.connectedAt != null) {
            value = call.talkSeconds(System.currentTimeMillis())
            delay(1000)
        }
    }
    return callSegment(call, selected, elapsed)
}

internal fun callSegment(call: CallSummary, selected: Boolean, elapsed: Long): ActivitySegment {
    val status = when (call.state) {
        CallState.AWAITING_OWNER -> "Pending"
        CallState.DRAINING -> "Ending…"
        CallState.ENDED -> if (call.endReason == DETACHED) "Detached" else "Ended"
        else -> if (call.connectedAt == null) "${call.progress}…" else callTime(elapsed)
    }
    return ActivitySegment(ActivityKind.Call, "Call, ${call.displayLabel}", "${call.displayLabel} · $status", when (call.state) {
            CallState.AWAITING_OWNER -> Presence.NeedsYou
            CallState.ENDED -> Presence.Idle
            else -> Presence.Running
        }, selected)
}

private val DriverConfig.label get() = when (this) {
    is DriverConfig.Cascade -> "Fast voice"
    is DriverConfig.Script -> "This chat"
    is DriverConfig.GptLive -> "GPT-Live"
    is DriverConfig.GeminiLive -> "Gemini Live"
    is DriverConfig.OpenAiRealtime -> "OpenAI Realtime"
}

private fun driverRoleSummary(driver: DriverConfig): String = when (driver) {
    is DriverConfig.Cascade ->
        "On-device voice handles live turns; this chat stays in charge of lookups, notes, and wrap-up."
    is DriverConfig.Script ->
        "This chat drives every turn directly — each remote utterance wakes this chat to reply or press keypad tones."
    is DriverConfig.GptLive, is DriverConfig.GeminiLive, is DriverConfig.OpenAiRealtime ->
        "Cloud live voice handles speech; this chat stays in charge of tools, private lookups, notes, and wrap-up."
}

private val DEFAULT_SELECTORS = setOf("", "fast", "fast-local")

/** What thinks for a fast voice: its [label], the [choice] if picked by name, why it can't be used, if it can't, and whether it's a [fastTier] default. */
internal data class FastModel(val label: String, val choice: ModelChoice?, val problem: String? = null, val fastTier: Boolean = false)

/** The models a fast voice may use. One on the phone would compete with live listening. */
internal fun fastModels(models: List<ModelChoice>) = models.filter { !it.onPhone && it.accountId != null && it.modelId != null }

private const val NO_CLOUD_MODEL =
    "Fast voice needs a cloud model. Connect one and allow cloud AI for Helm in Layer, under AI & Models."

/**
 * Names the model a call will really get, by the same rules it's resolved with when dialing.
 * [models] is empty until Layer answers. After that it always has at least the automatic choice.
 */
internal fun fastModel(
    selector: String, chatModel: ModelChoice?, models: List<ModelChoice>, fastTier: Set<Pair<String, String>> = emptySet(),
): FastModel {
    val usable = fastModels(models)
    val unavailable = when {
        models.isEmpty() -> "Checking Layer for cloud models… If this doesn't finish, open Layer and come back."
        usable.isEmpty() -> NO_CLOUD_MODEL
        else -> null
    }
    if (selector.trim() in DEFAULT_SELECTORS) {
        val model = selectCallModel(chatModel, models, fastTier)
        // A connected account still runs a model it no longer lists, so only the account has to be there.
        val problem = unavailable ?: if (usable.any { it.accountId == model?.accountId }) null
            else "${model?.label} is no longer connected. Choose another model, or reconnect it in Layer, under AI & Models."
        val fast = model != null && (model.accountId to model.modelId) in fastTier
        val name = if (fast) "Fast default" else "Chat default"
        return FastModel(if (model == null) name else "$name (${model.label})", null, problem, fast)
    }
    if (unavailable != null) return FastModel(selector, null, unavailable)
    val found = runCatching { resolveModelChoice(models, selector) }.getOrNull()
        ?: return FastModel(selector, null, "$selector isn't available. Choose another model.")
    return FastModel(found.label, found, if (found.onPhone) "Fast voice can't use a model on this phone. Choose a cloud model." else null)
}

internal fun DriverConfig.withVoice(voice: TtsVoice): DriverConfig = when (this) {
    is DriverConfig.Cascade -> copy(tts = voice)
    is DriverConfig.Script -> copy(tts = voice)
    else -> this
}

/** Approves the call as it was shown, down to which saved voice its card named. */
internal suspend fun CallManager.approveShown(shown: CallDetailState, options: VoiceOptions) =
    approveCall(shown.summary.id, expected = shown, expectedSavedVoiceId = options.savedVoiceId)

/** Works from the newest shared choice, since the other card may have changed it. */
private fun Agent.choose(callId: String, change: (CallDetailState) -> DriverConfig) = callAction {
    val now = checkNotNull(peekDetail(callId)?.value) { "Approval expired." }
    setPendingDriver(callId, change(now))
}

private enum class CallChoice { CONVERSATION, MODEL, VOICE }

/** Every card for a call shows and changes the one choice kept with it, and approves only what it shows. */
@Composable
internal fun CallConsentCard(agent: Agent, row: CallSummary, gutter: Dp) {
    val flow = remember(agent, row.id) { agent.calls.peekDetail(row.id) } ?: return
    val detail = flow.collectAsState().value ?: return
    val providers by agent.liveVoiceProviders.collectAsState()
    val models by agent.models.collectAsState()
    val fastTier by agent.fastCallModels.collectAsState()
    val synthesis by agent.synthesisCapabilities.collectAsState()
    val protocol by agent.ttsProtocolVersion.collectAsState()
    val chats by agent.open.collectAsState()
    // Voices and models are managed in Layer. Coming back from there is when they change.
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(agent, owner) {
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) { agent.refreshCapabilities() }
    }
    fun available(driver: DriverConfig) = when (driver) {
        is DriverConfig.Script, is DriverConfig.Cascade -> true
        is DriverConfig.GptLive, is DriverConfig.GeminiLive -> driver.kind in providers
        is DriverConfig.OpenAiRealtime -> false
    }
    val selected = detail.pendingDriver
    val voice = selected.tts
    // Trying another kind of conversation and coming back keeps the model and voice.
    var lastFast by remember(row.id) { mutableStateOf(row.driver as? DriverConfig.Cascade
        ?: DriverConfig.Cascade("fast-local", systemPrompt = row.driver.systemPrompt)) }
    var lastVoice by remember(row.id) { mutableStateOf(row.driver.tts ?: TtsVoice.DEFAULT) }
    LaunchedEffect(selected) {
        if (selected is DriverConfig.Cascade) lastFast = selected
        selected.tts?.let { lastVoice = it }
    }
    val drivers = remember(row.driver, lastFast) {
        val prompt = row.driver.systemPrompt
        listOf(lastFast, DriverConfig.Script(), DriverConfig.GptLive("", "", systemPrompt = prompt),
            DriverConfig.GeminiLive("", "", systemPrompt = prompt))
            .map { if (it !is DriverConfig.Cascade && it.kind == row.driver.kind) row.driver else it }
    }
    // models always has the default once Layer has answered.
    val options = remember(models.isNotEmpty(), protocol, synthesis) { VoiceOptions(models.isNotEmpty(), protocol, synthesis) }
    val chatModel = (chats[row.chatId] ?: agent.chat(row.chatId))?.model ?: agent.model.collectAsState().value
    val fast = (selected as? DriverConfig.Cascade)?.let { fastModel(it.modelSelector, chatModel, models, fastTier) }
    val scheme = MaterialTheme.colorScheme
    val name = recipientName(row.displayLabel)
    val attached = row.attached
    val listenOnly = row.listenOnly
    var choosing by rememberSaveable(row.id) { mutableStateOf<CallChoice?>(null) }
    var instructions by rememberSaveable(row.id) { mutableStateOf(false) }
    var approving by remember(row.id) { mutableStateOf(false) }
    HelmCard(Modifier.padding(horizontal = gutter, vertical = 6.dp), asks = true) {
        Text(when {
            attached && name.isNotEmpty() -> "Attach to $name?"
            attached -> "Attach to your current call?"
            else -> "Call ${name.ifEmpty { row.normalizedNumber }}?"
        }, style = MaterialTheme.typography.titleMedium)
        val line = if (attached) listOf(
            if (listenOnly) "Listen only · Your mic stays on. Helm hears only the other person."
            else "Helm speaks · Your mic is off until you take over or detach."
        ) else listOfNotNull(row.normalizedNumber.takeIf { name.isNotEmpty() }, "Test line".takeIf { !row.cellular })
        Text((listOfNotNull(line.joinToString(" · ").ifEmpty { null }) + callLimit(row.maxDurationSec, attached)).joinToString("\n"),
            style = MaterialTheme.typography.bodySmall.tabular, color = scheme.onSurfaceVariant)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(row.goal, style = MaterialTheme.typography.bodyMedium)
            if (row.sharedFacts.isNotEmpty()) {
                Text("Will share", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                for (fact in row.sharedFacts) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(painterResource(LayerIcons.Check), null, Modifier.padding(top = 2.dp).size(16.dp), tint = scheme.onSurfaceVariant)
                    Text(fact, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (!listenOnly && selected.systemPrompt.isNotBlank()) {
                DisclosureRow("Instructions for the voice", instructions, { instructions = !instructions })
                if (instructions) Text(selected.systemPrompt, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
        if (!listenOnly) {
            Column(Modifier.fillMaxWidth()) {
                ChoiceRow("Conversation", selected.label) { choosing = CallChoice.CONVERSATION }
                if (fast != null) ChoiceRow("Model", fast.label) { choosing = CallChoice.MODEL }
                if (voice != null) ChoiceRow("Voice", options.name(voice, detail.clipDurationMs)) { choosing = CallChoice.VOICE }
            }
            if (voice != null && options.outdated) Text("Layer needs an update to choose a voice. " +
                if (voice == TtsVoice.DEFAULT) "This call will use the $SYSTEM_VOICE." else "Choose Default to use the $SYSTEM_VOICE.",
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        val problem = if (listenOnly) null else when {
            !available(selected) -> "${selected.label} isn't set up. Choose another conversation."
            fast?.problem != null -> fast.problem
            else -> voice?.let(options::problem)
        }
        if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall, color = scheme.error)
        if (!listenOnly && voice?.cloned == true) ClonedVoiceCallout(if (voice == TtsVoice.SAVED_CLONE) options.savedName else "This call only")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button({
                approving = true
                agent.callAction {
                    try {
                        approveShown(detail, options)
                    } catch (e: Exception) {
                        // What was shown may be out of date. Show what's there now before asking again.
                        agent.refreshCapabilities()
                        throw e
                    } finally {
                        approving = false
                    }
                }
            }, Modifier.heightIn(min = TouchMin), enabled = problem == null && !approving) {
                Text(if (attached) "Approve & attach" else "Approve & dial")
            }
            TextButton({ agent.callAction { denyCall(row.id) } }, Modifier.heightIn(min = TouchMin)) { Text("Deny", color = scheme.onSurface) }
        }
    }
    val close = { choosing = null }
    when (choosing) {
        CallChoice.CONVERSATION -> ChoiceSheet("Conversation", close) {
            for (config in drivers) {
                val usable = available(config)
                ChoiceOption(config.label, when {
                    usable -> driverRoleSummary(config)
                    config is DriverConfig.GptLive -> "Add an OpenAI API key or ChatGPT account in Layer, under AI & Models."
                    config is DriverConfig.GeminiLive -> "Add a Gemini API key in Layer, under AI & Models."
                    else -> "Not available yet."
                }, selected.kind == config.kind, usable) {
                    // The clip may have been cleared since that voice was last chosen.
                    if (selected.kind != config.kind) agent.choose(row.id) { now ->
                        config.withVoice(lastVoice.takeUnless { it == TtsVoice.RECORDED_CLONE && now.clipId == null } ?: TtsVoice.DEFAULT)
                    }
                    close()
                }
            }
        }
        CallChoice.MODEL -> if (selected is DriverConfig.Cascade && fast != null) ChoiceSheet("Model", close) {
            fun pick(selector: String) {
                agent.choose(row.id) { now -> (now.pendingDriver as? DriverConfig.Cascade ?: selected).copy(modelSelector = selector) }
                close()
            }
            val default = fastModel("", chatModel, models, fastTier)
            ChoiceOption(default.label, default.problem ?: if (default.fastTier) "Uses your configured fast-tier cloud model."
                else "Follows the model this chat uses.",
                selected.modelSelector.trim() in DEFAULT_SELECTORS, default.problem == null) { pick("") }
            for (model in fastModels(models)) {
                ChoiceOption(model.label.substringBefore(" · "), model.label.substringAfter(" · ", ""), model == fast.choice) { pick(model.selector()) }
            }
        }
        CallChoice.VOICE -> if (voice != null) CallVoiceSheet(agent, detail, options, voice,
            { picked -> agent.choose(row.id) { it.pendingDriver.withVoice(picked) } }, close)
        null -> Unit
    }
}

@Composable
private fun ChoiceRow(label: String, value: String, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = TouchMin).clickable(role = Role.Button, onClickLabel = "Change", onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(buildAnnotatedString {
            withStyle(SpanStyle(color = scheme.onSurfaceVariant)) { append("$label: ") }
            append(value)
        }, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge)
        Icon(painterResource(R.drawable.ic_helm_down), null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
    }
}

/** Last thing before the button, so no one dials in a real person's voice without seeing it. */
@Composable
private fun ClonedVoiceCallout(whose: String) {
    val signals = LocalLayerSignals.current
    Row(Modifier.fillMaxWidth().background(signals.attentionContainer, TileShape).padding(12.dp).semantics(mergeDescendants = true) { },
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_helm_mic), null, Modifier.size(24.dp), tint = signals.attention)
        Column(Modifier.weight(1f)) {
            Text("Cloned voice: $whose", style = MaterialTheme.typography.titleSmall)
            Text("They will hear a copy of this voice.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChoiceSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text(title, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        Column(Modifier.selectableGroup().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp), content = content)
    }

/** One of several, in a sheet. [about] says what it is, or why it can't be chosen. */
@Composable
internal fun ChoiceOption(title: String, about: String, selected: Boolean, usable: Boolean = true, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .selectable(selected, enabled = usable, role = Role.RadioButton, onClick = onClick)
        .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected, null, enabled = usable)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (usable) scheme.onSurface else scheme.onSurfaceVariant)
            if (about.isNotEmpty()) Text(about, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
    }
}

/** What's left of a request nobody answered in time. */
@Composable
internal fun ExpiredApproval(agent: Agent, row: CallSummary, gutter: Dp) = Row(
    Modifier.fillMaxWidth().padding(horizontal = gutter).heightIn(min = TouchMin)
        .clickable(role = Role.Button, onClickLabel = "Request again") { agent.callAction { requestAgain(row.id) } },
    verticalAlignment = Alignment.CenterVertically,
) {
    val style = MaterialTheme.typography.bodyMedium
    Text("Approval expired · ", style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text("Request again", style = style, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun CallPane(agent: Agent, detail: ChatDetail.Call, gutter: Dp, spineLeft: Boolean, spineRight: Boolean, back: () -> Unit) {
    val id = detail.callId
    key(id) {
        val current by produceState(agent.calls.peekDetail(id)?.value, agent, id) {
            val flow = agent.calls.peekDetail(id) ?: withContext(Dispatchers.IO) { agent.calls.detail(id) }
            flow.collect { value = it }
        }
        val state = current?.takeIf { it.summary.chatId == detail.sourceChatId }
        BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            // A weighted child alone can be measured at zero when the IME squeezes the pane.
            val pane = Modifier.verticalScroll(rememberScrollState())
            val pending = state?.summary?.state == CallState.AWAITING_OWNER
            Column(if (pending) pane else pane.height(maxHeight.coerceAtLeast(440.dp))) {
                if (state == null) {
                    DetailBar("Call", gutter, "No longer available", back)
                } else {
                    val row = state.summary
                    val list = rememberLazyListState()
                    val spine = rememberSpineState(list)
                    val tick by produceState(0, row.ongoing) {
                        while (row.ongoing) {
                            delay(500)
                            value++
                        }
                    }
                    val remoteSpeakingStartMs by remember(agent.calls, row.id, row.endedAt) {
                        agent.calls.meters(row.id).map { it.remoteSpeakingStartMs }.distinctUntilChanged()
                    }.collectAsState(null)
                    // A growing gap can become a new stop. Freeze the transcript and map together.
                    val live = remember(state.entries, row, tick, remoteSpeakingStartMs) {
                        CallSpine(state.entries, row, System.currentTimeMillis(), remoteSpeakingStartMs)
                    }
                    val index = if (spine.visible) remember { live } else live
                    CallSpineHeader(spine, index, gutter) { CallStatusRow(agent.calls, state, gutter, back) }
                    if (!pending) CallTranscript(index, row, list, spine, spineLeft, spineRight,
                        Modifier.weight(1f).heightIn(min = 160.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    if (row.ongoing) CallControls(agent, row, gutter)
                    else if (pending) CallConsentCard(agent, row, gutter)
                    else if (row.endReason == APPROVAL_EXPIRED) ExpiredApproval(agent, row, gutter)
                    else if (row.endReason == DETACHED) Text("Detached. The call continues in Phone.", Modifier.padding(gutter),
                        style = MaterialTheme.typography.bodyMedium)
                    else Text(row.endReason ?: "Call ended", Modifier.padding(gutter),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** "Live · 02:00 · Gemini Live": whether it's on, for how long, and what speaks. */
internal fun callSubtitle(row: CallSummary, seconds: Long): String {
    val owner = !row.control.agentOutput && !row.control.agentListen
    val state = when (row.state) {
        CallState.AWAITING_OWNER -> return "Waiting for your approval"
        CallState.PREPARING, CallState.DIALING, CallState.RINGING -> row.progress
        CallState.ACTIVE -> when {
            row.driverState == DriverState.RECONNECTING -> "Reconnecting"
            row.listenOnly -> "Listening"
            owner -> "You're talking"
            else -> "Live"
        }
        CallState.DRAINING -> "Ending"
        CallState.ENDED -> if (row.endReason == DETACHED) "Detached" else "Ended"
    }
    return listOfNotNull(state, callTime(seconds).takeIf { row.connectedAt != null },
        row.driver.label.takeUnless { row.listenOnly }).joinToString(" · ")
}

@Composable
private fun CallStatusRow(manager: CallManager, state: CallDetailState, gutter: Dp, back: () -> Unit) {
    val row = state.summary
    val meters = remember(manager, row.id, row.endedAt) { manager.meters(row.id) }
    val seconds by remember(meters) { meters.map { it.durationSec }.distinctUntilChanged() }.collectAsState(meters.value.durationSec)
    var details by rememberSaveable(row.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    DetailBar(row.displayLabel, gutter, callSubtitle(row, seconds), back, buildList {
        // Only a test line has something to listen to here. A real call is on the phone's own speaker.
        if (row.ongoing && !row.cellular) add((if (row.control.monitor) "Stop listening in" else "Listen in") to {
            scope.launch { runCatching { manager.toggleMonitor(row.id) } }; Unit
        })
        if (row.ongoing && row.cellular && !row.listenOnly) add("Detach Helm · keep call" to {
            scope.launch { runCatching { manager.detach(row.id) } }; Unit
        })
        add("Call details" to { details = true })
    })
    if (row.ongoing) CallWaveform(meters, Modifier.padding(horizontal = gutter).padding(bottom = 6.dp))
    // The owner chose, or was promised, another voice. Say so where they're looking.
    if (state.usedSystemVoice) Text(SYSTEM_VOICE, Modifier.padding(horizontal = gutter).padding(bottom = 6.dp)
        .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (details) CallDetails(manager, state, seconds) { details = false }
}

private const val WAVE_BARS = 28

/** The last few seconds of both sides: what they say goes out to the left, what Helm says to the right. */
@Composable
private fun CallWaveform(meters: StateFlow<CallMeters>, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val heard = remember(meters) { FloatArray(WAVE_BARS) }
    val said = remember(meters) { FloatArray(WAVE_BARS) }
    var newest by remember(meters) { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(meters, owner) {
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val now = meters.value
                val next = (newest + 1) % WAVE_BARS
                heard[next] = (now.rxLevel * 5f).coerceIn(0f, 1f)
                said[next] = (now.txLevel * 5f).coerceIn(0f, 1f)
                newest = next
                delay(90)
            }
        }
    }
    Canvas(modifier.fillMaxWidth().height(24.dp).semantics { contentDescription = "Sound level, them on the left, Helm on the right" }) {
        val middle = size.width / 2
        val step = middle / WAVE_BARS
        val width = (step * .55f).coerceAtMost(3.dp.toPx())
        fun bars(levels: FloatArray, side: Int, color: Color) {
            for (age in 0 until WAVE_BARS) {
                val level = levels[(newest - age + WAVE_BARS) % WAVE_BARS]
                val x = middle + side * step * (age + .75f)
                val half = (size.height - width) * level / 2
                drawLine(if (level < .02f) colors.outlineVariant else color, Offset(x, size.height / 2 - half),
                    Offset(x, size.height / 2 + half), width, StrokeCap.Round)
            }
        }
        bars(heard, -1, colors.onSurface)
        bars(said, 1, colors.primary)
    }
}

/** What the line is made of, for when something's wrong with it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CallDetails(manager: CallManager, state: CallDetailState, seconds: Long, close: () -> Unit) {
    val row = state.summary
    // What spoke is only known while the approval is. An old call's isn't guessed at.
    val voice = if (state.usedSystemVoice) SYSTEM_VOICE else state.approvedSpeech?.let {
        when (row.driver.tts) {
            TtsVoice.DEFAULT -> "Layer's default, stock voice"
            TtsVoice.SUPERTONIC -> "Supertonic 3"
            TtsVoice.ZONOS -> "ZONOS3-Mini"
            TtsVoice.SAVED_CLONE -> "Cloned voice saved in Layer"
            TtsVoice.RECORDED_CLONE -> "Cloned voice, this call only"
            null -> null
        }
    }
    ModalBottomSheet(close, containerColor = MaterialTheme.colorScheme.surface) {
        SelectionContainer {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Call details", style = MaterialTheme.typography.titleMedium)
                val bridge by produceState(manager.bridgeState(row.id), row.id, row.ongoing) {
                    while (true) {
                        value = manager.bridgeState(row.id)
                        if (!row.ongoing) break
                        delay(1000)
                    }
                }
                fun words(name: String) = name.lowercase().replace('_', ' ').replaceFirstChar(Char::uppercase)
                for ((label, value) in listOfNotNull(
                    row.normalizedNumber.takeIf { it.isNotEmpty() }?.let { "Number" to it },
                    if (row.attached) "Mode" to (if (row.listenOnly) "Attached · listen only" else "Attached · speaking") else null,
                    "Time" to callClock(seconds, row.maxDurationSec),
                    if (!row.listenOnly) "Conversation" to row.driver.label else null,
                    voice?.let { "Voice" to it },
                    "Engine" to words(row.driverState.name),
                    "Line" to words(row.state.name),
                    "Phase" to if (row.phase == CallPhase.IVR) "Phone menu" else words(row.phase.name),
                    row.endReason?.let { "Ended" to it },
                    bridge?.let { "Audio bridge" to it },
                )) Column {
                    Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.bodyMedium.tabular)
                }
            }
        }
    }
}

@Composable
private fun CallTranscript(
    index: CallSpine, row: CallSummary, list: LazyListState, spine: SpineState,
    left: Boolean, right: Boolean, modifier: Modifier,
) {
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(list, spine.visible) {
        if (spine.visible) return@LaunchedEffect
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (moving, more) ->
            if (!more) follow = true else if (moving) follow = false
        }
    }
    LaunchedEffect(follow, index.items) {
        if (follow && index.items.isNotEmpty()) list.scrollToItem(index.items.lastIndex, Int.MAX_VALUE / 2)
    }
    val gutter = 18.dp
    Box(modifier.fillMaxWidth().spineGestures(index, list, spine, gutter, left, right) { follow = false }) {
        LazyColumn(Modifier.fillMaxSize(), state = list,
            contentPadding = PaddingValues(horizontal = gutter, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (index.items.isEmpty() && row.ongoing) item {
                Text(when (row.state) {
                    CallState.ACTIVE -> "Listening…"
                    CallState.DRAINING -> "Ending…"
                    else -> "${row.progress}…"
                }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            itemsIndexed(index.items, key = { _, item -> item.key }) { i, item ->
                val colors = MaterialTheme.colorScheme
                val accent = if (item is CallRow.DeadAir) colors.error else colors.primary
                Box(Modifier.fillMaxWidth().callSpineAccent(spine, index, i, accent)) {
                    when (item) {
                        is CallRow.Entry -> TranscriptRun(item, index.start)
                        is CallRow.Gap -> GapDivider(item)
                        is CallRow.DeadAir -> if (item.gap.open) DeadAirBand(item.gap) else GapDivider(item.gap)
                    }
                }
            }
        }
        CallSpineOverlay(index, list, spine, left, right)
        if (!spine.visible && !follow && list.canScrollForward) {
            Surface(onClick = { follow = true },
                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).size(48.dp),
                shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_helm_down), "Newest", Modifier.size(24.dp))
                }
            }
        }
    }
}

@Composable
private fun TranscriptRun(row: CallRow.Entry, start: Long) {
    val colors = MaterialTheme.colorScheme
    // The two on the line are the conversation. Everything else is said beside it.
    val aside = row.role != CallRole.REMOTE && row.role != CallRole.AGENT
    val tint = if (row.role == CallRole.AGENT) colors.primary else if (aside) colors.onSurfaceVariant else colors.onSurface
    val status = when (row.entry.status) {
        TranscriptStatus.INTERRUPTED -> " · interrupted"
        TranscriptStatus.PARTIAL -> "…"
        else -> ""
    }
    Column(Modifier.fillMaxWidth().padding(start = if (aside) 24.dp else 0.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = tint, fontWeight = if (aside) FontWeight.Medium else FontWeight.SemiBold)) { append(row.label) }
                append(status)
            }, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            val time = elapsed(row.startMs - start)
            Text(if (row.role.audible) "$time · ${row.duration}" else time, color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium.tabular)
        }
        val text = when (row.role) {
            CallRole.ASK -> row.entry.text.removePrefix("ask_helm: ").removePrefix("ASK_HELM ")
            CallRole.ANSWER -> row.entry.text.removePrefix("Supervisor answer: ")
            CallRole.NOTE -> row.entry.text.removePrefix("Supervisor note ")
            else -> row.entry.text
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, color = if (aside) colors.onSurfaceVariant else colors.onSurface)
    }
}

/** A silence that's over. Red says it was too long, and a dashed rule that something was looked up. */
@Composable
private fun GapDivider(gap: CallRow.Gap) {
    val colors = MaterialTheme.colorScheme
    val dead = gap.kind.dead
    val tint = if (dead) colors.error else colors.onSurfaceVariant
    val line = if (dead) colors.error else colors.outlineVariant
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val rule = Modifier.weight(1f).height(1.dp).drawBehind {
            val dash = if (gap.kind.lookup) PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())) else null
            drawLine(line, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.dp.toPx(), pathEffect = dash)
        }
        Spacer(rule)
        Text(if (dead || gap.kind.lookup) "${gap.label} · ${gap.duration}" else gap.duration, Modifier.padding(horizontal = 8.dp),
            color = tint, style = MaterialTheme.typography.labelMedium.tabular)
        Spacer(rule)
    }
}

/** Nobody is talking right now, and it's been too long. */
@Composable
private fun DeadAirBand(gap: CallRow.Gap) {
    val colors = MaterialTheme.colorScheme
    Text("${gap.label} · ${gap.waitingFor} · ${gap.duration}",
        Modifier.fillMaxWidth().background(colors.errorContainer, TileShape).padding(horizontal = 12.dp, vertical = 10.dp),
        color = colors.onErrorContainer, style = MaterialTheme.typography.labelLarge.tabular)
}

@Composable
private fun CallControls(agent: Agent, row: CallSummary, gutter: Dp) {
    val id = row.id
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val owner = !row.control.agentOutput && !row.control.agentListen
    val listenOnly = row.listenOnly
    val muted = if (owner) !row.control.localMic else !row.control.agentOutput
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) agent.callAction { takeOver(id) }
    }
    if (row.state == CallState.ACTIVE && !listenOnly) {
        var note by rememberSaveable(id, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
        CompactComposer(note, { note = it }, "Tell the agent…", Modifier.padding(horizontal = gutter).padding(top = 8.dp)) {
            val text = note.text.trim()
            agent.callAction { whisper(id, text, Urgency.INTERRUPT) }
            note = TextFieldValue()
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val pad = PaddingValues(horizontal = 12.dp)
        Button({ agent.callAction { hangup(id) } }, Modifier.weight(1f).heightIn(min = TouchMin), contentPadding = pad,
            colors = ButtonDefaults.buttonColors(scheme.error, scheme.onError)) { Text("Hang up", maxLines = 1) }
        if (listenOnly) {
            Button({ agent.callAction { detach(id) } }, Modifier.weight(1f).heightIn(min = TouchMin), contentPadding = pad,
                colors = ButtonDefaults.buttonColors(scheme.inverseSurface, scheme.inverseOnSurface)) {
                Text("Detach", maxLines = 1)
            }
        } else {
            Button({
                if (!owner && !row.cellular && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    permission.launch(Manifest.permission.RECORD_AUDIO)
                else agent.callAction { toggleTakeOver(id) }
            }, Modifier.weight(1f).heightIn(min = TouchMin), contentPadding = pad,
                colors = ButtonDefaults.buttonColors(scheme.inverseSurface, scheme.inverseOnSurface)) {
                Text(if (owner) "Hand back" else "Take over", maxLines = 1)
            }
            FilledIconToggleButton(muted, { agent.callAction { toggleMute(id) } }, Modifier.size(TouchMin),
                colors = IconButtonDefaults.filledIconToggleButtonColors(scheme.surfaceContainerHigh, scheme.onSurface,
                    checkedContainerColor = scheme.secondaryContainer, checkedContentColor = scheme.onSecondaryContainer)) {
                Icon(painterResource(if (muted) R.drawable.ic_helm_mic_off else R.drawable.ic_helm_mic),
                    if (owner) "Mute yourself" else "Mute the agent", Modifier.size(24.dp))
            }
        }
    }
}
