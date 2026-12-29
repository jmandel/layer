package dev.mandel.layer.helm

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.launch
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal val LocalOpenArtifact = compositionLocalOf<(ArtifactTarget) -> Unit> { {} }
internal data class ChartHost(
    val agent: Agent, val chat: Chat, val entry: Entry, val streaming: Boolean, val open: (ArtifactTarget) -> Unit,
)
internal val LocalChartHost = compositionLocalOf<ChartHost?> { null }

@Composable
private fun chartStyle(width: Float): ChartStyle {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val theme = remember(colors) {
        fun Color.hex() = "#%06x".format(toArgb() and 0xffffff)
        val dark = colors.surface.luminance() < 0.4
        val palette = listOf(colors.primary.hex(), colors.tertiary.hex(), colors.secondary.hex()) +
            if (dark) listOf("#f7bb73", "#87d4a0", "#ef94ae", "#8cc9fb")
            else listOf("#9b5400", "#21714b", "#af385b", "#1675ad")
        JSONObject().put("fg", colors.onSurface.hex()).put("muted", colors.onSurfaceVariant.hex())
            .put("accent", colors.primary.hex()).put("grid", colors.outlineVariant.hex())
            .put("dark", dark).put("palette", JSONArray(palette)).toString()
    }
    return ChartStyle(theme, (width.toInt() / 16 * 16).coerceIn(144, 1600), density.fontScale, density.density.coerceIn(2f, 3f))
}

@Composable
internal fun ArtifactDestination(
    agent: Agent, host: Host, chat: Chat?, target: ArtifactTarget, gutter: Dp,
    modifier: Modifier, onView: (Viewing) -> Unit, onClose: () -> Unit,
) = key(target) {
    Surface(modifier) {
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            val branch = chat?.takeIf { it.id == target.chatId }
            when (target) {
                is ArtifactTarget.File -> FileDestination(agent, host, branch, target, gutter, onView, onClose)
                is ArtifactTarget.Chart -> {
                    val entry = branch?.path?.find { it.id == target.entryId && it.kind == Entry.Kind.SAY }
                    val block by produceState<Result<Block.Code>?>(null, entry) {
                        value = withContext(Dispatchers.Default) {
                            runCatching {
                                val code = parseMarkdown(requireNotNull(entry).text)[target.blockIndex] as Block.Code
                                require(code.closed && isVegaLiteLanguage(code.language))
                                code
                            }
                        }
                    }
                    val code = block?.getOrNull()
                    if (branch != null && entry != null && code != null)
                        ExpandedChart(agent, host, branch, entry, code.text, gutter, onClose)
                    else DetailBar("Chart", gutter, if (branch == null || block == null) "Loading…" else "No longer available", onClose)
                }
            }
        }
    }
}

@Composable
private fun FileDestination(
    agent: Agent, host: Host, chat: Chat?, target: ArtifactTarget.File, gutter: Dp,
    onView: (Viewing) -> Unit, close: () -> Unit,
) {
    val source = target.source
    val stored = remember(chat?.path, source) {
        if (source is ArtifactFileSource.Stored) chat?.path?.let { it.visibleFile(it.lastIndex, source.fileId) } else null
    }
    val name = when (source) {
        is ArtifactFileSource.Stored -> stored?.name ?: source.fileId
        is ArtifactFileSource.Linux -> source.relativePath.substringAfterLast('/')
    }
    val result by produceState<Result<ArtifactContent>?>(null, chat?.id, stored) {
        if (chat == null) return@produceState
        value = runCatching {
            withContext(Dispatchers.IO) {
                when (source) {
                    is ArtifactFileSource.Stored -> {
                        val file = requireNotNull(stored)
                        artifactOrigin(file.id)
                        readArtifact(agent.chats.attachment(file.id), file)
                    }
                    is ArtifactFileSource.Linux -> {
                        val disk = agent.materializeLinuxFile(chat.agent?.rootId ?: chat.id, source.relativePath)
                        val id = requireNotNull(disk.parentFile).name
                        readArtifact(disk, Attached(id, name, inferMime(name), disk.length()))
                    }
                }
            }
        }
    }
    val content = result?.getOrNull()
    val file = content?.file
    if (chat == null || file == null || (source is ArtifactFileSource.Stored && stored == null)) {
        DetailBar(name, gutter, if (result == null) "Loading…" else "No longer available", close)
        return
    }
    if (content.pages > 0 || isRasterImageMime(file.mime)) {
        DetailBar(name, gutter, null, close)
        TextButton({
            val shots = if (content.pages == 0) listOf(Shot(name, content.disk) { Rect.Zero })
                else List(content.pages) { i -> Shot("$name, page ${i + 1}", content.disk, i) { Rect.Zero } }
            onView(Viewing(shots, 0))
        }) { Text("Open viewer") }
        return
    }
    FileReader(agent, host, chat, source, content, gutter, close)
}

