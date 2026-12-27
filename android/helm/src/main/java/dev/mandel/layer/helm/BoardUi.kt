package dev.mandel.layer.helm

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TileShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Opening a projection can read SQLite on first use.
@Composable
internal fun <T> boardState(rootId: String, initial: T, source: (String) -> StateFlow<T>) =
    key(rootId) {
        produceState(initial, rootId) {
            withContext(Dispatchers.IO) { source(rootId) }.collect { value = it }
        }
    }

@Composable
private fun boardAction(): (() -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return { action ->
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(context, e.message ?: "Action failed", Toast.LENGTH_LONG).show()
            }
        }
    }
}

@Composable
private fun StopAll(agent: Agent, rootId: String) {
    val act = boardAction()
    TextButton({ act { agent.stopAllAgents(rootId) } }) {
        Text("Stop all", color = MaterialTheme.colorScheme.error, maxLines = 1)
    }
}

@Composable
internal fun BoardHeaderBadge(summary: GroupSummary, onOpenBoard: () -> Unit) {
    if (summary.members.isEmpty()) return
    val activeCount = summary.members.count { it.state.active }
    val active = activeCount > 0
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onOpenBoard,
        shape = PillShape,
        color = if (active) scheme.primaryContainer else scheme.surfaceContainerHigh,
    ) {
        Text(
            text = if (active) "◉ $activeCount" else "Board · ${summary.members.size}",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            color = if (active) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
internal fun BoardStrip(summary: GroupSummary, onOpenBoard: () -> Unit) {
    val activeSummary = summary.counts(activeOnly = true).ifEmpty { return }
    val posts = summary.lastSeq
    val tail = if (posts > 0) " · $posts ${if (posts == 1) "post" else "posts"}" else ""
    Surface(
        onClick = onOpenBoard,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
        shape = TileShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "◉ $activeSummary$tail",
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("Board ›", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun BoardPane(host: Host, agent: Agent, rootId: String, gutter: Dp, onBack: () -> Unit, onOpenMember: (String) -> Unit) {
    val summary by boardState(rootId, GroupSummary(), agent::observeSwarm)
    val messages by boardState(rootId, emptyList<AgentMessage>(), agent::observeBoard)
    val open by agent.open.collectAsState()
    val heads by agent.list.collectAsState()
    val usage by remember(rootId, summary.members.size) { agent.boardUsageFlow(rootId) }.collectAsState(BoardUsage())
    val modelKeys = summary.members.map { it.chatId }.filterNot { it in open }
    val models by produceState(emptyMap<String, String>(), rootId, modelKeys) {
        value = withContext(Dispatchers.IO) { agent.memberModels(rootId) }
    }
    val members = summary.members
    val title = summary.title?.takeIf { it.isNotBlank() } ?: open[rootId]?.title ?: heads?.find { it.id == rootId }?.title ?: "Board"
    var expanded by rememberSaveable(rootId) { mutableStateOf(true) }
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        LayerTopBar(title, gutter, subtitle = "${members.size} ${if (members.size == 1) "agent" else "agents"} · ${usage.cost}",
            leadingIcon = LayerIcons.Back, leadingDescription = "Back", onLeadingClick = onBack,
            trailing = { if (summary.active) StopAll(agent, rootId) })
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = gutter, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (expanded) "Roster ▴" else "Roster ▾", style = MaterialTheme.typography.labelLarge)
            Text(summary.counts(), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val bound = minOf(200.dp, maxHeight * 0.38f)
            Column(Modifier.fillMaxSize()) {
                if (expanded) LazyColumn(Modifier.heightIn(max = bound)) {
                    items(members, key = { it.chatId }) { m ->
                        RosterRow(m, open[m.chatId]?.model?.label ?: models[m.chatId].orEmpty(), gutter) { onOpenMember(m.chatId) }
                    }
                }
                HorizontalDivider()
                Box(Modifier.weight(1f)) {
                    if (messages.isNotEmpty()) BoardTimeline(host, messages, members, gutter) { id ->
                        if (id == rootId) onBack() else onOpenMember(id)
                    }
                }
            }
        }
        BoardComposer(agent, rootId, members, gutter)
    }
}

@Composable
private fun RosterRow(member: AgentMember, model: String, gutter: Dp, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val (dot, tint) = when (member.state) {
        MemberState.Working -> "●" to colors.primary
        MemberState.Waiting -> "◌" to colors.tertiary
        MemberState.Stopped -> "○" to colors.onSurfaceVariant
        MemberState.Killed -> "×" to colors.error
    }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(horizontal = gutter),
        verticalAlignment = Alignment.CenterVertically) {
        Text(dot, Modifier.width(22.dp), color = tint)
        Text("@${member.name}", Modifier.weight(1.2f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        Text(model, Modifier.weight(1f).padding(horizontal = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Text(member.state.name, Modifier.width(68.dp), maxLines = 1, style = MaterialTheme.typography.labelMedium, color = tint)
        Text("›", style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun BoardTimeline(host: Host, messages: List<AgentMessage>, members: List<AgentMember>, gutter: Dp, onOpen: (String) -> Unit) {
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var follow by rememberSaveable { mutableStateOf(true) }
    val nearBottom = with(LocalDensity.current) { 48.dp.roundToPx() }
    LaunchedEffect(state, nearBottom) {
        snapshotFlow { Triple(state.isScrollInProgress, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset) }
            .collect { (moving, index, offset) ->
                if (moving || index == 0 && offset == 0) follow = index == 0 && offset < nearBottom
            }
    }
    LaunchedEffect(messages.lastOrNull()?.seq) {
        if (follow && messages.isNotEmpty()) state.scrollToItem(0)
    }
    Box(Modifier.fillMaxSize()) {
        // Stable keys hold the reader's place when new rows arrive below the viewport.
        LazyColumn(Modifier.fillMaxSize(), state, reverseLayout = true, contentPadding = PaddingValues(horizontal = gutter)) {
            items(messages.asReversed(), key = { it.seq }) { message ->
                BoardMessageRow(host, message, members, onOpen)
            }
        }
        if (!follow) FilledTonalButton({
            follow = true
            scope.launch { state.scrollToItem(0) }
        }, Modifier.align(Alignment.BottomCenter).padding(8.dp)) { Text("Jump to latest") }
    }
}

@Composable
private fun BoardMessageRow(host: Host, message: AgentMessage, members: List<AgentMember>, onOpen: (String) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val time = formatHumanTime(message.createdAt, is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current))
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("#${message.seq}", color = muted, style = MaterialTheme.typography.labelSmall)
            Text(message.byline, Modifier.weight(1f).clickable {
                onOpen(if (message.senderId == "owner") message.rootId else message.senderId)
            }, color = primary, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(time, color = muted, style = MaterialTheme.typography.labelSmall)
        }
        if (message.channel == "direct") {
            val target = members.find { it.chatId == message.recipientId }?.name ?: "parent"
            Text("Direct → @$target", color = muted, style = MaterialTheme.typography.labelMedium)
        }
        val spans = remember(message.body) { mentionSpans(message.body) }
        SelectionContainer {
            if (spans.isEmpty()) Markdown(message.body, host.copy, Modifier.fillMaxWidth())
            else Text(buildAnnotatedString {
                append(message.body)
                spans.forEach { addStyle(SpanStyle(color = primary), it.first, it.last + 1) }
            }, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun BoardComposer(agent: Agent, rootId: String, members: List<AgentMember>, gutter: Dp) {
    val names = listOf("all", "parent") + members.filter { it.kind == AgentKind.SWARM && it.state != MemberState.Killed }.map { it.name }
    MessageInput(rootId, "Post to board…", gutter, names) { agent.postBoardMessage(rootId, it) }
}

private val partialMention = Regex("(?<![a-zA-Z0-9_-])@[a-zA-Z0-9_-]*$")

@Composable
private fun MessageInput(id: String, hint: String, gutter: Dp, names: List<String> = emptyList(), send: (String) -> Unit) {
    var draft by rememberSaveable(id, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var sending by remember(id) { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val before = draft.text.take(draft.selection.min)
    val match = partialMention.find(before)
    fun insert(start: Int, text: String) {
        draft = TextFieldValue(draft.text.replaceRange(start, draft.selection.max, text), TextRange(start + text.length))
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 6.dp)) {
        if (match != null && names.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
            names.filter { it.startsWith(match.value.drop(1), ignoreCase = true) }.forEach { name ->
                TextButton({ insert(match.range.first, "@$name ") }, enabled = !sending) { Text("@$name") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (names.isNotEmpty()) IconButton({
                insert(before.length, if (before.lastOrNull()?.isWhitespace() != false) "@" else " @")
            }, enabled = !sending) { Text("@", color = MaterialTheme.colorScheme.primary) }
            OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), enabled = !sending,
                placeholder = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) }, maxLines = 4)
            TextButton({
                val text = draft.text.trim()
                sending = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { send(text) }
                        draft = TextFieldValue()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Toast.makeText(context, e.message ?: "Couldn’t send", Toast.LENGTH_LONG).show()
                    } finally {
                        sending = false
                    }
                }
            }, enabled = !sending && draft.text.isNotBlank()) { Text("Send") }
        }
    }
}

@Composable
internal fun ChildControls(agent: Agent, chat: Chat, state: MemberState?, gutter: Dp, usage: @Composable () -> Unit) {
    val link = requireNotNull(chat.agent)
    val act = boardAction()
    var picking by remember(chat.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = gutter), verticalAlignment = Alignment.CenterVertically) {
        usage()
        Text(chat.boardUsage.label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (state == MemberState.Waiting || state == MemberState.Stopped) {
            TextButton({ picking = true }) { Text("Change model", maxLines = 1) }
            if (picking) ModelSheet(chat.model, "Change model", { picking = false }) { model ->
                picking = false
                act { agent.switchAgentModel(link.rootId, link.name, model) }
            }
        }
        if (state?.active == true) TextButton({ act { agent.stopAgent(link.rootId, link.name) } }) {
            Text("Stop", color = MaterialTheme.colorScheme.error)
        }
    }
    if (state != null && state != MemberState.Killed) MessageInput(chat.id, "Send instruction", gutter) {
        agent.sendDirectInstruction(link.rootId, link.name, it)
    }
}

internal fun activitySummary(hasWatch: Boolean, waitCount: Int, workingAgents: Int, waitingAgents: Int): String? {
    val activeItems = (if (hasWatch) 1 else 0) + waitCount + (if (workingAgents + waitingAgents > 0) 1 else 0)
    if (activeItems < 2) return null
    return buildList {
        if (hasWatch) add("1 watch")
        if (waitCount > 0) add("$waitCount ${if (waitCount == 1) "wait" else "waits"}")
        if (workingAgents > 0) add("$workingAgents ${if (workingAgents == 1) "agent" else "agents"} working")
        if (waitingAgents > 0) add("$waitingAgents ${if (waitingAgents == 1) "agent" else "agents"} waiting")
    }.joinToString(" · ")
}

@Composable
internal fun LiveActivity(
    agent: Agent,
    chatId: String,
    watch: LiveWatchView?,
    waits: List<Plan>,
    group: GroupSummary?,
    room: Dp,
    onOpenBoard: () -> Unit,
) {
    val members = group?.members.orEmpty()
    val working = members.count { it.state == MemberState.Working }
    val waiting = members.count { it.state == MemberState.Waiting }
    val label = activitySummary(watch != null, waits.size, working, waiting)
    var expanded by rememberSaveable(chatId, label != null) { mutableStateOf(false) }
    if (label != null) {
        DisclosureRow(
            "◉  $label",
            expanded,
            onToggle = { expanded = !expanded },
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        if (!expanded) return
    }
    val bounds = if (label == null) Modifier else Modifier.heightIn(max = room).verticalScroll(rememberScrollState())
    Column(bounds) {
        watch?.let { WatchCard(agent, it) }
        waits.forEach { plan -> key(plan.id) { Box(Modifier.padding(horizontal = 16.dp)) { WaitCard(plan) } } }
        if (group != null && group.active) {
            BoardStrip(group, onOpenBoard)
        }
    }
}
