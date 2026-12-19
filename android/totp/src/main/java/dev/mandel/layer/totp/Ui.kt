package dev.mandel.layer.totp

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.design.ArtShape
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TimedHairline
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.design.rememberSecondClock
import dev.mandel.layer.design.screenGutter
import dev.mandel.layer.vault.AccessCard
import dev.mandel.layer.vault.AllowDialog
import dev.mandel.layer.vault.DevicesScreen
import dev.mandel.layer.vault.VaultController
import dev.mandel.layer.vault.Wrap
import java.time.ZoneId

/**
 * Pure lock-screen presentation & auto-unlock decision policy for Codes.
 */
internal object CodesLockPolicy {
    fun shouldAutoUnlock(
        locked: Boolean,
        promptOnLoad: Boolean,
        declined: Boolean,
        hasIdentity: Boolean,
        hasAccess: Boolean,
        hasWindowFocus: Boolean,
        promptShowing: Boolean,
        loadError: String?,
        unlockError: String?,
    ): Boolean = locked && promptOnLoad && !declined && (hasIdentity || hasAccess) && hasWindowFocus &&
        !promptShowing && loadError == null && unlockError == null

    fun shouldShowUnlockButton(
        declined: Boolean,
        loadError: String?,
        unlockError: String?,
    ): Boolean = declined || loadError != null || unlockError != null
}

/**
 * What the screens show and do. [MainActivity] is the real one; debug builds
 * have a preview with sample accounts and no vault (CodesPreviewActivity).
 */
interface CodesHost {
    val access: VaultController
    val locked: Boolean
    val declined: Boolean get() = false
    val unlockError: String? get() = null
    val snapshot: Vault.Snapshot?
    val loadError: String?
    val syncStatus: LayerClient.SyncStatus?
    val deleted: List<Pair<Account, Long>>
    var undo: Account?
    var pendingAdd: MainActivity.PendingAdd?
    var askPassword: String?
    var message: String?
    var screen: MainActivity.Screen

    fun unlock()
    fun refresh()
    fun createVault()
    fun revoke(w: Wrap)
    fun copy(a: Account, now: Long)
    fun rename(a: Account, issuer: String, label: String)
    fun delete(a: Account)
    fun restore(a: Account)
    fun openTrash()
    fun confirmAdd()
    fun addManual(issuer: String, label: String, secret: String)
    fun importAegis(json: String, password: CharArray?)
    fun startScan()
    fun startImage()
    fun startAegis()
    fun pasteLink()
}

/** One centered column on every width, so the codes always line up in the same place. */
private val ColumnMax = 560.dp

@Composable
fun CodesApp(act: CodesHost, dark: Boolean = isSystemInDarkTheme()) {
    LayerTheme(dark) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (act.locked) {
                LockScreen(
                    declined = act.declined,
                    loadError = act.loadError,
                    unlockError = act.unlockError,
                    onUnlock = { act.unlock() },
                )
            } else {
                Codes(act)
            }
        }
    }
}

