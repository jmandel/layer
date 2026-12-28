@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.mandel.layer.helm

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private enum class ChatDialog { Rename, Clear, Delete, Purge }

@Composable
internal fun ChatMenu(
    agent: Agent, head: Head, onBack: () -> Unit = {}, onWorkspace: (() -> Unit)? = null,
    onBoard: (() -> Unit)? = null, onDetails: (() -> Unit)? = null, onClear: (() -> Unit)? = null,
) {
    var menu by remember(head.id) { mutableStateOf(false) }
    var dialog by remember(head.id) { mutableStateOf<ChatDialog?>(null) }
    val scope = rememberCoroutineScope()
    val pinned = head.pinnedAt != null
    val archived = head.archivedAt != null
    Box {
        LayerIconButton(LayerIcons.More, "More options for ${head.title}", onClick = { menu = true })
        DropdownMenu(menu, { menu = false }) {
            if (onWorkspace != null) {
                SideMenuItem(head.id) { menu = false }
                DropdownMenuItem({ Text("Files & workspace") }, { menu = false; onWorkspace() })
                if (onBoard != null) DropdownMenuItem({ Text("Subagents & board") }, { menu = false; onBoard() })
                DropdownMenuItem({ Text("Chat details & export") }, { menu = false; onDetails?.invoke() })
                HorizontalDivider()
            }
            DropdownMenuItem({ Text("Rename") }, { menu = false; dialog = ChatDialog.Rename })
            DropdownMenuItem({ Text(if (pinned) "Unpin" else "Pin") }, {
                menu = false
                scope.launch(Dispatchers.IO) { agent.setPinned(head.id, !pinned) }
            })
            DropdownMenuItem({ Text(if (archived) "Unarchive" else "Archive") }, {
                menu = false
                scope.launch(Dispatchers.IO) { agent.setArchived(head.id, !archived) }
            })
            HorizontalDivider()
            val error = MaterialTheme.colorScheme.error
            if (onClear != null) DropdownMenuItem({ Text("Clear working data", color = error) },
                { menu = false; dialog = ChatDialog.Clear })
            DropdownMenuItem({ Text("Delete chat", color = error) }, { menu = false; dialog = ChatDialog.Delete })
            DropdownMenuItem({ Text("Purge chat", color = error) }, { menu = false; dialog = ChatDialog.Purge })
        }
    }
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

private enum class Review { Workspace, Details }

@Composable
internal fun ChatReviewActions(
    host: Host, chat: Chat, plans: List<Plan>, onView: (Viewing) -> Unit, onOpenJob: (String) -> Unit,
    onLeaveChat: () -> Unit, onBoard: (() -> Unit)?, suspendReview: Boolean = false, companionKey: Any? = null,
) {
    val agent = LocalContext.current.agent
    var review by rememberSaveable(chat.id) { mutableStateOf<Review?>(null) }
    var revision by remember(chat.id) { mutableIntStateOf(0) }
    var lastCompanion by remember(chat.id) { mutableStateOf(companionKey) }
    LaunchedEffect(companionKey) {
        if (companionKey != lastCompanion) {
            if (companionKey != null && review == Review.Workspace && !suspendReview) {
                // Keep review if the companion change was caused by suspending into an artifact.
            } else if (companionKey != null && companionKey !is CompanionPane.Artifact) {
                review = null
            }
            lastCompanion = companionKey
        }
    }
    val linked = remember(plans, chat.id) { plans.filter { it.source == chat.id } }
    val files = chat.path.flatMap { it.files }.filter { it.purpose != FilePurpose.CHART_DATA }.distinctBy { it.id }
    val pictures = chat.path.flatMap { it.tool?.pictures.orEmpty() }.distinct()
    val captureRevision by agent.captureRevision.collectAsState()
    val captures by produceState(emptyList<File>(), chat.id, captureRevision) {
        value = withContext(Dispatchers.IO) { agent.chatCaptures(chat.id) }
    }
    val linuxState by agent.linux.state.collectAsState()
    val tool = chat.path.lastOrNull { it.tool != null }
    val inspecting = review == Review.Workspace
    val scratch by produceState(emptyList<Pair<String, String>>(), chat.id, tool?.id, tool?.tool?.state, revision, inspecting) {
        value = withContext(Dispatchers.IO) { runCatching { agent.chatScratch(chat) }.getOrDefault(emptyList()) }
    }
    val linux by produceState(emptyList<ChatLinuxFile>(), chat.id, linuxState, tool?.id, tool?.tool?.state, inspecting) {
        value = runCatching { agent.chatLinuxFiles(chat.id) }.getOrDefault(emptyList())
    }
    val clear = { agent.clearWorkingData(chat.id); revision += 1 }
    val workspace = { review = Review.Workspace }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (files.isNotEmpty() || pictures.isNotEmpty() || captures.isNotEmpty() || linked.isNotEmpty() ||
            scratch.isNotEmpty() || linux.isNotEmpty()) {
            LayerIconButton(LayerIcons.Archive, "Files & workspace", onClick = workspace)
        }
        ChatMenu(agent, chat.head, onLeaveChat, workspace, onBoard, { review = Review.Details }, clear)
    }
    val dismiss = { review = null }
    if (!suspendReview) when (review) {
        Review.Workspace -> ChatWorkspaceSheet(host, agent, chat.id, files, pictures, captures, linux, scratch, linked,
            onView, onOpenJob, clear,
            { agent.deleteScratchKey(chat.id, it); revision++ }, dismiss)
        Review.Details -> ChatDetailsSheet(host, agent, chat, dismiss)
        null -> Unit
    }
}

