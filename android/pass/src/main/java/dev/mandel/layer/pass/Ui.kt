package dev.mandel.layer.pass

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

@Composable
fun PassApp(act: MainActivity) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme) {
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(act.message) { act.message?.let { snackbar.showSnackbar(it); act.message = null } }
        LaunchedEffect(act.undo) {
            val gone = act.undo ?: return@LaunchedEffect
            val r = snackbar.showSnackbar("Deleted ${gone.path}", actionLabel = "Undo", duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) act.restore(gone)
            act.undo = null
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Scaffold(snackbarHost = { SnackbarHost(snackbar) }, contentWindowInsets = WindowInsets(0)) { pad ->
                Column(Modifier.padding(pad).fillMaxSize()) {
                    TestBanner(Modifier.statusBarsPadding())
                    val s = act.screen
                    if (s != MainActivity.Screen.List) BackHandler { act.screen = MainActivity.Screen.List }
                    when (s) {
                        MainActivity.Screen.List -> ListScreen(act)
                        is MainActivity.Screen.View -> act.snapshot?.entries?.firstOrNull { it.id == s.id }?.let { ViewScreen(act, it) }
                            ?: LaunchedEffect(s.id) { act.screen = MainActivity.Screen.List }
                        is MainActivity.Screen.Edit -> EditScreen(act, s.id?.let { id -> act.snapshot?.entries?.firstOrNull { it.id == id } })
                        MainActivity.Screen.Devices -> DevicesScreen(act)
                    }
                }
            }
            act.asking?.let { AllowDialog(act, it) }
        }
    }
}

/** Always visible: this is a prototype holding sample data only. */
@Composable
private fun TestBanner(modifier: Modifier) = Text(
    "TEST VAULT · sample data only",
    modifier = modifier.fillMaxWidth().background(MaterialTheme.colorScheme.tertiaryContainer).padding(horizontal = 16.dp, vertical = 4.dp),
    color = MaterialTheme.colorScheme.onTertiaryContainer, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
)

@Composable
private fun TopRow(title: String, onBack: (() -> Unit)?, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "Back") } else Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        actions()
    }
}

@Composable
private fun Overflow(act: MainActivity) {
    var open by rememberSaveable { mutableStateOf(false) }
    var confirmWipe by rememberSaveable { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "More") }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(text = { Text("Add sample entries") }, onClick = { open = false; act.addSamples() })
        DropdownMenuItem(text = { Text("Devices with access") }, onClick = { open = false; act.screen = MainActivity.Screen.Devices })
        DropdownMenuItem(text = { Text("Trash") }, onClick = { open = false; act.openTrash() })
        if (act.unlocked) DropdownMenuItem(text = { Text("Lock now") }, onClick = { open = false; act.lock() })
        DropdownMenuItem(text = { Text("Wipe test vault", color = MaterialTheme.colorScheme.error) }, onClick = { open = false; confirmWipe = true })
    }
    if (confirmWipe) AlertDialog(
        onDismissRequest = { confirmWipe = false },
        title = { Text("Wipe the test vault?") },
        text = { Text("Deletes every test entry, every device's access and this phone's Pass key, on all devices. Entries stay in the layer's Trash for 30 days, still encrypted.") },
        confirmButton = { TextButton(onClick = { confirmWipe = false; act.wipe() }) { Text("Wipe", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text("Cancel") } },
    )
}

@Composable
private fun ListScreen(act: MainActivity) {
    val snap = act.snapshot
    var query by rememberSaveable { mutableStateOf("") }
    val entries = snap?.entries.orEmpty()
    val results = remember(entries, query) { Search.filter(entries, query) }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        TextField(
            value = query, onValueChange = { query = it }, modifier = Modifier.weight(1f),
            placeholder = { Text(if (entries.isNotEmpty()) "Search ${entries.size} entries" else "Search", maxLines = 1) },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Filled.Clear, "Clear search") }
                else IconButton(onClick = { act.screen = MainActivity.Screen.Edit(null) }) { Icon(Icons.Filled.Add, "New entry") }
            },
            singleLine = true, shape = RoundedCornerShape(28.dp),
            colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false),
        )
        if (act.unlocked) IconButton(onClick = { act.lock() }) { Icon(Icons.Filled.Lock, "Lock now") }
        Overflow(act)
    }
    act.syncStatus?.takeIf { it.stale(System.currentTimeMillis()) }?.let {
        Text("Offline", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
    }
    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { AccessCard(act) }
        when {
            snap == null && act.loadError != null -> item { Notice("Can't reach Layer", act.loadError!!) }
            snap == null -> {}
            entries.isEmpty() -> item { Notice("No entries", "Add one with +, or use ⋮ → Add sample entries once the vault is open.") }
            results.isEmpty() -> item { Notice("No matches", "Nothing matches \"$query\"") }
            else -> items(results, key = { it.id }) { e -> EntryRow(e) { act.screen = MainActivity.Screen.View(e.id) } }
        }
        if (entries.isNotEmpty()) item {
            TextButton(onClick = { act.openTrash() }, modifier = Modifier.padding(8.dp)) { Text("Trash") }
        }
    }
}

