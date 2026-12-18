package dev.mandel.layer.pass

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.design.ArtShape
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TimedHairline
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.TwoPaneMin
import dev.mandel.layer.design.rememberSecondClock
import dev.mandel.layer.design.screenGutter
import dev.mandel.layer.vault.AccessCard
import dev.mandel.layer.vault.AllowDialog
import dev.mandel.layer.vault.DevicesScreen
import dev.mandel.layer.vault.TopRow
import dev.mandel.layer.vault.VaultController
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/**
 * What the screens show and do. [MainActivity] is the real one; debug builds
 * have a preview with sample entries and no vault (PassPreviewActivity).
 */
interface PassHost {
    val access: VaultController
    val snapshot: Vault.Snapshot?
    val loadError: String?
    val unlocked: Boolean
    val revealed: Map<String, Body>
    val syncStatus: LayerClient.SyncStatus?
    var screen: MainActivity.Screen
    var message: String?
    var undo: Entry?

    fun lock()
    fun refresh()
    fun revoke(w: Wrap)
    fun reveal(e: Entry)
    fun save(existing: Entry?, path: String, url: String, text: String)
    fun delete(e: Entry)
    fun restore(e: Entry)
    fun addSamples()
    fun wipe()
    fun openTrash()
    fun copy(label: String, value: String)
}

@Composable
fun PassApp(act: PassHost, dark: Boolean = isSystemInDarkTheme()) {
    LayerTheme(dark) {
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(act.message) { act.message?.let { snackbar.showSnackbar(it); act.message = null } }
        LaunchedEffect(act.undo) {
            val gone = act.undo ?: return@LaunchedEffect
            val r = snackbar.showSnackbar("Deleted ${gone.path}", actionLabel = "Undo", duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) act.restore(gone)
            act.undo = null
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Scaffold(
                snackbarHost = {
                    SnackbarHost(snackbar, Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)))
                },
                contentWindowInsets = WindowInsets(0),
            ) { pad ->
                // Top and sides here, once; each pane adds the bottom (navigation bar, keyboard) itself.
                Box(
                    Modifier.padding(pad).fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)),
                ) { Panes(act) }
            }
            act.access.state.asking?.let { AllowDialog(act.access, it) }
        }
    }
}

/** The list, the open entry, or (on a wide window) both side by side. */
@Composable
private fun Panes(act: PassHost) {
    var query by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    var dirty by remember { mutableStateOf(false) } // the edit form has unsaved changes
    var leaving by remember { mutableStateOf<MainActivity.Screen?>(null) } // where to go if they're discarded
    val go: (MainActivity.Screen) -> Unit = { to -> if (dirty) leaving = to else act.screen = to }

    val s = act.screen
    if (s != MainActivity.Screen.List) BackHandler {
        go(if (s is MainActivity.Screen.Edit && s.id != null) MainActivity.Screen.View(s.id) else MainActivity.Screen.List)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gutter = screenGutter(maxWidth)
        val twoPane = maxWidth >= TwoPaneMin
        // Outer gutters and a 16 dp gap around a 280-360 dp list; the rest is the entry.
        val listWidth = ((maxWidth - gutter * 2 - 16.dp) * 0.4f).coerceIn(280.dp, 360.dp)
        val showList = s == MainActivity.Screen.List || (twoPane && s != MainActivity.Screen.Devices)
        val showDetail = s != MainActivity.Screen.List || twoPane
        Column(Modifier.fillMaxSize()) {
            TestBanner(gutter)
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (showList) ListPane(
                    act, query, { query = it }, listState, go,
                    start = gutter, end = if (twoPane) 8.dp else gutter, twoPane = twoPane,
                    modifier = if (twoPane) Modifier.width(gutter + listWidth + 8.dp) else Modifier.weight(1f),
                )
                if (showList && showDetail) VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                // One call site for both layouts, so a half-written edit survives folding.
                if (showDetail) Box(Modifier.weight(1f).fillMaxHeight()) {
                    DetailPane(act, s, go, start = if (twoPane) 16.dp else gutter, end = gutter) { dirty = it }
                }
            }
        }
    }
    leaving?.let { to ->
        AlertDialog(
            onDismissRequest = { leaving = null },
            title = { Text("Discard changes?") },
            text = { Text("This entry has changes that aren't saved.") },
            confirmButton = { DangerButton("Discard") { leaving = null; dirty = false; act.screen = to } },
            dismissButton = { DialogButton("Keep editing") { leaving = null } },
        )
    }
}

