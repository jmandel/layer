package dev.mandel.layer.helm

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.LayerIcons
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

internal sealed interface BoardMode {
    data class Standalone(val back: () -> Unit) : BoardMode
    data class Companion(
        val selected: String, val close: () -> Unit,
    ) : BoardMode
}

@Composable
internal fun BoardPane(
    host: Host, agent: Agent, drafts: BoardDrafts, rootId: String, summary: GroupSummary,
    mode: BoardMode, gutter: Dp, screen: (() -> Unit)?, coordinatorScreen: Boolean,
    onSelect: (String) -> Unit,
) {
    val messages by boardState<List<AgentMessage>?>(rootId, null, agent::observeBoard)
    val open by agent.open.collectAsState()
    val heads by agent.list.collectAsState()
    val usage by remember(rootId, summary.members.size) { agent.boardUsageFlow(rootId) }.collectAsState(BoardUsage())
    val modelKeys = summary.members.map { it.chatId }.filterNot { it in open }
    val details by produceState(emptyMap<String, Pair<String, BoardUsage>>(), rootId, modelKeys) {
        value = withContext(Dispatchers.IO) { agent.memberDetails(rootId) }
    }
    val members = summary.members
    val companion = mode as? BoardMode.Companion
    val standalone = mode as? BoardMode.Standalone
    val title = summary.boardTitle(open[rootId]?.title ?: heads?.find { it.id == rootId }?.title)
    val act = boardAction()
    var selection by rememberSaveable(rootId) { mutableStateOf<BoardTab?>(null) }
    val tab = selection ?: summary.defaultTab
    // Ignore the empty loading projection, then keep the tab stable as agents join or post.
    if (selection == null && members.isNotEmpty()) SideEffect { selection = tab }
    val tabs = rememberSaveableStateHolder()
    val label: (BoardTab) -> String = { if (it == BoardTab.Agents) "Agents · ${summary.allocated.size}" else "Messages" }

    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        CutoutTopBar(title, gutter, subtitle = usage.label.takeIf { tab == BoardTab.Messages },
            leadingIcon = standalone?.let { LayerIcons.Back }, leadingDescription = "Back", onLeadingClick = standalone?.back,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (screen != null) LayerIconButton(LayerIcons.Devices,
                        if (coordinatorScreen) "Coordinator screen" else "Screen", screen)
                    if (summary.allocated.isNotEmpty()) Box {
                        var menu by remember { mutableStateOf(false) }
                        LayerIconButton(LayerIcons.More, "Board actions", { menu = true })
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Stop all", color = MaterialTheme.colorScheme.error) },
                                onClick = { menu = false; act { agent.stopAllAgents(rootId) } },
                            )
                        }
                    }
                    if (companion != null) LayerIconButton(LayerIcons.Close, "Close board", companion.close)
                }
            })
        HorizontalDivider()
        SegPill(BoardTab.entries, tab, { selection = it }, label,
            Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 4.dp), fill = true) { option, selected ->
            Text(label(option), style = MaterialTheme.typography.labelLarge,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        tabs.SaveableStateProvider(tab.name) {
            when (tab) {
                BoardTab.Agents -> {
                    val runs by agent.runs.collectAsState()
                    val queued by agent.queuedAgents.collectAsState()
                    AgentRoster(rootId, summary, companion, gutter, usage, runs, queued, onSelect) { id ->
                        open[id]?.let { it.model.label to it.boardUsage } ?: details[id] ?: ("" to BoardUsage())
                    }
                }
                BoardTab.Messages -> {
                    val feed = messages
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        when {
                            feed == null -> Unit
                            feed.isEmpty() -> Text("No messages yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else -> BoardTimeline(host, feed, members, gutter, onSelect)
                        }
                    }
                    val workers = summary.liveSwarm
                    if (workers.isNotEmpty()) BoardComposer(agent, drafts, rootId, workers, gutter)
                }
            }
        }
    }
}

