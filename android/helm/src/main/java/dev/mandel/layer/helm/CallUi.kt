package dev.mandel.layer.helm

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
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

@Composable
internal fun callSegment(call: CallSummary, selected: Boolean): ActivitySegment {
    val elapsed by produceState(0L, call.id, call.startedAt, call.ongoing) {
        while (call.ongoing) {
            value = ((System.currentTimeMillis() - call.startedAt) / 1000).coerceAtLeast(0)
            delay(1000)
        }
    }
    val status = when (call.state) {
        CallState.AWAITING_OWNER -> "Pending"
        CallState.DRAINING -> "Ending…"
        CallState.ENDED -> "Ended"
        else -> callTime(elapsed)
    }
    return ActivitySegment(ActivityKind.Call, "Call, ${call.displayLabel}, $status", "${call.displayLabel} · $status", when (call.state) {
            CallState.AWAITING_OWNER -> Presence.NeedsYou
            CallState.ENDED -> Presence.Idle
            else -> Presence.Running
        }, selected, compact = "Call · $status")
}

private val DriverConfig.label get() = when (this) {
    is DriverConfig.Cascade -> "Fast voice"
    DriverConfig.Script -> "This chat"
    is DriverConfig.GptLive -> "GPT-Live"
    is DriverConfig.GeminiLive -> "Gemini Live"
    is DriverConfig.OpenAiRealtime -> "OpenAI Realtime"
}