@Composable
private fun DetailPane(
    act: PassHost, s: MainActivity.Screen, go: (MainActivity.Screen) -> Unit,
    start: Dp, end: Dp, onDirty: (Boolean) -> Unit,
) {
    val entries = act.snapshot?.entries
    when (s) {
        MainActivity.Screen.List -> Notice(
            LayerIcons.Key, "Select an entry", "Its details appear here.",
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        )
        is MainActivity.Screen.View -> {
            val e = entries?.firstOrNull { it.id == s.id }
            if (e != null) ViewScreen(act, e, go, start, end)
            // A new entry is opened just before the list that holds it reloads; a deleted one never comes.
            else LaunchedEffect(s.id) { delay(1_000); act.screen = MainActivity.Screen.List }
        }
        is MainActivity.Screen.Edit -> EditScreen(act, s.id?.let { id -> entries?.firstOrNull { it.id == id } }, go, start, end, onDirty)
        MainActivity.Screen.Devices -> DevicesScreen(act.access, onBack = { go(MainActivity.Screen.List) }, onRevoke = act::revoke)
    }
}

/** Always visible: this is a prototype holding sample data only. */
@Composable
private fun TestBanner(gutter: Dp) = Text(
    "TEST VAULT · sample data only",
    modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.tertiaryContainer).padding(horizontal = gutter, vertical = 4.dp),
    color = MaterialTheme.colorScheme.onTertiaryContainer, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
)

// ---- buttons ----

@Composable
private fun DialogButton(label: String, enabled: Boolean = true, onClick: () -> Unit) =
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = TouchMin)) { Text(label) }

@Composable
private fun DangerButton(label: String, @DrawableRes icon: Int? = null, onClick: () -> Unit) = TextButton(
    onClick = onClick, modifier = Modifier.heightIn(min = TouchMin),
    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
) { IconLabel(icon, label) }

@Composable
private fun TonalButton(label: String, @DrawableRes icon: Int? = null, modifier: Modifier = Modifier, onClick: () -> Unit) =
    FilledTonalButton(onClick = onClick, shape = PillShape, modifier = modifier.heightIn(min = TouchMin)) { IconLabel(icon, label) }

