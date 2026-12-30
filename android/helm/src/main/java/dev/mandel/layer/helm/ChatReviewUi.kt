package dev.mandel.layer.helm

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.helm.call.ongoing
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private enum class ChatDialog { Rename, Clear, Delete, Purge }

/** What's open of a chat's options: the menu, or a question that one of them asks first. */
internal class ChatOptionsState {
    var menu by mutableStateOf(false)
    private val shown = mutableStateOf<ChatDialog?>(null)
    private var dialog by shown

    internal class Option(val label: String, val destructive: Boolean = false, val run: () -> Unit)

    /** What can be done to any chat, in a menu or by TalkBack's actions. */
    fun options(context: android.content.Context, scope: kotlinx.coroutines.CoroutineScope, head: Head): List<Option> {
        val agent = context.agent
        val pinned = head.pinnedAt != null
        val archived = head.archivedAt != null
        return listOf(
            Option("Rename") { dialog = ChatDialog.Rename },
            Option(if (pinned) "Unpin" else "Pin") { scope.launch(Dispatchers.IO) { agent.setPinned(head.id, !pinned) } },
            Option("Stop agents & servers") {
                scope.launch(Dispatchers.IO) { agent.shutDownThread(head.id) }
                android.widget.Toast.makeText(context, "Stopped agents and servers", android.widget.Toast.LENGTH_SHORT).show()
            },
            Option(if (archived) "Unarchive" else "Archive") {
                scope.launch(Dispatchers.IO) { agent.setArchived(head.id, !archived) }
            },
            Option("Delete chat", destructive = true) { dialog = ChatDialog.Delete },
            Option("Purge chat", destructive = true) { dialog = ChatDialog.Purge },
        )
    }

    fun rename() { dialog = ChatDialog.Rename }

    fun clear() { dialog = ChatDialog.Clear }

    @Composable
    fun Dialogs(agent: Agent, head: Head, onBack: () -> Unit, onClear: (() -> Unit)?) =
        ChatDialogs(shown, agent, head, onBack, onClear)
}

/** The menu of [state], at the element it's put beside, and the dialogs that follow from it. */
@Composable
internal fun ChatOptions(
    state: ChatOptionsState, agent: Agent, head: Head, onBack: () -> Unit = {}, onClear: (() -> Unit)? = null,
    before: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    DropdownMenu(state.menu, { state.menu = false }) {
        val error = MaterialTheme.colorScheme.error
        before?.invoke(this)
        val (destructive, plain) = state.options(context, scope, head).partition { it.destructive }
        plain.forEach { DropdownMenuItem({ Text(it.label) }, { state.menu = false; it.run() }) }
        HorizontalDivider()
        if (onClear != null) DropdownMenuItem({ Text("Clear working data", color = error) },
            { state.menu = false; state.clear() })
        destructive.forEach { DropdownMenuItem({ Text(it.label, color = error) }, { state.menu = false; it.run() }) }
    }
    state.Dialogs(agent, head, onBack, onClear)
}

