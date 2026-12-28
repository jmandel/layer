@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.mandel.layer.helm

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TileShape
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun SideChatDestination(
    host: Host, drafts: BoardDrafts, slots: SaveableStateHolder, chat: Chat, routineModel: ModelChoice?, manager: SideChatManager,
    selected: String?, pane: Modifier?, focus: Int, covered: Boolean = false, onSelect: (String?, Boolean) -> Unit,
    onClose: () -> Unit, onReveal: (String) -> Unit, onScreen: (() -> Unit)?,
) {
    val threads by manager.threads.collectAsState()
    val active = threads?.find { it.sideId == selected }
    var openedFromList by rememberSaveable(chat.id) { mutableStateOf(false) }
    LaunchedEffect(active == null) { if (active == null) openedFromList = false }
    val companion = pane != null
    val body: @Composable () -> Unit = {
        BackHandler(enabled = !covered) {
            if (active != null && openedFromList) onSelect(null, false) else onClose()
        }
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            CutoutTopBar(
                title = if (active == null) "Side chats" else "Side chat",
                gutter = 16.dp,
                leadingIcon = if (companion) null else if (active != null && openedFromList) LayerIcons.Back else LayerIcons.Back,
                leadingDescription = if (active != null && openedFromList) "All side chats" else "Back",
                onLeadingClick = if (companion) null else ({
                    if (active != null && openedFromList) onSelect(null, false) else onClose()
                }),
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (active != null) {
                            if (companion) LayerIconButton(LayerIcons.Back, "All side chats", { onSelect(null, false) })
                            TextButton({ onSelect(manager.freshFrom(active.sideId), true) }) { Text("New") }
                            SideMenu(active, manager, { onSelect(null, false) }, (routineModel?.takeUnless { chat.model.onPhone } ?: chat.model).label, onScreen)
                        } else if (onScreen != null) TextButton(onScreen) { Text("Screen") }
                        if (companion) LayerIconButton(LayerIcons.Close, "Close side chats", onClose)
                    }
                },
            )
            HorizontalDivider()
            Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                when {
                    threads == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    active == null -> slots.SaveableStateProvider("sides/${chat.id}") {
                        SideList(threads.orEmpty(), manager) { id, focusEditor ->
                            openedFromList = true
                            onSelect(id, focusEditor)
                        }
                    }
                    else -> slots.SaveableStateProvider("side/${chat.id}/${active.sideId}") {
                        SideDialogue(host, drafts, chat, manager, active, focus, onClose, onReveal)
                    }
                }
            }
        }
    }
    Surface(pane ?: Modifier.fillMaxSize(), content = body)
}

@Composable
private fun SideList(threads: List<SideThread>, manager: SideChatManager, select: (String?, Boolean) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val (active, archived) = threads.partition { it.archivedAt == null }
    LazyColumn(Modifier.fillMaxSize()) {
        item { InlineAction("＋ New side chat") { select(manager.create(), true) } }
        items(active, key = { it.sideId }) { SideRow(it, manager) { select(it.sideId, false) } }
        if (archived.isNotEmpty()) {
            item { InlineAction("Archived (${archived.size}) " + if (expanded) "▴" else "▾") { expanded = !expanded } }
            if (expanded) items(archived, key = { it.sideId }) { SideRow(it, manager) { select(it.sideId, false) } }
        }
    }
}

@Composable
private fun SideRow(thread: SideThread, manager: SideChatManager, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text((if (thread.unread) "● " else "") + thread.title.ifBlank { "New side chat" },
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val preview = thread.busy ?: thread.draft.ifBlank { thread.messages.lastOrNull()?.text.orEmpty() }
            if (preview.isNotBlank()) Text(preview.take(200), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium)
            val date = remember(thread.updatedAt) {
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(thread.updatedAt))
            }
            Text("${thread.messages.size} messages · $date", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SideMenu(thread, manager)
    }
    HorizontalDivider()
}