@Composable
private fun IconLabel(@DrawableRes icon: Int?, label: String) {
    if (icon != null) {
        Icon(painterResource(icon), null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
    }
    Text(label)
}

@Composable
private fun Overflow(act: PassHost, go: (MainActivity.Screen) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    var confirmWipe by rememberSaveable { mutableStateOf(false) }
    Box {
        LayerIconButton(LayerIcons.More, "More", onClick = { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuItem(LayerIcons.Add, "Add sample entries") { open = false; act.addSamples() }
            MenuItem(LayerIcons.Devices, "Devices with access") { open = false; go(MainActivity.Screen.Devices) }
            MenuItem(LayerIcons.Archive, "Trash") { open = false; act.openTrash() }
            if (act.unlocked) MenuItem(LayerIcons.Lock, "Lock now") { open = false; act.lock() }
            MenuItem(LayerIcons.Trash, "Wipe test vault", MaterialTheme.colorScheme.error) { open = false; confirmWipe = true }
        }
    }
    if (confirmWipe) AlertDialog(
        onDismissRequest = { confirmWipe = false },
        title = { Text("Wipe the test vault?") },
        text = { Text("Deletes every test entry, every device's access and this phone's Pass key, on all devices. Entries stay in the layer's Trash for 30 days, still encrypted.") },
        confirmButton = { DangerButton("Wipe") { confirmWipe = false; act.wipe() } },
        dismissButton = { DialogButton("Cancel") { confirmWipe = false } },
    )
}

@Composable
private fun MenuItem(@DrawableRes icon: Int, label: String, color: Color? = null, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(label, color = color ?: MaterialTheme.colorScheme.onSurface) },
    leadingIcon = { Icon(painterResource(icon), null, Modifier.size(24.dp), tint = color ?: MaterialTheme.colorScheme.onSurfaceVariant) },
    onClick = onClick,
)

// ---- list ----

@Composable
private fun ListPane(
    act: PassHost, query: String, onQuery: (String) -> Unit, listState: LazyListState, go: (MainActivity.Screen) -> Unit,
    start: Dp, end: Dp, twoPane: Boolean, modifier: Modifier,
) = Column(modifier.fillMaxHeight()) {
    val snap = act.snapshot
    val entries = snap?.entries.orEmpty()
    val results = remember(entries, query) { Search.filter(entries, query) }
    val selected = when (val s = act.screen) {
        is MainActivity.Screen.View -> s.id
        is MainActivity.Screen.Edit -> s.id
        else -> null
    }
    // The icon buttons' own 12 dp padding lines their glyphs up with the gutter.
    Row(Modifier.fillMaxWidth().padding(start = start, end = (end - 12.dp).coerceAtLeast(0.dp), top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        PillSearch(
            query, onQuery,
            placeholder = if (entries.isNotEmpty()) "Search ${entries.size} entries" else "Search",
            modifier = Modifier.weight(1f),
            trailing = { LayerIconButton(LayerIcons.Add, "New entry", onClick = { go(MainActivity.Screen.Edit(null)) }) },
        )
        // The narrower list pane leaves this to the menu.
        if (act.unlocked && !twoPane) LayerIconButton(LayerIcons.Lock, "Lock now", onClick = { act.lock() })
        Overflow(act, go)
    }
    act.syncStatus?.takeIf { it.stale(System.currentTimeMillis()) }?.let {
        Text(
            "Offline", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = start, end = end, bottom = 4.dp),
        )
    }
    if (snap == null) {
        if (act.loadError != null) Notice(
            LayerIcons.LayerMark, "Can't reach Layer",
            "Pass keeps its entries in the Layer app. Check that it's installed and set up, then try again.",
            Modifier.weight(1f).verticalScroll(rememberScrollState()), action = "Try again" to { act.refresh() },
        )
        return@Column
    }
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth().padding(start = start - 8.dp, end = end - 8.dp),
        state = listState,
        contentPadding = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom).add(WindowInsets(bottom = 24.dp)).asPaddingValues(),
    ) {
        item(key = "access") { AccessCard(act.access, onCreate = { act.access.createVault() }, gutter = 8.dp) }
        when {
            entries.isEmpty() -> item(key = "empty") {
                Notice(
                    LayerIcons.Key, "No entries", "Add one with the + button, or choose Add sample entries from the menu once the vault is open.",
                    Modifier.fillParentMaxHeight(0.65f),
                )
            }
            results.isEmpty() -> item(key = "none") {
                Notice(LayerIcons.Search, "No matches", "Nothing matches \"$query\"", Modifier.fillParentMaxHeight(0.65f))
            }
            else -> items(results, key = { "e-" + it.id }) { e ->
                EntryRow(e, selected = twoPane && e.id == selected) { if (e.id != selected) go(MainActivity.Screen.View(e.id)) }
            }
        }
        if (entries.isNotEmpty()) item(key = "trash") {
            TextButton(
                onClick = { act.openTrash() }, modifier = Modifier.padding(top = 8.dp).heightIn(min = TouchMin),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) { IconLabel(LayerIcons.Archive, "Trash") }
        }
    }
}