private fun copyText(context: android.content.Context, host: Host, text: String) {
    runCatching { host.copy(text) }.onFailure {
        Toast.makeText(context, "Couldn’t copy text. Try selecting a smaller section.", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun FileReader(
    agent: Agent, host: Host, chat: Chat, source: ArtifactFileSource, content: ArtifactContent, gutter: Dp, close: () -> Unit,
) {
    val context = LocalContext.current
    val file = content.file
    val format = content.format
    val plain = format == FileFormat.Plain
    var raw by rememberSaveable { mutableStateOf(false) }
    var wrap by rememberSaveable { mutableStateOf(plain) }
    var reload by remember { mutableIntStateOf(0) }
    val target = source.reviewTarget(chat.agent?.rootId ?: chat.id)
    fun handoff(action: String) {
        if (source is ArtifactFileSource.Stored) {
            if (action == Intent.ACTION_SEND) shareFile(context, agent.chats, file)
            else openExternalFile(context, agent.chats, file)
        } else if (!openStagedFile(context, content.disk, file.name, file.mime, action)) {
            Toast.makeText(context, "Couldn’t open file", Toast.LENGTH_SHORT).show()
        }
    }
    val open = { handoff(Intent.ACTION_VIEW) }
    val share = { handoff(Intent.ACTION_SEND) }
    val save = {
        saveToDownloads(context, ensureExtension(file.name, file.mime), file.mime) { out ->
            content.disk.inputStream().use { it.copyTo(out) }
        }
    }
    val formatted = when (format) {
        FileFormat.Html -> "View rendered"
        FileFormat.Markdown -> "View formatted"
        FileFormat.Table -> "View table"
        else -> null
    }
    val largeTable = format == FileFormat.Table && content.table.isEmpty() && !content.text.isNullOrEmpty()
    val lines = raw || plain || largeTable || format == FileFormat.Code
    val subtitle = when {
        raw -> if (format == FileFormat.Table) "Raw text" else "Source"
        format == FileFormat.Html -> "Interactive HTML · Offline"
        else -> "${fileBadge(file)} · ${Attached.sizeText(file.size)}"
    }
    DetailBar(file.name, gutter, subtitle, close, actions = buildList {
        if (formatted != null && !largeTable) {
            val label = if (raw) formatted else if (format == FileFormat.Table) "View raw text" else "View source"
            add(label to { raw = !raw })
        }
        if (format == FileFormat.Html && !raw) add("Reload" to { reload++ })
        if (lines) add((if (wrap) "Don’t wrap lines" else "Wrap lines") to { wrap = !wrap })
        content.text?.let { text -> add("Copy" to { copyText(context, host, text) }) }
        add((if (source is ArtifactFileSource.Stored) "Copy link" else "Copy path") to { host.copy(target) })
        add("Share" to share)
        add("Save to Downloads" to save)
        add("Open in another app" to open)
    })
    if (content.text != null && file.size > TEXT_LIMIT && (format != FileFormat.Html || raw)) {
        Column(Modifier.padding(horizontal = gutter)) {
            Text("Showing only the first 2 MiB.", style = MaterialTheme.typography.bodySmall)
            TextButton(open) { Text("Open in another app") }
        }
    }
    if (largeTable) Text("This table is too large to format. Showing raw text.", Modifier.padding(gutter))
    if (content.review != null) {
        val rendered = !lines && format == FileFormat.Markdown
        ArtifactReview(agent, chat, target, content, rendered) { items, focus, comment ->
            when {
                lines || rendered -> key(rendered) {
                    ReviewText(content, rendered, wrap, plain, gutter, host.copy, items, focus, comment)
                }
                format == FileFormat.Html -> SandboxedHtmlBody(requireNotNull(content.origin), content.disk, reload) { reload++ }
                else -> FormattedTable(content, gutter)
            }
        }
    } else Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(gutter, 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StatusBadge(fileBadge(file))
        Text(file.name, style = MaterialTheme.typography.titleMedium)
        Text("${file.mime} · ${Attached.sizeText(file.size)}")
        FilledTonalButton(open) { Text("Open with…") }
        OutlinedButton(share) { Text("Share") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArtifactReview(
    agent: Agent, chat: Chat, target: String, content: ArtifactContent, rendered: Boolean,
    body: @Composable (List<ReviewItem>, (String) -> Unit, (Int, String) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val document = requireNotNull(content.review)
    val store = agent.chats.db.artifactComments
    val revision by store.revision.collectAsState()
    fun failure(e: Throwable) {
        Toast.makeText(context, e.message ?: "Couldn’t update review", Toast.LENGTH_LONG).show()
    }
    val items by produceState(emptyList<ReviewItem>(), revision, rendered, document) {
        runCatching {
            withContext(Dispatchers.IO) { document.review(store.list(chat.id, target), rendered) }
        }.onSuccess { value = it }.onFailure { ensureActive(); failure(it) }
    }
    var editing by remember { mutableStateOf<ArtifactComment?>(null) }
    var focus by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun change(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                work()
            } catch (e: Exception) {
                ensureActive()
                failure(e)
            } finally {
                busy = false
            }
        }
    }
    suspend fun send(rows: List<ArtifactComment>) = withContext(Dispatchers.IO) {
        val batch = document.review(rows, rendered)
        agent.sendArtifactReview(chat.id, formatReview(content.file.name, target, batch))
        store.delete(batch.map { it.row.id })
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            body(items, { focus = it }) { near, quote ->
                if (quote.isNotBlank()) change {
                    editing = withContext(Dispatchers.Default) { document.anchor(chat.id, target, rendered, near, quote) }
                }
            }
        }
        if (items.isNotEmpty()) TextButton({ focus = items.first().row.id }, Modifier.fillMaxWidth()) {
            Text("${items.size} ${if (items.size == 1) "comment" else "comments"} · Review & send")
        }
    }

    val draft = editing
    val allowed = chat.canSendReview()
    if (draft != null || (focus != null && items.isNotEmpty())) {
        ModalBottomSheet(onDismissRequest = { if (!busy) { editing = null; focus = null } },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            if (draft != null) {
                CommentEditor(draft, allowed, busy) { text, immediate ->
                    val row = draft.copy(comment = text)
                    change {
                        withContext(Dispatchers.IO) {
                            if (draft.comment.isEmpty()) store.insert(row) else store.update(row.id, text)
                        }
                        editing = null
                        if (immediate) send(listOf(row))
                    }
                }
            } else ReviewTray(items, focus, allowed, busy, edit = { editing = it }, delete = { id ->
                change {
                    val last = items.size == 1
                    withContext(Dispatchers.IO) { store.delete(id) }
                    if (last) focus = null
                }
            }, send = {
                change {
                    send(items.map { it.row })
                    focus = null
                }
            })
        }
    }
}

@Composable
private fun CommentEditor(
    draft: ArtifactComment, allowed: Boolean, busy: Boolean, save: (String, Boolean) -> Unit,
) {
    val fresh = draft.comment.isEmpty()
    var text by remember(draft.id) { mutableStateOf(draft.comment) }
    var immediate by remember(draft.id, allowed) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (fresh) "New comment" else "Edit comment", style = MaterialTheme.typography.titleLarge)
        Text("Commenting on", style = MaterialTheme.typography.labelMedium)
        Text(draft.quote, maxLines = 5, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), enabled = !busy,
            placeholder = { Text("Add a comment") }, minLines = 2, maxLines = 6)
        if (fresh) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Send right away", Modifier.weight(1f))
                Switch(immediate, { immediate = it }, enabled = allowed && !busy)
            }
            Text(if (allowed) "When off, this comment joins your review and is sent with the others." else REVIEW_BLOCKED,
                style = MaterialTheme.typography.bodySmall)
        }
        Button({ save(text.trim(), immediate) }, Modifier.align(Alignment.End), enabled = !busy && text.isNotBlank()) {
            Text(if (!fresh) "Save" else if (immediate) "Send" else "Add")
        }
    }
}

