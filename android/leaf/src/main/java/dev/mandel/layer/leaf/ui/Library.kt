@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.mandel.layer.leaf.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import dev.mandel.layer.design.*
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.leaf.R
import dev.mandel.layer.leaf.sync.Mode
import dev.mandel.layer.leaf.*
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.*
import kotlinx.coroutines.*

@Composable
fun Root(activity: MainActivity, c: LeafController, fold: FoldingFeature?, restore: String?) {
    val mode by c.sync.mode.collectAsState()
    val issue by c.sync.status.collectAsState()
    var catalogs by remember { mutableStateOf(false) }
    val all by c.books.collectAsState()
    val current by c.opened.collectAsState()
    val reading = current?.parked == false
    val opening by c.opening.collectAsState()
    val transfer by c.transfer.collectAsState()
    val notice by c.notice.collectAsState()
    val host = remember { SnackbarHostState() }
    val grid = rememberLazyGridState()
    var filter by remember { mutableStateOf(Filter()) }
    var details by remember { mutableStateOf<Book?>(null) }
    var settings by remember { mutableStateOf(false) }
    var restored by remember { mutableStateOf(false) }
    var expected by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) c.import(it, expected)
        expected = null
    }
    fun add(id: String? = null) {
        expected = id
        picker.launch(arrayOf("application/epub+zip", "application/pdf"))
    }
    LaunchedEffect(all) {
        if (all != null && !restored) {
            restored = true
            if (current == null) all?.find { it.id == restore && it.local }?.let { c.open(it) }
        }
    }
    LaunchedEffect(all != null) {
        if (all == null || restore != null || current != null || activity.incoming.isNotEmpty()) return@LaunchedEffect
        delay(450)
        if (activity.hasWindowFocus() && !catalogs && !settings && filter == Filter() &&
            !grid.isScrollInProgress && transfer == null) c.prepareRecent()
    }
    LaunchedEffect(notice) {
        val item = notice ?: return@LaunchedEffect
        val result = host.showSnackbar(item.message, if (item.undo != null) "Undo" else null, duration = SnackbarDuration.Short)
        if (result == SnackbarResult.ActionPerformed) item.undo?.invoke()
        c.notice.compareAndSet(item, null)
    }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize()) {
            current?.let { open ->
                key(open) {
                    Reading(activity, c, open, fold)
                    // Keep one live reader for quick round trips to Library.
                    if (open.parked) LaunchedEffect(Unit) {
                        delay(60_000)
                        c.releaseParked()
                    }
                }
            }
            if (!reading) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    transfer?.let { t ->
                        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(t.name + "  " + "%.1f MB".format(t.bytes / 1048576.0), Modifier.weight(1f), maxLines = 1)
                            TextButton(c::cancelTransfer) { Text("Cancel") }
                        }
                        if (t.total > 0) LinearProgressIndicator({ t.bytes.toFloat() / t.total }, Modifier.fillMaxWidth().height(2.dp))
                        else BusyLine(true)
                    }
                    if (mode == Mode.Connected && issue.isNotBlank()) TextButton(c.sync::refresh) { Text(issue) }
                    if (catalogs) Catalogs(c) { catalogs = false }
                    else Library(c, all, grid, filter, { filter = it }, { details = it }, { add() }, { settings = true }, { catalogs = true })
                }
                opening?.let { book ->
                    BackHandler { c.close() }
                    Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Cover(c, book, Modifier.width(116.dp))
                            Text(book.title, Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
                            BusyLine(true)
                            TextButton(c::close) { Text("Cancel") }
                        }
                    }
                }
            }
            SnackbarHost(host, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
        }
    }
    details?.let { book ->
        Details(c, book, { details = null }, { details = null; add(book.id) })
    }
    val disclosure = "Sync titles, shelves, reading places, highlights, notes and catalog names through Layer. Add each book file on each device."
    if (mode == Mode.Offer && activity.incoming.isEmpty()) AlertDialog({ c.sync.enable(false) },
        title = { Text("Connect Leaf to Layer?") }, text = { Text(disclosure) },
        confirmButton = { TextButton({ c.sync.enable(true) }) { Text("Connect") } },
        dismissButton = { TextButton({ c.sync.enable(false) }) { Text("Keep local") } })
    if (settings) Sheet("Settings", { settings = false }) {
        VolumePreference(c)
        Text("Volume up goes back one page. Volume down goes forward.", style = MaterialTheme.typography.bodySmall)
        Text("Books stay on this device.")
        if (mode != Mode.Absent) {
            Toggle("Connect to Layer", mode == Mode.Connected, c.sync::enable)
            Text(disclosure)
            if (mode == Mode.Connected) TextButton({ LayerClient.openTrash(activity, collections) }) { Text("Layer Trash") }
        } else Text("Install Layer to sync across devices.")
        val licenses by produceState("") {
            value = withContext(Dispatchers.IO) { activity.assets.open("notices.txt").bufferedReader().use { it.readText() } }
        }
        var show by remember { mutableStateOf(false) }
        TextButton({ show = !show }) { Text("Open-source licenses") }
        if (show) Text(licenses, style = MaterialTheme.typography.bodySmall)
    }
    if (activity.incoming.isNotEmpty()) AlertDialog(onDismissRequest = { activity.incoming = emptyList() },
        title = { Text("Add to Leaf?") }, text = { Text("Copy ${activity.incoming.size} file(s) to your library.") },
        confirmButton = { TextButton({
            c.close()
            c.import(activity.incoming)
            activity.incoming = emptyList()
        }, enabled = transfer == null) { Text("Add") } },
        dismissButton = { TextButton({ activity.incoming = emptyList() }) { Text("Cancel") } })
}