private fun dateTime(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))
private fun bytes(n: Long) = String.format(Locale.getDefault(), "%,d bytes", n)

@Composable
private fun ReviewRow(title: String, detail: String, open: (() -> Unit)? = null) {
    val action = if (open == null) Modifier else Modifier.clickable(onClick = open)
    Column(Modifier.fillMaxWidth().then(action).padding(vertical = 9.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun prettyValue(json: String): String = runCatching {
    when (json.trimStart().firstOrNull()) {
        '{' -> JSONObject(json).toString(2)
        '[' -> JSONArray(json).toString(2)
        else -> json
    }
}.getOrDefault(json).take(2048)

internal class Preview(val title: String, val path: String, val read: suspend () -> String)

@Composable
private fun ChatWorkspaceSheet(
    host: Host, agent: Agent, chatId: String, files: List<Attached>, pictures: List<String>, captures: List<File>,
    linux: List<ChatLinuxFile>, scratch: List<Pair<String, String>>, plans: List<Plan>,
    onView: (Viewing) -> Unit, onOpenJob: (String) -> Unit, clear: () -> Unit, delete: (String) -> Unit, dismiss: () -> Unit,
) {
    var preview by remember { mutableStateOf<Preview?>(null) }
    val openArtifact = LocalOpenArtifact.current
    var clearing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)) {
            item { Text("Files & workspace", style = MaterialTheme.typography.titleLarge) }
            item { SectionHeader("Files & captures") }
            if (files.isEmpty() && pictures.isEmpty() && captures.isEmpty() && linux.isEmpty()) item {
                Text("No files on this branch", style = MaterialTheme.typography.bodyMedium)
            }
            items(files, key = { it.id }) { file ->
                val context = LocalContext.current
                val kind = if (file.purpose == FilePurpose.DELIVERABLE) "Result" else "Attachment"
                ReviewRow(file.displayTitle, "$kind · ${fileBadge(file)} · ${bytes(file.size)}") {
                    openChatFile(context, agent, chatId, file, onView, onOpenHtml = { id, html ->
                        openArtifact(ArtifactTarget.Html(id, html.id))
                    }, onTextPreview = { preview = agent.preview(it) })
                }
            }
            itemsIndexed(pictures) { i, id ->
                ReviewRow("Picture ${i + 1}", "Tool screenshot · $id") {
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
            if (linux.isNotEmpty()) item { SectionHeader("Linux", "/work/$chatId") }
            items(linux) { file ->
                ReviewRow(file.path, "${bytes(file.size)} · ${dateTime(file.mtimeMs)}") {
                    preview = Preview(file.path, "/work/$chatId/${file.path}") { agent.readChatLinuxFile(chatId, file.path) }
                }
            }
            item {
                HorizontalDivider(Modifier.padding(top = 12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionHeader("Working data", scratch.size.toString(), modifier = Modifier.weight(1f))
                    if (scratch.isNotEmpty()) TextButton({ clearing = true }) {
                        Text("Clear all", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            items(scratch) { (key, json) ->
                Row(Modifier.padding(vertical = 6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(key, style = MaterialTheme.typography.titleSmall)
                        Text(remember(json) { prettyValue(json) }, style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    }
                    LayerIconButton(LayerIcons.Trash, "Delete $key", onClick = { removing = key }, tint = MaterialTheme.colorScheme.error)
                }
            }
            item {
                HorizontalDivider(Modifier.padding(top = 12.dp))
                SectionHeader("Linked routines", plans.size.toString())
            }
            items(plans) { plan ->
                ReviewRow(plan.spec.name, formatCadence(plan.spec)) { onOpenJob(plan.id) }
            }
        }
    }
    if (clearing) ClearConfirmation({ clearing = false }, clear)
    removing?.let { key ->
        ConfirmRemoval("Delete working value?", "Remove “$key” from every branch of this chat?", "Delete",
            { removing = null }) { delete(key) }
    }
    preview?.let { FilePreview(host, it) { preview = null } }
}

internal fun Agent.preview(file: Attached) = Preview(file.displayTitle,
    if (file.purpose == FilePurpose.ATTACHMENT) file.path else HELM_FILE_PREFIX + file.id) {
    chats.attachment(file.id).inputStream().use { it.readNBytes(65536).decodeToString() }
}

@Composable
internal fun FilePreview(host: Host, file: Preview, dismiss: () -> Unit) {
    val body by produceState("Loading…", file) {
        value = withContext(Dispatchers.IO) {
            runCatching { file.read() }.getOrElse { "Unable to read this file." }
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = {
        Text(file.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Text preview · up to 64 KiB", style = MaterialTheme.typography.labelSmall)
            SelectionContainer { Text(body, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
    }, confirmButton = { TextButton({ host.copy(file.path) }) { Text(if (file.path.startsWith(HELM_FILE_PREFIX)) "Copy link" else "Copy path") } },
        dismissButton = { TextButton(dismiss) { Text("Close") } })
}

@Composable
private fun ChatDetailsSheet(host: Host, agent: Agent, chat: Chat, dismiss: () -> Unit) {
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
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp)) {
            Text("Chat details & export", style = MaterialTheme.typography.titleLarge)
            ReviewRow("Total usage including subagents", usage.label)
            ReviewRow("Models on this branch", models.joinToString(", ").ifBlank { "None recorded" })
            val turns = path.count { it.kind == Entry.Kind.OWNER }
            val calls = path.count { it.kind == Entry.Kind.TOOL && it.tool?.name != Compactor.NAME }
            val compactions = path.count { it.kind == Entry.Kind.COMPACTION }
            ReviewRow("Branch activity", "$turns turns · $calls tool calls · $compactions compactions")
            ReviewRow("Created", dateTime(chat.head.createdAt))
            ReviewRow("Updated", dateTime(chat.updatedAt))
            HorizontalDivider()
            TextButton({ copy(true) }) { Text("Copy answers only") }
            TextButton({ copy(false) }) { Text("Copy full transcript (with steps)") }
        }
    }
}

@Composable
private fun SideMenuItem(chatId: String, dismiss: () -> Unit) {
    val open = LocalSideChat.current ?: return
    val threads by LocalContext.current.agent.sideChats(chatId).threads.collectAsState()
    val active = threads.orEmpty().filter { it.archivedAt == null }
    val count = if (active.isEmpty()) "" else " (${active.size})"
    val unread = if (active.any { it.unread }) " •" else ""
    DropdownMenuItem({ Text("Side chats$count$unread") }, { dismiss(); open(null) })
}

@Composable
internal fun WorkerSideMenu(chatId: String) {
    var menu by remember(chatId) { mutableStateOf(false) }
    Box {
        LayerIconButton(LayerIcons.More, "More options", { menu = true })
        DropdownMenu(menu, { menu = false }) { SideMenuItem(chatId) { menu = false } }
    }
}