@Composable
private fun AgentRoster(
    root: String, summary: GroupSummary, companion: BoardMode.Companion?, gutter: Dp,
    usage: BoardUsage, runs: Map<String, Run>, queued: Set<String>,
    onSelect: (String) -> Unit, details: (String) -> Pair<String, BoardUsage>,
) {
    var activeOnly by rememberSaveable { mutableStateOf(false) }
    var history by rememberSaveable { mutableStateOf(false) }
    val members = summary.allocated
    val retired = summary.retired
    val visible = summary.roster(activeOnly, queued)
    val capacity = summary.capacity(queued)
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = gutter, vertical = 6.dp)) {
            Text("${capacity.running}/${AgentPolicy.MAX_RUNNING} running · ${capacity.allocated}/${AgentPolicy.MAX_ALLOCATED} allocated" +
                if (capacity.queued > 0) " · ${capacity.queued} queued" else "", style = MaterialTheme.typography.labelLarge)
            Text(usage.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (members.isNotEmpty()) {
            val active = summary.roster(true, queued).size
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = gutter),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!activeOnly, { activeOnly = false }, { Text("All (${members.size})") })
                FilterChip(activeOnly, { activeOnly = true }, { Text("Active ($active)") })
            }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            if (companion != null && summary.members.isNotEmpty()) {
                item(root) {
                    RosterRow(null, "", gutter, companion.selected == root) { onSelect(root) }
                }
            }
            if (activeOnly && visible.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No active agents", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton({ activeOnly = false }) { Text("Show all") }
                }
            }
            items(visible, key = { it.chatId }) { member ->
                val id = member.chatId
                val (model, charges) = details(id)
                RosterRow(member, model, gutter, companion?.selected?.let { it == id },
                    charges, runs[id], id in queued) { onSelect(id) }
            }
            if (retired.isNotEmpty()) {
                item { DisclosureRow("History (${retired.size})", history, { history = !history }) }
                if (history) items(retired.asReversed(), key = { it.chatId }) { member ->
                    val id = member.chatId
                    RosterRow(member, details(id).first, gutter, companion?.selected?.let { it == id },
                        retired = true) { onSelect(id) }
                }
            }
        }
    }
}