private fun driverRoleSummary(driver: DriverConfig): String = when (driver) {
    is DriverConfig.Cascade ->
        "On-device voice handles live turns; this chat stays in charge of lookups, notes, and wrap-up."
    DriverConfig.Script ->
        "This chat drives every turn directly — each remote utterance wakes this chat to reply or press keypad tones."
    is DriverConfig.GptLive, is DriverConfig.GeminiLive, is DriverConfig.OpenAiRealtime ->
        "Cloud live voice handles speech; this chat stays in charge of tools, private lookups, notes, and wrap-up."
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CallConsentCard(agent: Agent, row: CallSummary, gutter: Dp) {
    val providers by agent.liveVoiceProviders.collectAsState()
    fun available(driver: DriverConfig) = when (driver) {
        DriverConfig.Script, is DriverConfig.Cascade -> true
        is DriverConfig.GptLive, is DriverConfig.GeminiLive -> driver.kind in providers
        is DriverConfig.OpenAiRealtime -> false
    }
    val drivers = remember(row.driver) {
        val prompt = row.driver.systemPrompt
        listOf(DriverConfig.Cascade("fast-local", systemPrompt = prompt), DriverConfig.Script,
            DriverConfig.GptLive("", "", systemPrompt = prompt), DriverConfig.GeminiLive("", "", systemPrompt = prompt))
            .map { if (it.kind == row.driver.kind) row.driver else it }
    }
    var selected by remember(row.id) { mutableStateOf(row.driver) }
    val scheme = MaterialTheme.colorScheme
    val models by agent.models.collectAsState()
    val defaultFastLabel = remember(models, row.chatId) {
        selectCallModel(agent.chat(row.chatId)?.model, models)?.label
    }
    val name = recipientName(row.displayLabel)
    var voices by rememberSaveable(row.id) { mutableStateOf(false) }
    var instructions by rememberSaveable(row.id) { mutableStateOf(false) }
    HelmCard(Modifier.padding(horizontal = gutter, vertical = 6.dp), asks = true) {
        Text("Call ${name.ifEmpty { row.normalizedNumber }}?", style = MaterialTheme.typography.titleMedium)
        Text(listOfNotNull(
            row.normalizedNumber.takeIf { name.isNotEmpty() }, "test line".takeIf { !row.cellular },
            "up to " + pluralize((row.maxDurationSec + 59) / 60, "minute"),
        ).joinToString(" · ").replaceFirstChar(Char::uppercase), style = MaterialTheme.typography.bodySmall.tabular, color = scheme.onSurfaceVariant)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(row.goal, style = MaterialTheme.typography.bodyMedium)
            if (row.sharedFacts.isNotEmpty()) {
                Text("Will share", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                for (fact in row.sharedFacts) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(painterResource(LayerIcons.Check), null, Modifier.padding(top = 2.dp).size(16.dp), tint = scheme.onSurfaceVariant)
                    Text(fact, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (selected.systemPrompt.isNotBlank()) {
                DisclosureRow("Instructions for the voice", instructions, { instructions = !instructions })
                if (instructions) Text(selected.systemPrompt, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = TouchMin)
            .clickable(role = Role.Button, onClickLabel = "Choose the voice") { voices = true },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Voice: ${selected.label}", style = MaterialTheme.typography.labelLarge)
            Icon(painterResource(R.drawable.ic_helm_down), null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
        }
        if (!available(selected)) Text("${selected.label} isn't set up. Choose another voice.",
            style = MaterialTheme.typography.bodySmall, color = scheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button({
                val driver = selected
                agent.callAction { approveCall(row.id, driver) }
            }, Modifier.heightIn(min = TouchMin), enabled = available(selected)) { Text("Approve & dial") }
            TextButton({ agent.callAction { denyCall(row.id) } }, Modifier.heightIn(min = TouchMin)) { Text("Deny", color = scheme.onSurface) }
        }
    }
    if (voices) {
        ModalBottomSheet({ voices = false }, containerColor = scheme.surfaceContainerLow) {
            Text("Voice", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
            Column(Modifier.selectableGroup().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
                for (config in drivers) {
                    val usable = available(config)
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .selectable(selected == config, enabled = usable, role = Role.RadioButton) {
                            selected = config
                            voices = false
                        }
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected == config, null, enabled = usable)
                        Column(Modifier.weight(1f)) {
                            Text(config.label, style = MaterialTheme.typography.bodyLarge,
                                color = if (usable) scheme.onSurface else scheme.onSurfaceVariant)
                            val model = (config as? DriverConfig.Cascade)?.let {
                                it.modelSelector.takeUnless { name -> name in setOf("", "fast", "fast-local") } ?: defaultFastLabel
                            }
                            Text(when {
                                usable -> model?.let { "Using $it. " }.orEmpty() + driverRoleSummary(config)
                                config is DriverConfig.GptLive -> "Add an OpenAI API key or ChatGPT account in Layer, under AI & Models."
                                config is DriverConfig.GeminiLive -> "Add a Gemini API key in Layer, under AI & Models."
                                else -> "Not available yet."
                            }, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        }
                    }
                }
            }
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
    BackHandler(onBack = back)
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
                    CallSpineHeader(spine, index, gutter) { CallStatusRow(agent.calls, row, gutter, back) }
                    if (!pending) CallTranscript(index, row, list, spine, spineLeft, spineRight,
                        Modifier.weight(1f).heightIn(min = 160.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    if (row.ongoing) CallControls(agent, row, gutter)
                    else if (pending) CallConsentCard(agent, row, gutter)
                    else if (row.endReason == APPROVAL_EXPIRED) ExpiredApproval(agent, row, gutter)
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
        CallState.PREPARING -> "Connecting"
        CallState.DIALING -> "Dialing"
        CallState.RINGING -> "Ringing"
        CallState.ACTIVE -> if (row.driverState == DriverState.RECONNECTING) "Reconnecting" else if (owner) "You're talking" else "Live"
        CallState.DRAINING -> "Ending"
        CallState.ENDED -> "Ended"
    }
    return "$state · ${callTime(seconds)} · ${row.driver.label}"
}

@Composable
private fun CallStatusRow(manager: CallManager, row: CallSummary, gutter: Dp, back: () -> Unit) {
    val meters = remember(manager, row.id, row.endedAt) { manager.meters(row.id) }
    val seconds by remember(meters) { meters.map { it.durationSec }.distinctUntilChanged() }.collectAsState(meters.value.durationSec)
    var details by rememberSaveable(row.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    DetailBar(row.displayLabel, gutter, callSubtitle(row, seconds), back, buildList {
        // Only a test line has something to listen to here. A real call is on the phone's own speaker.
        if (row.ongoing && !row.cellular) add((if (row.control.monitor) "Stop listening in" else "Listen in") to {
            scope.launch { runCatching { manager.toggleMonitor(row.id) } }; Unit
        })
        add("Call details" to { details = true })
    })
    if (row.ongoing) CallWaveform(meters, Modifier.padding(horizontal = gutter).padding(bottom = 6.dp))
    if (details) CallDetails(manager, row, seconds) { details = false }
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
private fun CallDetails(manager: CallManager, row: CallSummary, seconds: Long, close: () -> Unit) {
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
                    "Number" to row.normalizedNumber,
                    "Time" to "${callTime(seconds)} of ${callTime(row.maxDurationSec.toLong())}",
                    "Voice" to row.driver.label,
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
    Box(modifier.fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxSize(), state = list,
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (index.items.isEmpty() && row.ongoing) item {
                Text(when (row.state) {
                    CallState.ACTIVE -> "Listening…"
                    CallState.DRAINING -> "Ending…"
                    else -> "Connecting…"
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
        CallSpineOverlay(index, list, spine, left, right) { follow = false }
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
    val muted = if (owner) !row.control.localMic else !row.control.agentOutput
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) agent.callAction { takeOver(id) }
    }
    if (row.state == CallState.ACTIVE) {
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
