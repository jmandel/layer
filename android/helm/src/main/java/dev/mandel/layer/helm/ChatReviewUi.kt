@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.mandel.layer.helm

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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

internal enum class ChatReview { Workspace, Details }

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

@Composable
internal fun ChatReviewActions(
    chat: Chat, plans: List<Plan>, onOpenReview: (ChatReview) -> Unit,
    onLeaveChat: () -> Unit, onBoard: (() -> Unit)?,
) {
    val agent = LocalContext.current.agent
    val linked = remember(plans, chat.id) { plans.filter { it.source == chat.id } }
    val files = chat.path.flatMap { it.files }.filter { it.purpose != FilePurpose.CHART_DATA }.distinctBy { it.id }
    val pictures = chat.path.flatMap { it.tool?.pictures.orEmpty() }.distinct()
    val captureRevision by agent.captureRevision.collectAsState()
    val captures by produceState(emptyList<File>(), chat.id, captureRevision) {
        value = withContext(Dispatchers.IO) { agent.chatCaptures(chat.id) }
    }
    val linuxState by agent.linux.state.collectAsState()
    val tool = chat.path.lastOrNull { it.tool != null }
    val scratchRev by agent.scratchRevision.collectAsState()
    val scratch by produceState(emptyList<Pair<String, String>>(), chat.id, tool?.id, tool?.tool?.state, scratchRev) {
        value = withContext(Dispatchers.IO) { runCatching { agent.chatScratch(chat) }.getOrDefault(emptyList()) }
    }
    val linux by produceState(emptyList<ChatLinuxFile>(), chat.id, linuxState, tool?.id, tool?.tool?.state) {
        value = runCatching { agent.chatLinuxFiles(chat.id) }.getOrDefault(emptyList())
    }
    val clear = { agent.clearWorkingData(chat.id) }
    val fileCount = files.size + pictures.size + captures.size + linux.size
    val hasWorkspace = fileCount > 0 || linked.isNotEmpty() || scratch.isNotEmpty()
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (hasWorkspace) {
            if (fileCount > 0) {
                Row(
                    Modifier
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .clickable(onClickLabel = "Files & workspace") { onOpenReview(ChatReview.Workspace) }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        painterResource(LayerIcons.Archive),
                        contentDescription = "Files & workspace ($fileCount)",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        fileCount.toString(),
                        style = MaterialTheme.typography.labelMedium.tabular,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LayerIconButton(LayerIcons.Archive, "Files & workspace", onClick = { onOpenReview(ChatReview.Workspace) })
            }
        }
        ChatMenu(
            agent, chat.head, onLeaveChat,
            onWorkspace = { onOpenReview(ChatReview.Workspace) },
            onBoard = onBoard,
            onDetails = { onOpenReview(ChatReview.Details) },
            onClear = clear,
        )
    }
}

private fun dateTime(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))
private fun bytes(n: Long) = String.format(Locale.getDefault(), "%,d bytes", n)