/** A letter on a quiet tile, so the list has a steady left edge. */
@Composable
private fun Monogram(e: Entry, selected: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.size(48.dp).clip(ArtShape).background(if (selected) scheme.surface else scheme.surfaceContainerHigh).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val letter = e.name.firstOrNull { it.isLetterOrDigit() }
        if (letter != null) Text(letter.uppercase(), style = MaterialTheme.typography.titleMedium, color = if (selected) scheme.onSurface else scheme.onSurfaceVariant)
        else Icon(painterResource(LayerIcons.Key), null, Modifier.size(24.dp), tint = scheme.onSurfaceVariant)
    }
}

@Composable
private fun EntryRow(e: Entry, selected: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(TileShape)
            .background(if (selected) scheme.secondaryContainer else Color.Transparent)
            .clickable(onClick = onClick)
            .semantics { this.selected = selected }
            .heightIn(min = 60.dp)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Monogram(e, selected)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (selected) scheme.onSecondaryContainer else scheme.onSurface,
            )
            val sub = listOf(e.folder, e.url).filter { it.isNotEmpty() }.joinToString(" · ")
            if (sub.isNotEmpty()) Text(
                sub, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
            )
        }
    }
}

/** A centered message for an empty pane, with the one thing that helps. */
@Composable
private fun Notice(
    @DrawableRes icon: Int, title: String, body: String, modifier: Modifier = Modifier,
    action: Pair<String, () -> Unit>? = null,
) = Column(
    modifier.fillMaxWidth().padding(24.dp),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Box(
        Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) { Icon(painterResource(icon), null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer) }
    Spacer(Modifier.height(24.dp))
    Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
    Spacer(Modifier.height(8.dp))
    Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    action?.let { (label, onClick) ->
        Spacer(Modifier.height(24.dp))
        TonalButton(label, onClick = onClick)
    }
}

// ---- one entry ----

/** One labelled value in the entry card, with its actions on the right. */
@Composable
private fun Field(label: String, actions: @Composable RowScope.() -> Unit = {}, value: @Composable () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(4.dp))
        value()
    }
    Spacer(Modifier.width(8.dp))
    actions()
}