@Composable
private fun ReviewTray(
    items: List<ReviewItem>, focus: String?, allowed: Boolean, busy: Boolean,
    edit: (ArtifactComment) -> Unit, delete: (String) -> Unit, send: () -> Unit,
) {
    val state = rememberLazyListState(items.indexOfFirst { it.row.id == focus }.coerceAtLeast(0))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Text("Review", style = MaterialTheme.typography.titleLarge)
        LazyColumn(Modifier.weight(1f, fill = false), state) {
            itemsIndexed(items, key = { _, item -> item.row.id }) { i, item ->
                val row = item.row
                Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${i + 1}. ${item.location}", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                    Text(row.quote, maxLines = 5, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(row.comment)
                    Row {
                        TextButton({ edit(row) }, enabled = !busy) { Text("Edit") }
                        TextButton({ delete(row.id) }, enabled = !busy) { Text("Delete") }
                    }
                    HorizontalDivider()
                }
            }
        }
        if (!allowed) Text(REVIEW_BLOCKED, style = MaterialTheme.typography.bodySmall)
        Button(send, Modifier.fillMaxWidth().padding(vertical = 12.dp), enabled = allowed && !busy) { Text("Send review") }
    }
}

@Composable
private fun ReviewText(
    content: ArtifactContent, rendered: Boolean, wrap: Boolean, plain: Boolean, gutter: Dp,
    copy: (String) -> Unit, items: List<ReviewItem>, focus: (String) -> Unit, comment: (Int, String) -> Unit,
) {
    val state = rememberLazyListState()
    var top by remember { mutableFloatStateOf(0f) }
    val badges = remember(items) { items.withIndex().groupBy { it.value.block } }
    val toolbar = LocalTextToolbar.current
    SelectableContent("Comment", { text, rect ->
        val layout = state.layoutInfo
        val y = rect.top - top + layout.viewportStartOffset
        val near = layout.visibleItemsInfo.lastOrNull { it.offset <= y } ?: layout.visibleItemsInfo.firstOrNull()
        if (near != null) comment(near.index, text)
    }) {
        val scroll = rememberScrollState()
        LazyColumn(Modifier.fillMaxSize().onGloballyPositioned { top = it.positionInRoot().y }
            .then(if (rendered || wrap) Modifier else Modifier.horizontalScroll(scroll)), state,
            contentPadding = PaddingValues(gutter, if (rendered) 16.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (rendered) 10.dp else 0.dp)) {
            items(if (rendered) content.blocks.size else content.lines.size) { index ->
                Row {
                    badges[index]?.let { group ->
                        DisableSelection {
                            Column(Modifier.padding(end = 6.dp)) {
                                for ((i, item) in group) Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                                    Text("${i + 1}", Modifier.clickable(onClickLabel = "Review comment") { focus(item.row.id) }
                                        .padding(horizontal = 7.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                    if (!rendered) LineText(content.lines[index], wrap, plain)
                    else {
                        val block = content.blocks[index]
                        if (block is Block.Table) CompositionLocalProvider(LocalTextToolbar provides toolbar) {
                            SelectionContainer { Markdown(listOf(block), copy) }
                        } else Markdown(listOf(block), copy)
                    }
                }
            }
        }
    }
}

@Composable
private fun LineText(line: String, wrap: Boolean, plain: Boolean) {
    Text(line, softWrap = wrap, fontFamily = if (plain) null else FontFamily.Monospace,
        style = if (plain) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall)
}

@Composable
private fun FormattedTable(content: ArtifactContent, gutter: Dp) {
    SelectionContainer {
        LazyColumn(Modifier.horizontalScroll(rememberScrollState()), contentPadding = PaddingValues(gutter, 12.dp)) {
            itemsIndexed(content.table) { index, row ->
                Surface(color = if (index == 0) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface) {
                    Row {
                        row.forEach { cell ->
                            Text(cell, Modifier.width(160.dp).padding(8.dp),
                                style = if (index == 0) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TextLines(lines: List<String>, wrap: Boolean, plain: Boolean, gutter: Dp) {
    SelectionContainer {
        val scroll = rememberScrollState()
        LazyColumn(Modifier.fillMaxSize().then(if (wrap) Modifier else Modifier.horizontalScroll(scroll)),
            contentPadding = PaddingValues(gutter, 12.dp)) {
            items(lines.size) { index ->
                LineText(lines[index], wrap, plain)
            }
        }
    }
}

@Composable
private fun ReloadNotice(message: String, reload: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Text(message)
        TextButton(reload) { Text("Reload") }
    }
}

@Composable
private fun SandboxedHtmlBody(origin: String, disk: java.io.File, reload: Int, onReload: () -> Unit) {
    val context = LocalContext.current
    key(reload) {
        var link by remember { mutableStateOf<Pair<String, String>?>(null) }
        var failed by remember { mutableStateOf(false) }
        if (failed) ReloadNotice("The page stopped responding.", onReload)
        else AndroidView(factory = {
            sandboxWebView(it, origin, disk,
                external = { domain, url -> if (link == null) link = domain to url },
                gone = { failed = true; link = null })
        }, modifier = Modifier.fillMaxSize(), onRelease = { it.destroy() })
        link?.let { (domain, url) ->
            AlertDialog(onDismissRequest = { link = null }, title = { Text("Open $domain in browser?") },
                text = { Text(url, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton({
                    link = null
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                        .onFailure { Toast.makeText(context, "Couldn’t open link", Toast.LENGTH_SHORT).show() }
                }) { Text("Open") } },
                dismissButton = { TextButton({ link = null }) { Text("Cancel") } })
        }
    }
}

@Composable
internal fun VegaChartCard(raw: String, blockIndex: Int, closed: Boolean) {
    val host = LocalChartHost.current ?: return
    val summary = remember(raw, closed) { if (closed) extractVegaSummary(raw) else "Chart" }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val style = chartStyle(maxWidth.value - 24)
        var result by remember(raw, style) { mutableStateOf<Result<Bitmap>?>(null) }
        LaunchedEffect(raw, closed, host.entry.files, style) {
            if (!closed) return@LaunchedEffect
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val rendered = runCatching {
                val chart = withContext(Dispatchers.IO) { host.agent.resolveChart(host.chat, host.entry, raw).getOrThrow() }
                host.agent.chartRenderer.render(chart, style)
            }
            ensureActive()
            val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
            android.util.Log.d("HelmChart", "chart[$blockIndex] ${if (rendered.isSuccess) "ok" else "err"} in ${elapsed}ms (streaming=${host.streaming})")
            result = rendered
        }
        val bitmap = result?.getOrNull()
        val scheme = MaterialTheme.colorScheme
        Card(
            onClick = { host.open(ArtifactTarget.Chart(host.chat.id, host.entry.id, blockIndex)) },
            enabled = bitmap != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(summary, style = MaterialTheme.typography.labelLarge)
                when {
                    bitmap != null -> {
                        Image(bitmap.asImageBitmap(), summary, Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height))
                        Text("Vega-Lite · Tap to interact", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                    !closed -> {
                        Row(
                            Modifier.fillMaxWidth().height(120.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Writing chart spec…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                        }
                    }
                    result == null -> {
                        Row(
                            Modifier.fillMaxWidth().height(160.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Rendering chart…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                        }
                    }
                    else -> {
                        Text(
                            result?.exceptionOrNull()?.message?.take(180) ?: "Couldn’t draw chart.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.error,
                        )
                        TextButton({ host.open(ArtifactTarget.Chart(host.chat.id, host.entry.id, blockIndex)) }) { Text("Open chart") }
                    }
                }
            }
        }
    }
}

private enum class ChartMode { Interactive, Data, Spec }

@Composable
private fun ExpandedChart(agent: Agent, host: Host, chat: Chat, entry: Entry, raw: String, gutter: Dp, close: () -> Unit) {
    val context = LocalContext.current
    val resolved by produceState<Result<ResolvedChartSpec>?>(null) {
        value = withContext(Dispatchers.IO) { agent.resolveChart(chat, entry, raw) }
    }
    val chart = resolved?.getOrNull()
    var mode by rememberSaveable { mutableStateOf(ChartMode.Interactive) }
    val data by produceState<String?>(null, chart, mode) {
        if (mode == ChartMode.Data) value = withContext(Dispatchers.Default) { chart?.dataPreview() }
    }
    var reload by remember { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val style = chartStyle(maxWidth.value)
        Column {
            val active = if (resolved?.isFailure == true) ChartMode.Spec else mode
            DetailBar(extractVegaSummary(raw), gutter, "Vega-Lite · ${active.name}", close, actions = buildList {
                if (chart != null) {
                    if (active != ChartMode.Interactive) add("View interactive" to { mode = ChartMode.Interactive })
                    if (active != ChartMode.Data) add("View data" to { mode = ChartMode.Data })
                    add("Save PNG to Downloads" to {
                        saveToDownloads(context, "chart.png", "image/png") { out ->
                            check(agent.chartRenderer.render(chart, style).compress(Bitmap.CompressFormat.PNG, 100, out))
                        }
                    })
                }
                if (active != ChartMode.Spec) add("View spec" to { mode = ChartMode.Spec })
                add("Copy spec" to { copyText(context, host, raw) })
                if (active == ChartMode.Data) data?.let { add("Copy data" to { copyText(context, host, it) }) }
            })
            if (active != ChartMode.Interactive) {
                val text = if (active == ChartMode.Spec) raw else data
                val lines by produceState(emptyList<String>(), text) {
                    value = withContext(Dispatchers.Default) { artifactLines(text.orEmpty()) }
                }
                key(active) { TextLines(lines, false, false, gutter) }
            } else if (chart != null) key(reload) {
                var error by remember { mutableStateOf<String?>(null) }
                if (error != null) ReloadNotice(requireNotNull(error)) { reload++ }
                else {
                    val page = remember { ChartPage(context) { error = it } }
                    AndroidView(factory = { page.view }, modifier = Modifier.fillMaxSize(), onRelease = { page.destroy() })
                    LaunchedEffect(style) {
                        delay(100)
                        runCatching {
                            page.interactive(withContext(Dispatchers.Default) { style.payload(chart) })
                        }.onFailure {
                            ensureActive()
                            error = it.message ?: "Couldn’t load chart."
                        }
                    }
                }
            } else Text(resolved?.exceptionOrNull()?.message ?: "Loading…", Modifier.padding(16.dp))
        }
    }
}