@Composable
private fun ReviewRow(title: String, detail: String, trailing: (@Composable () -> Unit)? = null, open: (() -> Unit)? = null) {
    val action = if (open == null) Modifier else Modifier.clickable(onClick = open)
    Row(Modifier.fillMaxWidth().then(action).padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (trailing != null) trailing()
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

private data class BinaryLinuxFile(val file: File, val name: String, val mime: String, val size: Long)

/**
 * Full-pane Files & workspace screen mounted underneath ArtifactViewer and Viewer so returning
 * from any opened file is instant with zero slide-up animation and preserved scroll position.
 */
@Composable
internal fun ChatWorkspaceOverlay(
    host: Host,
    agent: Agent,
    chat: Chat,
    plans: List<Plan>,
    gutter: Dp,
    covered: Boolean,
    modifier: Modifier,
    onView: (Viewing) -> Unit,
    onOpenArtifact: (ArtifactTarget) -> Unit,
    onOpenJob: (String) -> Unit,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember(chat.id) { mutableIntStateOf(0) }
    val linked = remember(plans, chat.id) { plans.filter { it.source == chat.id } }
    val files = chat.path.flatMap { it.files }.filter { it.purpose != FilePurpose.CHART_DATA }.distinctBy { it.id }
    val pictures = chat.path.flatMap { it.tool?.pictures.orEmpty() }.distinct()
    val captureRevision by agent.captureRevision.collectAsState()
    val captures by produceState(emptyList<File>(), chat.id, captureRevision) {
        value = withContext(Dispatchers.IO) { agent.chatCaptures(chat.id) }
    }
    val linuxState by agent.linux.state.collectAsState()
    val tool = chat.path.lastOrNull { it.tool != null }
    val scratchRev by agent.scratchRevision.collectAsState()
    val scratch by produceState(emptyList<Pair<String, String>>(), chat.id, tool?.id, tool?.tool?.state, revision, scratchRev) {
        value = withContext(Dispatchers.IO) { runCatching { agent.chatScratch(chat) }.getOrDefault(emptyList()) }
    }
    val linux by produceState(emptyList<ChatLinuxFile>(), chat.id, linuxState, tool?.id, tool?.tool?.state) {
        value = runCatching { agent.chatLinuxFiles(chat.id) }.getOrDefault(emptyList())
    }
    var preview by remember { mutableStateOf<Preview?>(null) }
    var binaryDialog by remember { mutableStateOf<BinaryLinuxFile?>(null) }
    var openingLinux by remember { mutableStateOf<String?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = !covered, onBack = dismiss)

    fun openLinux(entry: ChatLinuxFile) {
        if (openingLinux != null) return
        val name = entry.path.substringAfterLast('/')
        val guessed = inferMime(entry.path)
        if (guessed == "text/html") {
            onOpenArtifact(ArtifactTarget.LinuxHtml(chat.id, entry.path))
            return
        }
        openingLinux = entry.path
        scope.launch {
            try {
                val staged = agent.materializeLinuxFile(chat.id, entry.path, entry.size, entry.mtimeMs)
                val head = withContext(Dispatchers.IO) { staged.inputStream().use { it.readNBytes(8192) } }
                val mime = sniffMagicMime(head) ?: guessed
                when {
                    mime == "text/html" -> onOpenArtifact(ArtifactTarget.LinuxHtml(chat.id, entry.path))
                    mime == "application/pdf" -> {
                        val pages = withContext(Dispatchers.IO) { pdfPageCount(staged) }
                        if (pages > 0) {
                            onView(Viewing(List(pages) { i -> Shot("$name, page ${i + 1}", staged, i) { Rect.Zero } }, 0))
                        } else if (!openStagedFile(context, staged, name, mime)) {
                            binaryDialog = BinaryLinuxFile(staged, name, mime, staged.length())
                        }
                    }
                    mime.startsWith("image/") && mime != "image/svg+xml" ->
                        onView(Viewing(listOf(Shot(name, staged) { Rect.Zero }), 0))
                    mime.startsWith("application/vnd.") || mime == "application/msword" ||
                        mime == "application/zip" || isLikelyBinary(head) -> {
                        if (!openStagedFile(context, staged, name, mime)) {
                            binaryDialog = BinaryLinuxFile(staged, name, mime, staged.length())
                        }
                    }
                    else -> preview = Preview(entry.path, "/work/${chat.id}/${entry.path}") {
                        staged.inputStream().use { it.readNBytes(65536).decodeToString() }
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(context, e.message ?: "Couldn’t open $name", Toast.LENGTH_SHORT).show()
            } finally {
                openingLinux = null
            }
        }
    }

    Surface(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            CutoutTopBar(
                title = "Files & workspace",
                gutter = gutter,
                leadingIcon = LayerIcons.Back,
                leadingDescription = "Back",
                onLeadingClick = dismiss,
            )
            HorizontalDivider()
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = gutter, vertical = 12.dp),
            ) {
                item { SectionHeader("Files & captures") }
                if (files.isEmpty() && pictures.isEmpty() && captures.isEmpty() && linux.isEmpty()) item {
                    Text("No files on this branch", style = MaterialTheme.typography.bodyMedium)
                }
                items(files, key = { it.id }) { file ->
                    val kind = if (file.purpose == FilePurpose.DELIVERABLE) "Result" else "Attachment"
                    val mime by produceState(file.mime, file.id, file.mime) {
                        if (value.isBlank() || value == "application/octet-stream") {
                            value = withContext(Dispatchers.IO) { resolvedMime(file, agent.chats.attachment(file.id)) }
                        }
                    }
                    ReviewRow(file.displayTitle, "$kind · ${fileBadge(file, mime)} · ${bytes(file.size)}") {
                        openChatFile(context, agent, chat.id, file, onView, onOpenHtml = { id, html ->
                            onOpenArtifact(ArtifactTarget.Html(id, html.id))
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
                if (linux.isNotEmpty()) item { SectionHeader("Linux", "/work/${chat.id}") }
                items(linux, key = { "lx:${it.path}" }) { file ->
                    val busy = openingLinux == file.path
                    ReviewRow(
                        title = file.path,
                        detail = "${bytes(file.size)} · ${dateTime(file.mtimeMs)}",
                        trailing = if (busy) ({ CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) }) else null,
                    ) { openLinux(file) }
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
                    SectionHeader("Linked routines", linked.size.toString())
                }
                items(linked) { plan ->
                    ReviewRow(plan.spec.name, formatCadence(plan.spec)) { onOpenJob(plan.id) }
                }
            }
        }
    }
    if (clearing) ClearConfirmation({ clearing = false }) { agent.clearWorkingData(chat.id); revision += 1 }
    removing?.let { key ->
        ConfirmRemoval("Delete working value?", "Remove “$key” from every branch of this chat?", "Delete",
            { removing = null }) { agent.deleteScratchKey(chat.id, key); revision += 1 }
    }
    preview?.let { FilePreview(host, it) { preview = null } }
    binaryDialog?.let { bin ->
        AlertDialog(
            onDismissRequest = { binaryDialog = null },
            title = { Text(bin.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = { Text("Binary file (${bin.mime} · ${bytes(bin.size)}). No built-in preview is available.") },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({
                        binaryDialog = null
                        saveToDownloads(context, bin.name, bin.mime) { out -> bin.file.inputStream().use { it.copyTo(out) } }
                    }) { Text("Save") }
                    TextButton({
                        binaryDialog = null
                        openStagedFile(context, bin.file, bin.name, bin.mime, Intent.ACTION_SEND)
                    }) { Text("Share") }
                }
            },
            dismissButton = { TextButton({ binaryDialog = null }) { Text("Close") } },
        )
    }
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
internal fun ChatDetailsSheet(host: Host, agent: Agent, chat: Chat, dismiss: () -> Unit) {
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
