@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.mandel.layer.helm

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
internal fun SideChatDestination(
    host: Host, drafts: BoardDrafts, chat: Chat, routineModel: ModelChoice?, manager: SideChatManager,
    selected: String?, focus: Int, onSelect: (String?, Boolean) -> Unit,
    back: () -> Unit, onClose: () -> Unit, onReveal: (String) -> Unit, onScreen: (() -> Unit)?,
) {
    val threads by manager.threads.collectAsState()
    val active = threads?.find { it.sideId == selected }
    // Raised a step from the chat it's beside.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerLow) { Column(Modifier.navigationBarsPadding().imePadding()) {
        DetailBar(if (active == null) "Side chats" else "Side chat", 16.dp, active?.title,
            back = back,
        ) {
            if (active != null) {
                TextButton({ onSelect(manager.freshFrom(active.sideId), true) }) { Text("New") }
                SideMenu(active, manager, { onSelect(null, false) }, (routineModel?.takeUnless { chat.model.onPhone } ?: chat.model).label, onScreen)
            } else {
                LayerIconButton(LayerIcons.Add, "New side chat", {
                    onSelect(manager.create(), true)
                })
                if (onScreen != null) ActionMenu(listOf("Live screen" to onScreen))
            }
        }
        Box(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            when {
                threads == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                active == null && selected != null -> Text("No longer available")
                active == null -> SideList(threads.orEmpty(), manager, onSelect)
                else -> SideDialogue(host, drafts, chat, manager, active, focus, onClose, onReveal)
            }
        }
    } }
}

@Composable
private fun SideList(threads: List<SideThread>, manager: SideChatManager, select: (String?, Boolean) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val (active, archived) = threads.partition { it.archivedAt == null }
    LazyColumn(Modifier.fillMaxSize()) {
        items(active, key = { it.sideId }) { SideRow(it, manager) { select(it.sideId, false) } }
        if (archived.isNotEmpty()) {
            item { DisclosureRow("Archived (${archived.size})", expanded, { expanded = !expanded }) }
            if (expanded) items(archived, key = { it.sideId }) { SideRow(it, manager) { select(it.sideId, false) } }
        }
    }
}

@Composable
private fun SideRow(thread: SideThread, manager: SideChatManager, open: () -> Unit) {
    val said = thread.busy ?: thread.draft.ifBlank { thread.messages.lastOrNull()?.text.orEmpty() }
    HelmRow(thread.title.ifBlank { "New side chat" },
        listOf(formatAgo(thread.updatedAt), outcomeLine(said).take(200)).filter(String::isNotBlank).joinToString(" · "),
        if (thread.busy != null) Presence.Running else if (thread.unread) Presence.Unread else Presence.Idle,
        null, selected = false, open, null, gutter = 0.dp, extra = { SideMenu(thread, manager) })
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
            HorizontalDivider()
            DropdownMenuItem({ Text("Delete", color = MaterialTheme.colorScheme.error) }, { open = false; deleting = true })
        }
    }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false }, title = { Text("Delete side chat?") },
        text = { Text("This permanently deletes its messages and drafts from this device.") },
        confirmButton = { TextButton({ deleting = false; manager.delete(id); list?.invoke() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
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
    // What it's about stays in sight, however long the talk gets.
    val about = thread.draftAnchor ?: thread.messages.lastOrNull { it.owner && it.anchor != null }?.anchor
    Column(Modifier.fillMaxSize()) {
        if (about != null && about.selectedText.isNotBlank()) AboutStrip(about.selectedText, about.entryId.takeIf { it in path }?.let { { reveal(it) } })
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
                            Surface(Modifier.align(Alignment.End).padding(start = 30.dp), shape = BubbleShape,
                                color = MaterialTheme.colorScheme.surfaceContainer) {
                                SideQuestion(message.text, host.copy, if (source == null) null else ({ reveal(source) }))
                            }
                        } else {
                            SelectionContainer { Markdown(message.text, host.copy) }
                            if (message.status != null && message.status != STREAMING)
                                Text(message.status, color = MaterialTheme.colorScheme.error)
                            if (message.status != STREAMING) Row {
                                LayerIconButton(LayerIcons.Copy, "Copy", { host.copy(message.text) }, enabled = message.text.isNotEmpty(), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (!archived) LayerIconButton(LayerIcons.Refresh, "Retry", { manager.send(id, retry = message.id) }, enabled = thread.busy == null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            val away by remember { derivedStateOf { state.canScrollBackward } }
            if (away) Surface({ scope.launch { state.animateScrollToItem(0) } }, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).size(TouchMin),
                shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                Box(contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_helm_down), "Latest", Modifier.size(24.dp)) }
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
        if (focus != 0 && focus != focused) {
            requester.requestFocus()
            focused = focus
            thread.draftAnchor?.let { typed = value.copy(selection = TextRange(it.quote.length.coerceAtMost(value.text.length))) }
        }
    }
    CompactComposer(value, {
        typed = it
        if (it.text != thread.draft) manager.edit(id, it.text)
    }, "Ask on the side…", Modifier.padding(vertical = 8.dp), field = Modifier.focusRequester(requester),
        onStop = if (thread.busy != null) ({ manager.stop(id); Unit }) else null, onSend = send)
}

/** The words in the main chat this is about. */
@Composable
private fun AboutStrip(quote: String, reveal: (() -> Unit)?) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(TileShape).background(scheme.surfaceContainer)
        .then(if (reveal == null) Modifier else Modifier.clickable(onClickLabel = "Show in main", onClick = reveal))
        .heightIn(min = TouchMin).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("About: “${quote.replace(Regex("\\s+"), " ").trim()}”", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (reveal != null) Chevron()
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
            FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                runCatching {
                    check(agent.open.value[chat.id] != null) { "Chat deleted" }
                    if (link == null) agent.send(chat.id, text, how = How.AFTER)
                    else agent.sendDirectInstruction(link.rootId, chat.id, link.name, text)
                }.onSuccess { done() }.onFailure {
                    Toast.makeText(context, it.message ?: "Couldn't send", Toast.LENGTH_LONG).show()
                }
            }, Modifier.heightIn(min = TouchMin), enabled = text.isNotBlank()) { Text("Send to main") }
            TextButton({
                if (link == null) agent.drafts.add(chat.id, text)
                else {
                    val draft = drafts.editor("direct/${chat.id}")
                    val combined = listOf(draft.value.text, text).filter { it.isNotBlank() }.joinToString("\n\n")
                    draft.edit(TextFieldValue(combined, TextRange(combined.length)))
                }
                done()
            }, Modifier.heightIn(min = TouchMin), enabled = text.isNotBlank()) { Text("Edit in draft") }
            }
        }
    }
}