/** What this phone can do with the vault, and the next step if it can't yet. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccessCard(act: MainActivity) {
    val a = act.snapshot?.access ?: return
    val pending = if (a.mine != null) a.pending else emptyList()
    val (title, body, buttons) = when {
        !act.hasIdentity -> Triple(
            "Set up this phone",
            "Pass makes a key for this phone, protected by your fingerprint or PIN, then asks for access to the vault.",
            listOf<Pair<String, () -> Unit>>("Set up" to act::setUp),
        )
        a.noVault -> Triple(
            "No vault yet",
            "Create the TEST vault here. If another phone already has one, wait for it to sync instead.",
            listOf("Create test vault" to act::createVault),
        )
        a.mine == null && a.myRequest != null -> Triple(
            "Waiting for access",
            "Open Pass on a device that already has access and allow this phone. Check that it shows this code:\n${act.fingerprint(a.myRequest!!.recipient)}",
            emptyList(),
        )
        a.mine == null -> Triple(
            "No access",
            if (a.removed) "This phone was removed from the vault, or its request was denied." else "This phone can't open the vault.",
            listOf("Ask for access" to act::requestAccess),
        )
        // Shown whenever someone is waiting, so a dismissed (Later) request isn't forgotten.
        pending.isNotEmpty() -> Triple(
            "${pending.size} device${if (pending.size > 1) "s" else ""} asking for access",
            pending.joinToString { it.name },
            listOf((if (act.unlocked) "Review" else "Unlock to review") to act::review),
        )
        else -> return
    }
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium)
            if (buttons.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, f) in buttons) FilledTonalButton(onClick = f, modifier = Modifier.padding(top = 8.dp)) { Text(label) }
            }
        }
    }
}

@Composable
private fun EntryRow(e: Entry, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val sub = listOf(e.folder, e.url).filter { it.isNotEmpty() }.joinToString(" · ")
        if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Notice(title: String, body: String) = Column(Modifier.fillMaxWidth().padding(24.dp)) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewScreen(act: MainActivity, e: Entry) {
    val body = act.revealed[e.id]
    var show by rememberSaveable(e.id) { mutableStateOf(false) }
    LaunchedEffect(e.id, act.unlocked) { if (act.unlocked && body == null) act.reveal(e) }
    TopRow(e.name, onBack = { act.screen = MainActivity.Screen.List })
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp)) {
        Label("Path"); Text(e.path, style = MaterialTheme.typography.bodyLarge)
        val url = e.url.ifEmpty { body?.url.orEmpty() }
        if (url.isNotEmpty()) { Label("URL"); Text(url, style = MaterialTheme.typography.bodyLarge) }
        if (body == null) {
            Spacer(Modifier.height(16.dp))
            FilledTonalButton(onClick = { act.reveal(e) }) { Text("Unlock to show") }
        } else {
            Label("Password")
            Text(
                if (show) body.password else "•".repeat(minOf(body.password.length, 16)),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { act.copy("password", body.password) }) { Text("Copy password") }
                TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") }
            }
            if (body.username.isNotEmpty()) {
                Label("Username"); Text(body.username, style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { act.copy("username", body.username) }) { Text("Copy username") }
            }
            body.otpauth?.let { Totp.parse(it) }?.let { OtpBlock(act, it) }
            if (body.extra.isNotEmpty()) {
                Label("Other lines")
                Text(body.extra, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
        }
        Spacer(Modifier.height(24.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { act.screen = MainActivity.Screen.Edit(e.id) }) { Text("Edit") }
            TextButton(onClick = { act.delete(e) }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        }
        Text(
            "Changed " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(e.changed)) + if (e.test) " · test entry" else "",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OtpBlock(act: MainActivity, p: Totp.Params) {
    // Like Codes: no seconds text; a thin bar that drains every frame and
    // refills with a short ease, and the next code in the last 5 s.
    val now by produceState(System.currentTimeMillis()) {
        while (true) withFrameMillis { value = System.currentTimeMillis() }
    }
    val step = now / 1000 / p.period
    val code = remember(step) { Totp.code(p, now) }
    val left = Totp.remaining(p, now)
    Label("One-time code")
    FlowRow(verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.width(IntrinsicSize.Max).semantics { contentDescription = "Code ${code.toList().joinToString(" ")}, $left seconds left" }) {
            Text(formatCode(code), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.headlineSmall, maxLines = 1, softWrap = false)
            TimeBar(now, p.period, Modifier.fillMaxWidth().padding(vertical = 4.dp).height(3.dp))
            // Reserved line, so the block never changes height when the next code appears.
            Text(
                "next " + formatCode(remember(step) { Totp.code(p, now + p.period * 1000L) }),
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false,
                modifier = Modifier.alpha(if (left <= 5) 1f else 0f).clearAndSetSemantics {},
            )
        }
        TextButton(onClick = { act.copy("code", code) }, modifier = Modifier.align(Alignment.CenterVertically)) { Text("Copy code") }
    }
}

/** "123 456" / "1234 5678": split in the middle (thin space), as in Codes. */
private fun formatCode(c: String): String = if (c.length < 6) c else c.substring(0, c.length / 2) + " " + c.substring(c.length / 2)

