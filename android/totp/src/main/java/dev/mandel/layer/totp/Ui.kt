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
import androidx.compose.material3.SnackbarHost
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

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            FloatingActionButton(onClick = { adding = true }, modifier = Modifier.navigationBarsPadding()) {
                Icon(MaterialIcons.Filled.Add, "Add account")
            }
        },
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            SearchField(query, accounts.size, Modifier.statusBarsPadding()) { query = it }
            if (act.syncing) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            else Spacer(Modifier.height(2.dp))

            when {
                snap == null && act.loadError != null -> Notice("Can't reach Layer", act.loadError!!)
                snap == null -> Spacer(Modifier)
                accounts.isEmpty() -> EmptyState(act)
                else -> LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(bottom = 96.dp),
                    modifier = Modifier.fillMaxSize().imePadding(),
                ) {
                    if (query.isBlank()) {
                        if (top.isNotEmpty()) {
                            item(key = "h-suggested") { SectionLabel("Suggested") }
                            items(top, key = { "s-" + it.id }) { a ->
                                SuggestedCard(a, now, onCopy) { editing = a }
                            }
                            item(key = "h-all") { SectionLabel("All accounts") }
                        }
                        var letter: Char? = null
                        for (a in accounts) {
                            val l = a.title.firstOrNull()?.uppercaseChar()?.takeIf { it.isLetter() } ?: '#'
                            if (l != letter) {
                                letter = l
                                stickyHeader(key = "l-$l") { LetterHeader(l) }
                            }
                            item(key = "a-" + a.id) { CodeRow(a, now, onCopy) { editing = a } }
                        }
                    } else {
                        if (results.isEmpty()) item { Notice("No matches", "Nothing matches \"$query\"") }
                        items(results, key = { "r-" + it.id }) { a -> CodeRow(a, now, onCopy) { editing = a } }
                    }
                }
            }
        }
    }

    editing?.let { a -> EditSheet(a, onDismiss = { editing = null }, act) }
    if (adding) AddSheet(act, onDismiss = { adding = false }, onManual = { adding = false; manual = true })
    if (manual) ManualDialog(onDismiss = { manual = false }) { i, l, s -> manual = false; act.addManual(i, l, s) }
    act.pendingAdd?.let { ConfirmAdd(it, act) }
    act.askPassword?.let { json -> PasswordDialog(onDismiss = { act.askPassword = null }) { act.importAegis(json, it) } }
}