@Composable
private fun FieldDivider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewScreen(act: PassHost, e: Entry, go: (MainActivity.Screen) -> Unit, start: Dp, end: Dp) {
    val body = act.revealed[e.id]
    var show by rememberSaveable(e.id) { mutableStateOf(false) }
    LaunchedEffect(e.id, act.unlocked) { if (act.unlocked && body == null) act.reveal(e) }
    val scroll = rememberSaveable(e.id, saver = ScrollState.Saver) { ScrollState(0) }
    Column(Modifier.fillMaxSize()) {
        TopRow(e.name, onBack = { go(MainActivity.Screen.List) }, gutter = start)
        Column(
            Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                .verticalScroll(scroll).padding(start = start, end = end, top = 8.dp, bottom = 24.dp),
        ) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = TileShape, modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                Column(Modifier.padding(vertical = 8.dp)) {
                    if (body == null) {
                        Field("Password") { Secret("•".repeat(12)) }
                        TonalButton("Unlock to show", LayerIcons.Lock, Modifier.padding(start = 16.dp, bottom = 12.dp)) { act.reveal(e) }
                    } else {
                        Field("Password", actions = {
                            LayerIconButton(
                                if (show) LayerIcons.VisibilityOff else LayerIcons.Visibility,
                                if (show) "Hide password" else "Show password", onClick = { show = !show },
                            )
                            LayerIconButton(LayerIcons.Copy, "Copy password", onClick = { act.copy("password", body.password) })
                        }) {
                            if (show) Secret(body.password)
                            else Secret("•".repeat(minOf(body.password.length, 16)), Modifier.semantics { contentDescription = "Hidden" })
                        }
                        if (body.username.isNotEmpty()) {
                            FieldDivider()
                            Field("Username", actions = {
                                LayerIconButton(LayerIcons.Copy, "Copy username", onClick = { act.copy("username", body.username) })
                            }) { Text(body.username, style = MaterialTheme.typography.bodyLarge) }
                        }
                        remember(body) { body.otpauth?.let { Totp.parse(it) } }?.let {
                            FieldDivider()
                            OtpField(act, it)
                        }
                    }
                    val url = e.url.ifEmpty { body?.url.orEmpty() }
                    if (url.isNotEmpty()) {
                        FieldDivider()
                        Field("URL", actions = {
                            LayerIconButton(LayerIcons.Copy, "Copy URL", onClick = { act.copy("URL", url) })
                        }) { Text(url, style = MaterialTheme.typography.bodyLarge) }
                    }
                    FieldDivider()
                    Field("Path") { Text(e.path, style = MaterialTheme.typography.bodyLarge) }
                    if (body != null && body.extra.isNotEmpty()) {
                        FieldDivider()
                        Field("Other lines") {
                            Text(body.extra, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TonalButton("Edit", LayerIcons.Edit) { go(MainActivity.Screen.Edit(e.id)) }
                DangerButton("Delete", LayerIcons.Trash) { act.delete(e) }
            }
            val changed = remember(e.changed) { DateFormat.getDateTimeInstance().format(Date(e.changed)) }
            Text(
                "Changed $changed" + if (e.test) " · test entry" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp),
            )
        }
    }
}

@Composable
private fun Secret(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)

/** The current one-time code over the time it has left, as in Codes; the next code shows in the last 5 s. */
@Composable
private fun OtpField(act: PassHost, p: Totp.Params) {
    val now = rememberSecondClock()
    val step = now / 1000 / p.period
    val code = remember(p, step) { Totp.code(p, now) }
    val next = remember(p, step) { Totp.code(p, now + p.period * 1000L) }
    val left = Totp.remaining(p, now)
    Field("One-time code", actions = {
        LayerIconButton(LayerIcons.Copy, "Copy code", onClick = { act.copy("code", code) })
    }) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            Text(
                formatCode(code), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.headlineSmall, maxLines = 1, softWrap = false,
                modifier = Modifier.semantics { contentDescription = "Code ${code.toList().joinToString(" ")}" },
            )
            TimedHairline(Modifier.padding(vertical = 4.dp).widthIn(max = 200.dp).clip(PillShape), periodSeconds = p.period)
            // Reserved line, so the block never changes height when the next code appears.
            Text(
                "next " + formatCode(next), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false,
                modifier = Modifier.alpha(if (left <= 5) 1f else 0f).clearAndSetSemantics {},
            )
        }
    }
}

/** "123 456" / "1234 5678": split in the middle (thin space), as in Codes. */
private fun formatCode(c: String): String = if (c.length < 6) c else c.substring(0, c.length / 2) + "\u2009" + c.substring(c.length / 2)