/** A glyph in a tonal circle, above a centered message. */
@Composable
private fun HeroIcon(@DrawableRes icon: Int) = Box(
    Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
    contentAlignment = Alignment.Center,
) {
    Icon(painterResource(icon), null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
}

@Composable
private fun LockScreen(
    declined: Boolean,
    loadError: String?,
    unlockError: String?,
    onUnlock: () -> Unit,
) {
    val error = loadError ?: unlockError
    val showUnlockButton = CodesLockPolicy.shouldShowUnlockButton(declined, loadError, unlockError)
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HeroIcon(LayerIcons.Lock)
        Spacer(Modifier.height(24.dp))
        if (!showUnlockButton) {
            Text(
                "Unlocking…",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(20.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.5.dp,
            )
        } else {
            Text(
                "Codes is locked",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            if (error != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onUnlock,
                shape = PillShape,
                modifier = Modifier.widthIn(min = 160.dp).heightIn(min = TouchMin),
            ) { Text("Unlock") }
        }
    }
}

/** Trash and Devices with access, at the foot of the list. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Footer(act: CodesHost, gutter: Dp) = FlowRow(Modifier.padding(horizontal = gutter - 12.dp, vertical = 8.dp)) {
    if (act.deleted.isNotEmpty()) FooterButton(LayerIcons.Trash, "Trash (${act.deleted.size})") { act.openTrash() }
    if (act.snapshot?.access?.noVault == false) FooterButton(LayerIcons.Devices, "Devices with access") { act.screen = MainActivity.Screen.Devices }
}

@Composable
private fun FooterButton(@DrawableRes icon: Int, label: String, onClick: () -> Unit) = TextButton(
    onClick = onClick,
    modifier = Modifier.heightIn(min = TouchMin),
    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
    contentPadding = ButtonDefaults.TextButtonContentPadding,
) {
    Icon(painterResource(icon), null, Modifier.size(20.dp))
    Spacer(Modifier.width(8.dp))
    Text(label)
}

@Composable
private fun Codes(act: CodesHost) {
    // Held here so a visit to Devices keeps the search and the place in the list.
    var query by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val snackbar = remember { SnackbarHostState() }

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

    Scaffold(
        snackbarHost = {
            SnackbarHost(snackbar, Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)))
        },
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
            when (act.screen) {
                MainActivity.Screen.Devices -> {
                    BackHandler { act.screen = MainActivity.Screen.List }
                    DevicesScreen(act.access, onBack = { act.screen = MainActivity.Screen.List }, onRevoke = act::revoke)
                }
                MainActivity.Screen.List -> CodesList(act, query, { query = it }, listState)
            }
        }
    }
    act.access.state.asking?.let { AllowDialog(act.access, it) }
}

@Composable
private fun CodesList(act: CodesHost, query: String, onQuery: (String) -> Unit, listState: LazyListState) {
    val snap = act.snapshot
    val now = rememberSecondClock()
    var editing by remember { mutableStateOf<Account?>(null) }
    var adding by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current

    val accounts = snap?.accounts.orEmpty()
    // Suggestions are recomputed when the minute changes, not every second.
    val minute = now / 60_000
    val top = remember(snap, minute) {
        if (snap == null) emptyList() else Suggest.top(accounts.filter { it.readable }, snap.usage, now, ZoneId.systemDefault())
    }
    val results = remember(accounts, query) { Search.filter(accounts, query) }
    val groups = remember(accounts) { groupByService(accounts) }
    val onCopy: (Account) -> Unit = { a ->
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        act.copy(a, System.currentTimeMillis())
    }
    val logos = snap?.logos.orEmpty()

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val gutter = screenGutter(maxWidth)
        val wide = maxWidth > ColumnMax + gutter * 2
        Column(Modifier.widthIn(max = ColumnMax + gutter * 2).fillMaxSize()) {
            PillSearch(
                query, onQuery,
                placeholder = if (accounts.isNotEmpty()) "Search ${accounts.size} accounts" else "Search",
                modifier = Modifier.padding(horizontal = gutter, vertical = 8.dp),
                trailing = { LayerIconButton(LayerIcons.Add, "Add account", onClick = { adding = true }) },
            )
            // The shared 30 s window. Codes with another period are rare; their rows
            // show the next code in their own last seconds too.
            TimedHairline(if (wide) Modifier.padding(horizontal = gutter).clip(PillShape) else Modifier)
            act.syncStatus?.takeIf { it.stale(now) }?.let { st ->
                Text(
                    "Offline · last synced " + (if (st.lastOkAt == 0L) "never" else ago(st.lastOkAt, now)),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = gutter, vertical = 4.dp),
                )
            }

            // No list until there's something to put in it: an empty one would forget a restored scroll position.
            if (snap == null) {
                if (act.loadError != null) Notice(
                    LayerIcons.LayerMark, "Can't reach Layer",
                    "Codes reads your accounts through the Layer app. Check that it's installed and set up, then try again.",
                    Modifier.weight(1f).verticalScroll(rememberScrollState()), action = "Try again" to { act.refresh() },
                )
            } else LazyColumn(
                state = listState,
                contentPadding = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom).add(WindowInsets(bottom = 16.dp)).asPaddingValues(),
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                // Only when there's something to do: set up, create, waiting, no access, devices asking.
                item(key = "access") { AccessCard(act.access, onCreate = act::createVault, gutter = gutter) }
                if (accounts.isEmpty()) {
                    item(key = "empty") {
                        Notice(
                            LayerIcons.Key, "No accounts yet", "Add one with the + button, or bring everything over from Aegis.",
                            Modifier.fillParentMaxHeight(0.65f), action = "Import Aegis export" to { act.startAegis() },
                        )
                    }
                    return@LazyColumn
                }
                if (query.isNotBlank()) {
                    if (results.isEmpty()) item(key = "none") {
                        Notice(LayerIcons.Search, "No matches", "Nothing matches \"$query\"", Modifier.fillParentMaxHeight(0.65f))
                    }
                    items(results, key = { "r-" + it.id }) { a -> CodeRow(a, now, logos, gutter, onCopy) { editing = a } }
                    return@LazyColumn
                }
                if (top.isNotEmpty()) {
                    itemsIndexed(top, key = { _, a -> "s-" + a.id }) { i, a ->
                        // Edge to edge on the cover screen; one rounded group in the centered column.
                        val shape = if (wide) groupShape(i == 0, i == top.lastIndex) else RectangleShape
                        CodeRow(a, now, logos, gutter, onCopy, suggested = true, shape = shape) { editing = a }
                    }
                    item(key = "divider") {
                        if (wide) Spacer(Modifier.height(8.dp)) else HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                // Several accounts at one service: the label once, its accounts beneath.
                for (group in groups) {
                    if (group.size == 1) {
                        val a = group[0]
                        item(key = "a-" + a.id) { CodeRow(a, now, logos, gutter, onCopy) { editing = a } }
                    } else {
                        item(key = "g-" + group[0].id) { ServiceHeader(group[0], gutter) }
                        items(group, key = { "a-" + it.id }) { a ->
                            CodeRow(a, now, logos, gutter, onCopy, child = true) { editing = a }
                        }
                    }
                }
                item(key = "footer") { Footer(act, gutter) }
            }
        }
    }

    editing?.let { a -> EditSheet(a, onDismiss = { editing = null }, act) }
    if (adding) AddSheet(act, onDismiss = { adding = false }, onManual = { adding = false; manual = true })
    if (manual) ManualDialog(onDismiss = { manual = false }) { i, l, s -> manual = false; act.addManual(i, l, s) }
    act.pendingAdd?.let { ConfirmAdd(it, act) }
    act.askPassword?.let { json -> PasswordDialog(onDismiss = { act.askPassword = null }) { act.importAegis(json, it) } }
}

private fun groupShape(first: Boolean, last: Boolean): Shape {
    val t = if (first) 16.dp else 0.dp
    val b = if (last) 16.dp else 0.dp
    return RoundedCornerShape(topStart = t, topEnd = t, bottomStart = b, bottomEnd = b)
}

/** A centered message that fills an empty list, with the one thing that helps. */
@Composable
private fun Notice(
    @DrawableRes icon: Int, title: String, body: String, modifier: Modifier = Modifier,
    action: Pair<String, () -> Unit>? = null,
) = Column(
    modifier.fillMaxWidth().padding(32.dp),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    HeroIcon(icon)
    Spacer(Modifier.height(24.dp))
    Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
    Spacer(Modifier.height(8.dp))
    Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    action?.let { (label, onClick) ->
        Spacer(Modifier.height(24.dp))
        FilledTonalButton(onClick = onClick, shape = PillShape, modifier = Modifier.heightIn(min = TouchMin)) { Text(label) }
    }
}

/** "123 456" / "1234 5678": split in the middle (thin space) for reading aloud or typing. */
fun formatCode(c: String): String = if (c.length < 6) c else c.substring(0, c.length / 2) + "\u2009" + c.substring(c.length / 2)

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
    a: Account, now: Long, logos: Map<String, String>, gutter: Dp, onCopy: (Account) -> Unit,
    suggested: Boolean = false, child: Boolean = false, shape: Shape = RectangleShape, onLong: () -> Unit,
) {
    // Under a service label the row names just the account: "Acme Team" / "me@x.org".
    val (title, subtitle) = if (child) {
        val parts = a.label.split(" · ", limit = 2)
        parts[0].ifBlank { a.issuer } to parts.getOrElse(1) { "" }
    } else a.title to a.subtitle
    // Without the secret (this phone isn't in the vault yet) the row keeps its shape with dots for the code.
    val readable = a.readable
    val code = remember(a.id, readable, now / 1000 / a.period) { if (readable) Otp.code(a, now) else "•".repeat(a.digits) }
    val left = Otp.remaining(a, now)
    Row(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (suggested) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent)
            .combinedClickable(onClick = { onCopy(a) }, onLongClick = onLong, onClickLabel = "Copy code", onLongClickLabel = "Edit")
            .semantics { contentDescription = if (readable) "${a.title} $subtitle, code ${code.toList().joinToString(" ")}, $left seconds left" else "${a.title} $subtitle, code hidden" }
            .padding(horizontal = gutter, vertical = 6.dp)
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
                color = if (!readable) MaterialTheme.colorScheme.onSurfaceVariant else if (suggested) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            // In the code's last 5 s; fits within the two-line row height, so rows never grow.
            if (readable && left <= 5) Text(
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
private fun ServiceHeader(a: Account, gutter: Dp) = Text(
    a.issuer, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines = 1, overflow = TextOverflow.Ellipsis,
    modifier = Modifier.fillMaxWidth().padding(start = gutter, end = gutter, top = 12.dp),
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
    if (img != null) {
        Box(modifier.clip(ArtShape).background(Color.White), contentAlignment = Alignment.Center) {
            Image(img, null, Modifier.fillMaxSize(0.78f))
        }
    } else {
        val palette = listOf(
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer,
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer,
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer,
        )
        val (bg, fg) = palette[Math.floorMod(normalizeIssuer(a.title).hashCode(), palette.size)]
        Box(modifier.clip(ArtShape).background(bg), contentAlignment = Alignment.Center) {
            Text(
                a.title.firstOrNull()?.uppercase() ?: "?", color = fg, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleMedium, maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(act: CodesHost, onDismiss: () -> Unit, onManual: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Text(
                "Add account", style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
            )
            SheetAction(LayerIcons.QrCode, "Scan QR code", "Point the camera at the setup code") { onDismiss(); act.startScan() }
            SheetAction(LayerIcons.Image, "QR code from an image", "A screenshot of the setup page") { onDismiss(); act.startImage() }
            SheetAction(LayerIcons.Link, "Paste link", "An otpauth:// link you copied") { onDismiss(); act.pasteLink() }
            SheetAction(LayerIcons.Key, "Enter key manually", "Type the setup key") { onManual() }
            HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            SheetAction(LayerIcons.Download, "Import Aegis export", "Plain or password-protected .json") { onDismiss(); act.startAegis() }
        }
    }
}

@Composable
private fun SheetAction(@DrawableRes icon: Int, title: String, detail: String, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp).padding(horizontal = 24.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Icon(painterResource(icon), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.width(16.dp))
    Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditSheet(a: Account, onDismiss: () -> Unit, act: CodesHost) {
    var issuer by remember(a.id) { mutableStateOf(a.issuer) }
    var label by remember(a.id) { mutableStateOf(a.label) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()
                .padding(horizontal = 24.dp).padding(bottom = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Logo(a, act.snapshot?.logos.orEmpty(), Modifier.size(48.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        a.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "${a.digits} digits · every ${a.period} s · ${a.algo}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(issuer, { issuer = it }, label = { Text("Service") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(label, { label = it }, label = { Text("Account") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(24.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { act.delete(a); onDismiss() }, modifier = Modifier.heightIn(min = TouchMin),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Icon(painterResource(LayerIcons.Trash), null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Delete")
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = TouchMin)) { Text("Cancel") }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { act.rename(a, issuer, label); onDismiss() },
                    enabled = issuer != a.issuer || label != a.label,
                    shape = PillShape, modifier = Modifier.heightIn(min = TouchMin),
                ) { Text("Save") }
            }
        }
    }
}

/** A dialog's answer, at the 48 dp touch height. */
@Composable
private fun DialogButton(label: String, enabled: Boolean = true, onClick: () -> Unit) =
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = TouchMin)) { Text(label) }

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
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(issuer, { issuer = it }, label = { Text("Service") }, singleLine = true)
                OutlinedTextField(label, { label = it }, label = { Text("Account (optional)") }, singleLine = true)
                OutlinedTextField(
                    secret, { secret = it }, label = { Text("Setup key") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                )
            }
        },
        confirmButton = { DialogButton("Add", enabled = issuer.isNotBlank() && secret.isNotBlank()) { onAdd(issuer, label, secret) } },
        dismissButton = { DialogButton("Cancel", onClick = onDismiss) },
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
                Text("This export is encrypted. Enter its password: Aegis's backup password if you set one in Aegis under Settings, Security, otherwise your Aegis password.")
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    pw, { pw = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
            }
        },
        confirmButton = { DialogButton("Unlock", enabled = pw.isNotEmpty()) { onSubmit(pw.toCharArray()); pw = "" } },
        dismissButton = { DialogButton("Cancel", onClick = onDismiss) },
    )
}

@Composable
private fun ConfirmAdd(p: MainActivity.PendingAdd, act: CodesHost) {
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
        confirmButton = { DialogButton("Add") { act.confirmAdd() } },
        dismissButton = { DialogButton("Cancel") { act.pendingAdd = null } },
    )
}