@Composable
private fun SearchField(query: String, count: Int, modifier: Modifier, onChange: (String) -> Unit) {
    TextField(
        value = query,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        placeholder = { Text(if (count > 0) "Search $count accounts" else "Search") },
        leadingIcon = { Icon(MaterialIcons.Filled.Search, null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(MaterialIcons.Filled.Clear, "Clear search") }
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
private fun SectionLabel(text: String) = Text(
    text.uppercase(Locale.getDefault()),
    style = MaterialTheme.typography.labelLarge,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp),
)

@Composable
private fun LetterHeader(l: Char) = Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
    Text(
        l.toString(),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 10.dp, bottom = 2.dp),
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

/** "123 456" / "1234 5678": split in the middle for reading aloud or typing. */
fun formatCode(c: String): String = if (c.length < 6) c else c.substring(0, c.length / 2) + " " + c.substring(c.length / 2)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SuggestedCard(a: Account, now: Long, onCopy: (Account) -> Unit, onLong: () -> Unit) {
    val code = remember(a.id, now / 1000 / a.period) { Otp.code(a, now) }
    val left = Otp.remaining(a, now)
    ElevatedCard(
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(20.dp))
            .combinedClickable(onClick = { onCopy(a) }, onLongClick = onLong, onClickLabel = "Copy code")
            .semantics { contentDescription = "${a.title}, code ${code.toList().joinToString(" ")}, $left seconds left" },
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Logo(a, 48.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(a.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (a.subtitle.isNotEmpty()) Text(
                    a.subtitle, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    formatCode(code),
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, fontSize = 32.sp,
                    color = MaterialTheme.colorScheme.primary, maxLines = 1,
                )
                NextCode(a, now, left)
            }
            Ring(left, a.period, 34.dp)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CodeRow(a: Account, now: Long, onCopy: (Account) -> Unit, onLong: () -> Unit) {
    val code = remember(a.id, now / 1000 / a.period) { Otp.code(a, now) }
    val left = Otp.remaining(a, now)
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = { onCopy(a) }, onLongClick = onLong, onClickLabel = "Copy code")
            .semantics { contentDescription = "${a.title}, code ${code.toList().joinToString(" ")}, $left seconds left" }
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Logo(a, 36.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(a.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (a.subtitle.isNotEmpty()) Text(
                a.subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(formatCode(code), fontFamily = FontFamily.Monospace, fontSize = 22.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            NextCode(a, now, left)
        }
        Spacer(Modifier.width(10.dp))
        Ring(left, a.period, 22.dp)
    }
}

/** In a code's last 5 seconds, show the one that comes next. */
@Composable
private fun NextCode(a: Account, now: Long, left: Int) {
    if (left <= 5) Text(
        "next " + formatCode(Otp.code(a, now, step = 1)),
        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
    )
}

/** Time left as a ring that empties, with the seconds inside. Shape, not color, carries the meaning. */
@Composable
private fun Ring(left: Int, period: Int, size: Dp) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    val fill = MaterialTheme.colorScheme.primary
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val w = this.size.minDimension * 0.12f
            val inset = w / 2
            val arc = Size(this.size.width - w, this.size.height - w)
            drawArc(track, 0f, 360f, false, Offset(inset, inset), arc, style = Stroke(w))
            drawArc(fill, -90f, -360f * left / period, false, Offset(inset, inset), arc, style = Stroke(w, cap = StrokeCap.Round))
        }
        Text("$left", fontSize = (size.value * 0.36f).sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

/** Bundled logo for the issuer; else the icon Aegis carried over; else a letter. */
@Composable
private fun Logo(a: Account, size: Dp) {
    val ctx = LocalContext.current
    val img: ImageBitmap? = remember(a.issuer, a.label, a.icon) {
        Icons.iconFor(ctx, a.issuer, a.label)?.asImageBitmap()
            ?: a.icon?.let { b64 ->
                runCatching {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
    }
    if (img != null) {
        Box(
            Modifier.size(size).clip(RoundedCornerShape(size / 4)).background(Color.White),
            contentAlignment = Alignment.Center,
        ) { Image(img, null, Modifier.size(size * 0.8f)) }
    } else {
        val palette = listOf(
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer,
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer,
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer,
        )
        val (bg, fg) = palette[Math.floorMod(a.title.lowercase().hashCode(), palette.size)]
        Box(Modifier.size(size).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
            Text(
                a.title.firstOrNull()?.uppercase() ?: "?", color = fg,
                fontSize = (size.value * 0.45f).sp, fontWeight = FontWeight.SemiBold,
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
    var confirmDelete by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.navigationBarsPadding().imePadding().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Logo(a, 40.dp)
                Spacer(Modifier.width(12.dp))
                Text(a.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(issuer, { issuer = it }, label = { Text("Service") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(label, { label = it }, label = { Text("Account") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
            Row {
                TextButton(onClick = { confirmDelete = true }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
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
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete ${a.title}?") },
        text = { Text("It's removed from every device. Make sure you can still sign in to ${a.title} another way (or have turned off 2FA there).") },
        confirmButton = {
            TextButton(onClick = { confirmDelete = false; act.delete(a); onDismiss() }) {
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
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
                Text("This export is encrypted. Enter the password you use to unlock Aegis.")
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
                                Logo(a, 24.dp)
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