// ---- editing ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditScreen(act: PassHost, e: Entry?, go: (MainActivity.Screen) -> Unit, start: Dp, end: Dp, onDirty: (Boolean) -> Unit) {
    val old = e?.let { act.revealed[it.id] }
    val back = { go(if (e == null) MainActivity.Screen.List else MainActivity.Screen.View(e.id)) }
    if (e != null && old == null) {
        // Editing needs the current body: unlock first.
        LaunchedEffect(e.id) { act.reveal(e) }
        Column(Modifier.fillMaxSize()) {
            TopRow("Edit ${e.name}", onBack = back, gutter = start)
            Notice(
                LayerIcons.Lock, "Locked", "Unlock to edit this entry.",
                Modifier.weight(1f).verticalScroll(rememberScrollState()), action = "Unlock" to { act.reveal(e) },
            )
        }
        return
    }
    val oldPath = e?.path.orEmpty()
    val oldUrl = e?.url.orEmpty()
    val oldText = old?.text ?: "\nlogin: "
    var path by rememberSaveable(e?.id) { mutableStateOf(oldPath) }
    var url by rememberSaveable(e?.id) { mutableStateOf(oldUrl) }
    var text by rememberSaveable(e?.id) { mutableStateOf(oldText) }
    var generating by rememberSaveable { mutableStateOf(false) }
    val dirty = path != oldPath || url != oldUrl || text != oldText
    LaunchedEffect(dirty) { onDirty(dirty) }
    DisposableEffect(Unit) { onDispose { onDirty(false) } }
    val plain = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)
    Column(Modifier.fillMaxSize()) {
        TopRow(if (e == null) "New entry" else "Edit ${e.name}", onBack = back, gutter = start)
        Column(
            Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                .verticalScroll(rememberScrollState()).padding(start = start, end = end, top = 8.dp, bottom = 24.dp).widthIn(max = 640.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(path, { path = it }, label = { Text("Path (folder/name)") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = plain)
            OutlinedTextField(url, { url = it }, label = { Text("Website or app id (for autofill)") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = plain)
            OutlinedTextField(
                text, { text = it }, label = { Text("Password on the first line, then anything") }, minLines = 5,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.fillMaxWidth(),
                keyboardOptions = plain,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TonalButton("Generate password", LayerIcons.Key) { generating = true }
                Button(
                    onClick = { act.save(e, path, url, text) }, enabled = path.isNotBlank(),
                    shape = PillShape, modifier = Modifier.heightIn(min = TouchMin),
                ) { IconLabel(LayerIcons.Check, "Save") }
            }
            if (e != null) Text("The previous version is kept (one level).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (generating) GenerateDialog(onDismiss = { generating = false }) { pw ->
        generating = false
        val rest = text.substringAfter('\n', "")
        text = pw + "\n" + rest
    }
}

@Composable
private fun GenerateDialog(onDismiss: () -> Unit, onUse: (String) -> Unit) {
    var length by rememberSaveable { mutableIntStateOf(24) }
    var lower by rememberSaveable { mutableStateOf(true) }
    var upper by rememberSaveable { mutableStateOf(true) }
    var digits by rememberSaveable { mutableStateOf(true) }
    var symbols by rememberSaveable { mutableStateOf(true) }
    val opts = Generator.Options(length, lower, upper, digits, symbols)
    var pw by rememberSaveable(opts) { mutableStateOf(runCatching { Generator.generate(opts) }.getOrDefault("")) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Generate password") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = TileShape, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        pw.ifEmpty { "Choose at least one kind" }, style = MaterialTheme.typography.titleMedium,
                        fontFamily = if (pw.isEmpty()) null else FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                TextButton(
                    onClick = { pw = runCatching { Generator.generate(opts) }.getOrDefault("") },
                    modifier = Modifier.align(Alignment.End).heightIn(min = TouchMin),
                ) { IconLabel(LayerIcons.Refresh, "Another") }
                Text("Length $length", style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
                Slider(
                    value = length.toFloat(), onValueChange = { length = it.toInt() }, valueRange = 8f..64f,
                    modifier = Modifier.semantics { contentDescription = "Length" },
                )
                Choice("Lowercase a–z", lower) { lower = it }
                Choice("Uppercase A–Z", upper) { upper = it }
                Choice("Digits 0–9", digits) { digits = it }
                Choice("Symbols !#%…", symbols) { symbols = it }
            }
        },
        confirmButton = { DialogButton("Use", enabled = pw.isNotEmpty()) { onUse(pw) } },
        dismissButton = { DialogButton("Cancel", onClick = onDismiss) },
    )
}

@Composable
private fun Choice(label: String, value: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(value, role = Role.Checkbox, onValueChange = onChange).heightIn(min = TouchMin),
    verticalAlignment = Alignment.CenterVertically,
) {
    Checkbox(value, onCheckedChange = null)
    Spacer(Modifier.width(12.dp))
    Text(label, style = MaterialTheme.typography.bodyLarge)
}
