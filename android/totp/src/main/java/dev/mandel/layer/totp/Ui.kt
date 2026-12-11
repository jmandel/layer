package dev.mandel.layer.totp

import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons as MaterialIcons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.time.ZoneId
import java.util.Locale

@Composable
fun CodesApp(act: MainActivity) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (act.locked) LockScreen { act.unlock() } else Codes(act)
        }
    }
}

@Composable
private fun LockScreen(onUnlock: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(MaterialIcons.Filled.Lock, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text("Codes is locked", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(24.dp))
        OutlinedButton(onClick = onUnlock) { Text("Unlock") }
    }
}

/** Current time, ticking on each second boundary. */
@Composable
private fun rememberNow(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1000 - value % 1000)
        }
    }
    return now
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun Codes(act: MainActivity) {
    val snap = act.snapshot
    val now = rememberNow()
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<Account?>(null) }
    var adding by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val haptic = LocalHapticFeedback.current
    val listState = rememberLazyListState()

    LaunchedEffect(act.message) {
        act.message?.let { snackbar.showSnackbar(it); act.message = null }
    }
    LaunchedEffect(act.undo) {
        val gone = act.undo ?: return@LaunchedEffect
        val name = gone.title + if (gone.subtitle.isNotEmpty()) " · ${gone.subtitle}" else ""
        val r = snackbar.showSnackbar("Deleted $name", actionLabel = "Undo", duration = SnackbarDuration.Long)
        if (r == SnackbarResult.ActionPerformed) act.restore(gone)
        act.undo = null
    }
    var showDeleted by remember { mutableStateOf(false) }

    val accounts = snap?.accounts.orEmpty()
    // Suggestions are recomputed when the minute changes, not every second.
    val minute = now / 60_000
    val top = remember(snap, minute) {
        if (snap == null) emptyList() else Suggest.top(accounts, snap.usage, now, ZoneId.systemDefault())
    }
    val results = remember(accounts, query) { Search.filter(accounts, query) }
    val onCopy: (Account) -> Unit = { a ->
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        act.copy(a, System.currentTimeMillis())
    }

    val logos = snap?.logos.orEmpty()

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            SearchField(query, accounts.size, Modifier.statusBarsPadding(), onAdd = { adding = true }) { query = it }
            TimeBar()
            act.syncStatus?.takeIf { it.stale(now) }?.let { st ->
                Text(
                    "Offline · last synced " + (if (st.lastOkAt == 0L) "never" else ago(st.lastOkAt, now)),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            when {
                snap == null && act.loadError != null -> Notice("Can't reach Layer", act.loadError!!)
                snap == null -> Spacer(Modifier)
                accounts.isEmpty() -> EmptyState(act)
                else -> LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(bottom = 16.dp),
                    modifier = Modifier.fillMaxSize().imePadding(),
                ) {
                    if (query.isBlank() && top.isNotEmpty()) {
                        items(top, key = { "s-" + it.id }) { a ->
                            CodeRow(a, now, logos, suggested = true, onCopy) { editing = a }
                        }
                        item(key = "divider") { HorizontalDivider() }
                    }
                    if (query.isNotBlank() && results.isEmpty()) item { Notice("No matches", "Nothing matches \"$query\"") }
                    if (query.isNotBlank()) {
                        items(results, key = { "r-" + it.id }) { a -> CodeRow(a, now, logos, suggested = false, onCopy) { editing = a } }
                    } else {
                        // Several accounts at one service: the label once, its accounts beneath.
                        for (group in groupByService(accounts)) {
                            if (group.size == 1) {
                                val a = group[0]
                                item(key = "a-" + a.id) { CodeRow(a, now, logos, suggested = false, onCopy) { editing = a } }
                            } else {
                                item(key = "g-" + group[0].id) { ServiceHeader(group[0]) }
                                items(group, key = { "a-" + it.id }) { a ->
                                    CodeRow(a, now, logos, suggested = false, onCopy, child = true) { editing = a }
                                }
                            }
                        }
                        if (act.deleted.isNotEmpty()) item(key = "deleted") {
                            TextButton(onClick = { showDeleted = true }, modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
                                Text("Recently deleted (${act.deleted.size})")
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { a -> EditSheet(a, onDismiss = { editing = null }, act) }
    if (showDeleted) DeletedSheet(act, now, onDismiss = { showDeleted = false })
    if (adding) AddSheet(act, onDismiss = { adding = false }, onManual = { adding = false; manual = true })
    if (manual) ManualDialog(onDismiss = { manual = false }) { i, l, s -> manual = false; act.addManual(i, l, s) }
    act.pendingAdd?.let { ConfirmAdd(it, act) }
    act.askPassword?.let { json -> PasswordDialog(onDismiss = { act.askPassword = null }) { act.importAegis(json, it) } }
}

@Composable
private fun SearchField(query: String, count: Int, modifier: Modifier, onAdd: () -> Unit, onChange: (String) -> Unit) {
    TextField(
        value = query,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        placeholder = { Text(if (count > 0) "Search $count accounts" else "Search", maxLines = 1) },
        leadingIcon = { Icon(MaterialIcons.Filled.Search, null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(MaterialIcons.Filled.Clear, "Clear search") }
            else IconButton(onClick = onAdd) { Icon(MaterialIcons.Filled.Add, "Add account") }
        },
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        ),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false),
    )
}

@Composable
private fun Notice(title: String, body: String) = Column(Modifier.fillMaxWidth().padding(32.dp)) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun EmptyState(act: MainActivity) = Column(Modifier.fillMaxWidth().padding(32.dp)) {
    Text("No accounts yet", style = MaterialTheme.typography.titleLarge)
    Spacer(Modifier.height(8.dp))
    Text(
        "Add one with the + button, or bring everything over from Aegis.",
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(16.dp))
    OutlinedButton(onClick = { act.startAegis() }) { Text("Import Aegis export") }
}

/** "123 456" / "1234 5678": split in the middle (thin space) for reading aloud or typing. */
fun formatCode(c: String): String = if (c.length < 6) c else c.substring(0, c.length / 2) + "\u2009" + c.substring(c.length / 2)

/**
 * Time left in the shared 30 s window, as a bar that drains smoothly every
 * frame and refills with a short ease at each new code. Codes with another
 * period are rare; their rows show the next code in their last seconds too.
 */
@Composable
private fun TimeBar() {
    val t by produceState(System.currentTimeMillis()) {
        while (true) withFrameMillis { value = System.currentTimeMillis() }
    }
    val phase = (t % 30_000L) / 1000f // seconds into the window
    val remaining = 1f - phase / 30f
    val refill = 0.45f
    val shown = if (phase < refill) {
        val x = phase / refill
        remaining * (1f - (1f - x) * (1f - x) * (1f - x)) // ease-out cubic up to the level it drains from
    } else remaining
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val fill = MaterialTheme.colorScheme.primary
    Canvas(
        Modifier.fillMaxWidth().height(3.dp)
            .semantics { contentDescription = "${(remaining * 30).toInt() + 1} seconds until codes change" },
    ) {
        drawRect(track)
        drawRect(fill, size = Size(size.width * shown, size.height))
    }
}

/**
 * One account. Every row has the same shape: a square logo exactly as tall as
 * the two text lines beside it (so logos form an even column and grow with the
 * text size), name over account on the left, code over a reserved "next" line
 * on the right (so rows never change height when the next code appears).
 * Tap copies, long-press edits. Suggested rows are tinted with a larger code.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CodeRow(
    a: Account, now: Long, logos: Map<String, String>, suggested: Boolean,
    onCopy: (Account) -> Unit, child: Boolean = false, onLong: () -> Unit,
) {
    // Under a service label the row names just the account: "Acme Team" / "me@x.org".
    val (title, subtitle) = if (child) {
        val parts = a.label.split(" · ", limit = 2)
        parts[0].ifBlank { a.issuer } to parts.getOrElse(1) { "" }
    } else a.title to a.subtitle
    val code = remember(a.id, now / 1000 / a.period) { Otp.code(a, now) }
    val left = Otp.remaining(a, now)
    Row(
        Modifier.fillMaxWidth()
            .background(if (suggested) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent)
            .combinedClickable(onClick = { onCopy(a) }, onLongClick = onLong, onClickLabel = "Copy code")
            .semantics { contentDescription = "${a.title} $subtitle, code ${code.toList().joinToString(" ")}, $left seconds left" }
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // At very large text sizes the logo and code stop growing, so names keep their room.
        Logo(a, logos, Modifier.heightIn(max = 56.dp).fillMaxHeight().aspectRatio(1f))
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            // Invisible two-line stand-in: every row is two lines tall, whether or not it has an account line.
            Column(Modifier.alpha(0f).clearAndSetSemantics {}) {
                Text(" ", style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                Text(" ", style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            }
            Column {
                Text(
                    title, style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (suggested) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) Text(
                    subtitle, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        val scale = LocalDensity.current.fontScale
        val damp = minOf(scale, 1.3f) / scale // codes follow the text size up to 130%
        Column(Modifier.fillMaxHeight(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.Center) {
            Text(
                formatCode(code), fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false, letterSpacing = (-0.5).sp,
                fontSize = (if (suggested) 25f else 22f).times(damp).sp,
                lineHeight = (if (suggested) 28f else 25f).times(damp).sp,
                fontWeight = FontWeight.Medium,
                color = if (suggested) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            // In the code's last 5 s; fits within the two-line row height, so rows never grow.
            if (left <= 5) Text(
                "next " + formatCode(Otp.code(a, now, step = 1)), fontFamily = FontFamily.Monospace,
                fontSize = 12f.times(damp).sp, lineHeight = 14f.times(damp).sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false,
            )
        }
    }
}

/** Consecutive accounts (already sorted by name) at the same service. */
private fun groupByService(accounts: List<Account>): List<List<Account>> {
    val out = mutableListOf<MutableList<Account>>()
    for (a in accounts) {
        val last = out.lastOrNull()
        if (last != null && a.issuer.isNotBlank() && normalizeIssuer(last[0].issuer) == normalizeIssuer(a.issuer)) last += a
        else out += mutableListOf(a)
    }
    return out
}

/** Slim label above several accounts at one service; each row below keeps its logo. */
@Composable
private fun ServiceHeader(a: Account) = Text(
    a.issuer, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines = 1, overflow = TextOverflow.Ellipsis,
    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp),
)

/**
 * Logo fetched into the layer for this issuer; else the bundled pack; else the
 * icon Aegis carried over; else a letter.
 */
@Composable
private fun Logo(a: Account, logos: Map<String, String>, modifier: Modifier) {
    val ctx = LocalContext.current
    val fetched = logos[normalizeIssuer(a.issuer)]
    val img: ImageBitmap? = remember(a.issuer, a.label, a.icon, fetched) {
        fetched?.let { Icons.decode(it) }?.asImageBitmap()
            ?: Icons.iconFor(ctx, a.issuer, a.label)?.asImageBitmap()
            ?: a.icon?.let { b64 ->
                runCatching {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
    }
    // Sized by the caller (the row's text height); percentages keep the look at any size.
    // No BoxWithConstraints: rows measure intrinsic height, which subcomposition can't answer.
    val shape = RoundedCornerShape(25)
    if (img != null) {
        Box(modifier.clip(shape).background(Color.White), contentAlignment = Alignment.Center) {
            Image(img, null, Modifier.fillMaxSize(0.78f))
        }
    } else {
        val palette = listOf(
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer,
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer,
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer,
        )
        val (bg, fg) = palette[Math.floorMod(normalizeIssuer(a.title).hashCode(), palette.size)]
        Box(modifier.clip(shape).background(bg), contentAlignment = Alignment.Center) {
            Text(
                a.title.firstOrNull()?.uppercase() ?: "?", color = fg, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleMedium, maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(act: MainActivity, onDismiss: () -> Unit, onManual: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
            Text("Add account", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
            SheetAction("Scan QR code", "Point the camera at the setup code") { onDismiss(); act.startScan() }
            SheetAction("QR code from an image", "A screenshot of the setup page") { onDismiss(); act.startImage() }
            SheetAction("Paste link", "An otpauth:// link you copied") { onDismiss(); act.pasteLink() }
            SheetAction("Enter key manually", "Type the setup key") { onManual() }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SheetAction("Import Aegis export", "Plain or password-protected .json") { onDismiss(); act.startAegis() }
        }
    }
}

@Composable
private fun SheetAction(title: String, detail: String, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(title) },
    supportingContent = { Text(detail) },
    modifier = Modifier.combinedClickableCompat(onClick),
)

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit) = this.combinedClickable(onClick = onClick)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditSheet(a: Account, onDismiss: () -> Unit, act: MainActivity) {
    var issuer by remember(a.id) { mutableStateOf(a.issuer) }
    var label by remember(a.id) { mutableStateOf(a.label) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.navigationBarsPadding().imePadding().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Logo(a, act.snapshot?.logos.orEmpty(), Modifier.size(40.dp))
                Spacer(Modifier.width(12.dp))
                Text(a.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(issuer, { issuer = it }, label = { Text("Service") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(label, { label = it }, label = { Text("Account") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
            Row {
                TextButton(onClick = { act.delete(a); onDismiss() }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(
                    onClick = { act.rename(a, issuer, label); onDismiss() },
                    enabled = issuer != a.issuer || label != a.label,
                ) { Text("Save") }
            }
            Text(
                "${a.digits} digits · every ${a.period} s · ${a.algo}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Deleted accounts (from the layer's history), newest first; Restore brings one back on every device. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeletedSheet(act: MainActivity, now: Long, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 16.dp)) {
            Text("Recently deleted", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
            LazyColumn {
                items(act.deleted, key = { it.first.id }) { (a, at) ->
                    ListItem(
                        headlineContent = { Text(a.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Text(
                                listOf("Deleted " + ago(at, now), a.subtitle).filter { it.isNotEmpty() }.joinToString(" · "),
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingContent = { Logo(a, act.snapshot?.logos.orEmpty(), Modifier.size(40.dp)) },
                        trailingContent = { TextButton(onClick = { act.restore(a) }) { Text("Restore") } },
                    )
                }
            }
        }
    }
}

/** "just now", "5 min ago", "3 h ago", "2 days ago". */
fun ago(t: Long, now: Long): String {
    val m = (now - t) / 60_000
    return when {
        m < 1 -> "just now"
        m < 60 -> "$m min ago"
        m < 48 * 60 -> "${m / 60} h ago"
        else -> "${m / 60 / 24} days ago"
    }
}

@Composable
private fun ManualDialog(onDismiss: () -> Unit, onAdd: (String, String, String) -> Unit) {
    var issuer by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter setup key") },
        text = {
            Column {
                OutlinedTextField(issuer, { issuer = it }, label = { Text("Service") }, singleLine = true)
                OutlinedTextField(label, { label = it }, label = { Text("Account (optional)") }, singleLine = true)
                OutlinedTextField(
                    secret, { secret = it }, label = { Text("Setup key") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrect = false),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(issuer, label, secret) }, enabled = issuer.isNotBlank() && secret.isNotBlank()) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun PasswordDialog(onDismiss: () -> Unit, onSubmit: (CharArray) -> Unit) {
    var pw by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Aegis password") },
        text = {
            Column {
                Text("This export is encrypted. Enter its password: Aegis's backup password if you set one in Aegis → Settings → Security, otherwise your Aegis password.")
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    pw, { pw = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSubmit(pw.toCharArray()); pw = "" }, enabled = pw.isNotEmpty()) { Text("Unlock") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ConfirmAdd(p: MainActivity.PendingAdd, act: MainActivity) {
    AlertDialog(
        onDismissRequest = { act.pendingAdd = null },
        title = { Text(if (p.accounts.size == 1) "Add ${p.accounts[0].title}?" else "Add ${p.accounts.size} accounts?") },
        text = {
            Column {
                if (p.accounts.size == 1) {
                    val a = p.accounts[0]
                    if (a.subtitle.isNotEmpty()) Text(a.subtitle)
                } else {
                    LazyColumn(Modifier.height(240.dp)) {
                        items(p.accounts.sortedWith(byName)) { a ->
                            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Logo(a, act.snapshot?.logos.orEmpty(), Modifier.size(24.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    a.title + if (a.subtitle.isNotEmpty()) " · ${a.subtitle}" else "",
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                val notes = buildList {
                    if (p.duplicates > 0) add("${p.duplicates} already added")
                    if (p.skipped > 0) add("${p.skipped} skipped (not time-based codes)")
                }
                if (notes.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(notes.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
                Text("From ${p.source}. Synced to your other devices.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { act.confirmAdd() }) { Text("Add") } },
        dismissButton = { TextButton(onClick = { act.pendingAdd = null }) { Text("Cancel") } },
    )
}
