package dev.mandel.layer.helm

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import dev.mandel.layer.design.LayerTopBar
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
        val screen: (() -> Unit)?, val coordinatorScreen: Boolean,
    ) : BoardMode
}

@Composable
internal fun BoardPane(
    host: Host, agent: Agent, drafts: BoardDrafts, rootId: String, summary: GroupSummary,
    mode: BoardMode, gutter: Dp, onSelect: (String) -> Unit,
) {
    val messages by boardState(rootId, emptyList<AgentMessage>(), agent::observeBoard)
    val open by agent.open.collectAsState()
    val heads by agent.list.collectAsState()
    val usage by remember(rootId, summary.members.size) { agent.boardUsageFlow(rootId) }.collectAsState(BoardUsage())
    val modelKeys = summary.members.map { it.chatId }.filterNot { it in open }
    val models by produceState(emptyMap<String, String>(), rootId, modelKeys) {
        value = withContext(Dispatchers.IO) { agent.memberModels(rootId) }
    }
    val members = summary.members
    val companion = mode as? BoardMode.Companion
    val standalone = mode as? BoardMode.Standalone
    val title = summary.boardTitle(open[rootId]?.title ?: heads?.find { it.id == rootId }?.title, companion != null)
    val act = boardAction()
    val stop = { act { agent.stopAllAgents(rootId) } }
    val roster = rememberLazyListState()
    var disclosure by rememberSaveable { mutableStateOf<Boolean?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        val expanded = disclosure ?: (maxHeight >= 420.dp)
        val narrow = maxWidth < 300.dp
        Column(Modifier.fillMaxSize()) {
            LayerTopBar(title, gutter, subtitle = "${members.size} ${if (members.size == 1) "agent" else "agents"} · ${usage.cost}",
                leadingIcon = standalone?.let { LayerIcons.Back }, leadingDescription = "Back", onLeadingClick = standalone?.back,
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (companion?.screen != null) {
                            if (narrow || companion.coordinatorScreen) LayerIconButton(LayerIcons.Devices,
                                if (companion.coordinatorScreen) "Coordinator screen" else "Screen", companion.screen)
                            else TextButton(companion.screen) { Text("Screen") }
                        }
                        if (summary.active) {
                            if (companion?.screen == null && !narrow) TextButton(stop) {
                                Text("Stop all", color = MaterialTheme.colorScheme.error, maxLines = 1)
                            } else Box {
                                var menu by remember { mutableStateOf(false) }
                                LayerIconButton(LayerIcons.More, "Board actions", { menu = true })
                                DropdownMenu(menu, { menu = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Stop all", color = MaterialTheme.colorScheme.error) },
                                        onClick = { menu = false; stop() },
                                    )
                                }
                            }
                        }
                        if (companion != null) LayerIconButton(LayerIcons.Close, "Close board", companion.close)
                    }
                })
            Row(Modifier.fillMaxWidth().clickable { disclosure = !expanded }.heightIn(min = TouchMin).padding(horizontal = gutter),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (expanded) "Roster ▴" else "Roster ▾", style = MaterialTheme.typography.labelLarge)
                Text(summary.counts(), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            BoxWithConstraints(Modifier.weight(1f)) {
                val bound = minOf(200.dp, maxHeight * 0.38f)
                Column(Modifier.fillMaxSize()) {
                    if (expanded) LazyColumn(Modifier.heightIn(max = bound), state = roster) {
                        item(rootId) {
                            RosterRow(null, "", gutter, companion?.selected?.let { it == rootId }) { onSelect(rootId) }
                        }
                        items(members, key = { it.chatId }) { m ->
                            RosterRow(m, open[m.chatId]?.model?.label ?: models[m.chatId].orEmpty(), gutter,
                                companion?.selected?.let { it == m.chatId }) { onSelect(m.chatId) }
                        }
                    }
                    HorizontalDivider()
                    Box(Modifier.weight(1f)) {
                        if (messages.isNotEmpty()) BoardTimeline(host, messages, members, gutter, onSelect)
                    }
                }
            }
            BoardComposer(agent, drafts, rootId, members, gutter)
        }
    }
}

@Composable
private fun RosterRow(member: AgentMember?, model: String, gutter: Dp, selected: Boolean?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val action = if (selected == null) Modifier.clickable(onClick = onClick) else Modifier.selectable(selected, onClick = onClick)
    val highlight = if (selected == true) Modifier.background(colors.secondaryContainer) else Modifier
    Row(Modifier.fillMaxWidth().then(highlight).then(action).heightIn(min = TouchMin).padding(horizontal = gutter),
        verticalAlignment = Alignment.CenterVertically) {
        val ink = if (selected == true) colors.onSecondaryContainer else colors.onSurface
        if (member == null) {
            Text("Coordinator", Modifier.weight(1f), color = ink, style = MaterialTheme.typography.titleSmall)
        } else {
            val (dot, tint) = when (member.state) {
                MemberState.Working -> "●" to colors.primary
                MemberState.Waiting -> "◌" to colors.tertiary
                MemberState.Stopped -> "○" to colors.onSurfaceVariant
                MemberState.Killed -> "×" to colors.error
            }
            Text(dot, Modifier.width(22.dp), color = tint)
            Column(Modifier.weight(1f).padding(end = 6.dp)) {
                Text("@${member.name}", color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                if (model.isNotBlank()) Text(model, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Text(member.state.label, maxLines = 1, style = MaterialTheme.typography.labelMedium, color = tint)
        }
        if (selected == null) Text(" ›", style = MaterialTheme.typography.titleLarge)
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
            Text("#${message.seq}", color = muted, style = MaterialTheme.typography.labelSmall.tabular)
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
    val names = listOf("all", "parent") + members.filter { it.kind == AgentKind.SWARM && it.state != MemberState.Killed }.map { it.name }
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
                act { agent.switchAgentModel(link.rootId, link.name, model) }
            }
        }
        if (state?.active == true) TextButton({ act { agent.stopAgent(link.rootId, link.name) } }) {
            Text("Stop", color = MaterialTheme.colorScheme.error)
        }
    }
    if (state != null && state != MemberState.Killed) MessageInput(drafts, "direct/${chat.id}", "Message @${link.name}…", gutter) {
        agent.sendDirectInstruction(link.rootId, chat.id, link.name, it)
    }
}