@Composable
private fun RosterRow(member: AgentMember?, model: String, gutter: Dp, selected: Boolean?,
    usage: BoardUsage? = null, run: Run? = null, queued: Boolean = false, retired: Boolean = false, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val action = if (selected == null) Modifier.clickable(onClick = onClick) else Modifier.selectable(selected, onClick = onClick)
    val highlight = if (selected == true) Modifier.background(colors.secondaryContainer) else Modifier
    Row(Modifier.fillMaxWidth().then(highlight).then(action).heightIn(min = TouchMin).padding(horizontal = gutter, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val ink = if (selected == true) colors.onSecondaryContainer else colors.onSurface
        if (member == null) {
            Text("Coordinator", Modifier.weight(1f), color = ink, style = MaterialTheme.typography.titleSmall)
        } else {
            val tint = when (member.state) {
                MemberState.Working -> colors.primary
                MemberState.Waiting -> colors.tertiary
                MemberState.Stopped -> colors.onSurfaceVariant
                MemberState.Killed -> colors.error
            }
            Box(Modifier.size(8.dp).background(tint, CircleShape))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).padding(end = 6.dp)) {
                Text("@${member.name}", color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                val kind = if (member.kind == AgentKind.DIRECT) "Direct" else "Swarm"
                Text(if (model.isBlank()) kind else "$kind · $model", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (run != null && !queued && member.state == MemberState.Working) {
                    val elapsed = rememberElapsedLabel(member.chatId, run.statusAt)
                    Text(listOfNotNull(run.status, elapsed).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = tint)
                }
                if (usage != null) Text(usage.label, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Text(if (retired) "retired" else if (queued) "queued" else member.state.label, maxLines = 1, style = MaterialTheme.typography.labelMedium, color = tint)
        }
    }
}

@Composable
private fun BoardTimeline(host: Host, messages: List<AgentMessage>, members: List<AgentMember>, gutter: Dp, onOpen: (String) -> Unit) {
    var follow by rememberSaveable { mutableStateOf(true) }
    var anchor by rememberSaveable { mutableStateOf<Int?>(null) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    // The index is relative to the newest post. Resolve it again after a hidden Board
    // returns, since new posts may have arrived while its feed was unobserved.
    val state = remember {
        val index = if (follow) 0 else messages.asReversed().indexOfFirst { it.seq == anchor }.coerceAtLeast(0)
        androidx.compose.foundation.lazy.LazyListState(index, if (follow) 0 else offset)
    }
    val scope = rememberCoroutineScope()
    val nearBottom = with(LocalDensity.current) { 48.dp.roundToPx() }
    LaunchedEffect(state, nearBottom) {
        snapshotFlow {
            val index = state.firstVisibleItemIndex
            val key = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? Int
            Triple(state.isScrollInProgress, key, state.firstVisibleItemScrollOffset)
        }.collect { (moving, seq, pixels) ->
            if (seq != null) {
                anchor = seq
                offset = pixels
                val newest = state.firstVisibleItemIndex == 0
                if (moving || newest && pixels == 0) follow = newest && pixels < nearBottom
            }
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
            Text(message.badge, color = muted, style = MaterialTheme.typography.labelSmall.tabular)
            Box(Modifier.weight(1f).clickable { onOpen(message.conversationId) }.heightIn(min = TouchMin),
                contentAlignment = Alignment.CenterStart) {
                Text(message.byline, color = primary, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(time, Modifier.weight(0.8f, fill = false), color = muted, style = MaterialTheme.typography.labelSmall.tabular,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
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
private fun BoardComposer(agent: Agent, drafts: BoardDrafts, rootId: String, members: List<AgentMember>, gutter: Dp) {
    val names = listOf("all", "parent") + members.map { it.name }
    MessageInput(drafts, "board/$rootId", "Post to board…", gutter, names) { agent.postBoardMessage(rootId, it) }
}

private val partialMention = Regex("(?<![a-zA-Z0-9_-])@[a-zA-Z0-9_-]*$")

@Composable
private fun MessageInput(drafts: BoardDrafts, id: String, hint: String, gutter: Dp, names: List<String> = emptyList(), send: (String) -> Unit) {
    val editor = remember(drafts, id) { drafts.editor(id) }
    val draft = editor.value
    val sending = editor.sending
    val context = LocalContext.current.applicationContext
    val before = draft.text.take(draft.selection.min)
    val match = partialMention.find(before)
    fun insert(start: Int, text: String) {
        editor.edit(TextFieldValue(draft.text.replaceRange(start, draft.selection.max, text), TextRange(start + text.length)))
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 6.dp)) {
        if (match != null && names.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
            names.filter { it.startsWith(match.value.drop(1), ignoreCase = true) }.forEach { name ->
                TextButton({ insert(match.range.first, "@$name ") }, enabled = !sending) { Text("@$name") }
            }
        }
        val submit: () -> Unit = {
            drafts.submit(editor, send) { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
        }
        val enabled = !sending && draft.text.isNotBlank()
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = names.isNotEmpty() && maxWidth < 252.dp
            val buttonAlignment = if (narrow) Alignment.BottomEnd else Alignment.CenterEnd
            val field = Modifier.fillMaxWidth().padding(
                start = if (narrow || names.isEmpty()) 0.dp else TouchMin,
                end = if (narrow) 0.dp else TouchMin,
                bottom = if (narrow) TouchMin else 0.dp,
            )
            OutlinedTextField(draft, editor::edit, field.semantics { contentDescription = hint },
                placeholder = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) }, maxLines = 4)
            if (names.isNotEmpty()) IconButton({
                insert(before.length, if (before.lastOrNull()?.isWhitespace() != false) "@" else " @")
            }, Modifier.align(if (narrow) Alignment.BottomStart else Alignment.CenterStart), enabled = !sending) {
                Text("@", color = MaterialTheme.colorScheme.primary)
            }
            IconButton(submit, Modifier.align(buttonAlignment), enabled = enabled) {
                Icon(painterResource(R.drawable.ic_helm_send), "Send · " + hint.removeSuffix("…"), Modifier.size(24.dp))
            }
        }
    }
}

@Composable
internal fun ChildControls(agent: Agent, drafts: BoardDrafts, chat: Chat, state: MemberState?, gutter: Dp, usage: @Composable () -> Unit) {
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
                act { agent.switchAgentModel(link.rootId, chat.id, model) }
            }
        }
        if (state != null && state != MemberState.Killed) TextButton({ act { agent.stopAgent(link.rootId, chat.id) } }) {
            Text("Stop", color = MaterialTheme.colorScheme.error)
        }
    }
    if (state != null && state != MemberState.Killed) MessageInput(drafts, "direct/${chat.id}", "Message @${link.name}…", gutter) {
        agent.sendDirectInstruction(link.rootId, chat.id, link.name, it)
    }
}
