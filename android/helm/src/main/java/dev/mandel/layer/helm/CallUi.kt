@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.mandel.layer.helm

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LocalLayerSignals
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.helm.call.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
    return ActivitySegment(ActivityKind.Call, "Call, ${call.displayLabel}, $status", "Call · $status", "Call",
        ready = call.state == CallState.AWAITING_OWNER, historical = call.state == CallState.ENDED, selected = selected)
}

@Composable
private fun CallBadge(label: String) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(label, Modifier.padding(horizontal = 9.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
    }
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
        "On-device voice handles live turns; this chat stays in charge of lookups (ask_helm), whispers, and wrap-up."
    DriverConfig.Script ->
        "This chat drives every turn directly — each remote utterance wakes this chat to reply or press keypad tones."
    is DriverConfig.GptLive, is DriverConfig.GeminiLive, is DriverConfig.OpenAiRealtime ->
        "Cloud live voice handles speech; this chat stays in charge of tools, private lookups, whispers, and wrap-up."
}

@Composable
internal fun CallConsentCard(agent: Agent, row: CallSummary, gutter: Dp, expanded: Boolean = false) {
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
    Card(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 6.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Voice call approval", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (row.normalizedNumber.startsWith(TEST_PREFIX)) CallBadge("+999 Test")
                CallBadge("Max ${callTime(row.maxDurationSec.toLong())}")
            }
            Text("${row.displayLabel} · ${row.normalizedNumber}", style = MaterialTheme.typography.titleSmall)
            val detailsModifier = if (expanded) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().heightIn(max = 110.dp).verticalScroll(rememberScrollState())
            Column(detailsModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(row.goal, style = MaterialTheme.typography.bodyMedium)
                if (row.sharedFacts.isNotEmpty()) {
                    Text("Shared facts: " + row.sharedFacts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                if (selected.systemPrompt.isNotBlank()) {
                    Text("Instructions: ${selected.systemPrompt}", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
            }
            HorizontalDivider()
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (config in drivers) {
                    FilterChip(selected == config, { selected = config }, { Text(config.label) },
                        enabled = available(config))
                }
            }
            val fastModel = (selected as? DriverConfig.Cascade)?.let {
                it.modelSelector.takeUnless { name -> name in setOf("", "fast", "fast-local") } ?: defaultFastLabel
            }
            val roleText = fastModel?.let { "Using $it. " }.orEmpty() + driverRoleSummary(selected)
            Text(roleText, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            if ("gpt_live" !in providers) Text("Add an OpenAI API key or ChatGPT account in Layer → AI & Models",
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            if ("gemini_live" !in providers) Text("Add a Gemini API key in Layer → AI & Models",
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button({
                    val driver = selected
                    agent.callAction { approveCall(row.id, driver) }
                }, enabled = available(selected)) { Text("Approve & Dial") }
                TextButton({ agent.callAction { denyCall(row.id) } }) { Text("Deny") }
            }
        }
    }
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
                    HorizontalDivider()
                    if (row.ongoing) CallControls(agent, row, gutter)
                    else if (pending) CallConsentCard(agent, row, gutter, expanded = true)
                    else Text(row.endReason ?: "Call ended", Modifier.padding(gutter),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun CallStatusRow(manager: CallManager, row: CallSummary, gutter: Dp, back: () -> Unit) {
    val meters by remember(manager, row.id, row.endedAt) { manager.meters(row.id) }.collectAsState()
    DetailBar(row.displayLabel, gutter, "${row.normalizedNumber} · ${callTime(meters.durationSec)}", back)
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        CallBadge(row.state.name.replace('_', ' '))
        CallBadge(row.driverState.name)
        if (row.ongoing) {
            Level("RX", meters.rxLevel)
            Level("TX", meters.txLevel)
        }
        CallBadge(row.driver.label)
        CallBadge(row.phase.name)
    }
}

@Composable
private fun Level(name: String, level: Float) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = MaterialTheme.typography.labelSmall)
        LinearProgressIndicator(progress = { (level * 5f).coerceIn(0f, 1f) }, modifier = Modifier.width(40.dp))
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
                        is CallRow.DeadAir -> DeadAirBand(item.gap, index.start)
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
    val tint = when (row.role) {
        CallRole.REMOTE -> colors.onSurface
        CallRole.AGENT -> colors.primary
        CallRole.WHISPER -> colors.tertiary
        else -> colors.secondary
    }
    val mark = when (row.role) {
        CallRole.ASK, CallRole.NOTE -> "◇ "
        CallRole.ANSWER -> "◆ "
        CallRole.WHISPER -> "● "
        else -> ""
    }
    val suffix = when (row.entry.status) {
        TranscriptStatus.INTERRUPTED -> " ⟋"
        TranscriptStatus.PARTIAL -> " …"
        else -> ""
    }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(mark + row.label + suffix, style = MaterialTheme.typography.labelLarge, color = tint)
            if (row.role.audible) {
                val bar = Modifier.height(6.dp).width((row.endMs - row.startMs).div(180f).coerceIn(5f, 54f).dp)
                Spacer(when (row.role) {
                    CallRole.DTMF -> Modifier.size(10.dp).border(1.5.dp, tint)
                    CallRole.REMOTE -> bar.border(1.dp, tint, CircleShape)
                    else -> bar.background(tint, CircleShape)
                })
            }
            Spacer(Modifier.weight(1f))
            val time = elapsed(row.startMs - start)
            Text(if (row.role.audible) "$time · ${row.duration}" else time, color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
        }
        val text = when (row.role) {
            CallRole.ASK -> row.entry.text.removePrefix("ask_helm: ").removePrefix("ASK_HELM ")
            CallRole.ANSWER -> row.entry.text.removePrefix("Supervisor answer: ")
            CallRole.NOTE -> row.entry.text.removePrefix("Supervisor note ")
            else -> row.entry.text
        }
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Modifier.lookupHatch(gap: CallRow.Gap): Modifier {
    if (!gap.kind.lookup) return this
    val tint = if (gap.kind.dead) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
    return clipToBounds().drawBehind {
        var x = 0f
        while (x < size.width + size.height) {
            drawLine(tint.copy(alpha = .12f), Offset(x, 0f), Offset(x - size.height, size.height), 2.dp.toPx())
            x += 8.dp.toPx()
        }
    }
}

@Composable
private fun GapDivider(gap: CallRow.Gap) {
    val colors = MaterialTheme.colorScheme
    val strong = gap.kind == GapKind.AWKWARD
    val tint = when {
        gap.kind.lookup -> colors.secondary
        strong -> colors.onSurface
        else -> LocalLayerSignals.current.ink3
    }
    Row(Modifier.fillMaxWidth().lookupHatch(gap), verticalAlignment = Alignment.CenterVertically) {
        val rule = Modifier.weight(1f).height(2.dp).drawBehind {
            val dash = if (gap.kind.lookup) PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())) else null
            drawLine(tint.copy(alpha = if (strong) .5f else .25f), Offset.Zero, Offset(size.width, 0f),
                if (strong) 2.dp.toPx() else 1.dp.toPx(), pathEffect = dash)
        }
        Spacer(rule)
        Text((if (gap.kind.lookup) "◇ Lookup pause · " else "") + gap.duration, Modifier.padding(horizontal = 8.dp),
            color = tint, style = MaterialTheme.typography.labelMedium, fontWeight = if (strong) FontWeight.Bold else null)
        Spacer(rule)
    }
}

@Composable
private fun DeadAirBand(gap: CallRow.Gap, start: Long) {
    val colors = MaterialTheme.colorScheme
    val label = "${elapsed(gap.startMs - start)} · ${gap.label} · ${gap.waitingFor} · ${gap.duration}"
    Text(label, Modifier.fillMaxWidth().background(colors.errorContainer).lookupHatch(gap)
        .semantics { contentDescription = label }.padding(10.dp), color = colors.error,
        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
}

@Composable
private fun CallControls(agent: Agent, row: CallSummary, gutter: Dp) {
    val id = row.id
    val context = LocalContext.current
    val owner = !row.control.agentOutput && !row.control.agentListen
    val muted = if (owner) !row.control.localMic else !row.control.agentOutput
    val virtual = row.normalizedNumber.startsWith(TEST_PREFIX)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) agent.callAction { takeOver(id) }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = gutter),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Button({ agent.callAction { hangup(id) } }, colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError
        )) { Text("Hang up") }
        FilterChip(owner, {
            if (!owner && virtual && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                permission.launch(Manifest.permission.RECORD_AUDIO)
            else agent.callAction { toggleTakeOver(id) }
        }, { Text(if (owner) "Hand back" else "Take over") })
        FilterChip(muted, { agent.callAction { toggleMute(id) } }, { Text(if (muted) "Unmute" else "Mute") })
        if (virtual) FilterChip(row.control.monitor, { agent.callAction { toggleMonitor(id) } }, { Text("Monitor") })
    }
    if (row.state == CallState.ACTIVE) {
        var note by remember(id) { mutableStateOf("") }
        Row(Modifier.padding(horizontal = gutter, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(note, { note = it }, Modifier.weight(1f), placeholder = { Text("Tell the agent…") }, singleLine = true)
            TextButton({
                val text = note.trim()
                agent.callAction { whisper(id, text, Urgency.INTERRUPT) }
                note = ""
            }, Modifier.heightIn(min = TouchMin), enabled = note.isNotBlank()) { Text("Send") }
        }
    }
}