/** An open chat's More button. Home's rows open [ChatOptions] when held. */
@Composable
internal fun ChatMenu(
    agent: Agent, head: Head, onBack: () -> Unit = {}, onWorkspace: (() -> Unit)? = null,
    onBoard: (() -> Unit)? = null, onDetails: (() -> Unit)? = null, onClear: (() -> Unit)? = null,
    iconSize: Dp = 24.dp, tint: Color = MaterialTheme.colorScheme.onSurface,
    buttonWidth: Dp = TouchMin,
) {
    val state = remember(head.id) { ChatOptionsState() }
    val close = { state.menu = false }
    Box(contentAlignment = Alignment.Center) {
        IconButton(onClick = { state.menu = true }, modifier = Modifier.size(buttonWidth, TouchMin)) {
            Icon(
                painterResource(LayerIcons.More),
                contentDescription = "More options for ${head.title}",
                tint = tint,
                modifier = Modifier.size(iconSize),
            )
        }
        ChatOptions(state, agent, head, onBack, onClear) {
            if (onWorkspace != null) {
                SideMenuItem(head.id, close)
                DropdownMenuItem({ Text("Files") }, { close(); onWorkspace() })
                if (onBoard != null) DropdownMenuItem({ Text("Agents & board") }, { close(); onBoard() })
                DropdownMenuItem({ Text("Chat details & export") }, { close(); onDetails?.invoke() })
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun ChatDialogs(shown: MutableState<ChatDialog?>, agent: Agent, head: Head, onBack: () -> Unit, onClear: (() -> Unit)?) {
    var dialog by shown
    val scope = rememberCoroutineScope()
    val dismiss = { dialog = null }
    when (dialog) {
        ChatDialog.Rename -> {
            var title by remember { mutableStateOf(head.title) }
            val valid = title.trim().length in 1..120
            AlertDialog(onDismissRequest = dismiss, title = { Text("Rename chat") }, text = {
                OutlinedTextField(title, { title = it }, singleLine = true, isError = !valid,
                    label = { Text("Title") }, supportingText = { Text("${title.trim().length} / 120") })
            }, confirmButton = {
                TextButton({ dismiss(); scope.launch(Dispatchers.IO) { agent.rename(head.id, title) } }, enabled = valid) { Text("Save") }
            }, dismissButton = { TextButton(dismiss) { Text("Cancel") } })
        }
        ChatDialog.Clear -> ClearConfirmation(dismiss) { onClear?.invoke() }
        ChatDialog.Delete -> ConfirmRemoval("Delete chat?", "Delete “${head.title}” and its files?", "Delete", dismiss) {
            onBack()
            agent.delete(head.id)
        }
        ChatDialog.Purge -> ConfirmRemoval("Purge chat?",
            "Permanently erase this chat, its files, working data, and local database traces on this phone, and scrub its synced copy in Layer. This cannot be undone and cannot remove data already sent to cloud models.",
            "Purge", dismiss) {
            onBack()
            agent.purge(head.id)
        }
        null -> Unit
    }
}

@Composable
private fun ConfirmRemoval(title: String, message: String, action: String, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton({ dismiss(); confirm() }) { Text(action, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } })
}

@Composable
private fun ClearConfirmation(dismiss: () -> Unit, confirm: () -> Unit) =
    ConfirmRemoval("Clear working data?", "Erase saved working values on every branch of this chat. Messages and files stay.",
        "Clear", dismiss, confirm)

internal fun Chat.branchFiles() = path.flatMap { it.files }.filter { it.purpose != FilePurpose.CHART_DATA }.distinctBy { it.id }

@Composable
internal fun ChatActions(
    chat: Chat, show: (ChatDetail) -> Unit,
    onLeaveChat: () -> Unit, onBoard: (() -> Unit)?,
) {
    val agent = LocalContext.current.agent
    val fileCount = remember(chat.path) { chat.branchFiles().size }
    val clear = { agent.clearWorkingData(chat.id) }
    val scheme = MaterialTheme.colorScheme
    // One symmetric pill for both actions, drawn 40 dp high inside full 48 dp touch targets
    // and aligned with LayerTopBar's content rail (endPad = gutter - 12.dp).
    Row(
        Modifier.padding(end = 12.dp).height(TouchMin).clip(PillShape).drawBehind {
            val inset = 4.dp.toPx()
            val pillH = size.height - 2 * inset
            drawRoundRect(scheme.surfaceContainer, Offset(0f, inset), Size(size.width, pillH), CornerRadius(pillH / 2))
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.height(TouchMin).widthIn(min = TouchMin)
                .clickable(role = Role.Button, onClickLabel = "Files") { show(ChatDetail.Files()) }
                .padding(start = 14.dp, end = 12.dp),
            Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_helm_file), "Files", Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
            if (fileCount > 0) Text(fileCount.toString(), style = MaterialTheme.typography.labelMedium.tabular, color = scheme.onSurfaceVariant)
        }
        Box(Modifier.size(1.dp, 18.dp).background(scheme.outlineVariant))
        ChatMenu(
            agent, chat.head, onLeaveChat,
            onWorkspace = { show(ChatDetail.Files()) },
            onBoard = onBoard,
            onDetails = { show(ChatDetail.Info) },
            onClear = clear,
            iconSize = 20.dp,
            tint = scheme.onSurfaceVariant,
            buttonWidth = TouchMin,
        )
    }
}

private fun dateTime(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

@Composable
private fun ReviewRow(title: String, detail: String, open: (() -> Unit)? = null) {
    val action = if (open == null) Modifier else Modifier.clickable(onClick = open)
    Row(Modifier.fillMaxWidth().then(action).heightIn(min = 48.dp).padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun prettyValue(json: String): String = runCatching {
    when (json.trimStart().firstOrNull()) {
        '{' -> JSONObject(json).toString(2)
        '[' -> JSONArray(json).toString(2)
        else -> json
    }
}.getOrDefault(json).take(2048)

internal fun android.content.Context.openLivePreview(id: String) {
    val preview = agent.linuxPreviews.active.value.find { it.id == id } ?: return
    try {
        startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse(preview.url)).addCategory(android.content.Intent.CATEGORY_BROWSABLE))
    } catch (_: android.content.ActivityNotFoundException) {
        android.widget.Toast.makeText(this, "No browser available", android.widget.Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun ChatFiles(
    agent: Agent,
    chat: Chat,
    group: GroupSummary,
    idle: Boolean,
    plans: List<Plan>,
    gutter: Dp,
    filesDetail: ChatDetail.Files,
    show: (ChatDetail) -> Unit,
    modifier: Modifier,
    onView: (Viewing) -> Unit,
    onOpenArtifact: (ArtifactTarget) -> Unit,
    onOpenJob: (String) -> Unit,
    copy: (String) -> Unit,
    dismiss: () -> Unit,
) {
    val folder = filesDetail.folder
    val listState = rememberLazyListState()
    if (folder != null) {
        LinuxBrowser(agent.linux, chat.id, folder, gutter, modifier, copy, dismiss,
            openFolder = { show(ChatDetail.Files(it)) }, onOpenArtifact = onOpenArtifact)
        return
    }
    var revision by remember(chat.id) { mutableIntStateOf(0) }
    val active by agent.linuxPreviews.active.collectAsState()
    val previews = active.filter { it.chatId == chat.id }
    val tasks by agent.linuxTasks.all.collectAsState()
    val resources = previews.map { it.id } + tasks.filter { it.chatId == chat.id }.map { it.id }
    val linked = remember(plans, chat.id) { plans.filter { it.source == chat.id } }
    val files = remember(chat.path) { chat.branchFiles() }
    val pictures = chat.path.flatMap { it.tool?.pictures.orEmpty() }.distinct()
    val captureRevision by agent.captureRevision.collectAsState()
    val captures by produceState(emptyList<File>(), chat.id, captureRevision) {
        value = withContext(Dispatchers.IO) { agent.chatCaptures(chat.id) }
    }
    val tool = chat.path.lastOrNull { it.tool != null }
    val scratchRev by agent.scratchRevision.collectAsState()
    val scratch by produceState(emptyList<Pair<String, String>>(), chat.id, tool?.id, tool?.tool?.state, revision, scratchRev) {
        value = withContext(Dispatchers.IO) { runCatching { agent.chatScratch(chat) }.getOrDefault(emptyList()) }
    }
    val queued by agent.queuedAgents.collectAsState()
    val runs by agent.runs.collectAsState()
    val browserTabs by agent.browser.tabs.collectAsState()
    val tabs = browserTabs.filter { it.chatId == chat.id || agent.rootFor(it.chatId) == chat.id }
    val checklist by remember(agent, chat.id, chat.leaf) { agent.observeChecklist(chat) }.collectAsState(null)
    val allCalls by agent.calls.allCalls.collectAsState()
    val calls = remember(allCalls, chat.id) { allCalls.filter { it.chatId == chat.id }.kept() }
    val is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val scope = rememberCoroutineScope()
    var planning by remember(chat.id) { mutableStateOf(false) }
    var advanced by rememberSaveable(chat.id) { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<String?>(null) }

    Surface(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            DetailBar("Files", gutter, chat.head.title, dismiss, scrolled = { listState.canScrollBackward },
                destructive = if (scratch.isEmpty()) emptyList() else listOf("Clear working data" to { clearing = true }))
            LazyColumn(
                Modifier.fillMaxSize(), state = listState,
                contentPadding = PaddingValues(horizontal = gutter, vertical = 12.dp),
            ) {
                if (group.members.isNotEmpty()) item {
                    ReviewRow("Agents & board", group.receipt(queued)) { show(ChatDetail.Board) }
                }
                if (tabs.isNotEmpty()) item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val detail = tabs.singleOrNull()?.hostOrTitle?.removePrefix("www.")?.ifBlank { "New tab" } ?: "${tabs.size} tabs"
                        Box(Modifier.weight(1f)) {
                            ReviewRow("Browser", detail) { show(ChatDetail.Browser(chat.id, tabs.singleOrNull()?.id, filesDetail)) }
                        }
                        if (tabs.closable(runs)) TextButton({ scope.launch { agent.browser.closeTabs(tabs.map { it.id }) } },
                            Modifier.heightIn(min = TouchMin)) { Text("Close all") }
                    }
                }
                checklist?.let { plan ->
                    item {
                        ReviewRow("Plan", listOfNotNull("${plan.completed} of ${plan.steps.size}", plan.current?.text).joinToString(" · ")) {
                            planning = true
                        }
                    }
                }
                if (resources.isNotEmpty()) item {
                    ReviewRow("Tasks", resources.size.toString()) {
                        show(ChatDetail.Tasks(chat.id, resources.singleOrNull(), filesDetail))
                    }
                }
                if (calls.isNotEmpty()) item { SectionHeader("Calls", calls.size.toString()) }
                items(calls, key = { it.id }) { call ->
                    val time = formatHumanTime(call.startedAt, is24Hour = is24Hour)
                    ReviewRow(call.displayLabel, listOfNotNull(if (call.ongoing) "Ongoing" else call.duration, time).joinToString(" · ")) {
                        show(ChatDetail.Call(chat.id, call.id, filesDetail))
                    }
                }
                for ((purpose, label) in listOf(FilePurpose.DELIVERABLE to "Results", FilePurpose.ATTACHMENT to "Your attachments")) {
                    val group = files.filter { it.purpose == purpose }
                    if (group.isEmpty()) continue
                    item { SectionHeader(label, group.size.toString()) }
                    items(group, key = { it.id }) { file ->
                        ReviewRow(file.displayTitle, "${fileBadge(file)} · ${Attached.sizeText(file.size)}") {
                            openChatFile(chat.id, file, onView, onOpenArtifact)
                        }
                    }
                }
                if (pictures.isNotEmpty() || captures.isNotEmpty()) item { SectionHeader("What Helm saw") }
                itemsIndexed(pictures) { i, id ->
                    ReviewRow("Picture ${i + 1}", "Screenshot") {
                        onView(Viewing(pictures.mapIndexed { n, picture ->
                            Shot("Picture ${n + 1}", agent.chats.sharpest(picture)) { Rect.Zero }
                        }, i))
                    }
                }
                itemsIndexed(captures) { i, file ->
                    ReviewRow("Capture ${i + 1}", "Temporary · current run") {
                        onView(Viewing(listOf(Shot("Capture ${i + 1}", file) { Rect.Zero }), 0))
                    }
                }
                if (scratch.isNotEmpty()) item { SectionHeader("Working data", scratch.size.toString()) }
                items(scratch) { (key, json) ->
                    Row(Modifier.padding(vertical = 6.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(key, style = MaterialTheme.typography.titleSmall)
                            Text(remember(json) { prettyValue(json) }, style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace, maxLines = 6, overflow = TextOverflow.Ellipsis)
                        }
                        LayerIconButton(LayerIcons.Trash, "Delete $key", onClick = { removing = key }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (linked.isNotEmpty()) item { SectionHeader("Linked routines", linked.size.toString()) }
                items(linked) { plan ->
                    ReviewRow(plan.spec.name, formatCadence(plan.spec)) { onOpenJob(plan.id) }
                }
                if (group.members.isEmpty() && tabs.isEmpty() && checklist == null && calls.isEmpty() &&
                    resources.isEmpty() && files.isEmpty() && pictures.isEmpty() && captures.isEmpty() && scratch.isEmpty() && linked.isEmpty()) item {
                    Text("Nothing here yet. What you attach and what Helm makes will be.", Modifier.padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                item {
                    DisclosureRow("Advanced", advanced, { advanced = !advanced }, Modifier.padding(top = 12.dp))
                    if (advanced) Row(verticalAlignment = Alignment.CenterVertically) {
                        val path = "/work/${chat.id}"
                        Box(Modifier.weight(1f)) { ReviewRow("Linux folder", path) { show(ChatDetail.Files("")) } }
                        LayerIconButton(LayerIcons.Copy, "Copy path", { copy(path) }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    if (planning) checklist?.let { plan ->
        ChecklistSheet(plan, idle, { agent.clearPlan(chat.id) }) { planning = false }
    } ?: LaunchedEffect(Unit) { planning = false }
    if (clearing) ClearConfirmation({ clearing = false }) { agent.clearWorkingData(chat.id); revision += 1 }
    removing?.let { key ->
        ConfirmRemoval("Delete working value?", "Remove “$key” from every branch of this chat?", "Delete",
            { removing = null }) { agent.deleteScratchKey(chat.id, key); revision += 1 }
    }
}

@Composable
private fun LinuxBrowser(
    linux: Linux, chatId: String, folder: String, gutter: Dp, modifier: Modifier, copy: (String) -> Unit, up: () -> Unit,
    openFolder: (String) -> Unit, onOpenArtifact: (ArtifactTarget) -> Unit,
) {
    var hidden by rememberSaveable(chatId) { mutableStateOf(false) }
    val state by linux.state.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    Surface(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            DetailBar(folder.substringAfterLast('/').ifEmpty { "Linux folder" }, gutter,
                folder.substringBeforeLast('/', "").ifEmpty { null }, up,
                actions = listOf("Refresh" to { refresh++ },
                    "Copy path" to { copy("/work/$chatId" + if (folder.isEmpty()) "" else "/$folder") }))
            key(folder) {
                val listing by produceState<LinuxDirListing?>(null, state, hidden, refresh) {
                    value = linux.listDirectory(chatId, folder, hidden)
                }
                val result = listing
                if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LazyColumn(contentPadding = PaddingValues(gutter, 12.dp)) {
                    if (folder.isNotEmpty()) item {
                        ReviewRow("Up one folder", folder.substringBeforeLast('/', "Linux folder")) { up() }
                    }
                    result.unavailableReason?.let { item { Text(it) } }
                    if (result.hiddenCount > 0 || hidden) item {
                        Row(Modifier.fillMaxWidth().toggleable(hidden, role = Role.Switch) { hidden = it }.heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Show hidden & generated (${result.hiddenCount})", Modifier.weight(1f))
                            Switch(hidden, onCheckedChange = null)
                        }
                    }
                    if (result.entries.isEmpty() && result.unavailableReason == null) item { Text("No visible files or folders") }
                    for (directory in listOf(true, false)) {
                        val entries = result.entries.filter { it.directory == directory }
                        if (entries.isEmpty()) continue
                        item { SectionHeader(if (directory) "Folders" else "Files", entries.size.toString()) }
                        items(entries, key = { it.path }) { entry ->
                            ReviewRow(entry.name, if (directory) "Folder" else "${Attached.sizeText(entry.size)} · ${dateTime(entry.mtimeMs)}") {
                                if (directory) openFolder(entry.path)
                                else onOpenArtifact(ArtifactTarget.File(chatId, ArtifactFileSource.Linux(entry.path)))
                            }
                        }
                    }
                    if (result.truncated) item { Text("This folder is large. Only part of it is shown.") }
                }
            }
        }
    }
}

@Composable
internal fun ChatDetails(
    host: Host, agent: Agent, chat: Chat, gutter: Dp, modifier: Modifier,
    dismiss: () -> Unit,
) {
    val usage by remember(chat.id) { agent.boardUsageFlow(chat.id) }.collectAsState(chat.boardUsage)
    val path = chat.path
    val models = path.map { it.model }.filter { it.isNotBlank() }.distinct()
    val scope = rememberCoroutineScope()
    fun copy(answersOnly: Boolean) {
        scope.launch {
            val text = withContext(Dispatchers.Default) { chatTranscript(path, answersOnly) }
            if (text.isNotBlank()) host.copy(text)
            dismiss()
        }
    }
    Surface(modifier.fillMaxSize()) {
        Column(Modifier.navigationBarsPadding()) {
            DetailBar("Chat details & export", gutter, chat.head.title, dismiss, actions = listOf(
                "Copy answers only" to { copy(true) },
                "Copy full transcript (with steps)" to { copy(false) },
            ))
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 12.dp)) {
                ReviewRow("Total usage including subagents", usage.label)
                ReviewRow("Models on this branch", models.joinToString(", ").ifBlank { "None recorded" })
                val turns = path.count { it.kind == Entry.Kind.OWNER }
                val calls = path.count { it.kind == Entry.Kind.TOOL && it.tool?.name != Compactor.NAME }
                val compactions = path.count { it.kind == Entry.Kind.COMPACTION }
                ReviewRow("Branch activity", "$turns turns · $calls tool calls · $compactions compactions")
                ReviewRow("Created", dateTime(chat.head.createdAt))
                ReviewRow("Updated", dateTime(chat.updatedAt))
            }
        }
    }
}

@Composable
private fun SideMenuItem(chatId: String, dismiss: () -> Unit) {
    val open = LocalSideChat.current ?: return
    val threads by LocalContext.current.agent.sideChats(chatId).threads.collectAsState()
    val active = threads.orEmpty().filter { it.archivedAt == null }
    val count = if (active.isEmpty()) "" else " (${active.size})"
    DropdownMenuItem({ Text("Side chats$count") }, { dismiss(); open(null) },
        trailingIcon = if (active.any { it.unread }) ({ PresenceMark(Presence.Unread) }) else null)
}

@Composable
internal fun WorkerSideMenu(chatId: String) {
    var menu by remember(chatId) { mutableStateOf(false) }
    Box {
        LayerIconButton(LayerIcons.More, "More options", { menu = true })
        DropdownMenu(menu, { menu = false }) { SideMenuItem(chatId) { menu = false } }
    }
}

@Composable
internal fun TasksPane(agent: Agent, detail: ChatDetail.Tasks, gutter: Dp, back: () -> Unit) {
    val active by agent.linuxPreviews.active.collectAsState()
    val previews = active.filter { it.chatId == detail.sourceChatId }
        .sortedByDescending { it.id == detail.focusedId }
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        val all by agent.linuxTasks.all.collectAsState()
        val (running, finished) = all.filter { it.chatId == detail.sourceChatId }
            .sortedByDescending { it.id == detail.focusedId }.partition { it.active }
        val list = rememberLazyListState()
        DetailBar("Tasks", gutter, "${running.size + previews.size} active", back, scrolled = { list.canScrollBackward })
        LazyColumn(state = list, contentPadding = PaddingValues(gutter), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (detail.focusedId != null && previews.none { it.id == detail.focusedId } && all.none { it.id == detail.focusedId }) {
                item { Text("No longer available") }
            } else if (running.isEmpty() && previews.isEmpty() && finished.isEmpty()) item { Text("No active tasks or previews") }
            items(running, key = { it.id }) { TaskRow(agent, it, list) }
            items(previews, key = { it.id }) { preview ->
                Text(preview.title.ifBlank { "Live preview" }, style = MaterialTheme.typography.titleSmall)
                val time = android.text.format.DateFormat.getTimeFormat(context).format(Date(preview.expiresAt))
                Text(":${preview.guestPort} · Expires $time", style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton({ context.openLivePreview(preview.id) }) { Text("Open in browser") }
                    TextButton({ agent.linuxPreviews.close(preview.id) }) {
                        Text("Close preview", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (finished.isNotEmpty()) item { SectionHeader("Recently finished") }
            items(finished, key = { it.id }) { TaskRow(agent, it, list) }
        }
    }
}

@Composable
private fun TaskRow(agent: Agent, task: LinuxTask, list: androidx.compose.foundation.lazy.LazyListState) {
    var expanded by rememberSaveable(task.id) { mutableStateOf(false) }
    val now by produceState(System.currentTimeMillis(), task.active) {
        while (task.active) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(1000)
        }
    }
    fun duration(ms: Long) = android.text.format.DateUtils.formatElapsedTime(ms.coerceAtLeast(0) / 1000)
    val elapsed = duration(task.elapsedMs ?: (now - task.started))
    Column {
        Text(task.title, style = MaterialTheme.typography.titleSmall)
        Text("${task.state} · $elapsed / ${duration(task.deadline - task.started)}" +
            (task.exitCode?.let { " · exit $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton({ expanded = !expanded }) { Text(if (expanded) "Hide log" else "Show log") }
            if (task.active) TextButton({ agent.stopTask(task.chatId, task.id) }) {
                Text("Stop", color = MaterialTheme.colorScheme.error)
            }
        }
        val visible by remember(list, task.id) {
            derivedStateOf { list.layoutInfo.visibleItemsInfo.any { it.key == task.id } }
        }
        if (expanded && visible) {
            val owner = LocalLifecycleOwner.current
            val tail by produceState("Loading…", owner, task) {
                owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    do {
                        value = runCatching { agent.linux.taskTail(task) }.getOrNull()?.ifBlank { "No output yet" }
                            ?: "Log unavailable"
                        if (task.active) kotlinx.coroutines.delay(2000)
                    } while (task.active)
                }
            }
            Text(task.log, style = MaterialTheme.typography.labelSmall)
            Text(tail.lines().takeLast(30).joinToString("\n"), fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