@Composable
private fun SideMenu(
    thread: SideThread, manager: SideChatManager, list: (() -> Unit)? = null,
    model: String = "", screen: (() -> Unit)? = null,
) {
    val id = thread.sideId
    var open by remember(id) { mutableStateOf(false) }
    var deleting by remember(id) { mutableStateOf(false) }
    var usage by remember(id) { mutableStateOf(false) }
    val archived = thread.archivedAt != null
    Box {
        LayerIconButton(LayerIcons.More, "Side chat options", { open = true })
        DropdownMenu(open, { open = false }) {
            if (list != null) {
                if (!archived) DropdownMenuItem({ Text("Summarize for main") },
                    { open = false; manager.send(id, summarize = true) },
                    enabled = thread.busy == null && thread.messages.isNotEmpty() && thread.handoff == null)
                DropdownMenuItem({ Text("All side chats") }, { open = false; list() })
                DropdownMenuItem({ Text("Model & usage") }, { open = false; usage = true })
                if (screen != null) DropdownMenuItem({ Text("Live screen") }, { open = false; screen() })
                HorizontalDivider()
            }
            DropdownMenuItem({ Text(if (archived) "Unarchive" else "Archive") }, {
                open = false
                manager.archive(id)
                if (!archived) list?.invoke()
            })
            DropdownMenuItem({ Text("Delete", color = MaterialTheme.colorScheme.error) }, { open = false; deleting = true })
        }
    }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false }, title = { Text("Delete side chat?") },
        text = { Text("This permanently deletes its messages and drafts from this device.") },
        confirmButton = { TextButton({ deleting = false; manager.delete(id); list?.invoke() }) { Text("Delete") } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } })
    if (usage) {
        val u = thread.usage
        val cost = u.cost?.let { String.format(Locale.US, "$%.6f", it / 1e6) } ?: "Unavailable"
        AlertDialog(onDismissRequest = { usage = false }, title = { Text("Model & usage") },
            text = { Text("Inherited model · $model\nLast request · ${u.model.ifBlank { "—" }} ${u.finish}\nContext · ${u.context} tokens\n\nSide chat totals\nInput · ${u.input}\nCached · ${u.cached}\nOutput · ${u.output}\nReported cost · $cost") },
            confirmButton = { TextButton({ usage = false }) { Text("Done") } })
    }
}

@Composable
private fun SideDialogue(
    host: Host, drafts: BoardDrafts, chat: Chat, manager: SideChatManager, thread: SideThread,
    focus: Int, close: () -> Unit, reveal: (String) -> Unit,
) {
    val id = thread.sideId
    val archived = thread.archivedAt != null
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val path = remember(chat.leaf) { chat.path.mapTo(hashSetOf()) { it.id } }
    LaunchedEffect(thread.handoff != null) { if (thread.handoff != null) state.scrollToItem(0) }
    LaunchedEffect(thread.unread) { if (thread.unread) manager.read(id) }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            // Reverse layout pins a growing reply at the bottom until the owner scrolls away.
            LazyColumn(Modifier.fillMaxSize(), state, reverseLayout = true, contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom)) {
                if (!archived && thread.handoff != null) item("handoff") {
                    Handoff(drafts, chat, manager, thread, close)
                }
                itemsIndexed(thread.messages.asReversed(), key = { _, m -> m.id }) { index, message ->
                    val older = thread.messages.getOrNull(thread.messages.lastIndex - index - 1)
                    Column(Modifier.fillMaxWidth()) {
                        if (message.earlier(path) && older?.earlier(path) != true) {
                            HorizontalDivider()
                            Text("Earlier version", Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.labelMedium)
                        } else if (!message.earlier(path) && older?.earlier(path) == true) HorizontalDivider()
                        if (message.owner) {
                            val source = message.anchor?.entryId?.takeIf { it in path }
                            Surface(Modifier.align(Alignment.End).padding(start = 30.dp), shape = TileShape,
                                color = MaterialTheme.colorScheme.secondaryContainer) {
                                SideQuestion(message.text, host.copy, if (source == null) null else ({ reveal(source) }))
                            }
                        } else {
                            SelectionContainer { Markdown(message.text, host.copy) }
                            if (message.status != null && message.status != STREAMING)
                                Text(message.status, color = MaterialTheme.colorScheme.error)
                            if (message.status != STREAMING) Row {
                                TextButton({ host.copy(message.text) }, enabled = message.text.isNotEmpty()) { Text("Copy") }
                                if (!archived) TextButton({ manager.send(id, retry = message.id) }, enabled = thread.busy == null) {
                                    Text("Retry")
                                }
                            }
                        }
                    }
                }
            }
            val away by remember { derivedStateOf { state.canScrollBackward } }
            if (away) FilledTonalButton({ scope.launch { state.animateScrollToItem(0) } }, Modifier.align(Alignment.BottomCenter)) {
                Text("↓ Latest")
            }
        }
        thread.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        thread.busy?.let { Text(it, style = MaterialTheme.typography.labelMedium) }
        if (archived) InlineAction("Unarchive to continue") { manager.archive(id) }
        else SideComposer(thread, manager, focus) {
            manager.send(id)
            scope.launch { state.scrollToItem(0) }
        }
    }
}

