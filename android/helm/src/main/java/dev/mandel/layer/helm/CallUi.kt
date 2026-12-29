@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.mandel.layer.helm

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.helm.call.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
        listOf(DriverConfig.Cascade("fast-local"), DriverConfig.Script,
            DriverConfig.GptLive("", ""), DriverConfig.GeminiLive("", ""))
            .map { if (it.kind == row.driver.kind) row.driver else it }
    }
    var selected by remember(row.id) { mutableStateOf(row.driver) }
    val expired by produceState(false, row.id) {
        delay((row.startedAt + DialPolicy.TTL_MS - System.currentTimeMillis()).coerceAtLeast(0))
        value = true
    }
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
                val cascade = selected as? DriverConfig.Cascade
                if (cascade != null && cascade.systemPrompt.isNotBlank()) {
                    Text("Instructions: ${cascade.systemPrompt}", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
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
            if (expired) Text("Approval expired. Ask the chat to request a new call.",
                style = MaterialTheme.typography.bodySmall, color = scheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button({
                    val driver = selected
                    agent.callAction { approveCall(row.id, driver) }
                }, enabled = available(selected) && !expired) { Text("Approve & Dial") }
                TextButton({ agent.callAction { denyCall(row.id) } }) { Text("Deny") }
            }
        }
    }
}

@Composable
internal fun CallPane(agent: Agent, detail: ChatDetail.Call, gutter: Dp, back: () -> Unit) {
    BackHandler(onBack = back)
    val id = detail.callId
    val current by produceState<CallDetailState?>(null, agent, id) {
        val flow = withContext(Dispatchers.IO) { agent.calls.detail(id) }
        flow.collect { value = it }
    }
    val state = current?.takeIf { it.summary.id == id && it.summary.chatId == detail.sourceChatId }
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        if (state == null) {
            DetailBar("Call", gutter, "No longer available", back)
        } else {
            val row = state.summary
            DetailBar(row.displayLabel, gutter, "${row.normalizedNumber} · ${callTime(state.durationSec)}", back)
            FlowRow(Modifier.padding(horizontal = gutter, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                CallBadge(row.state.name.replace('_', ' '))
                CallBadge(row.driverState.name)
                CallBadge(row.driver.label)
                CallBadge(row.phase.name)
                if (row.ongoing) {
                    Level("RX", state.rxLevel)
                    Level("TX", state.txLevel)
                }
            }
            CallTranscript(state.entries, gutter, Modifier.weight(1f))
            HorizontalDivider()
            if (row.ongoing) CallControls(agent, row, gutter)
            else if (row.state == CallState.AWAITING_OWNER) CallConsentCard(agent, row, gutter, expanded = true)
            else Text(row.endReason ?: "Call ended", Modifier.padding(gutter),
                style = MaterialTheme.typography.bodyMedium)
        }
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
private fun CallTranscript(entries: List<TranscriptEntry>, gutter: Dp, modifier: Modifier) {
    val list = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (moving, more) ->
            if (moving || !more) follow = !more
        }
    }
    LaunchedEffect(entries.lastOrNull(), entries.size) {
        if (follow && entries.isNotEmpty()) list.scrollToItem(entries.lastIndex)
    }
    LazyColumn(modifier.fillMaxWidth(), state = list, contentPadding = PaddingValues(gutter),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(entries, key = { it.utteranceId }) { entry ->
            val scheme = MaterialTheme.colorScheme
            val (label, tint) = when (entry.speaker) {
                TranscriptSpeaker.REMOTE -> "Remote" to scheme.onSurface
                TranscriptSpeaker.AGENT -> "Agent" to scheme.primary
                TranscriptSpeaker.OWNER -> "Owner whisper" to scheme.tertiary
                TranscriptSpeaker.TOOL -> "Tool" to scheme.secondary
                TranscriptSpeaker.SYSTEM -> "System" to scheme.onSurfaceVariant
            }
            Column(Modifier.padding(start = if (entry.speaker == TranscriptSpeaker.AGENT) 18.dp else 0.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(label, color = tint, style = MaterialTheme.typography.labelLarge)
                    if (entry.status != TranscriptStatus.FINAL) CallBadge(entry.status.name)
                }
                Text(entry.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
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
            OutlinedTextField(note, { note = it }, Modifier.weight(1f), placeholder = { Text("Tell the agent…") }, maxLines = 3)
            TextButton({
                val text = note.trim()
                agent.callAction { whisper(id, text, Urgency.INTERRUPT) }
                note = ""
            }, Modifier.heightIn(min = TouchMin), enabled = note.isNotBlank()) { Text("Send") }
        }
    }
}