@Composable
private fun Library(c: LeafController, all: List<Book>?, grid: LazyGridState, filter: Filter, update: (Filter) -> Unit,
                    details: (Book) -> Unit, add: () -> Unit, settings: () -> Unit, catalogs: () -> Unit) {
    var filters by remember { mutableStateOf(false) }
    var focus by remember { mutableStateOf(false) }
    val chrome = rememberScrollAwayChrome(focus || filter.query.isNotEmpty(), filter, grid.scrollPosition())
    val list by produceState<List<Book>?>(null, all, filter) {
        val books = all ?: return@produceState
        val old = value
        val keep = grid.isScrollInProgress || grid.firstVisibleItemIndex > 0
        value = withContext(Dispatchers.Default) {
            val sorted = filter.apply(books)
            if (keep && old != null) {
                val order = old.mapIndexed { i, item -> item.id to i }.toMap()
                sorted.sortedBy { order[it.id] ?: Int.MAX_VALUE }
            } else sorted
        }
    }
    LaunchedEffect(filter) { grid.scrollToItem(0) }
    if (filters) Sheet("Library", { filters = false }) {
        Options("Sort", listOf("Recent", "Added", "Title", "Author", "Progress"), filter.order) { update(filter.copy(order = it)) }
        Options("Show", listOf("", "Unread", "Reading", "Finished"), filter.state) { update(filter.copy(state = it)) }
        Options("Format", listOf("", "EPUB", "PDF"), filter.format) { update(filter.copy(format = it)) }
        val tags = all.orEmpty().flatMap { it.labels }.distinct().sorted()
        if (tags.isNotEmpty()) Options("Shelves and tags", listOf("") + tags, filter.label) { update(filter.copy(label = it)) }
        Toggle("On this device", filter.local) { update(filter.copy(local = it)) }
        TextButton({ update(Filter()); filters = false }) { Text("Reset") }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gutter = screenGutter(maxWidth)
        val shown = list.orEmpty()
        fun read(item: Book) { if (item.local) c.open(item) else details(item) }
        ScrollAwayLayout(chrome, Modifier.fillMaxSize(), header = {
            Column {
                LayerTopBar("Leaf", gutter, trailing = {
                    LayerIconButton(LayerIcons.Add, "Add books", add)
                    LayerIconButton(R.drawable.ic_leaf_catalogs, "Catalogs", catalogs)
                    LayerIconButton(LayerIcons.Settings, "Settings", settings)
                })
                PillSearch(filter.query, { update(filter.copy(query = it)) }, "Title, author or tag",
                    Modifier.padding(horizontal = gutter).onFocusChanged { focus = it.hasFocus })
                Row(Modifier.padding(horizontal = gutter).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(filter.label.ifEmpty { "Library" }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton({ filters = true }) {
                        Icon(androidx.compose.ui.res.painterResource(LayerIcons.Filter), "Sort and filter")
                        Spacer(Modifier.width(6.dp))
                        Text(filter.order)
                    }
                }
            }
        }) { top ->
            LazyVerticalGrid(GridCells.Adaptive(132.dp), state = grid, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(gutter, top, gutter, 24.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                if (shown.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth().padding(top = 52.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        when {
                            list == null -> { var slow by remember { mutableStateOf(false) }
                                LaunchedEffect(Unit) { delay(120); slow = true }
                                if (slow) CircularProgressIndicator() }
                            all.isNullOrEmpty() -> {
                                Text("Your library", style = MaterialTheme.typography.headlineSmall)
                                Text("Bring an EPUB or PDF from Files.", Modifier.padding(vertical = 16.dp))
                                Button(add) { Text("Open a book") }
                                TextButton(catalogs) { Text("Browse catalogs") }
                            }
                            else -> { Text("No matching books"); TextButton({ update(Filter()) }) { Text("Clear filters") } }
                        }
                    }
                }
                val reading = shown.filter { it.status == "Reading" }
                if (reading.isNotEmpty() && filter == Filter()) item(key = "continue", span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        SectionTitle("Continue")
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(reading, key = { it.id }) { item ->
                                Row(Modifier.width(284.dp).clip(TileShape).background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .combinedClickable(onClick = { read(item) }, onLongClick = { details(item) }).padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Cover(c, item, Modifier.width(64.dp))
                                    Column(Modifier.padding(start = 12.dp)) {
                                        Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Progress(item)
                                    }
                                }
                            }
                        }
                        SectionTitle("All books", Modifier.padding(top = 20.dp))
                    }
                }
                items(shown, key = { it.id }) { item ->
                    Column(Modifier.combinedClickable(onClick = { read(item) }, onLongClick = { details(item) })) {
                        Cover(c, item, Modifier.fillMaxWidth())
                        Text(item.title, Modifier.padding(top = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleSmall)
                        if (item.author.isNotBlank()) Text(item.author, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Progress(item)
                    }
                }
            }
        }
    }
}

@Composable private fun Progress(item: Book) {
    val status = if (item.status == "Reading") "${item.percent}%" else item.status
    Text("${item.format} · $status" + if (item.local) "" else " · Locate file",
        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp))
    if (item.status == "Reading") LinearProgressIndicator({ item.percent / 100f }, Modifier.fillMaxWidth().height(2.dp))
}

@Composable private fun Cover(c: LeafController, book: Book, modifier: Modifier) {
    val image by produceState(c.cover(book.id), book.id, book.local) {
        if (book.local && value == null) value = withContext(Dispatchers.IO) { c.loadCover(book.id) }
    }
    Box(modifier.aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        image?.let { Image(remember(it) { it.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            ?: Text(book.title, Modifier.padding(12.dp), style = MaterialTheme.typography.titleMedium, maxLines = 5)
    }
}

@Composable fun Sheet(title: String, dismiss: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            body()
        }
    }
}

@Composable internal fun VolumePreference(c: LeafController) {
    Toggle("Volume buttons turn pages", c.volumeTurns) { c.volumeTurns = it }
}

@Composable fun Toggle(label: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = TouchMin)
        .toggleable(value, role = Role.Switch, onValueChange = change), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, onCheckedChange = null)
    }
}