@Composable
private fun SideComposer(thread: SideThread, manager: SideChatManager, focus: Int, send: () -> Unit) {
    val id = thread.sideId
    val requester = remember { FocusRequester() }
    // Keep only cursor offsets in saved state. Draft text belongs to the local side store.
    var start by rememberSaveable { mutableIntStateOf(thread.draft.length) }
    var end by rememberSaveable { mutableIntStateOf(thread.draft.length) }
    var typed by remember { mutableStateOf(TextFieldValue(thread.draft, TextRange(start, end))) }
    var focused by rememberSaveable { mutableIntStateOf(0) }
    val value = if (typed.text == thread.draft) typed else TextFieldValue(thread.draft,
        TextRange(thread.draftAnchor?.quote?.length?.coerceAtMost(thread.draft.length) ?: thread.draft.length)).also { typed = it }
    SideEffect {
        start = value.selection.start
        end = value.selection.end
    }
    LaunchedEffect(focus) {
        if (focus != 0) {
            requester.requestFocus()
            if (focus != focused) {
                focused = focus
                thread.draftAnchor?.let { typed = value.copy(selection = TextRange(it.quote.length.coerceAtMost(value.text.length))) }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(value, {
            typed = it
            if (it.text != thread.draft) manager.edit(id, it.text)
        }, Modifier.weight(1f).focusRequester(requester), placeholder = { Text("Ask a question") },
            maxLines = 5, shape = TileShape)
        if (thread.busy != null) TextButton({ manager.stop(id) }) { Text("Stop") }
        else TextButton(send, enabled = value.text.isNotBlank()) { Text("Send") }
    }
}

@Composable
private fun Handoff(drafts: BoardDrafts, chat: Chat, manager: SideChatManager, thread: SideThread, close: () -> Unit) {
    val text = thread.handoff ?: return
    val context = LocalContext.current
    val agent = context.agent
    val link = chat.agent
    val id = thread.sideId
    fun done() { manager.handoff(id, null); close() }
    Surface(shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Review for main", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                LayerIconButton(LayerIcons.Close, "Discard summary", { manager.handoff(id, null) })
            }
            OutlinedTextField(text, { manager.handoff(id, it) }, Modifier.fillMaxWidth(), maxLines = 8)
            TextButton({
                if (link == null) agent.drafts.add(chat.id, text)
                else {
                    val draft = drafts.editor("direct/${chat.id}")
                    val combined = listOf(draft.value.text, text).filter { it.isNotBlank() }.joinToString("\n\n")
                    draft.edit(TextFieldValue(combined, TextRange(combined.length)))
                }
                done()
            }, enabled = text.isNotBlank()) { Text("Put in draft") }
            Button({
                runCatching {
                    check(agent.open.value[chat.id] != null) { "Chat deleted" }
                    if (link == null) agent.send(chat.id, text, how = How.AFTER)
                    else agent.sendDirectInstruction(link.rootId, chat.id, link.name, text)
                }.onSuccess { done() }.onFailure {
                    Toast.makeText(context, it.message ?: "Couldn't send", Toast.LENGTH_LONG).show()
                }
            }, enabled = text.isNotBlank()) { Text("Send to main") }
        }
    }
}