/** Time left in the code's period: drains smoothly, refills with an ease-out over ~0.45 s. */
@Composable
private fun TimeBar(now: Long, period: Int, modifier: Modifier) {
    val phase = (now % (period * 1000L)) / 1000f
    val remaining = 1f - phase / period
    val refill = 0.45f
    val shown = if (phase < refill) {
        val x = phase / refill
        remaining * (1f - (1f - x) * (1f - x) * (1f - x))
    } else remaining
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val fill = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        drawRect(track)
        drawRect(fill, size = Size(size.width * shown, size.height))
    }
}

@Composable
private fun Label(s: String) = Text(
    s, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(top = 16.dp, bottom = 2.dp),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditScreen(act: MainActivity, e: Entry?) {
    val old = e?.let { act.revealed[it.id] }
    if (e != null && old == null) {
        // Editing needs the current body: unlock first.
        LaunchedEffect(e.id) { act.reveal(e) }
        TopRow("Edit ${e.name}", onBack = { act.screen = MainActivity.Screen.View(e.id) })
        Notice("Locked", "Unlock to edit this entry.")
        return
    }
    var path by rememberSaveable(e?.id) { mutableStateOf(e?.path.orEmpty()) }
    var url by rememberSaveable(e?.id) { mutableStateOf(e?.url.orEmpty()) }
    var text by rememberSaveable(e?.id) { mutableStateOf(old?.text ?: "\nlogin: ") }
    var generating by rememberSaveable { mutableStateOf(false) }
    TopRow(if (e == null) "New entry" else "Edit ${e.name}", onBack = { act.screen = if (e == null) MainActivity.Screen.List else MainActivity.Screen.View(e.id) })
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding().padding(horizontal = 16.dp)) {
        OutlinedTextField(path, { path = it }, label = { Text("Path (folder/name)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false))
        OutlinedTextField(url, { url = it }, label = { Text("Website or app id (for autofill)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false))
        OutlinedTextField(
            text, { text = it }, label = { Text("Password on the first line, then anything") }, minLines = 5,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { generating = true }, modifier = Modifier.padding(top = 8.dp)) { Text("Generate password") }
            FilledTonalButton(onClick = { act.save(e, path, url, text) }, enabled = path.isNotBlank(), modifier = Modifier.padding(top = 8.dp)) { Text("Save") }
        }
        if (e != null) Text("The previous version is kept (one level).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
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
                Text(pw.ifEmpty { "Choose at least one kind" }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text("Length $length")
                Slider(value = length.toFloat(), onValueChange = { length = it.toInt() }, valueRange = 8f..64f)
                for ((label, value, set) in listOf(
                    Triple("Lowercase a–z", lower) { v: Boolean -> lower = v },
                    Triple("Uppercase A–Z", upper) { v: Boolean -> upper = v },
                    Triple("Digits 0–9", digits) { v: Boolean -> digits = v },
                    Triple("Symbols !#%…", symbols) { v: Boolean -> symbols = v },
                )) Row(Modifier.fillMaxWidth().clickable { set(!value) }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(value, set)
                    Text(label)
                }
                TextButton(onClick = { pw = runCatching { Generator.generate(opts) }.getOrDefault("") }) { Text("Another") }
            }
        },
        confirmButton = { TextButton(onClick = { onUse(pw) }, enabled = pw.isNotEmpty()) { Text("Use") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DevicesScreen(act: MainActivity) {
    val a = act.snapshot?.access ?: return
    var revokingId by rememberSaveable { mutableStateOf<String?>(null) }
    val revoking = a.wraps.firstOrNull { it.id == revokingId }
    TopRow("Devices with access", onBack = { act.screen = MainActivity.Screen.List })
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
        val current = a.wraps.filter { it.vault == a.vault }
        item {
            Text(
                if (a.noVault) "No vault yet." else "Vault ${a.vault.take(8)} · ${current.size} with access. Each can unwrap the vault key; names and urls are readable by Pass on every layer device.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp),
            )
        }
        items(current, key = { "w" + it.id }) { w ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(w.name + if (w.member == a.me) " (this phone)" else "", style = MaterialTheme.typography.bodyLarge)
                val by = a.members.firstOrNull { it.id == w.by }?.name ?: if (w.by == w.member) "itself (created the vault)" else "another device"
                Text("${w.kind} · allowed by $by", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                a.members.firstOrNull { it.id == w.member }?.let { Text("Key ${act.fingerprint(it.recipient)}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                if (w.member != a.me) TextButton(onClick = { revokingId = w.id }) { Text("Remove…", color = MaterialTheme.colorScheme.error) }
            }
            HorizontalDivider()
        }
        val pending = if (a.noVault) emptyList() else a.pending
        if (pending.isNotEmpty()) {
            item { Label("  Asking for access") }
            items(pending, key = { "p" + it.id }) { m ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(m.name, style = MaterialTheme.typography.bodyLarge)
                    Text("Key ${act.fingerprint(m.recipient)}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    FlowRow {
                        TextButton(onClick = { act.deny(m) }) { Text("Deny") }
                        TextButton(onClick = { act.approve(m) }, enabled = a.mine != null) { Text("Allow") }
                    }
                }
            }
        }
        val stale = a.wraps.filter { it.vault != a.vault }
        if (stale.isNotEmpty()) item {
            Text("${stale.size} wrap(s) for another vault key (two vaults were made while apart); they are removed at the next key rotation.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
        }
    }
    revoking?.let { w ->
        AlertDialog(
            onDismissRequest = { revokingId = null },
            title = { Text("Remove ${w.name}?") },
            text = { Text("It loses access, and the vault key is replaced: every entry is re-encrypted and the other devices get the new key. Anything it already copied stays readable to it, as with any lost device.") },
            confirmButton = { TextButton(onClick = { revokingId = null; act.revoke(w) }) { Text("Remove and rotate", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { revokingId = null }) { Text("Cancel") } },
        )
    }
}

/** The permission prompt: another device asks to open the vault. */
@Composable
private fun AllowDialog(act: MainActivity, m: Member) {
    AlertDialog(
        onDismissRequest = { act.later(m) },
        title = { Text("Allow ${m.name} to open the vault?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${m.name} (${m.kind}) asks to read every password in the TEST vault.")
                Spacer(Modifier.height(8.dp))
                Text("Check it shows the same code:")
                Text(act.fingerprint(m.recipient), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                Text("If you didn't just set up Pass on that device, deny.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { act.approve(m) }) { Text("Allow") } },
        dismissButton = {
            Row {
                TextButton(onClick = { act.later(m) }) { Text("Later") }
                TextButton(onClick = { act.deny(m) }) { Text("Deny") }
            }
        },
    )
}