@Composable fun Options(title: String, options: List<String>, value: String, change: (String) -> Unit) {
    Text(title, style = MaterialTheme.typography.labelLarge)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(options) { item ->
            FilterChip(item == value, { change(item) }, { Text(item.ifEmpty { "All" }) })
        }
    }
}

@Composable private fun Details(c: LeafController, book: Book, dismiss: () -> Unit, locate: () -> Unit) {
    var title by remember { mutableStateOf(book.title) }
    var author by remember { mutableStateOf(book.author) }
    var labels by remember { mutableStateOf(book.labels.joinToString()) }
    var finished by remember { mutableStateOf(book.finished) }
    val context = LocalContext.current
    val marks by produceState(emptyList<Mark>(), book.id) { value = withContext(Dispatchers.IO) { c.db.marks(book.id) } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri != null) c.io.launch {
            runCatching { requireNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter().use {
                it.write(markdown(book, marks))
            } }.onFailure { c.message("Couldn’t save notes. Try another folder.") }
        }
    }
    Sheet("Book details", dismiss) {
        if (!book.local) Button(locate) { Text("Locate file") }
        OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("Title") })
        OutlinedTextField(author, { author = it }, Modifier.fillMaxWidth(), label = { Text("Author") })
        OutlinedTextField(labels, { labels = it }, Modifier.fillMaxWidth(), label = { Text("Shelves, #tags (comma separated)") })
        Toggle("Finished", finished) { finished = it }
        Button({
            c.edit { metadata(book, title.trim(), author.trim(),
                labels.split(',').map(String::trim).filter(String::isNotEmpty).toSet(), finished) }
            dismiss()
        }, enabled = title.isNotBlank()) { Text("Save") }
        if (marks.isNotEmpty()) {
            SectionTitle("Notes and marks · ${marks.size}")
            TextButton({ save.launch("${book.title}.md") }) { Text("Export Markdown") }
            val export by produceState("", marks) { value = withContext(Dispatchers.Default) { markdown(book, marks) } }
            var preview by remember { mutableStateOf(false) }
            TextButton({ preview = !preview }) { Text("Preview and share") }
            if (preview) {
                Text(export, style = MaterialTheme.typography.bodyMedium)
                Button({ context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND)
                    .setType("text/plain").putExtra(Intent.EXTRA_TEXT, export), "Share notes")) },
                    enabled = export.length in 1..100000) { Text("Share") }
            }
        }
        if (book.local) TextButton({ c.dropCopy(book.id); dismiss() }) { Text("Remove local copy") }
        Text("Removing from the library keeps your annotations.", style = MaterialTheme.typography.bodySmall)
        TextButton({ c.remove(Key(BOOK, book.id)); dismiss() }) { Text("Remove from library", color = MaterialTheme.colorScheme.error) }
    }
}
